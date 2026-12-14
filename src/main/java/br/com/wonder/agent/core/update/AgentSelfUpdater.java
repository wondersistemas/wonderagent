package br.com.wonder.agent.core.update;

import br.com.wonder.agent.core.service.WinSwServiceManager;
import br.com.wonder.agent.model.config.DesiredState;
import jakarta.enterprise.context.ApplicationScoped;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Gerencia auto-atualização segura do próprio executável wonderagent.exe no Windows.
 *
 * Fluxo:
 *   1. Compara DesiredState.agentVersion com agent.version atual.
 *   2. Baixa o novo .exe para {download.temp-dir}/wonderagent-{versao}.exe.
 *   3. Valida integridade via SHA-256 (quando agentSha256 é fornecido).
 *   4. Gera e dispara um script PowerShell desacoplado que:
 *        - para o serviço WonderAgent (WinSW / sc.exe)
 *        - cria backup wonderagent.exe.bak
 *        - substitui wonderagent.exe (com retries para locks do Windows)
 *        - inicia o serviço WonderAgent e confirma RUNNING
 *        - faz rollback automático para wonderagent.exe.bak se falhar
 */
@Slf4j
@ApplicationScoped
public class AgentSelfUpdater {

    @FunctionalInterface
    interface ScriptLauncher {
        void launch(List<String> command) throws IOException;
    }

    @ConfigProperty(name = "agent.version", defaultValue = "1.0.0-SNAPSHOT")
    String currentVersion;

    @ConfigProperty(name = "agent.home", defaultValue = "wonderagent-data")
    String agentHome;

    @ConfigProperty(name = "agent.central-url", defaultValue = "https://deploy.wonder.com.br")
    String centralUrl;

    @ConfigProperty(name = "agent.jwt-token", defaultValue = "")
    Optional<String> jwtToken;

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
    private final boolean windowsOverride;
    private final boolean useWindowsOverride;

    public AgentSelfUpdater() {
        this.launcher = cmd -> new ProcessBuilder(cmd)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        this.useWindowsOverride = false;
        this.windowsOverride = false;
    }

    // Visível para testes unitários
    AgentSelfUpdater(ScriptLauncher launcher, boolean simulateWindows) {
        this.launcher = launcher;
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
        if (targetVersion.trim().equals(currentVersion)) {
            log.debug("Agente já está na versão desejada ({})", currentVersion);
            return false;
        }

        try {
            return applyUpdate(targetVersion.trim(), url.trim(), desired.agentSha256(), null, progress);
        } catch (SelfUpdateException e) {
            log.error("Auto-update do agente para {} falhou: {}", targetVersion, e.getMessage(), e);
            progress.accept("AVISO: falha no auto-update do agente: " + e.getMessage());
            return false;
        }
    }

    /**
     * Baixa o novo executável da URL informada, valida SHA-256 (se fornecido) e dispara o updater.
     */
    public boolean applyUpdate(String targetVersion, String url, String expectedSha256,
                               Path explicitTargetExe, Consumer<String> progress) throws SelfUpdateException {
        if (!isWindows()) {
            log.info("Auto-update do agente só é executado automaticamente no Windows (SO atual: {})",
                    System.getProperty("os.name"));
            progress.accept("Auto-update ignorado fora do Windows.");
            return false;
        }

        Path targetExe = resolveTargetExecutable(explicitTargetExe);
        if (targetExe == null) {
            throw new SelfUpdateException(
                    "Não foi possível determinar o caminho de wonderagent.exe (rodando em JVM? Informe --target).",
                    null);
        }

        String safeVersion = (targetVersion != null && !targetVersion.isBlank())
                ? targetVersion.replaceAll("[^a-zA-Z0-9._-]", "_")
                : "latest";

        Path stagingDir = Path.of(tempDir);
        Path stagedExe = stagingDir.resolve("wonderagent-" + safeVersion + ".exe");

        progress.accept("Baixando nova versão do WonderAgent (" + safeVersion + ")...");
        log.info("Iniciando auto-update do agente: {} → {} ({})", currentVersion, safeVersion, url);
        downloadFile(url, stagedExe);

        if (expectedSha256 != null && !expectedSha256.isBlank()) {
            verifySha256(stagedExe, expectedSha256.trim());
            progress.accept("Checksum SHA-256 verificado.");
        }

        Path workDir = targetExe.getParent() != null ? targetExe.getParent() : Path.of(agentHome);
        Path logFile = Path.of(agentHome, "logs", "self-update.log");
        Path scriptFile = stagingDir.resolve("apply-agent-update.ps1");

        try {
            Files.createDirectories(logFile.getParent());
            String script = renderUpdateScript(targetExe, stagedExe, workDir, logFile,
                    WinSwServiceManager.AGENT_SERVICE_ID, ProcessHandle.current().pid());
            Files.writeString(scriptFile, script, StandardCharsets.UTF_8);

            progress.accept("Agendando troca do executável e reinício do serviço " + WinSwServiceManager.AGENT_SERVICE_ID + "...");
            launcher.launch(List.of(
                    "powershell.exe",
                    "-NoProfile",
                    "-NonInteractive",
                    "-ExecutionPolicy", "Bypass",
                    "-WindowStyle", "Hidden",
                    "-File", scriptFile.toAbsolutePath().toString()
            ));
            log.info("Script de auto-update disparado: {} (log em {})", scriptFile, logFile);
            return true;
        } catch (IOException e) {
            throw new SelfUpdateException("Falha ao disparar script de auto-update: " + e.getMessage(), e);
        }
    }

