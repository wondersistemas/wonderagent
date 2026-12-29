package br.com.wonder.agent.core.update;

import br.com.wonder.agent.core.config.AgentConfigInitializer;
import br.com.wonder.agent.core.service.WinSwServiceManager;
import br.com.wonder.agent.model.config.DesiredState;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Gerencia auto-atualização segura do próprio executável wonderagent.exe no Windows.
 *
 * Fluxo:
 *   1. Compara DesiredState.agentVersion com agent.version atual e consulta histórico/backoff
 *      de tentativas anteriores (.self-update-state.properties) para evitar loops de reinício.
 *   2. Exige SHA-256 válido em atualizações automáticas (e exige origem confiável se omitido via CLI).
 *   3. Baixa o novo .exe tratando redirects manualmente para nunca vazar Authorization entre origens.
 *   4. Valida integridade via SHA-256 e confere se o binário empacota a versão esperada (--version).
 *   5. Gera e dispara um script PowerShell fora da árvore/Job Object do WinSW (via WMI Win32_Process.Create)
 *      que para o serviço, faz backup, substitui o binário, reinicia e executa rollback se falhar.
 */
@Slf4j
@ApplicationScoped
public class AgentSelfUpdater {

    public static final String BOOT_HEALTHY_MARKER_NAME = ".boot-healthy";
    static final String STATE_FILE_NAME = ".self-update-state.properties";
    static final int MAX_ATTEMPTS_PER_TARGET = 3;
    private static final int MAX_REDIRECTS = 5;
    private static final Pattern SHA256_HEX_PATTERN = Pattern.compile("^[0-9a-fA-F]{64}$");

    @FunctionalInterface
    interface ScriptLauncher {
        void launch(List<String> command) throws IOException;
    }

    @FunctionalInterface
    interface BinaryVersionProbe {
        String probeVersion(Path executable, Path workingDir) throws IOException, InterruptedException;
    }

    @FunctionalInterface
    interface DirectoryAclHardener {
        void harden(Path directory) throws IOException;
    }

    @ConfigProperty(name = "agent.version", defaultValue = "1.0.0-SNAPSHOT")
    String currentVersion;

    @ConfigProperty(name = "agent.home", defaultValue = "wonderagent-data")
    String agentHome;

    @ConfigProperty(name = "agent.central-url", defaultValue = "https://deploy.wonder.com.br")
    String centralUrl;

    @ConfigProperty(name = "agent.jwt-token", defaultValue = "")
    Optional<String> jwtToken;

    /** Token atualizado após cadastro automático; {@link #jwtToken} é o fallback (testes). */
    @Inject
    br.com.wonder.agent.core.identity.AgentIdentity identity;

    @ConfigProperty(name = "agent.self-update.enabled", defaultValue = "true")
    boolean selfUpdateEnabled;

    @ConfigProperty(name = "download.temp-dir", defaultValue = "wonderagent-data/downloads")
    String tempDir;

    @ConfigProperty(name = "download.repository.url", defaultValue = "")
    Optional<String> repositoryUrl;

    @ConfigProperty(name = "download.repository.username", defaultValue = "")
    Optional<String> repositoryUsername;

    @ConfigProperty(name = "download.repository.password", defaultValue = "")
    Optional<String> repositoryPassword;

    private final ScriptLauncher launcher;
    private final BinaryVersionProbe versionProbe;
    private final DirectoryAclHardener aclHardener;
    private final Clock clock;
    private final boolean windowsOverride;
    private final boolean useWindowsOverride;

