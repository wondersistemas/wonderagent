package br.com.wonder.agent.core.service;

import jakarta.enterprise.context.ApplicationScoped;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Gerencia serviços Windows usando WinSW (Windows Service Wrapper) em substituição ao NSSM.
 *
 * Convenção WinSW adotada (compatível com WinSW v2 e v3):
 *   - Agente:  {workDir}\WonderAgentService.exe + WonderAgentService.xml  (ID: WonderAgent)
 *   - WildFly: {workDir}\WildFlyService.exe     + WildFlyService.xml      (ID: WildFly ou configurável)
 *
 * O executável base (winsw.exe) é copiado para o nome do wrapper específico; cada serviço
 * ganha rotação de logs nativa (roll-by-size) e restart automático em caso de falha.
 */
@Slf4j
@ApplicationScoped
public class WinSwServiceManager {

    public static final String AGENT_SERVICE_ID = "WonderAgent";
    public static final String AGENT_WRAPPER_NAME = "WonderAgentService";
    public static final String WILDFLY_WRAPPER_NAME = "WildFlyService";

    private static final int MAX_INSTALL_ATTEMPTS = 12;
    private static final java.util.regex.Pattern SC_STATE_LINE_PATTERN =
            java.util.regex.Pattern.compile(":\\s*(\\d+)\\s+([A-Z_]+)");

    public enum ServiceState {
        NOT_INSTALLED,
        STOPPED,
        START_PENDING,
        STOP_PENDING,
        RUNNING,
        UNKNOWN;

        public boolean isRunningOrStarting() {
            return this == RUNNING || this == START_PENDING;
        }

        public boolean isActiveOrTransitioning() {
            return this == RUNNING || this == START_PENDING || this == STOP_PENDING;
        }
    }

    @FunctionalInterface
    public interface CommandExecutor {
        int execute(List<String> command, Path workingDir) throws IOException, InterruptedException;
    }

    @FunctionalInterface
    public interface ServiceInspector {
        ServiceState inspect(String serviceId, Path workingDir);
    }

    /** Retorna o StartName (conta de logon) do serviço registrado no SCM, se disponível. */
    @FunctionalInterface
    public interface AccountInspector {
        Optional<String> startName(String serviceId);
    }

    private final CommandExecutor executor;
    private final ServiceInspector inspector;
    private final AccountInspector accountInspector;
    private final long retryDelayMs;

    public WinSwServiceManager() {
        this((cmd, dir) -> {
            ProcessBuilder pb = new ProcessBuilder(cmd).inheritIO();
            if (dir != null && Files.isDirectory(dir)) {
                pb.directory(dir.toFile());
            }
            return pb.start().waitFor();
        }, WinSwServiceManager::defaultInspectService, WinSwServiceManager::defaultInspectStartName, 1000L);
    }

    // Visível para testes unitários
    WinSwServiceManager(CommandExecutor executor) {
        this(executor, (id, dir) -> ServiceState.UNKNOWN, 0L);
    }

    // Visível para testes unitários com inspeção de estado e backoff
    WinSwServiceManager(CommandExecutor executor, ServiceInspector inspector, long retryDelayMs) {
        this(executor, inspector, id -> Optional.empty(), retryDelayMs);
    }

    // Visível para testes unitários com inspeção de conta de logon
    WinSwServiceManager(CommandExecutor executor, ServiceInspector inspector,
                        AccountInspector accountInspector, long retryDelayMs) {
        this.executor = executor;
        this.inspector = inspector != null ? inspector : (id, dir) -> ServiceState.UNKNOWN;
        this.accountInspector = accountInspector != null ? accountInspector : id -> Optional.empty();
        this.retryDelayMs = Math.max(0L, retryDelayMs);
    }