    private Path resolveTargetExecutable(Path explicitTarget) {
        if (explicitTarget != null) {
            return explicitTarget.toAbsolutePath().normalize();
        }
        Optional<String> cmd = ProcessHandle.current().info().command();
        if (cmd.isPresent()) {
            Path p = Path.of(cmd.get());
            String name = p.getFileName().toString().toLowerCase();
            if (!name.equals("java.exe") && !name.equals("javaw.exe") && !name.equals("java")) {
                return p.toAbsolutePath().normalize();
            }
        }
        Path defaultExe = Path.of(agentHome, "wonderagent.exe");
        return Files.isRegularFile(defaultExe) ? defaultExe.toAbsolutePath().normalize() : null;
    }

    private void downloadFile(String url, Path destination) throws SelfUpdateException {
        try {
            Files.createDirectories(destination.getParent());
            HttpClient client = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .connectTimeout(Duration.ofSeconds(30))
                    .build();

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(180))
                    .GET();

            attachAuthHeaderIfMatching(url, reqBuilder);

            HttpResponse<Path> resp = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofFile(destination));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                Files.deleteIfExists(destination);
                throw new SelfUpdateException("Download retornou HTTP " + resp.statusCode() + " para " + url, null);
            }
            if (Files.size(destination) == 0) {
                Files.deleteIfExists(destination);
                throw new SelfUpdateException("Arquivo baixado está vazio: " + url, null);
            }
        } catch (SelfUpdateException e) {
            throw e;
        } catch (Exception e) {
            throw new SelfUpdateException("Falha ao baixar " + url + ": " + e.getMessage(), e);
        }
    }

    private void attachAuthHeaderIfMatching(String url, HttpRequest.Builder reqBuilder) {
        String repo = repositoryUrl != null ? repositoryUrl.orElse("") : "";
        String repoUser = repositoryUsername != null ? repositoryUsername.orElse("") : "";
        String repoPass = repositoryPassword != null ? repositoryPassword.orElse("") : "";
        if (!repo.isBlank() && url.startsWith(repo) && !repoUser.isBlank() && !repoPass.isBlank()) {
            String basic = Base64.getEncoder()
                    .encodeToString((repoUser + ":" + repoPass).getBytes(StandardCharsets.UTF_8));
            reqBuilder.header("Authorization", "Basic " + basic);
            return;
        }
        String token = jwtToken != null ? jwtToken.orElse("") : "";
        if (centralUrl != null && !centralUrl.isBlank() && url.startsWith(centralUrl) && !token.isBlank()) {
            reqBuilder.header("Authorization", "Bearer " + token);
        }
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
     * Gera o script PowerShell de atualização com backup, retries de substituição e rollback automático.
     */
    public static String renderUpdateScript(Path targetExe, Path stagedExe, Path workDir,
                                            Path logFile, String serviceName, long currentPid) {
        String target = psEscape(targetExe.toAbsolutePath().toString());
        String staged = psEscape(stagedExe.toAbsolutePath().toString());
        String backup = psEscape(targetExe.toAbsolutePath().toString() + ".bak");
        String wrapperExe = psEscape(workDir.resolve(WinSwServiceManager.AGENT_WRAPPER_NAME + ".exe")
                .toAbsolutePath().toString());
        String logPath = psEscape(logFile.toAbsolutePath().toString());
        String svc = psEscape(serviceName);

        return """
                $ErrorActionPreference = 'Stop'
                $TargetExe  = '%s'
                $StagedExe  = '%s'
                $BackupExe  = '%s'
                $WrapperExe = '%s'
                $LogFile    = '%s'
                $Service    = '%s'
                $ParentPid  = %d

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

                Write-Log "=== Iniciando auto-update do WonderAgent ==="
                Start-Sleep -Seconds 2
                try {
                    Stop-AgentService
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
                    Write-Log "Auto-update concluido com sucesso!"
                } catch {
                    Write-Log "ERRO no auto-update: $($_.Exception.Message) — iniciando rollback"
                    if (Test-Path $BackupExe) {
                        try {
                            Copy-Item -Path $BackupExe -Destination $TargetExe -Force
                            Write-Log "Backup restaurado para $TargetExe"
                            Start-AgentService | Out-Null
                            Write-Log "Rollback finalizado"
                        } catch {
                            Write-Log "ERRO CRITICO no rollback: $($_.Exception.Message)"
                        }
                    }
                }
                """.formatted(target, staged, backup, wrapperExe, logPath, svc, currentPid);
    }

    private boolean isWindows() {
        if (useWindowsOverride) return windowsOverride;
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static String psEscape(String value) {
        return value.replace("'", "''");
    }

    public static class SelfUpdateException extends Exception {
        public SelfUpdateException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