    public AgentSelfUpdater() {
        this.launcher = cmd -> {
            Process proc = new ProcessBuilder(cmd)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            try {
                // O comando bootstrap apenas invoca Win32_Process.Create e encerra rapidamente
                proc.waitFor(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        this.versionProbe = AgentSelfUpdater::defaultProbeBinaryVersion;
        AgentConfigInitializer defaultInitializer = new AgentConfigInitializer();
        this.aclHardener = defaultInitializer::restrictDirectoryPermissions;
        this.clock = Clock.systemUTC();
        this.useWindowsOverride = false;
        this.windowsOverride = false;
    }

    // Visível para testes unitários
    AgentSelfUpdater(ScriptLauncher launcher, boolean simulateWindows) {
        this(launcher, null, Clock.systemUTC(), null, simulateWindows);
    }

    // Visível para testes unitários com controle de relógio e probe de versão
    AgentSelfUpdater(ScriptLauncher launcher, BinaryVersionProbe versionProbe,
                     Clock clock, boolean simulateWindows) {
        this(launcher, versionProbe, clock, null, simulateWindows);
    }

    // Visível para testes unitários incluindo verificação de endurecimento de ACL
    AgentSelfUpdater(ScriptLauncher launcher, BinaryVersionProbe versionProbe,
                     Clock clock, DirectoryAclHardener aclHardener, boolean simulateWindows) {
        this.launcher = launcher;
        this.versionProbe = versionProbe;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.aclHardener = aclHardener != null
                ? aclHardener
                : AgentConfigInitializer.forTesting(cmd -> 0, false)::restrictDirectoryPermissions;
        this.useWindowsOverride = true;
        this.windowsOverride = simulateWindows;
    }

    /**
     * Verifica se o servidor central solicitou uma nova versão do agente e, se sim,
     * baixa o novo binário e agenda a troca com rollback automático.
     *
     * @return true se um auto-update foi iniciado (o chamador deve encerrar o ciclo atual),
     *         false se nenhuma atualização do agente foi necessária ou se não se aplica.
     */
    public boolean checkAndApply(DesiredState desired, Consumer<String> progress) {
        if (!selfUpdateEnabled || desired == null) return false;
        String targetVersion = desired.agentVersion();
        String url = desired.agentUrl();
        if (targetVersion == null || targetVersion.isBlank() || url == null || url.isBlank()) {
            return false;
        }
        String trimmedVersion = targetVersion.trim();
        if (trimmedVersion.equals(currentVersion)) {
            clearAttemptStateIfPresent();
            log.debug("Agente já está na versão desejada ({})", currentVersion);
            return false;
        }

        String sha256 = desired.agentSha256();
        if (sha256 == null || sha256.isBlank()) {
            log.error("Auto-update do agente para {} recusado: DesiredState não informou agentSha256", trimmedVersion);
            progress.accept("AVISO: auto-update do agente recusado — agentSha256 obrigatório não informado pelo servidor central.");
            return false;
        }

        String trimmedSha = sha256.trim();
        if (shouldSkipDueToBackoff(trimmedVersion, trimmedSha, progress)) {
            return false;
        }

        try {
            return applyUpdateInternal(trimmedVersion, url.trim(), trimmedSha, null, true, true, progress);
        } catch (SelfUpdateException e) {
            log.error("Auto-update do agente para {} falhou: {}", trimmedVersion, e.getMessage(), e);
            progress.accept("AVISO: falha no auto-update do agente: " + e.getMessage());
            return false;
        }
    }

    /**
     * Baixa o novo executável da URL informada, valida SHA-256 e dispara o updater (uso via CLI manual).
     * Quando {@code expectedSha256} não é informado, a URL deve pertencer estritamente ao servidor central
     * ou ao repositório configurado.
     */
    public boolean applyUpdate(String targetVersion, String url, String expectedSha256,
                               Path explicitTargetExe, Consumer<String> progress) throws SelfUpdateException {
        boolean verifyPackagedVersion = targetVersion != null
                && !targetVersion.isBlank()
                && !"manual".equalsIgnoreCase(targetVersion.trim())
                && !"latest".equalsIgnoreCase(targetVersion.trim());
        return applyUpdateInternal(targetVersion, url, expectedSha256, explicitTargetExe,
                false, verifyPackagedVersion, progress);
    }

    private boolean applyUpdateInternal(String targetVersion, String url, String expectedSha256,
                                        Path explicitTargetExe, boolean requireSha256,
                                        boolean verifyPackagedVersion, Consumer<String> progress)
            throws SelfUpdateException {
        if (!isWindows()) {
            log.info("Auto-update do agente só é executado automaticamente no Windows (SO atual: {})",
                    System.getProperty("os.name"));
            progress.accept("Auto-update ignorado fora do Windows.");
            return false;
        }

        URI parsedUrl = parseHttpUri(url);
        boolean hasSha = expectedSha256 != null && !expectedSha256.isBlank();
        if (requireSha256 && !hasSha) {
            throw new SelfUpdateException("Checksum SHA-256 é obrigatório para auto-update automático", null);
        }
        if (hasSha && !SHA256_HEX_PATTERN.matcher(expectedSha256.trim()).matches()) {
            throw new SelfUpdateException("Formato de SHA-256 inválido (esperado 64 caracteres hexadecimais)", null);
        }
        if (!hasSha && !isTrustedUpdateUri(parsedUrl)) {
            throw new SelfUpdateException(
                    "Atualização sem SHA-256 recusada: a URL deve pertencer ao servidor central ou repositório configurado",
                    null);
        }

        Path targetExe = resolveTargetExecutable(explicitTargetExe);
        if (targetExe == null) {
            throw new SelfUpdateException(
                    "Não foi possível determinar o caminho de wonderagent.exe (rodando em JVM? Informe --target).",
                    null);
        }

        String safeVersion = (targetVersion != null && !targetVersion.isBlank())
                ? targetVersion.trim().replaceAll("[^a-zA-Z0-9._-]", "_")
                : "latest";

        Path stagingDir = Path.of(tempDir).toAbsolutePath().normalize();
        prepareRestrictedStagingDir(stagingDir);
        Path stagedExe = stagingDir.resolve("wonderagent-" + safeVersion + ".exe");

        progress.accept("Baixando nova versão do WonderAgent (" + safeVersion + ")...");
        log.info("Iniciando auto-update do agente: {} → {} ({})", currentVersion, safeVersion, parsedUrl);
        downloadFile(parsedUrl, stagedExe, hasSha);

        if (hasSha) {
            verifySha256(stagedExe, expectedSha256.trim());
            progress.accept("Checksum SHA-256 verificado.");
        }

        if (verifyPackagedVersion && versionProbe != null) {
            verifyPackagedExecutableVersion(stagedExe, stagingDir, targetVersion.trim(), expectedSha256);
            progress.accept("Versão empacotada no novo executável confirmada (" + targetVersion.trim() + ").");
        }

        if (requireSha256) {
            recordAttempt(targetVersion.trim(), expectedSha256.trim());
        }

        Path workDir = targetExe.getParent() != null
                ? targetExe.getParent().toAbsolutePath().normalize()
                : Path.of(agentHome).toAbsolutePath().normalize();
        Path targetHome = AgentConfigInitializer.resolveConfiguredAgentHome(workDir);
        Path logFile = targetHome.resolve("logs").resolve("self-update.log");
        Path scriptFile = stagingDir.resolve("apply-agent-update.ps1");

        try {
            Files.createDirectories(logFile.getParent());
            Files.deleteIfExists(scriptFile);
            boolean requireBootMarker = !isDowngrade(currentVersion, targetVersion);
            String script = renderUpdateScript(targetExe, stagedExe, workDir, logFile,
                    WinSwServiceManager.AGENT_SERVICE_ID, ProcessHandle.current().pid(), requireBootMarker);
            // UTF-8 com BOM (\uFEFF) garante parsing correto no Windows PowerShell 5.1 mesmo com caminhos acentuados
            Files.writeString(scriptFile, "\uFEFF" + script, StandardCharsets.UTF_8);

            progress.accept("Agendando troca do executável e reinício do serviço " + WinSwServiceManager.AGENT_SERVICE_ID + "...");
            launcher.launch(buildDetachedLaunchCommand(scriptFile));
            log.info("Script de auto-update disparado fora da árvore do serviço: {} (log em {})", scriptFile, logFile);
            return true;
        } catch (IOException e) {
            throw new SelfUpdateException("Falha ao disparar script de auto-update: " + e.getMessage(), e);
        }
    }

    /**
     * Monta comando PowerShell curto que cria o processo do updater via WMI/CIM ({@code Win32_Process.Create}).
     * Processos criados por {@code Win32_Process.Create} nascem sob {@code WmiPrvSE.exe}, completamente
     * fora da árvore de processos e do Job Object do WinSW — sobrevivendo a {@code WonderAgentService.exe stop}.
     * Inclui fallback para {@code Start-Process} caso o serviço WMI não esteja disponível.
     */
    static List<String> buildDetachedLaunchCommand(Path scriptFile) {
        String absScript = scriptFile.toAbsolutePath().toString();
        String wmiCmdLine = "powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -WindowStyle Hidden -File \""
                + absScript.replace("\"", "`\"") + "\"";
        String bootstrap = "$cmd = '" + psEscape(wmiCmdLine) + "'; "
                + "$r = Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{ CommandLine = $cmd } -ErrorAction SilentlyContinue; "
                + "if (-not $r -or $r.ReturnValue -ne 0) { "
                + "Start-Process -FilePath 'powershell.exe' -WindowStyle Hidden "
                + "-ArgumentList @('-NoProfile','-NonInteractive','-ExecutionPolicy','Bypass','-File','" + psEscape(absScript) + "') "
                + "}";
        return List.of(
                "powershell.exe",
                "-NoProfile",
                "-NonInteractive",
                "-ExecutionPolicy", "Bypass",
                "-WindowStyle", "Hidden",
                "-Command", bootstrap
        );
    }

    private void verifyPackagedExecutableVersion(Path stagedExe, Path stagingDir,
                                                 String expectedVersion, String expectedSha256)
            throws SelfUpdateException {
        try {
            String reported = versionProbe.probeVersion(stagedExe, stagingDir);
            if (reported == null || reported.isBlank()) {
                deleteQuietly(stagedExe);
                if (expectedSha256 != null && !expectedSha256.isBlank()) {
                    recordAttempt(expectedVersion, expectedSha256.trim());
                }
                throw new SelfUpdateException(
                        "Novo executável não reportou versão válida ao executar --version",
                        null);
            }
            String normalized = reported.trim();
            if (!normalized.equals(expectedVersion) && !normalized.endsWith(" " + expectedVersion)) {
                deleteQuietly(stagedExe);
                if (expectedSha256 != null && !expectedSha256.isBlank()) {
                    recordAttempt(expectedVersion, expectedSha256.trim());
                }
                throw new SelfUpdateException(
                        "Versão empacotada no novo executável ('" + normalized
                                + "') difere da versão solicitada ('" + expectedVersion + "')",
                        null);
            }
        } catch (SelfUpdateException e) {
            throw e;
        } catch (Exception e) {
            deleteQuietly(stagedExe);
            if (expectedSha256 != null && !expectedSha256.isBlank()) {
                recordAttempt(expectedVersion, expectedSha256.trim());
            }
            throw new SelfUpdateException("Novo executável falhou na verificação prévia (--version): " + e.getMessage(), e);
        }
    }

    private static void deleteQuietly(Path file) {
        if (file == null) return;
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {}
    }

    private void prepareRestrictedStagingDir(Path stagingDir) throws SelfUpdateException {
        try {
            Files.createDirectories(stagingDir);
            if (aclHardener != null) {
                aclHardener.harden(stagingDir);
            }
        } catch (IOException e) {
            throw new SelfUpdateException(
                    "Falha ao preparar/restringir permissões do diretório de staging (" + stagingDir + "): " + e.getMessage(),
                    e);
        }
    }

    private static String defaultProbeBinaryVersion(Path executable, Path workingDir)
            throws IOException, InterruptedException {
        return runVersionProbeCommand(
                List.of(executable.toAbsolutePath().toString(), "--version"),
                workingDir,
                20_000L
        );
    }

    static String runVersionProbeCommand(List<String> command, Path workingDir, long timeoutMs)
            throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        if (workingDir != null && Files.isDirectory(workingDir)) {
            pb.directory(workingDir.toFile());
        }
        // Garante leitura limpa da versão embutida no binário, sem logs em console/arquivo nem config externa
        pb.environment().remove("QUARKUS_CONFIG_LOCATIONS");
        pb.environment().remove("AGENT_VERSION");
        pb.environment().remove("AGENT_HOME");
        pb.environment().put("WONDER_DISABLE_EXTERNAL_CONFIG", "true");
        pb.environment().put("QUARKUS_LOG_CONSOLE_ENABLE", "false");
        pb.environment().put("QUARKUS_LOG_FILE_ENABLE", "false");
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process proc = pb.start();
        java.util.concurrent.CompletableFuture<byte[]> stdoutFuture =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try (InputStream in = proc.getInputStream()) {
                        return in.readAllBytes();
                    } catch (IOException e) {
                        return new byte[0];
                    }
                });
        boolean finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        if (!finished) {
            proc.destroyForcibly();
            throw new IOException("Timeout ao executar --version no novo binário");
        }
        if (proc.exitValue() != 0) {
            throw new IOException("Código de saída " + proc.exitValue() + " ao verificar --version");
        }
        byte[] out;
        try {
            out = stdoutFuture.get(2, TimeUnit.SECONDS);
        } catch (Exception e) {
            out = new byte[0];
        }
        return extractVersionFromProbeOutput(new String(out, StandardCharsets.UTF_8));
    }

