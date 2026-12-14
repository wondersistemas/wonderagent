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

    public enum ServiceState {
        NOT_INSTALLED,
        STOPPED,
        RUNNING,
        UNKNOWN
    }

    @FunctionalInterface
    public interface CommandExecutor {
        int execute(List<String> command, Path workingDir) throws IOException, InterruptedException;
    }

    @FunctionalInterface
    public interface ServiceInspector {
        ServiceState inspect(String serviceId, Path workingDir);
    }

    private final CommandExecutor executor;
    private final ServiceInspector inspector;
    private final long retryDelayMs;

    public WinSwServiceManager() {
        this((cmd, dir) -> {
            ProcessBuilder pb = new ProcessBuilder(cmd).inheritIO();
            if (dir != null && Files.isDirectory(dir)) {
                pb.directory(dir.toFile());
            }
            return pb.start().waitFor();
        }, WinSwServiceManager::defaultInspectService, 1000L);
    }

    // Visível para testes unitários
    WinSwServiceManager(CommandExecutor executor) {
        this(executor, (id, dir) -> ServiceState.UNKNOWN, 0L);
    }

    // Visível para testes unitários com inspeção de estado e backoff
    WinSwServiceManager(CommandExecutor executor, ServiceInspector inspector, long retryDelayMs) {
        this.executor = executor;
        this.inspector = inspector != null ? inspector : (id, dir) -> ServiceState.UNKNOWN;
        this.retryDelayMs = Math.max(0L, retryDelayMs);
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
            // Código 1060 = ERROR_SERVICE_DOES_NOT_EXIST
            if (rc == 1060) {
                return ServiceState.NOT_INSTALLED;
            }
            byte[] out = stdoutFuture.get(2, TimeUnit.SECONDS);
            String text = new String(out, StandardCharsets.UTF_8).toUpperCase(Locale.ROOT);
            if (text.contains("1060")) {
                return ServiceState.NOT_INSTALLED;
            }
            if (text.contains("RUNNING")) {
                return ServiceState.RUNNING;
            }
            if (rc == 0) {
                return ServiceState.STOPPED;
            }
            return ServiceState.UNKNOWN;
        } catch (InterruptedException e) {
            if (p != null) p.destroyForcibly();
            Thread.currentThread().interrupt();
            return ServiceState.UNKNOWN;
        } catch (Exception e) {
            if (p != null) p.destroyForcibly();
            return ServiceState.UNKNOWN;
        }
    }

    /**
     * Gera WonderAgentService.xml, copia o binário WinSW e registra (ou atualiza de forma idempotente)
     * o serviço Windows WonderAgent.
     */
    public void installAgentService(Path exePath, Path workDir, Path winswSource, boolean startAfterInstall)
            throws ServiceException {
        installOrUpdateService(
                winswSource,
                workDir,
                AGENT_WRAPPER_NAME,
                AGENT_SERVICE_ID,
                renderAgentXml(exePath, workDir),
                startAfterInstall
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
        String effectiveName = (serviceName != null && !serviceName.isBlank()) ? serviceName : "WildFly";
        try {
            Files.createDirectories(workDir);
            Files.createDirectories(workDir.resolve("logs"));

            Path launcher = workDir.resolve("wildfly-service-launcher.cmd");
            Files.writeString(launcher, renderWildflyLauncherCmd(wildflyHome));

            String xmlContent = renderWildflyXml(effectiveName, launcher, wildflyHome, workDir);
            Path existingWrapper = workDir.resolve(WILDFLY_WRAPPER_NAME + ".exe").toAbsolutePath().normalize();
            ServiceState currentState = inspector.inspect(effectiveName, workDir);

            if (currentState == ServiceState.RUNNING && Files.isRegularFile(existingWrapper)) {
                Path xmlFile = workDir.resolve(WILDFLY_WRAPPER_NAME + ".xml");
                Files.writeString(xmlFile, xmlContent);
                log.info("Serviço {} já está registrado e em execução — preservando processo ativo sem interrupção (XML e launcher atualizados)",
                        effectiveName);
                return;
            }

            boolean shouldStart = startAfterInstall || currentState == ServiceState.RUNNING;
            installOrUpdateService(
                    winswSource,
                    workDir,
                    WILDFLY_WRAPPER_NAME,
                    effectiveName,
                    xmlContent,
                    shouldStart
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
                                        String serviceId, String xmlContent, boolean startAfterInstall)
            throws ServiceException {
        try {
            Files.createDirectories(workDir);
            Files.createDirectories(workDir.resolve("logs"));

            Path existingWrapper = workDir.resolve(wrapperName + ".exe").toAbsolutePath().normalize();
            if (Files.exists(existingWrapper)) {
                log.info("Wrapper existente detectado em {} — parando/removendo registro anterior para upgrade idempotente",
                        existingWrapper);
                runBestEffort(List.of(existingWrapper.toString(), "stop"), workDir);
                waitUntilNotRunning(serviceId, workDir);
                runBestEffort(List.of(existingWrapper.toString(), "uninstall"), workDir);
                waitUntilDeleted(serviceId, workDir);
            }

            Path wrapperExe = prepareWrapperBinary(winswSource, workDir, wrapperName);
            Path xmlFile = workDir.resolve(wrapperName + ".xml");
            Files.writeString(xmlFile, xmlContent);
            log.info("Descritor WinSW gravado em {}", xmlFile);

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

            if (startAfterInstall) {
                runOrThrow(List.of(wrapperExe.toString(), "start"), workDir,
                        "Serviço " + serviceId + " instalado, mas falhou ao iniciar");
            }
        } catch (ServiceException e) {
            throw e;
        } catch (Exception e) {
            throw new ServiceException("Erro ao instalar serviço " + serviceId + ": " + e.getMessage(), e);
        }
    }

    private void waitUntilNotRunning(String serviceId, Path workDir) {
        if (retryDelayMs <= 0) return;
        for (int i = 0; i < 20; i++) {
            ServiceState st = inspector.inspect(serviceId, workDir);
            if (st != ServiceState.RUNNING) {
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
     */
    public static String renderWildflyLauncherCmd(Path wildflyHome) {
        String wfHome = wildflyHome.toAbsolutePath().toString();
        return "@echo off\r\n"
                + "setlocal disabledelayedexpansion\r\n"
                + "set \"WILDFLY_HOME=" + wfHome + "\"\r\n"
                + "set \"NOPAUSE=true\"\r\n"
                + "if exist \"%WILDFLY_HOME%\\.env\" (\r\n"
                + "  for /f \"usebackq eol=# tokens=1* delims==\" %%A in (\"%WILDFLY_HOME%\\.env\") do (\r\n"
                + "    if not \"%%A\"==\"\" set \"%%A=%%B\"\r\n"
                + "  )\r\n"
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
