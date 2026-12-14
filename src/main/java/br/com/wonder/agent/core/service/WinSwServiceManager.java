package br.com.wonder.agent.core.service;

import jakarta.enterprise.context.ApplicationScoped;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Optional;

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

    @FunctionalInterface
    public interface CommandExecutor {
        int execute(List<String> command, Path workingDir) throws IOException, InterruptedException;
    }

    private final CommandExecutor executor;

    public WinSwServiceManager() {
        this((cmd, dir) -> {
            ProcessBuilder pb = new ProcessBuilder(cmd).inheritIO();
            if (dir != null && Files.isDirectory(dir)) {
                pb.directory(dir.toFile());
            }
            return pb.start().waitFor();
        });
    }

    // Visível para testes unitários
    WinSwServiceManager(CommandExecutor executor) {
        this.executor = executor;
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
     * O launcher lê {wildflyHome}\.env em tempo de execução para que atualizações de credenciais
     * feitas pelo provisionamento entrem em vigor no próximo restart sem reinstalar o serviço.
     */
    public void installWildflyService(Path wildflyHome, String serviceName, Path workDir,
                                      Path winswSource, boolean startAfterInstall) throws ServiceException {
        String effectiveName = (serviceName != null && !serviceName.isBlank()) ? serviceName : "WildFly";
        try {
            Files.createDirectories(workDir);
            Path launcher = workDir.resolve("wildfly-service-launcher.cmd");
            Files.writeString(launcher, renderWildflyLauncherCmd(wildflyHome));

            installOrUpdateService(
                    winswSource,
                    workDir,
                    WILDFLY_WRAPPER_NAME,
                    effectiveName,
                    renderWildflyXml(effectiveName, launcher, wildflyHome, workDir),
                    startAfterInstall
            );
        } catch (ServiceException e) {
            throw e;
        } catch (Exception e) {
            throw new ServiceException("Erro ao instalar serviço " + effectiveName + ": " + e.getMessage(), e);
        }
    }

    /**
     * Instala ou reinstala um serviço WinSW de forma idempotente:
     *   - Se o wrapper já existir no diretório (upgrade), para e desregistra a instância anterior
     *     antes de substituir o binário do wrapper (evitando lock de arquivo em uso no Windows).
     *   - Se `install` falhar porque o serviço já existia no SCM sem wrapper local, remove o
     *     registro antigo via sc.exe e tenta novamente uma vez.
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
                runBestEffort(List.of(existingWrapper.toString(), "uninstall"), workDir);
            }

            Path wrapperExe = prepareWrapperBinary(winswSource, workDir, wrapperName);
            Path xmlFile = workDir.resolve(wrapperName + ".xml");
            Files.writeString(xmlFile, xmlContent);
            log.info("Descritor WinSW gravado em {}", xmlFile);

            int rc = executor.execute(List.of(wrapperExe.toString(), "install"), workDir);
            if (rc != 0) {
                log.info("WinSW install retornou {} para {} — tentando limpeza de registro prévio e nova tentativa",
                        rc, serviceId);
                runBestEffort(List.of(wrapperExe.toString(), "stop"), workDir);
                runBestEffort(List.of(wrapperExe.toString(), "uninstall"), workDir);
                runBestEffort(List.of("sc", "stop", serviceId), workDir);
                runBestEffort(List.of("sc", "delete", serviceId), workDir);
                runOrThrow(List.of(wrapperExe.toString(), "install"), workDir,
                        "Falha ao instalar serviço " + serviceId + " via WinSW");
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
                // Ignora erro de stop caso o serviço já esteja parado
                try {
                    executor.execute(List.of(wrapperExe.toString(), "stop"), workDir);
                } catch (Exception e) {
                    log.debug("Aviso ao parar {} antes de remover: {}", serviceId, e.getMessage());
                }
                runOrThrow(List.of(wrapperExe.toString(), "uninstall"), workDir,
                        "Falha ao remover serviço " + serviceId + " via WinSW");
            } else {
                log.warn("Wrapper {} não encontrado — tentando remoção via sc.exe", wrapperExe);
                try {
                    executor.execute(List.of("sc", "stop", serviceId), workDir);
                } catch (Exception ignored) {}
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