    static String extractVersionFromProbeOutput(String rawOutput) {
        if (rawOutput == null) return null;
        String candidate = null;
        for (String line : rawOutput.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()
                    || "${agent.version}".equals(trimmed)
                    || trimmed.startsWith("WARNING:")
                    || trimmed.contains("[io.quarkus")
                    || trimmed.contains(" INFO ")
                    || trimmed.contains(" WARN ")) {
                continue;
            }
            candidate = trimmed;
        }
        return candidate;
    }

    private boolean shouldSkipDueToBackoff(String targetVersion, String sha256, Consumer<String> progress) {
        Path stateFile = stateFilePath();
        if (!Files.isRegularFile(stateFile)) return false;

        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(stateFile)) {
            props.load(in);
        } catch (IOException e) {
            log.debug("Não foi possível ler {}: {}", stateFile, e.getMessage());
            return false;
        }

        String lastVersion = props.getProperty("version", "");
        String lastSha = props.getProperty("sha256", "");
        if (!targetVersion.equals(lastVersion) || !sha256.equalsIgnoreCase(lastSha)) {
            return false;
        }

        int attempts = parseIntSafe(props.getProperty("attempts"), 0);
        long lastEpoch = parseLongSafe(props.getProperty("lastAttemptEpochSeconds"), 0L);
        if (attempts >= MAX_ATTEMPTS_PER_TARGET) {
            String msg = "Auto-update para " + targetVersion + " suspenso após " + attempts
                    + " tentativas sem sucesso (aguardando nova versão ou novo checksum no servidor central).";
            log.warn(msg);
            progress.accept("AVISO: " + msg);
            return true;
        }

        if (attempts > 0 && lastEpoch > 0) {
            // Backoff progressivo: 1h após 1ª tentativa falha/revertida, 6h após 2ª tentativa
            long backoffSeconds = attempts == 1 ? 3600L : 21600L;
            long elapsed = Math.max(0L, Instant.now(clock).getEpochSecond() - lastEpoch);
            if (elapsed < backoffSeconds) {
                long remainingMin = Math.max(1L, (backoffSeconds - elapsed + 59) / 60);
                log.info("Auto-update para {} já tentado há {}s (tentativa {}/{}) — aguardando backoff (~{} min restantes)",
                        targetVersion, elapsed, attempts, MAX_ATTEMPTS_PER_TARGET, remainingMin);
                progress.accept("Auto-update para " + targetVersion + " em backoff (" + remainingMin + " min restantes).");
                return true;
            }
        }
        return false;
    }

    private void recordAttempt(String targetVersion, String sha256) {
        Path stateFile = stateFilePath();
        Properties existing = new Properties();
        if (Files.isRegularFile(stateFile)) {
            try (InputStream in = Files.newInputStream(stateFile)) {
                existing.load(in);
            } catch (IOException ignored) {}
        }

        int prevAttempts = 0;
        if (targetVersion.equals(existing.getProperty("version", ""))
                && sha256.equalsIgnoreCase(existing.getProperty("sha256", ""))) {
            prevAttempts = parseIntSafe(existing.getProperty("attempts"), 0);
        }

        Properties updated = new Properties();
        updated.setProperty("version", targetVersion);
        updated.setProperty("sha256", sha256.toLowerCase(Locale.ROOT));
        updated.setProperty("attempts", String.valueOf(prevAttempts + 1));
        updated.setProperty("lastAttemptEpochSeconds", String.valueOf(Instant.now(clock).getEpochSecond()));

        try {
            if (stateFile.getParent() != null) {
                Files.createDirectories(stateFile.getParent());
            }
            try (OutputStream out = Files.newOutputStream(stateFile)) {
                updated.store(out, "WonderAgent self-update attempt state");
            }
        } catch (IOException e) {
            log.warn("Não foi possível persistir estado de auto-update em {}: {}", stateFile, e.getMessage());
        }
    }

    private void clearAttemptStateIfPresent() {
        try {
            Files.deleteIfExists(stateFilePath());
        } catch (IOException e) {
            log.debug("Não foi possível remover estado antigo de self-update: {}", e.getMessage());
        }
    }

    private Path stateFilePath() {
        return Path.of(agentHome, STATE_FILE_NAME);
    }

    private Path resolveTargetExecutable(Path explicitTarget) {
        if (explicitTarget != null) {
            return explicitTarget.toAbsolutePath().normalize();
        }
        Optional<String> cmd = ProcessHandle.current().info().command();
        if (cmd.isPresent()) {
            Path p = Path.of(cmd.get());
            String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
            if (!name.equals("java.exe") && !name.equals("javaw.exe") && !name.equals("java")) {
                return p.toAbsolutePath().normalize();
            }
        }
        Path defaultExe = Path.of(agentHome, "wonderagent.exe");
        return Files.isRegularFile(defaultExe) ? defaultExe.toAbsolutePath().normalize() : null;
    }

    private void downloadFile(URI initialUri, Path destination, boolean hasSha256) throws SelfUpdateException {
        try {
            Files.createDirectories(destination.getParent());
            Files.deleteIfExists(destination);
            HttpClient client = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .connectTimeout(Duration.ofSeconds(30))
                    .build();

            URI currentUri = initialUri;
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(currentUri)
                        .timeout(Duration.ofSeconds(180))
                        .GET();

                // Só envia Authorization se o URI atual pertencer à mesma origem configurada
                // (nunca propaga credenciais em redirect para host externo)
                if (hop == 0 || sameOrigin(initialUri, currentUri)) {
                    attachAuthHeaderIfMatching(currentUri, reqBuilder);
                }

                Files.deleteIfExists(destination);
                HttpResponse<Path> resp = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofFile(destination));
                int status = resp.statusCode();

                if (isRedirectStatus(status)) {
                    Files.deleteIfExists(destination);
                    if (hop == MAX_REDIRECTS) {
                        throw new SelfUpdateException("Número máximo de redirecionamentos excedido para " + initialUri, null);
                    }
                    String location = resp.headers().firstValue("Location")
                            .orElseThrow(() -> new SelfUpdateException("HTTP " + status + " sem cabeçalho Location", null));
                    URI nextUri = parseHttpUri(currentUri.resolve(location).toString());
                    if ("https".equalsIgnoreCase(initialUri.getScheme()) && !"https".equalsIgnoreCase(nextUri.getScheme())) {
                        throw new SelfUpdateException("Redirecionamento inseguro de HTTPS para HTTP bloqueado: " + nextUri, null);
                    }
                    if (!hasSha256 && !isTrustedUpdateUri(nextUri)) {
                        throw new SelfUpdateException(
                                "Atualização sem SHA-256 recusada após redirecionamento para origem não confiável: "
                                        + nextUri.getHost(),
                                null);
                    }
                    currentUri = nextUri;
                    continue;
                }

                if (status < 200 || status >= 300) {
                    Files.deleteIfExists(destination);
                    throw new SelfUpdateException("Download retornou HTTP " + status + " para " + currentUri, null);
                }
                if (Files.size(destination) == 0) {
                    Files.deleteIfExists(destination);
                    throw new SelfUpdateException("Arquivo baixado está vazio: " + currentUri, null);
                }
                return;
            }
        } catch (SelfUpdateException e) {
            throw e;
        } catch (Exception e) {
            throw new SelfUpdateException("Falha ao baixar " + initialUri + ": " + e.getMessage(), e);
        }
    }

    private static boolean isRedirectStatus(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static URI parseHttpUri(String rawUrl) throws SelfUpdateException {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new SelfUpdateException("URL de download vazia", null);
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
                throw new SelfUpdateException("Esquema de URL não suportado (use http ou https): " + rawUrl, null);
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                throw new SelfUpdateException("Host inválido na URL: " + rawUrl, null);
            }
            return uri;
        } catch (IllegalArgumentException e) {
            throw new SelfUpdateException("URL inválida: " + rawUrl, e);
        }
    }

    void attachAuthHeaderIfMatching(URI targetUri, HttpRequest.Builder reqBuilder) {
        String repo = repositoryUrl != null ? repositoryUrl.orElse("") : "";
        String repoUser = repositoryUsername != null ? repositoryUsername.orElse("") : "";
        String repoPass = repositoryPassword != null ? repositoryPassword.orElse("") : "";
        if (!repo.isBlank() && !repoUser.isBlank() && !repoPass.isBlank() && matchesConfiguredBaseUri(targetUri, repo)) {
            String basic = Base64.getEncoder()
                    .encodeToString((repoUser + ":" + repoPass).getBytes(StandardCharsets.UTF_8));
            reqBuilder.header("Authorization", "Basic " + basic);
            return;
        }
        String token = identity != null
                ? identity.token().orElse("")
                : (jwtToken != null ? jwtToken.orElse("") : "");
        if (centralUrl != null && !centralUrl.isBlank() && !token.isBlank() && matchesConfiguredBaseUri(targetUri, centralUrl)) {
            reqBuilder.header("Authorization", "Bearer " + token);
        }
    }

    private boolean isTrustedUpdateUri(URI targetUri) {
        String repo = repositoryUrl != null ? repositoryUrl.orElse("") : "";
        if (!repo.isBlank() && matchesConfiguredBaseUri(targetUri, repo)) {
            return true;
        }
        return centralUrl != null && !centralUrl.isBlank() && matchesConfiguredBaseUri(targetUri, centralUrl);
    }

    static boolean matchesConfiguredBaseUri(URI targetUri, String configuredBase) {
        if (targetUri == null || configuredBase == null || configuredBase.isBlank()) return false;
        final URI baseUri;
        try {
            baseUri = URI.create(configuredBase.trim());
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (!sameOrigin(targetUri, baseUri)) {
            return false;
        }
        String basePath = normalizePath(baseUri.getPath());
        if (basePath.isEmpty() || "/".equals(basePath)) {
            return true;
        }
        String targetPath = normalizePath(targetUri.getPath());
        return targetPath.equals(basePath) || targetPath.startsWith(basePath + "/");
    }

    static boolean sameOrigin(URI a, URI b) {
        if (a == null || b == null) return false;
        if (a.getScheme() == null || b.getScheme() == null) return false;
        if (a.getHost() == null || b.getHost() == null) return false;
        return a.getScheme().equalsIgnoreCase(b.getScheme())
                && a.getHost().equalsIgnoreCase(b.getHost())
                && effectivePort(a) == effectivePort(b);
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) return uri.getPort();
        if ("https".equalsIgnoreCase(uri.getScheme())) return 443;
        if ("http".equalsIgnoreCase(uri.getScheme())) return 80;
        return -1;
    }

    private static String normalizePath(String path) {
        if (path == null || path.isEmpty()) return "";
        if (path.length() > 1 && path.endsWith("/")) {
            return path.substring(0, path.length() - 1);
        }
        return path;
    }

    static void verifySha256(Path file, String expectedHex) throws SelfUpdateException {
        try {
            String actual = sha256(file);
            if (!actual.equalsIgnoreCase(expectedHex)) {
                Files.deleteIfExists(file);
                throw new SelfUpdateException(
                        "Checksum SHA-256 inválido (esperado=" + expectedHex + ", obtido=" + actual + ")", null);
            }
        } catch (SelfUpdateException e) {
            throw e;
        } catch (Exception e) {
            throw new SelfUpdateException("Erro ao calcular SHA-256: " + e.getMessage(), e);
        }
    }

    public static String sha256(Path file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
                }
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 não disponível", e);
        }
    }

    /**
     * Detecta se {@code targetVersion} é um downgrade semântico em relação a {@code currentVersion}.
     * Em downgrades para versões anteriores à introdução do marcador {@code .boot-healthy},
     * o script valida a saúde pela permanência contínua do serviço Running + PID vivo por 25s.
     */
    static boolean isDowngrade(String currentVersion, String targetVersion) {
        if (currentVersion == null || targetVersion == null) return false;
        String cur = currentVersion.trim();
        String tgt = targetVersion.trim();
        if (cur.isEmpty() || tgt.isEmpty()
                || "manual".equalsIgnoreCase(tgt)
                || "latest".equalsIgnoreCase(tgt)) {
            return false;
        }
        return compareSemverLike(tgt, cur) < 0;
    }

    private static int compareSemverLike(String a, String b) {
        String[] aParts = a.split("-", 2);
        String[] bParts = b.split("-", 2);
        String[] aNums = aParts[0].split("\\.");
        String[] bNums = bParts[0].split("\\.");
        int len = Math.max(aNums.length, bNums.length);
        for (int i = 0; i < len; i++) {
            int av = i < aNums.length ? parseIntSafe(aNums[i], 0) : 0;
            int bv = i < bNums.length ? parseIntSafe(bNums[i], 0) : 0;
            if (av != bv) {
                return Integer.compare(av, bv);
            }
        }
        boolean aPre = aParts.length > 1 && !aParts[1].isBlank();
        boolean bPre = bParts.length > 1 && !bParts[1].isBlank();
        if (aPre == bPre) {
            return aPre ? aParts[1].compareToIgnoreCase(bParts[1]) : 0;
        }
        // Versão pré-release (ex: 1.1.0-SNAPSHOT) é menor que release final (1.1.0)
        return aPre ? -1 : 1;
    }

    /**
     * Gera o script PowerShell de atualização exigindo {@code .boot-healthy} por padrão.
     */
    public static String renderUpdateScript(Path targetExe, Path stagedExe, Path workDir,
                                            Path logFile, String serviceName, long currentPid) {
        return renderUpdateScript(targetExe, stagedExe, workDir, logFile, serviceName, currentPid, true);
    }

    /**
     * Gera o script PowerShell de atualização com backup, retries de substituição,
     * verificação de boot estável (.boot-healthy em upgrades, ou estabilidade contínua de PID
     * em downgrades para versões legadas) e rollback automático.
     */
    public static String renderUpdateScript(Path targetExe, Path stagedExe, Path workDir,
                                            Path logFile, String serviceName, long currentPid,
                                            boolean requireBootMarker) {
        String target = psEscape(targetExe.toAbsolutePath().toString());
        String staged = psEscape(stagedExe.toAbsolutePath().toString());
        String backup = psEscape(targetExe.toAbsolutePath().toString() + ".bak");
        String wrapperExe = psEscape(workDir.resolve(WinSwServiceManager.AGENT_WRAPPER_NAME + ".exe")
                .toAbsolutePath().toString());
        String logPath = psEscape(logFile.toAbsolutePath().toString());
        Path baseWorkDir = workDir != null
                ? workDir.toAbsolutePath().normalize()
                : (targetExe.toAbsolutePath().normalize().getParent() != null
                        ? targetExe.toAbsolutePath().normalize().getParent()
                        : Path.of("").toAbsolutePath().normalize());
        Path targetHome = AgentConfigInitializer.resolveConfiguredAgentHome(baseWorkDir);
        String bootMarker = psEscape(targetHome.resolve(BOOT_HEALTHY_MARKER_NAME).toAbsolutePath().toString());
        String svc = psEscape(serviceName);
        String psRequireMarker = requireBootMarker ? "$true" : "$false";

        return """
                $ErrorActionPreference = 'Stop'
                $TargetExe         = '%s'
                $StagedExe         = '%s'
                $BackupExe         = '%s'
                $WrapperExe        = '%s'
                $LogFile           = '%s'
                $BootMarker        = '%s'
                $Service           = '%s'
                $ParentPid         = %d
                $RequireBootMarker = %s

                function Write-Log($msg) {
                    $ts = (Get-Date).ToString('yyyy-MM-dd HH:mm:ss')
                    Add-Content -Path $LogFile -Value "[$ts] $msg" -Encoding UTF8
                }

                function Stop-AgentService {
                    if (Test-Path $WrapperExe) {
                        Write-Log "Parando servico via WinSW ($WrapperExe stop)"
                        & $WrapperExe stop | Out-Null
                    } else {
                        Write-Log "Parando servico via sc.exe stop $Service"
                        & sc.exe stop $Service | Out-Null
                    }
                    for ($i = 0; $i -lt 30; $i++) {
                        $s = Get-Service -Name $Service -ErrorAction SilentlyContinue
                        if (-not $s -or $s.Status -eq 'Stopped') { break }
                        Start-Sleep -Seconds 1
                    }
                    # Aguarda processo pai liberar o binario
                    for ($i = 0; $i -lt 15; $i++) {
                        if (-not (Get-Process -Id $ParentPid -ErrorAction SilentlyContinue)) { break }
                        Start-Sleep -Seconds 1
                    }
                }

                function Start-AgentService {
                    if (Test-Path $WrapperExe) {
                        Write-Log "Iniciando servico via WinSW ($WrapperExe start)"
                        & $WrapperExe start | Out-Null
                    } else {
                        Write-Log "Iniciando servico via sc.exe start $Service"
                        & sc.exe start $Service | Out-Null
                    }
                    for ($i = 0; $i -lt 20; $i++) {
                        $s = Get-Service -Name $Service -ErrorAction SilentlyContinue
                        if ($s -and $s.Status -eq 'Running') { return $true }
                        Start-Sleep -Seconds 1
                    }
                    return $false
                }

                function Find-TargetAgentPid {
                    $procs = Get-CimInstance Win32_Process -Filter "Name = 'wonderagent.exe'" -ErrorAction SilentlyContinue
                    foreach ($pr in $procs) {
                        if ($pr.ProcessId -ne $ParentPid -and $pr.ExecutablePath -and ($pr.ExecutablePath -ieq $TargetExe)) {
                            return [int]$pr.ProcessId
                        }
                    }
                    return 0
                }

                function Confirm-AgentHealthyBoot {
                    $bootPid = 0
                    if (-not $RequireBootMarker) {
                        Write-Log "Modo downgrade detectado - validando servico Running + PID estavel por 25s (sem exigir .boot-healthy)"
                        for ($i = 0; $i -lt 20; $i++) {
                            $bootPid = Find-TargetAgentPid
                            if ($bootPid -gt 0) { break }
                            Start-Sleep -Seconds 1
                        }
                        if ($bootPid -le 0) {
                            Write-Log "Processo wonderagent.exe ($TargetExe) nao encontrado apos start no downgrade"
                            return $false
                        }
                        for ($j = 0; $j -lt 25; $j++) {
                            Start-Sleep -Seconds 1
                            $s = Get-Service -Name $Service -ErrorAction SilentlyContinue
                            $p = Get-Process -Id $bootPid -ErrorAction SilentlyContinue
                            if (-not $s -or $s.Status -ne 'Running' -or -not $p) {
                                Write-Log "Processo do agente (PID=$bootPid) morreu ou reiniciou durante validacao de downgrade"
                                return $false
                            }
                        }
                        return $true
                    }

                    for ($i = 0; $i -lt 45; $i++) {
                        $s = Get-Service -Name $Service -ErrorAction SilentlyContinue
                        if ($s -and $s.Status -eq 'Running' -and (Test-Path $BootMarker)) {
                            $lines = Get-Content -Path $BootMarker -ErrorAction SilentlyContinue
                            foreach ($line in $lines) {
                                if ($line -match '^pid=(\\d+)$') {
                                    $cand = [int]$matches[1]
                                    if ($cand -gt 0 -and $cand -ne $ParentPid -and (Get-Process -Id $cand -ErrorAction SilentlyContinue)) {
                                        $bootPid = $cand
                                        break
                                    }
                                }
                            }
                            if ($bootPid -gt 0) { break }
                        }
                        Start-Sleep -Seconds 1
                    }
                    if ($bootPid -le 0) {
                        Write-Log "Marcador de boot saudavel ($BootMarker) nao confirmado em 45s"
                        return $false
                    }
                    Write-Log "Boot inicial confirmado (PID=$bootPid) - aguardando janela de estabilidade de 12s"
                    Start-Sleep -Seconds 12
                    $sAfter = Get-Service -Name $Service -ErrorAction SilentlyContinue
                    $pAfter = Get-Process -Id $bootPid -ErrorAction SilentlyContinue
                    if (-not $sAfter -or $sAfter.Status -ne 'Running' -or -not $pAfter) {
                        Write-Log "Processo do novo agente (PID=$bootPid) morreu ou reiniciou durante a janela de estabilidade"
                        return $false
                    }
                    return $true
                }

                Write-Log "=== Iniciando auto-update do WonderAgent ==="
                Start-Sleep -Seconds 2
                try {
                    Stop-AgentService
                    if (Test-Path $BootMarker) {
                        Remove-Item -Path $BootMarker -Force -ErrorAction SilentlyContinue
                    }
                    if (Test-Path $TargetExe) {
                        Copy-Item -Path $TargetExe -Destination $BackupExe -Force
                        Write-Log "Backup criado em $BackupExe"
                    }
                    $copied = $false
                    for ($attempt = 1; $attempt -le 10; $attempt++) {
                        try {
                            Copy-Item -Path $StagedExe -Destination $TargetExe -Force
                            $copied = $true
                            break
                        } catch {
                            Write-Log "Tentativa $attempt/10 de substituir binario falhou: $($_.Exception.Message)"
                            Start-Sleep -Seconds 1
                        }
                    }
                    if (-not $copied) { throw "Nao foi possivel substituir $TargetExe apos 10 tentativas" }
                    Write-Log "Novo executavel copiado para $TargetExe"

                    $started = Start-AgentService
                    if (-not $started) {
                        throw "Servico $Service nao atingiu estado Running apos atualizacao"
                    }
                    $healthy = Confirm-AgentHealthyBoot
                    if (-not $healthy) {
                        throw "Novo binario nao manteve boot estavel apos iniciar servico $Service"
                    }
                    Write-Log "Auto-update concluido com sucesso!"
                } catch {
                    Write-Log "ERRO no auto-update: $($_.Exception.Message) - iniciando rollback"
                    if (Test-Path $BackupExe) {
                        try {
                            try { Stop-AgentService } catch {}
                            $restored = $false
                            for ($r = 1; $r -le 10; $r++) {
                                try {
                                    Copy-Item -Path $BackupExe -Destination $TargetExe -Force
                                    $restored = $true
                                    break
                                } catch {
                                    Start-Sleep -Seconds 1
                                }
                            }
                            if (-not $restored) { throw "Falha ao restaurar $BackupExe apos 10 tentativas" }
                            Write-Log "Backup restaurado para $TargetExe"
                            Start-AgentService | Out-Null
                            Write-Log "Rollback finalizado"
                        } catch {
                            Write-Log "ERRO CRITICO no rollback: $($_.Exception.Message)"
                        }
                    }
                }
                """.formatted(target, staged, backup, wrapperExe, logPath, bootMarker, svc, currentPid, psRequireMarker);
    }

    private boolean isWindows() {
        if (useWindowsOverride) return windowsOverride;
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static String psEscape(String value) {
        return value.replace("'", "''");
    }

    private static int parseIntSafe(String raw, int fallback) {
        if (raw == null) return fallback;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static long parseLongSafe(String raw, long fallback) {
        if (raw == null) return fallback;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public static class SelfUpdateException extends Exception {
        public SelfUpdateException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