    /**
     * Lê o StartName do serviço via CIM (independente do idioma do Windows, ao contrário do {@code sc qc}).
     */
    static Optional<String> defaultInspectStartName(String serviceId) {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
                || serviceId == null || !serviceId.matches("[A-Za-z0-9_.\\-]+")) {
            return Optional.empty();
        }
        Process p = null;
        try {
            String ps = "$s = Get-CimInstance Win32_Service -Filter \"Name='" + serviceId + "'\" -ErrorAction SilentlyContinue; "
                    + "if ($s) { [Console]::Out.Write($s.StartName) }";
            p = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                    "-Command", ps)
                    .redirectErrorStream(true)
                    .start();
            Process proc = p;
            java.util.concurrent.CompletableFuture<byte[]> out =
                    java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try (InputStream in = proc.getInputStream()) {
                            return in.readAllBytes();
                        } catch (IOException e) {
                            return new byte[0];
                        }
                    });
            if (!p.waitFor(20, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return Optional.empty();
            }
            String name = new String(out.get(2, TimeUnit.SECONDS), StandardCharsets.UTF_8).strip();
            return (p.exitValue() == 0 && !name.isEmpty()) ? Optional.of(name) : Optional.empty();
        } catch (InterruptedException e) {
            if (p != null) p.destroyForcibly();
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception e) {
            if (p != null) p.destroyForcibly();
            return Optional.empty();
        }
    }

    public static ServiceState inspectWindowsService(String serviceId) {
        return defaultInspectService(serviceId, null);
    }

    static ServiceState defaultInspectService(String serviceId, Path workingDir) {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            return ServiceState.UNKNOWN;
        }
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("sc.exe", "query", serviceId)
                    .redirectErrorStream(true);
            if (workingDir != null && Files.isDirectory(workingDir)) {
                pb.directory(workingDir.toFile());
            }
            p = pb.start();
            Process proc = p;
            java.util.concurrent.CompletableFuture<byte[]> stdoutFuture =
                    java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try (InputStream in = proc.getInputStream()) {
                            return in.readAllBytes();
                        } catch (IOException e) {
                            return new byte[0];
                        }
                    });
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return ServiceState.UNKNOWN;
            }
            int rc = p.exitValue();
            byte[] out = stdoutFuture.get(2, TimeUnit.SECONDS);
            String raw = new String(out, StandardCharsets.UTF_8);
            return parseScQueryOutput(rc, raw);
        } catch (InterruptedException e) {
            if (p != null) p.destroyForcibly();
            Thread.currentThread().interrupt();
            return ServiceState.UNKNOWN;
        } catch (Exception e) {
            if (p != null) p.destroyForcibly();
            return ServiceState.UNKNOWN;
        }
    }

    static ServiceState parseScQueryOutput(int rc, String rawOutput) {
        // Código 1060 = ERROR_SERVICE_DOES_NOT_EXIST
        if (rc == 1060) {
            return ServiceState.NOT_INSTALLED;
        }
        String text = rawOutput != null ? rawOutput.toUpperCase(Locale.ROOT) : "";
        if (text.contains("1060")) {
            return ServiceState.NOT_INSTALLED;
        }
        for (String line : text.split("\\R")) {
            // sc.exe imprime "STATE : 3 STOP_PENDING" (ou "ESTADO : 3 STOP_PENDING" em pt-BR)
            if (!line.contains("STATE") && !line.contains("ESTADO") && !line.contains("_PENDING")
                    && !line.contains("RUNNING") && !line.contains("STOPPED") && !line.contains("PAUSED")) {
                continue;
            }
            java.util.regex.Matcher m = SC_STATE_LINE_PATTERN.matcher(line);
            if (m.find()) {
                String code = m.group(1);
                String token = m.group(2);
                if ("3".equals(code) || "STOP_PENDING".equals(token)) {
                    return ServiceState.STOP_PENDING;
                }
                if ("2".equals(code) || "5".equals(code)
                        || "START_PENDING".equals(token) || "CONTINUE_PENDING".equals(token)) {
                    return ServiceState.START_PENDING;
                }
                if ("4".equals(code) || "6".equals(code) || "7".equals(code)
                        || "RUNNING".equals(token) || "PAUSE_PENDING".equals(token) || "PAUSED".equals(token)) {
                    return ServiceState.RUNNING;
                }
                if ("1".equals(code) || "STOPPED".equals(token)) {
                    return ServiceState.STOPPED;
                }
            }
        }
        if (text.contains("STOP_PENDING")) return ServiceState.STOP_PENDING;
        if (text.contains("START_PENDING") || text.contains("CONTINUE_PENDING")) return ServiceState.START_PENDING;
        if (text.contains("RUNNING")) return ServiceState.RUNNING;
        if (text.contains("STOPPED")) return ServiceState.STOPPED;
        return ServiceState.UNKNOWN;
    }

    /**
     * Gera WonderAgentService.xml, copia o binário WinSW e registra (ou atualiza de forma idempotente)
     * o serviço Windows WonderAgent.
     */
    public void installAgentService(Path exePath, Path workDir, Path winswSource, boolean startAfterInstall)
            throws ServiceException {
        installAgentService(exePath, workDir, winswSource, startAfterInstall, null);
    }

    /**
     * @param account conta de logon desejada; {@code null} mantém a conta atual do serviço já registrado
     *                (ou LocalSystem em instalações novas)
     */
    public void installAgentService(Path exePath, Path workDir, Path winswSource, boolean startAfterInstall,
                                    ServiceAccount account) throws ServiceException {
        installOrUpdateService(
                winswSource,
                workDir,
                AGENT_WRAPPER_NAME,
                AGENT_SERVICE_ID,
                renderAgentXml(exePath, workDir),
                startAfterInstall,
                account
        );
    }

    /**
     * Para e remove o serviço WonderAgent via WinSW (com fallback para sc.exe se wrapper ausente).
     */
    public void uninstallAgentService(Path workDir) throws ServiceException {
        uninstallService(workDir, AGENT_WRAPPER_NAME, AGENT_SERVICE_ID);
    }

    /**
     * Gera wildfly-service-launcher.cmd + WildFlyService.xml, copia o WinSW e registra o serviço WildFly.
     *
     * Em upgrades nos quais o serviço WildFly já está registrado e RUNNING, atualiza apenas o XML e o
     * launcher .cmd em disco sem parar o WildFly do cliente (zero downtime). Caso precise reinstalar um
     * serviço que estava em execução, religa-o automaticamente ao final.
     */
    public void installWildflyService(Path wildflyHome, String serviceName, Path workDir,
                                      Path winswSource, boolean startAfterInstall) throws ServiceException {
        installWildflyService(wildflyHome, serviceName, workDir, winswSource, startAfterInstall, null);
    }

    /**
     * @param account conta de logon desejada; {@code null} mantém a conta atual. Uma troca de conta (ou nova senha)
     *                exige re-registro no SCM e, portanto, reinicia o WildFly se ele estiver em execução.
     */
    public void installWildflyService(Path wildflyHome, String serviceName, Path workDir,
                                      Path winswSource, boolean startAfterInstall,
                                      ServiceAccount account) throws ServiceException {
        String effectiveName = (serviceName != null && !serviceName.isBlank()) ? serviceName : "WildFly";
        try {
            Files.createDirectories(workDir);
            Files.createDirectories(workDir.resolve("logs"));

            Path launcher = workDir.resolve("wildfly-service-launcher.cmd");
            Files.writeString(launcher, renderWildflyLauncherCmd(wildflyHome));

            String xmlContent = renderWildflyXml(effectiveName, launcher, wildflyHome, workDir);
            Path existingWrapper = workDir.resolve(WILDFLY_WRAPPER_NAME + ".exe").toAbsolutePath().normalize();
            ServiceState currentState = inspector.inspect(effectiveName, workDir);

            boolean accountChange = account != null
                    && (account.hasPassword() || !accountMatches(account, accountInspector.startName(effectiveName)));
            if (currentState.isRunningOrStarting() && Files.isRegularFile(existingWrapper) && !accountChange) {
                Path xmlFile = workDir.resolve(WILDFLY_WRAPPER_NAME + ".xml");
                Files.writeString(xmlFile, withServiceAccount(xmlContent, account, false));
                grantServiceControl(effectiveName, account, workDir);
                log.info("Serviço {} já está registrado e ativo ({}) — preservando processo sem interrupção (XML e launcher atualizados)",
                        effectiveName, currentState);
                return;
            }

            boolean shouldStart = startAfterInstall || currentState.isRunningOrStarting();
            installOrUpdateService(
                    winswSource,
                    workDir,
                    WILDFLY_WRAPPER_NAME,
                    effectiveName,
                    xmlContent,
                    shouldStart,
                    account
            );
        } catch (ServiceException e) {
            throw e;
        } catch (Exception e) {
            throw new ServiceException("Erro ao instalar serviço " + effectiveName + ": " + e.getMessage(), e);
        }
    }

    /**
     * Instala ou reinstala um serviço WinSW de forma idempotente:
     *   - Se o wrapper já existir no diretório (upgrade), para e desregistra a instância anterior,
     *     aguardando o SCM concluir a exclusão (evita erro 1072 - ERROR_SERVICE_MARKED_FOR_DELETE).
     *   - Se `install` falhar transitoriamente (ex: services.msc aberto segurando handle durante delete),
     *     faz polling com backoff até o SCM liberar o registro.
     */
    private void installOrUpdateService(Path winswSource, Path workDir, String wrapperName,
                                        String serviceId, String xmlContent, boolean startAfterInstall,
                                        ServiceAccount account)
            throws ServiceException {
        Path xmlFile = workDir.resolve(wrapperName + ".xml");
        boolean passwordWritten = false;
        try {
            Files.createDirectories(workDir);
            Files.createDirectories(workDir.resolve("logs"));

            Path existingWrapper = workDir.resolve(wrapperName + ".exe").toAbsolutePath().normalize();
            boolean wrapperExists = Files.exists(existingWrapper);
            Optional<String> currentAccount = wrapperExists ? accountInspector.startName(serviceId) : Optional.empty();

            if (wrapperExists && shouldKeepRegistration(account, currentAccount)) {
                // Conta de usuário já registrada no SCM e nenhuma senha nova: re-registrar perderia a credencial.
                // Atualiza só o XML (lido pelo WinSW a cada start) e preserva o registro.
                Files.writeString(xmlFile, withServiceAccount(xmlContent, account, false));
                log.info("Serviço {} mantido com a conta atual ({}) — descritor WinSW atualizado sem re-registro",
                        serviceId, currentAccount.orElse("desconhecida"));
                grantServiceControl(serviceId, account, workDir);
                if (startAfterInstall && !inspector.inspect(serviceId, workDir).isRunningOrStarting()) {
                    runOrThrow(List.of(existingWrapper.toString(), "start"), workDir,
                            "Serviço " + serviceId + " atualizado, mas falhou ao iniciar");
                }
                return;
            }
            if (account != null && !account.isLocalSystem() && !account.hasPassword()) {
                throw new ServiceException("Senha obrigatória para registrar o serviço " + serviceId
                        + " com a conta " + account.qualifiedName()
                        + " (informe --service-password ou a variável INSTALL_SERVICE_PASSWORD).", null);
            }

            if (wrapperExists) {
                log.info("Wrapper existente detectado em {} — parando/removendo registro anterior para upgrade idempotente",
                        existingWrapper);
                runBestEffort(List.of(existingWrapper.toString(), "stop"), workDir);
                waitUntilNotRunning(serviceId, workDir);
                runBestEffort(List.of(existingWrapper.toString(), "uninstall"), workDir);
                waitUntilDeleted(serviceId, workDir);
            }

            Path wrapperExe = prepareWrapperBinary(winswSource, workDir, wrapperName);
            // A senha só existe no XML durante o `install` (o WinSW a repassa ao SCM e concede
            // SeServiceLogonRight via allowservicelogon); o bloco finally regrava o XML sem ela.
            passwordWritten = account != null && account.hasPassword();
            Files.writeString(xmlFile, withServiceAccount(xmlContent, account, true));
            log.info("Descritor WinSW gravado em {} (conta: {})", xmlFile,
                    account != null ? account.qualifiedName() : "LocalSystem");

            int rc = executor.execute(List.of(wrapperExe.toString(), "install"), workDir);
            if (rc != 0) {
                log.info("WinSW install retornou {} para {} — limpando registro prévio e aguardando liberação do SCM",
                        rc, serviceId);
                runBestEffort(List.of(wrapperExe.toString(), "stop"), workDir);
                waitUntilNotRunning(serviceId, workDir);
                runBestEffort(List.of(wrapperExe.toString(), "uninstall"), workDir);
                runBestEffort(List.of("sc", "stop", serviceId), workDir);
                runBestEffort(List.of("sc", "delete", serviceId), workDir);
                waitUntilDeleted(serviceId, workDir);

                int maxRetries = retryDelayMs > 0 ? MAX_INSTALL_ATTEMPTS : 1;
                int lastRc = rc;
                boolean installed = false;
                for (int attempt = 1; attempt <= maxRetries; attempt++) {
                    if (retryDelayMs > 0) {
                        sleepQuietly(retryDelayMs);
                    }
                    lastRc = executor.execute(List.of(wrapperExe.toString(), "install"), workDir);
                    if (lastRc == 0) {
                        installed = true;
                        break;
                    }
                    log.debug("Tentativa {}/{} de instalar serviço {} retornou código {} (aguardando SCM liberar 1072)",
                            attempt, maxRetries, serviceId, lastRc);
                }
                if (!installed) {
                    throw new ServiceException(
                            "Falha ao instalar serviço " + serviceId + " via WinSW (código " + lastRc
                                    + ") — feche o console services.msc se estiver aberto e verifique permissões de Administrador.",
                            null);
                }
            }

            if (passwordWritten) {
                Files.writeString(xmlFile, withServiceAccount(xmlContent, account, false));
                passwordWritten = false;
            }
            // O re-registro recria o descritor de segurança do serviço: reaplica o controle pela conta
            grantServiceControl(serviceId, account, workDir);

            if (startAfterInstall) {
                String hint = (account != null && !account.isLocalSystem())
                        ? " (verifique a senha da conta " + account.qualifiedName()
                          + " e o direito 'Fazer logon como serviço' — erro 1069 indica falha de logon)"
                        : "";
                runOrThrow(List.of(wrapperExe.toString(), "start"), workDir,
                        "Serviço " + serviceId + " instalado, mas falhou ao iniciar" + hint);
            }
        } catch (ServiceException e) {
            throw e;
        } catch (Exception e) {
            throw new ServiceException("Erro ao instalar serviço " + serviceId + ": " + e.getMessage(), e);
        } finally {
            if (passwordWritten) {
                try {
                    Files.writeString(xmlFile, withServiceAccount(xmlContent, account, false));
                } catch (IOException e) {
                    log.warn("Não foi possível remover a senha do descritor {}: {}", xmlFile, e.getMessage());
                }
            }
        }
    }

    /**
     * Permite que a conta de serviço (usuário específico) consulte, inicie e pare o serviço sem ser
     * Administradora — necessário porque o agente, rodando com essa conta, controla o WildFly
     * ({@code sc start/stop}) e o próprio serviço no self-update. Acrescenta a ACE
     * {@code (A;;CCLCSWRPWPDTLOCRRC;;;<SID>)} ao DACL via {@code sc sdset} (idempotente). Falha só gera aviso:
     * contas Administradoras já têm esses direitos.
     */
    void grantServiceControl(String serviceId, ServiceAccount account, Path workDir) {
        if (account == null || account.isLocalSystem()) {
            return;
        }
        String acct = account.qualifiedName().replace("'", "''");
        String svc = serviceId.replace("'", "''");
        String script = "$ErrorActionPreference = 'Stop'; "
                + "$a = '" + acct + "'; "
                + "if ($a.StartsWith('.\\')) { $a = $env:COMPUTERNAME + $a.Substring(1) }; "
                + "$sid = (New-Object System.Security.Principal.NTAccount($a)).Translate([System.Security.Principal.SecurityIdentifier]).Value; "
                + "$sd = ((& sc.exe sdshow '" + svc + "') -join '').Trim(); "
                + "if (-not $sd.StartsWith('D:')) { exit 2 }; "
                + "if ($sd.Contains(';;;' + $sid + ')')) { exit 0 }; "
                + "$ace = '(A;;CCLCSWRPWPDTLOCRRC;;;' + $sid + ')'; "
                + "$i = $sd.IndexOf('S:'); "
                + "if ($i -ge 0) { $sd = $sd.Substring(0, $i) + $ace + $sd.Substring($i) } else { $sd = $sd + $ace }; "
                + "& sc.exe sdset '" + svc + "' $sd | Out-Null; "
                + "exit $LASTEXITCODE";
        try {
            int rc = executor.execute(List.of("powershell.exe", "-NoProfile", "-NonInteractive",
                    "-ExecutionPolicy", "Bypass", "-Command", script), workDir);
            if (rc != 0) {
                log.warn("Não foi possível conceder a {} o controle do serviço {} (código {}) — "
                        + "sem ser Administradora, a conta não conseguirá iniciar/parar o serviço", account.qualifiedName(), serviceId, rc);
            } else {
                log.info("Conta {} autorizada a consultar/iniciar/parar o serviço {}", account.qualifiedName(), serviceId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("Falha ao ajustar permissões do serviço {}: {}", serviceId, e.getMessage());
        }
    }

    /**
     * Decide se um serviço já registrado deve ser preservado (sem uninstall/install) para não perder a credencial:
     *   - conta não informada e serviço roda com usuário específico → mantém;
     *   - mesmo usuário informado sem senha → mantém;
     *   - LocalSystem explícito, senha nova ou conta diferente → re-registra.
     */
    static boolean shouldKeepRegistration(ServiceAccount desired, Optional<String> currentStartName) {
        if (desired == null) {
            return currentStartName.map(c -> !ServiceAccount.isLocalSystemName(c)).orElse(false);
        }
        if (desired.isLocalSystem() || desired.hasPassword()) {
            return false;
        }
        return accountMatches(desired, currentStartName);
    }

    /** Conta desconhecida (CIM indisponível) é tratada como compatível para não interromper o serviço. */
    static boolean accountMatches(ServiceAccount desired, Optional<String> currentStartName) {
        return currentStartName
                .map(c -> desired.matchesStartName(c, System.getenv("COMPUTERNAME")))
                .orElse(true);
    }

    /**
     * Insere o bloco {@code <serviceaccount>} (formato WinSW v2: domain/user/password/allowservicelogon)
     * antes de {@code </service>}. Sem conta ou com LocalSystem, retorna o XML inalterado.
     */
    static String withServiceAccount(String xml, ServiceAccount account, boolean includePassword) {
        if (account == null || account.isLocalSystem()) {
            return xml;
        }
        StringBuilder block = new StringBuilder()
                .append("  <serviceaccount>\n")
                .append("    <domain>").append(xmlEscape(account.domain())).append("</domain>\n")
                .append("    <user>").append(xmlEscape(account.user())).append("</user>\n");
        if (includePassword && account.hasPassword()) {
            block.append("    <password>").append(xmlEscape(account.password())).append("</password>\n");
        }
        block.append("    <allowservicelogon>true</allowservicelogon>\n")
                .append("  </serviceaccount>\n");
        int idx = xml.lastIndexOf("</service>");
        if (idx < 0) {
            return xml;
        }
        return xml.substring(0, idx) + block + xml.substring(idx);
    }

    private void waitUntilNotRunning(String serviceId, Path workDir) {
        if (retryDelayMs <= 0) return;
        for (int i = 0; i < 60; i++) {
            ServiceState st = inspector.inspect(serviceId, workDir);
            if (!st.isActiveOrTransitioning()) {
                return;
            }
            sleepQuietly(Math.min(500L, retryDelayMs));
        }
    }

    private void waitUntilDeleted(String serviceId, Path workDir) {
        if (retryDelayMs <= 0) return;
        for (int i = 0; i < 24; i++) {
            ServiceState st = inspector.inspect(serviceId, workDir);
            if (st == ServiceState.NOT_INSTALLED || st == ServiceState.UNKNOWN) {
                return;
            }
            sleepQuietly(Math.min(500L, retryDelayMs));
        }
    }

    private static void sleepQuietly(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void runBestEffort(List<String> cmd, Path workDir) {
        try {
            executor.execute(cmd, workDir);
        } catch (Exception e) {
            log.debug("Comando best-effort ignorado ({}): {}", String.join(" ", cmd), e.getMessage());
        }
    }

    /**
     * Para e remove o serviço WildFly via WinSW (com fallback para sc.exe).
     */
    public void uninstallWildflyService(Path workDir, String serviceName) throws ServiceException {
        String effectiveName = (serviceName != null && !serviceName.isBlank()) ? serviceName : "WildFly";
        uninstallService(workDir, WILDFLY_WRAPPER_NAME, effectiveName);
    }

    private void uninstallService(Path workDir, String wrapperName, String serviceId) throws ServiceException {
        try {
            Path wrapperExe = workDir.resolve(wrapperName + ".exe");
            if (Files.exists(wrapperExe)) {
                try {
                    executor.execute(List.of(wrapperExe.toString(), "stop"), workDir);
                } catch (Exception e) {
                    log.debug("Aviso ao parar {} antes de remover: {}", serviceId, e.getMessage());
                }
                waitUntilNotRunning(serviceId, workDir);
                runOrThrow(List.of(wrapperExe.toString(), "uninstall"), workDir,
                        "Falha ao remover serviço " + serviceId + " via WinSW");
            } else {
                log.warn("Wrapper {} não encontrado — tentando remoção via sc.exe", wrapperExe);
                try {
                    executor.execute(List.of("sc", "stop", serviceId), workDir);
                } catch (Exception ignored) {}
                waitUntilNotRunning(serviceId, workDir);
                runOrThrow(List.of("sc", "delete", serviceId), workDir,
                        "Falha ao remover serviço " + serviceId + " via sc.exe");
            }
        } catch (ServiceException e) {
            throw e;
        } catch (Exception e) {
            throw new ServiceException("Erro ao remover serviço " + serviceId + ": " + e.getMessage(), e);
        }
    }

    /**
     * Resolve o executável winsw.exe: aceita caminho explícito ou busca ao lado do workDir / PATH.
     */
    public Optional<Path> resolveWinswBinary(String configuredPath, Path workDir) {
        if (configuredPath != null && !configuredPath.isBlank()) {
            Path explicit = Path.of(configuredPath);
            if (Files.isRegularFile(explicit)) return Optional.of(explicit.toAbsolutePath());
            Path relativeToWork = workDir.resolve(configuredPath);
            if (Files.isRegularFile(relativeToWork)) return Optional.of(relativeToWork.toAbsolutePath());
        }
        for (String candidate : List.of("winsw.exe", "WinSW-x64.exe", "WonderAgentService.exe")) {
            Path inWork = workDir.resolve(candidate);
            if (Files.isRegularFile(inWork)) return Optional.of(inWork.toAbsolutePath());
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null) {
            String sep = System.getProperty("path.separator", ";");
            for (String dir : pathEnv.split(java.util.regex.Pattern.quote(sep))) {
                if (dir.isBlank()) continue;
                Path candidate = Path.of(dir, "winsw.exe");
                if (Files.isRegularFile(candidate)) return Optional.of(candidate.toAbsolutePath());
            }
        }
        return Optional.empty();
    }

    private Path prepareWrapperBinary(Path winswSource, Path workDir, String wrapperName)
            throws IOException, ServiceException {
        if (winswSource == null || !Files.isRegularFile(winswSource)) {
            throw new ServiceException(
                    "Executável WinSW (winsw.exe) não encontrado. "
                            + "Baixe WinSW-x64.exe para " + workDir + "\\winsw.exe ou informe --winsw <caminho>.",
                    null);
        }
        Path target = workDir.resolve(wrapperName + ".exe").toAbsolutePath().normalize();
        Path source = winswSource.toAbsolutePath().normalize();
        if (!source.equals(target)) {
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return target;
    }

    private void runOrThrow(List<String> cmd, Path workDir, String errorPrefix)
            throws IOException, InterruptedException, ServiceException {
        log.info("Executando: {}", String.join(" ", cmd));
        int rc = executor.execute(cmd, workDir);
        if (rc != 0) {
            throw new ServiceException(errorPrefix + " (código " + rc + ") — verifique permissões de Administrador.", null);
        }
    }

    /**
     * Gera o XML WinSW do serviço WonderAgent.
     */
    public static String renderAgentXml(Path exePath, Path workDir) {
        String exe = xmlEscape(exePath.toAbsolutePath().toString());
        String dir = xmlEscape(workDir.toAbsolutePath().toString());
        String logDir = xmlEscape(workDir.resolve("logs").toAbsolutePath().toString());
        return """
                <service>
                  <id>WonderAgent</id>
                  <name>WonderAgent</name>
                  <description>Agente pull de deploy on-premises da Wonder</description>
                  <executable>%s</executable>
                  <workingdirectory>%s</workingdirectory>
                  <startmode>Automatic</startmode>
                  <delayedAutoStart>true</delayedAutoStart>
                  <stoptimeout>30sec</stoptimeout>
                  <stopparentprocessfirst>true</stopparentprocessfirst>
                  <logpath>%s</logpath>
                  <log mode="roll-by-size">
                    <sizeThreshold>10240</sizeThreshold>
                    <keepFiles>5</keepFiles>
                  </log>
                  <onfailure action="restart" delay="10 sec"/>
                  <onfailure action="restart" delay="30 sec"/>
                  <onfailure action="restart" delay="60 sec"/>
                  <resetfailure>1 hour</resetfailure>
                </service>
                """.formatted(exe, dir, logDir);
    }

    /**
     * Gera o XML WinSW do serviço WildFly (gerenciado via wildfly-service-launcher.cmd).
     */
    public static String renderWildflyXml(String serviceId, Path launcherCmd, Path wildflyHome, Path workDir) {
        String id = xmlEscape(serviceId);
        String launcher = xmlEscape(launcherCmd.toAbsolutePath().toString());
        String wfHome = xmlEscape(wildflyHome.toAbsolutePath().toString());
        String logDir = xmlEscape(workDir.resolve("logs").toAbsolutePath().toString());
        return """
                <service>
                  <id>%s</id>
                  <name>Wonder %s</name>
                  <description>Servidor de aplicacao WildFly gerenciado pelo WonderAgent</description>
                  <executable>%s</executable>
                  <workingdirectory>%s</workingdirectory>
                  <startmode>Automatic</startmode>
                  <stoptimeout>60sec</stoptimeout>
                  <logpath>%s</logpath>
                  <log mode="roll-by-size">
                    <sizeThreshold>20480</sizeThreshold>
                    <keepFiles>5</keepFiles>
                  </log>
                  <onfailure action="restart" delay="15 sec"/>
                  <onfailure action="restart" delay="30 sec"/>
                  <resetfailure>1 hour</resetfailure>
                </service>
                """.formatted(id, id, launcher, wfHome, logDir);
    }

    /**
     * Script wrapper Windows que carrega {wildflyHome}\.env antes de iniciar standalone.bat
     * e define NOPAUSE=true para evitar bloqueio no encerramento do serviço.
     *
     * O parsing do .env usa [Environment]::SetEnvironmentVariable no PowerShell (sem expansão nem
     * re-parsing pelo cmd.exe), preservando caracteres especiais como aspas duplas ("), !, &, |, ^ e %
     * em senhas (ex: DB_PASSWORD) sem risco de truncamento ou injeção de comandos sob SYSTEM.
     */
    public static String renderWildflyLauncherCmd(Path wildflyHome) {
        String wfHome = wildflyHome.toAbsolutePath().toString();
        String psEnvLoader = "$f = Join-Path $env:WILDFLY_HOME '.env'; "
                + "$q = [char]34; "
                + "Get-Content -LiteralPath $f -Encoding UTF8 | ForEach-Object { "
                + "$l = $_.Trim(); "
                + "if ($l -and -not $l.StartsWith('#')) { "
                + "$i = $l.IndexOf('='); "
                + "if ($i -gt 0) { "
                + "$k = $l.Substring(0, $i).Trim(); "
                + "$v = $l.Substring($i + 1).Trim(); "
                + "if ($v.Length -ge 2 -and $v.StartsWith($q) -and $v.EndsWith($q) "
                + "-and $k -notmatch '(?i)(PASSWORD|SECRET|TOKEN)' "
                + "-and -not $v.Substring(1, $v.Length - 2).Contains($q)) { "
                + "$v = $v.Substring(1, $v.Length - 2) "
                + "}; "
                + "if ($k) { [Environment]::SetEnvironmentVariable($k, $v, 'Process') } "
                + "} } }; "
                + "& (Join-Path $env:WILDFLY_HOME 'bin\\standalone.bat')";
        return "@echo off\r\n"
                + "setlocal disabledelayedexpansion\r\n"
                + "set \"WILDFLY_HOME=" + wfHome + "\"\r\n"
                + "set \"NOPAUSE=true\"\r\n"
                + "if exist \"%WILDFLY_HOME%\\.env\" (\r\n"
                + "  if \"%~1\"==\"\" (\r\n"
                + "    powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -Command \"" + psEnvLoader + "; exit $LASTEXITCODE\"\r\n"
                + "  ) else (\r\n"
                + "    powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -Command \"" + psEnvLoader + "\" %*\r\n"
                + "  )\r\n"
                + "  exit /b %ERRORLEVEL%\r\n"
                + ")\r\n"
                + "call \"%WILDFLY_HOME%\\bin\\standalone.bat\" %*\r\n";
    }

    static String xmlEscape(String value) {
        if (value == null) return "";
        return value
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    public static class ServiceException extends Exception {
        public ServiceException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
