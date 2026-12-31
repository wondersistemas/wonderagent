package br.com.wonder.agent.driver.wildfly;

import br.com.wonder.agent.core.service.WinSwServiceManager;
import br.com.wonder.agent.core.service.WinSwServiceManager.ServiceState;
import br.com.wonder.agent.model.config.AdditionalArtifact;
import br.com.wonder.agent.model.deploy.Artifact;
import br.com.wonder.agent.model.deploy.DeployResult;
import br.com.wonder.agent.model.deploy.ExtraDeploy;
import br.com.wonder.agent.model.deploy.HealthStatus;
import br.com.wonder.agent.model.deploy.InstalledExtra;
import br.com.wonder.agent.model.driver.RuntimeDriver;
import br.com.wonder.agent.model.state.RuntimeState;
import br.com.wonder.agent.model.util.FileChecksum;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Typed;
import jakarta.inject.Named;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Driver para WildFly 36. Funciona em Windows e Linux.
 * Usa a management API HTTP (porta 9990) para detectar estado e gerenciar deployments.
 * Usa ProcessHandle.allProcesses() para localizar o processo WildFly pelo wildflyHome,
 * evitando afetar outras instâncias Java ou WildFly em execução na mesma máquina.
 *
 * Ver docs/drivers/wildfly-driver.md para detalhes de cada operação.
 */
@Slf4j
@Named("wildfly")
@ApplicationScoped
@Typed(WildflyDriver.class)
public class WildflyDriver implements RuntimeDriver {

    @ConfigProperty(name = "driver.wildfly.home")
    String wildflyHome;

    @ConfigProperty(name = "driver.wildfly.management-port", defaultValue = "9990")
    int managementPort;

    @ConfigProperty(name = "driver.wildfly.deploy-path")
    String deployPath;

    @ConfigProperty(name = "driver.wildfly.artifact-name")
    String artifactName;

    @ConfigProperty(name = "driver.wildfly.start-timeout-seconds", defaultValue = "180")
    int startTimeoutSeconds;

    @ConfigProperty(name = "driver.wildfly.stop-timeout-seconds", defaultValue = "60")
    int stopTimeoutSeconds;

    @ConfigProperty(name = "driver.wildfly.health-check-url")
    String healthCheckUrl;

    @ConfigProperty(name = "driver.wildfly.health-check-timeout-seconds", defaultValue = "10")
    int healthCheckTimeoutSeconds;

    @ConfigProperty(name = "driver.wildfly.health-check-retries", defaultValue = "6")
    int healthCheckRetries;

    @ConfigProperty(name = "driver.wildfly.service-mode", defaultValue = "false")
    boolean serviceMode;

    @ConfigProperty(name = "driver.wildfly.service-name", defaultValue = "WildFly")
    String serviceName = "WildFly";

    private static final int WINDOWS_PID_PROBE_TIMEOUT_SECONDS = 8;
    private static final long WINDOWS_NEGATIVE_PID_CACHE_TTL_MS = 10_000L;
    private static final int MIN_STOPPED_PROBES_BEFORE_EARLY_EXIT = 3;

    private static final String EXTRA_MARKER_PREFIX = ".wonder-extra-";
    private static final String EXTRA_MARKER_SUFFIX = ".json";
    private static final ObjectMapper MARKER_MAPPER = new ObjectMapper()
            .registerModule(new ParameterNamesModule())
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    record CommandResult(int exitCode, String output) {}

    // Visíveis no pacote para testes determinísticos sem sleeps longos
    long statePollIntervalMs = 2_000L;
    long startSpawnGraceMs = 15_000L;
    long partialGraceMs = 6_000L;
    long healthRetryIntervalMs = 10_000L;

    private volatile long cachedWindowsPid = -1L;
    private volatile long lastNegativeWindowsPidProbeMs = 0L;
    private final ThreadLocal<Boolean> bypassNegativePidCache = ThreadLocal.withInitial(() -> Boolean.FALSE);

    @Override
    public String getRuntimeType() {
        return "wildfly";
    }

    /**
     * Detecta estado sem efeitos colaterais.
     * Sequência: processo vivo? → porta management? → API responde? → deployment OK?
     */
    @Override
    public RuntimeState detectState() {
        try {
            if (!isProcessAlive()) {
                return RuntimeState.STOPPED;
            }
            if (!isManagementPortOpen()) {
                return RuntimeState.HUNG;
            }
            String serverState = queryManagementApi("server-state");
            if (!"running".equals(serverState)) {
                return RuntimeState.HUNG;
            }
            if (hasFailedDeployment()) {
                return RuntimeState.PARTIAL;
            }
            return RuntimeState.RUNNING;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return RuntimeState.UNKNOWN;
        } catch (Exception e) {
            log.error("Erro ao detectar estado do WildFly — retornando UNKNOWN: {}", e.getMessage(), e);
            return RuntimeState.UNKNOWN;
        }
    }

    @Override
    public String getInstalledVersion() {
        Path marker = Path.of(deployPath, ".wonder-version");
        try {
            return Files.exists(marker) ? Files.readString(marker).trim() : null;
        } catch (IOException e) {
            log.warn("Não foi possível ler arquivo de versão: {}", e.getMessage());
            return null;
        }
    }

    @Override
    public java.util.Optional<String> getInstalledChecksum() {
        Path marker = Path.of(deployPath, ".wonder-sha1");
        try {
            if (Files.exists(marker)) return java.util.Optional.of(Files.readString(marker).trim());
        } catch (IOException e) {
            log.warn("Não foi possível ler arquivo de checksum: {}", e.getMessage());
        }
        return java.util.Optional.empty();
    }

    @Override
    public java.util.Optional<java.nio.file.Path> getInstalledArtifactPath() {
        Path war = Path.of(deployPath, artifactName);
        return Files.exists(war) ? java.util.Optional.of(war) : java.util.Optional.empty();
    }

    @Override
    public DeployResult deploy(Artifact artifact) {
        Instant start = Instant.now();
        Path deployDir = Path.of(deployPath);
        if (!Files.isDirectory(deployDir)) {
            String reason = "Diretório de deployments não existe: " + deployDir.toAbsolutePath()
                    + " — WildFly não provisionado? Execute 'provision' antes do deploy";
            log.error(reason);
            return DeployResult.failure(artifact.version(), Duration.between(start, Instant.now()),
                    RuntimeState.STOPPED, RuntimeState.STOPPED, reason);
        }
        try {
            Path target = Path.of(deployPath, artifactName);
            warnAboutForeignDeployments();
            backupCurrentVersion(target);

            Files.copy(artifact.localFile(), target, StandardCopyOption.REPLACE_EXISTING);

            Files.writeString(Path.of(deployPath, ".wonder-version"), artifact.version());
            Files.writeString(Path.of(deployPath, ".wonder-sha1"), FileChecksum.sha1(target));

            log.info("Artefato copiado para {}", target);
            return DeployResult.success(artifact.version(), Duration.between(start, Instant.now()),
                    RuntimeState.STOPPED, RuntimeState.STOPPED);
        } catch (IOException e) {
            // FileSystemException (NoSuchFile, AccessDenied...) só traz os caminhos em getMessage():
            // sem o tipo da exceção a causa fica invisível no log e no painel.
            log.error("Falha ao copiar artefato para {}", deployPath, e);
            return DeployResult.failure(artifact.version(), Duration.between(start, Instant.now()),
                    RuntimeState.STOPPED, RuntimeState.STOPPED,
                    "Falha ao copiar artefato (" + e.getClass().getSimpleName() + "): " + e.getMessage());
        }
    }

    private void backupCurrentVersion(Path target) {
        if (!Files.exists(target)) return;
        String previousVersion = getInstalledVersion();
        String label = previousVersion != null ? previousVersion : "unknown";
        Path backup = target.resolveSibling(artifactName + ".backup-" + label);
        try {
            Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING);
            log.info("Backup da versão anterior criado: {}", backup.getFileName());
        } catch (IOException e) {
            log.warn("Não foi possível criar backup do WAR anterior ({}): {}", label, e.getMessage());
        }
    }

    @Override
    public boolean start() {
        invalidateWindowsPidCache();
        if (!serviceMode && !Files.exists(Path.of(wildflyHome, "jboss-modules.jar"))) {
            log.error("WildFly não encontrado em {} — execute 'provision' antes de fazer deploy", wildflyHome);
            return false;
        }
        log.info("Iniciando WildFly (timeout={}s, home={}, serviceMode={})",
                startTimeoutSeconds, wildflyHome, serviceMode);
        Instant waitStart = Instant.now();
        long deadlineMs = System.currentTimeMillis() + (Math.max(1, startTimeoutSeconds) * 1000L);
        try {
            if (serviceMode) {
                String svc = effectiveServiceName();
                if (isLinux()) {
                    CommandResult res = execServiceCommand(
                            java.util.List.of("systemctl", "start", svc.toLowerCase()),
                            Math.max(5, startTimeoutSeconds));
                    if (res.exitCode() != 0) {
                        log.error("Falha ao iniciar serviço '{}' via systemctl (código {}): {}",
                                svc.toLowerCase(), res.exitCode(), res.output());
                        return false;
                    }
                } else if (!startWindowsService(svc, deadlineMs)) {
                    return false;
                }
            } else if (isLinux()) {
                String envExports = buildEnvExports();
                ProcessBuilder pb = new ProcessBuilder("bash", "-c",
                        envExports + "nohup " + wildflyHome + "/bin/standalone.sh > /dev/null 2>&1 &");
                pb.directory(Path.of(wildflyHome).toFile());
                launchDirectProcess(pb, true);
            } else {
                ProcessBuilder pb = new ProcessBuilder(wildflyHome + "/bin/standalone.bat");
                loadWildflyEnvInto(pb.environment());
                // Sem isso, o WildFly bloqueia ao encher o buffer do pipe de stdout/stderr assim
                // que o boot gera muito log (WAR grande) — ninguém aqui drena esses streams, e o
                // processo só destrava quando o wonderagent termina e o handle do pipe é fechado.
                // O branch Linux já evita isso via "> /dev/null 2>&1".
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                pb.redirectError(ProcessBuilder.Redirect.DISCARD);
                pb.directory(Path.of(wildflyHome).toFile());
                launchDirectProcess(pb, false);
            }
            int remainingSeconds = Math.max(1,
                    (int) Math.ceil((deadlineMs - System.currentTimeMillis()) / 1000.0));
            boolean started = waitForState(RuntimeState.RUNNING, remainingSeconds);
            if (!started) {
                // Elapsed real, não o timeout configurado: waitForState também aborta antes do prazo
                // ao detectar estado terminal (STOPPED/PARTIAL), e "em 300s" mascarava esse caso.
                long elapsed = Duration.between(waitStart, Instant.now()).toSeconds();
                RuntimeState current = detectStateWithoutNegativeCache();
                log.error("WildFly não atingiu estado RUNNING após {}s (timeout configurado={}s) — estado atual: {}",
                        elapsed, startTimeoutSeconds, current);
                if (current == RuntimeState.PARTIAL) logDeploymentFailure();
            }
            return started;
        } catch (IOException e) {
            log.error("Falha ao iniciar WildFly (home={}): {}", wildflyHome, e.getMessage(), e);
            return false;
        }
    }

    private boolean startWindowsService(String svc, long deadlineMs) {
        long stopWaitCap = Math.min(deadlineMs, System.currentTimeMillis() + 30_000L);
        if (queryWindowsServiceState(svc) == ServiceState.STOP_PENDING) {
            log.info("Serviço Windows '{}' ainda em STOP_PENDING — aguardando conclusão antes de sc start", svc);
            waitForWindowsServiceNotStopping(svc, stopWaitCap);
        }
        if (queryWindowsServiceState(svc) == ServiceState.STOPPED && isProcessAlive()
                && !stopOrphanWildfly(svc, deadlineMs)) {
            log.error("Não foi possível encerrar o WildFly órfão — serviço '{}' não será iniciado"
                    + " para não subir uma segunda instância (porta em uso)", svc);
            return false;
        }

        CommandResult res = execServiceCommand(java.util.List.of("sc.exe", "start", svc), 30);
        if (res.exitCode() == 0) {
            return true;
        }

        // Código 1056 = ERROR_SERVICE_ALREADY_RUNNING (também retornado pelo SCM quando o wrapper ainda está em STOP_PENDING)
        if (res.exitCode() == 1056) {
            ServiceState st = queryWindowsServiceState(svc);
            if (st == ServiceState.STOP_PENDING) {
                log.info("sc start '{}' retornou 1056 com serviço em STOP_PENDING — aguardando STOPPED para retentar", svc);
                waitForWindowsServiceNotStopping(svc, Math.min(deadlineMs, System.currentTimeMillis() + 30_000L));
                st = queryWindowsServiceState(svc);
            }
            if (st == ServiceState.STOPPED) {
                res = execServiceCommand(java.util.List.of("sc.exe", "start", svc), 30);
                if (res.exitCode() == 0) {
                    return true;
                }
                st = queryWindowsServiceState(svc);
            }
            if (st.isRunningOrStarting()) {
                log.info("Serviço Windows '{}' já está iniciando/em execução ({}) — aguardando WildFly responder", svc, st);
                return true;
            }
        }

        log.error("Falha ao iniciar serviço Windows '{}' via sc.exe (código {}): {}",
                svc, res.exitCode(), res.output());
        return false;
    }

    private void waitForWindowsServiceNotStopping(String svc, long capDeadlineMs) {
        long stepMs = Math.max(50L, Math.min(500L, statePollIntervalMs));
        while (System.currentTimeMillis() < capDeadlineMs) {
            ServiceState st = queryWindowsServiceState(svc);
            if (st != ServiceState.STOP_PENDING) {
                return;
            }
            try {
                Thread.sleep(stepMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private boolean waitForWindowsServiceStopped(String svc, long deadlineMs) {
        // Garante ao menos uma pequena janela para o wrapper WinSW encerrar logo após o término do java.exe
        long effectiveDeadline = Math.max(deadlineMs, System.currentTimeMillis() + Math.min(5_000L, statePollIntervalMs * 3));
        long stepMs = Math.max(50L, Math.min(500L, statePollIntervalMs));
        ServiceState last = queryWindowsServiceState(svc);
        while (last.isActiveOrTransitioning() && System.currentTimeMillis() < effectiveDeadline) {
            try {
                Thread.sleep(stepMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            last = queryWindowsServiceState(svc);
        }
        if (last.isActiveOrTransitioning()) {
            log.warn("JVM do WildFly encerrou, mas serviço Windows '{}' permaneceu em {} após timeout", svc, last);
            return false;
        }
        return true;
    }

    void launchDirectProcess(ProcessBuilder pb, boolean waitForLauncherExit) throws IOException {
        Process p = pb.start();
        if (waitForLauncherExit) {
            try {
                p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    ServiceState queryWindowsServiceState(String svc) {
        return WinSwServiceManager.inspectWindowsService(svc);
    }

    CommandResult execServiceCommand(java.util.List<String> command, int timeoutSeconds) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(command).redirectErrorStream(true);
            if (wildflyHome != null && Files.isDirectory(Path.of(wildflyHome))) {
                pb.directory(Path.of(wildflyHome).toFile());
            }
            p = pb.start();
            Process proc = p;
            java.util.concurrent.CompletableFuture<byte[]> stdoutFuture =
                    java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try (var in = proc.getInputStream()) {
                            return in.readAllBytes();
                        } catch (IOException e) {
                            return new byte[0];
                        }
                    });
            if (!p.waitFor(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return new CommandResult(-1, "timeout após " + timeoutSeconds + "s");
            }
            byte[] out = stdoutFuture.get(2, java.util.concurrent.TimeUnit.SECONDS);
            return new CommandResult(p.exitValue(),
                    new String(out, java.nio.charset.StandardCharsets.UTF_8).trim());
        } catch (InterruptedException e) {
            if (p != null) p.destroyForcibly();
            Thread.currentThread().interrupt();
            return new CommandResult(-1, "interrompido");
        } catch (Exception e) {
            if (p != null) p.destroyForcibly();
            return new CommandResult(-1, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    @Override
    public boolean stop() {
        invalidateWindowsPidCache();
        log.info("Parando WildFly (timeout={}s, serviceMode={})", stopTimeoutSeconds, serviceMode);
        long deadlineMs = System.currentTimeMillis() + (Math.max(1, stopTimeoutSeconds) * 1000L);
        try {
            if (serviceMode) {
                String svc = effectiveServiceName();
                if (isLinux()) {
                    execServiceCommand(java.util.List.of("systemctl", "stop", svc.toLowerCase()),
                            Math.max(5, stopTimeoutSeconds));
                } else {
                    return stopWindowsService(svc, deadlineMs);
                }
            } else {
                shutdownViaManagementApi();
            }
            int remainingSeconds = Math.max(1,
                    (int) Math.ceil((deadlineMs - System.currentTimeMillis()) / 1000.0));
            boolean stopped = waitForState(RuntimeState.STOPPED, remainingSeconds);
            if (!stopped) {
                log.error("WildFly não atingiu estado STOPPED em {}s — estado atual: {}",
                        stopTimeoutSeconds, detectStateWithoutNegativeCache());
            }
            return stopped;
        } catch (Exception e) {
            log.error("Falha ao parar WildFly: {}", e.getMessage(), e);
            return false;
        }
    }

    /**
     * Para o serviço Windows do WildFly preferindo o shutdown pela management API.
     *
     * <p>{@code sc stop} faz o WinSW mandar Ctrl+C ao launcher (cmd → powershell → cmd standalone.bat → java).
     * O java encerra, mas o cmd do standalone.bat fica preso no prompt "Deseja finalizar o arquivo em lotes
     * (S/N)?": o WinSW espera todo o {@code stoptimeout}, mata só o cmd raiz e deixa powershell/cmd órfãos
     * segurando os pipes de log. O {@code sc start} seguinte sobe um WinSW que morre com IOException no
     * {@code WildFlyService.out.log}/{@code err.log} em uso, deixando o java recém-iniciado órfão; o SCM aplica
     * {@code onfailure=restart} e cada novo wrapper sobe outra JVM que falha com "Address already in use".
     *
     * <p>Com o shutdown via API o java sai com código 0, o standalone.bat termina normalmente, o launcher sai
     * e o WinSW encerra o serviço como parada limpa (sem ação de falha). {@code sc stop} fica como fallback.
     */
    private boolean stopWindowsService(String svc, long deadlineMs) {
        boolean shutdownRequested = false;
        if (isManagementPortOpen()) {
            try {
                requestManagementShutdown();
                shutdownRequested = true;
            } catch (Exception e) {
                log.warn("Shutdown via management API falhou ({}) — usando sc stop", e.getMessage());
            }
        }
        if (shutdownRequested) {
            // Metade do prazo para a JVM sair sozinha; o restante fica para o fallback sc stop/forceKill
            long gracefulDeadline = System.currentTimeMillis()
                    + Math.max(1_000L, (deadlineMs - System.currentTimeMillis()) / 2);
            boolean javaStopped = waitForState(RuntimeState.STOPPED, secondsUntil(gracefulDeadline));
            if (javaStopped && waitForWindowsServiceStopped(svc, gracefulDeadline)) {
                return true;
            }
            log.warn("WildFly/serviço '{}' não encerrou após shutdown via management API — usando sc stop", svc);
        }

        ServiceState st = queryWindowsServiceState(svc);
        if (st.isActiveOrTransitioning()) {
            execServiceCommand(java.util.List.of("sc.exe", "stop", svc), 15);
        }
        boolean stopped = waitForState(RuntimeState.STOPPED, secondsUntil(deadlineMs))
                && waitForWindowsServiceStopped(svc, deadlineMs);
        if (!stopped && isProcessAlive()) {
            log.warn("WildFly ainda em execução após parar o serviço '{}' — encerrando processo", svc);
            stopped = forceKill() && waitForWindowsServiceStopped(svc, deadlineMs);
        }
        if (!stopped) {
            log.error("WildFly não atingiu estado STOPPED em {}s — estado atual: {} (serviço: {})",
                    stopTimeoutSeconds, detectStateWithoutNegativeCache(), queryWindowsServiceState(svc));
        }
        return stopped;
    }

    /**
     * Encerra uma JVM do WildFly desta instalação que esteja rodando fora do serviço (wrapper WinSW morto
     * ou processo iniciado manualmente). Sem isso o {@code sc start} sobe uma segunda JVM que falha por
     * porta em uso e o SCM entra em loop de restart.
     */
    private boolean stopOrphanWildfly(String svc, long deadlineMs) {
        log.warn("Serviço '{}' está parado, mas há um processo WildFly desta instalação em execução"
                + " — encerrando antes de iniciar o serviço", svc);
        if (isManagementPortOpen()) {
            try {
                requestManagementShutdown();
                long cap = Math.min(deadlineMs, System.currentTimeMillis() + Math.max(1, stopTimeoutSeconds) * 1000L);
                if (waitForState(RuntimeState.STOPPED, secondsUntil(cap))) {
                    return true;
                }
            } catch (Exception e) {
                log.warn("Shutdown do WildFly órfão via management API falhou: {}", e.getMessage());
            }
        }
        return forceKill();
    }

    private static int secondsUntil(long deadlineMs) {
        return Math.max(1, (int) Math.ceil((deadlineMs - System.currentTimeMillis()) / 1000.0));
    }

    void requestManagementShutdown() throws IOException, InterruptedException {
        shutdownViaManagementApi();
    }

    @Override
    public boolean forceKill() {
        invalidateWindowsPidCache();
        OptionalLong pid = findWildflyPid();
        if (pid.isEmpty()) {
            // ProcessHandle.allProcesses() pode não enxergar a command line no Windows —
            // fallback via PowerShell CIM (e wmic em versões antigas) para encontrar o PID.
            pid = findWildflyPidOnWindows();
        }
        if (pid.isPresent()) {
            log.warn("forceKill: matando processo WildFly PID={}", pid.getAsLong());
        } else {
            log.warn("forceKill: nenhum processo WildFly encontrado (pode já estar parado)");
        }
        try {
            if (pid.isPresent()) {
                long p = pid.getAsLong();
                ProcessHandle.of(p).ifPresent(ProcessHandle::destroyForcibly);
                // Fallback taskkill caso destroyForcibly não funcione (ex: sem permissão)
                killViaTaskkill(p);
            }
            boolean stopped = waitForState(RuntimeState.STOPPED, 15);
            if (!stopped) {
                log.error("forceKill: processo não terminou em 15s — PID={}", pid.isPresent() ? pid.getAsLong() : "desconhecido");
            }
            return stopped;
        } catch (Exception e) {
            log.error("forceKill falhou: {}", e.getMessage(), e);
            return false;
        }
    }

    /**
     * Localiza o PID do processo WildFly no Windows quando ProcessHandle.allProcesses()
     * não consegue ler commandLine() (comum em Native Image ou sem privilégios elevados).
     *
     * Usa PowerShell CIM (Get-CimInstance Win32_Process), compatível com Windows Server 2012+
     * até Windows Server 2025 / Windows 11 24H2 (onde wmic foi removido).
     * Mantém fallback para wmic caso PowerShell falhe em ambientes legados.
     */
    void invalidateWindowsPidCache() {
        cachedWindowsPid = -1L;
        lastNegativeWindowsPidProbeMs = 0L;
    }

    private OptionalLong findWildflyPidOnWindows() {
        if (isLinux()) return OptionalLong.empty();

        long cached = cachedWindowsPid;
        if (cached > 0) {
            boolean stillAlive = ProcessHandle.of(cached).map(ProcessHandle::isAlive).orElse(false);
            if (stillAlive) {
                return OptionalLong.of(cached);
            }
            cachedWindowsPid = -1L;
        }

        long now = System.currentTimeMillis();
        boolean allowNegativeCache = !Boolean.TRUE.equals(bypassNegativePidCache.get());
        if (allowNegativeCache
                && now - lastNegativeWindowsPidProbeMs < WINDOWS_NEGATIVE_PID_CACHE_TTL_MS
                && !isManagementPortOpen()) {
            return OptionalLong.empty();
        }

        OptionalLong cimPid = findWildflyPidViaCim();
        if (cimPid.isPresent()) {
            cachedWindowsPid = cimPid.getAsLong();
            lastNegativeWindowsPidProbeMs = 0L;
            return cimPid;
        }
        OptionalLong wmicPid = findWildflyPidViaWmic();
        if (wmicPid.isPresent()) {
            cachedWindowsPid = wmicPid.getAsLong();
            lastNegativeWindowsPidProbeMs = 0L;
            return wmicPid;
        }
        lastNegativeWindowsPidProbeMs = System.currentTimeMillis();
        return OptionalLong.empty();
    }

    OptionalLong findWildflyPidViaCim() {
        String psCommand = buildCimPidCommand(jbossModulesJarPath());
        Optional<String> out = runCommandWithTimeout(
                java.util.List.of("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", psCommand),
                WINDOWS_PID_PROBE_TIMEOUT_SECONDS);
        if (out.isEmpty()) {
            return OptionalLong.empty();
        }
        OptionalLong parsed = parseFirstPidLine(out.get());
        parsed.ifPresent(pid -> log.debug("findWildflyPidViaCim: PID={}", pid));
        return parsed;
    }

    static String buildCimPidCommand(String jbossModulesJarAbsPath) {
        // Escapa aspas simples para string literal do PowerShell (' -> '').
        // Filtra apenas java.exe/javaw.exe (evita self-match no powershell.exe) e exige o caminho
        // completo até jboss-modules.jar (evita falso positivo entre prefixos como wildfly vs wildfly-homolog).
        String escaped = jbossModulesJarAbsPath.replace("'", "''");
        return "$jar = '" + escaped + "'; "
                + "Get-CimInstance Win32_Process -Filter \"Name = 'java.exe' OR Name = 'javaw.exe'\" | "
                + "Where-Object { $_.CommandLine -and $_.CommandLine.IndexOf($jar, [StringComparison]::OrdinalIgnoreCase) -ge 0 } | "
                + "Select-Object -First 1 -ExpandProperty ProcessId";
    }

    static OptionalLong parseFirstPidLine(String output) {
        if (output == null || output.isBlank()) return OptionalLong.empty();
        for (String line : output.split("[\\r\\n]+")) {
            String trimmed = line.trim();
            if (trimmed.matches("\\d+")) {
                return OptionalLong.of(Long.parseLong(trimmed));
            }
            if (trimmed.startsWith("ProcessId=")) {
                String val = trimmed.substring("ProcessId=".length()).trim();
                if (val.matches("\\d+")) {
                    return OptionalLong.of(Long.parseLong(val));
                }
            }
        }
        return OptionalLong.empty();
    }

    // Fallback legado via wmic (Windows Server 2012/2016/2019 caso PowerShell falhe).
    OptionalLong findWildflyPidViaWmic() {
        String jar = jbossModulesJarPath().replace("\\", "\\\\");
        String filter = "name='java.exe' and commandline like '%" + jar + "%'";
        Optional<String> out = runCommandWithTimeout(
                java.util.List.of("wmic", "process", "where", filter, "get", "ProcessId", "/VALUE"),
                WINDOWS_PID_PROBE_TIMEOUT_SECONDS);
        if (out.isEmpty()) {
            return OptionalLong.empty();
        }
        OptionalLong parsed = parseFirstPidLine(out.get());
        parsed.ifPresent(pid -> log.debug("findWildflyPidViaWmic: PID={}", pid));
        return parsed;
    }

    static Optional<String> runCommandWithTimeout(java.util.List<String> command, int timeoutSeconds) {
        Process p = null;
        try {
            p = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .start();
            Process proc = p;
            java.util.concurrent.CompletableFuture<byte[]> stdoutFuture =
                    java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try (var in = proc.getInputStream()) {
                            return in.readAllBytes();
                        } catch (IOException e) {
                            return new byte[0];
                        }
                    });
            boolean finished = p.waitFor(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                log.warn("Comando '{}' excedeu timeout de {}s e foi encerrado", command.get(0), timeoutSeconds);
                return Optional.empty();
            }
            if (p.exitValue() != 0) {
                return Optional.empty();
            }
            byte[] bytes = stdoutFuture.get(2, java.util.concurrent.TimeUnit.SECONDS);
            return Optional.of(new String(bytes, java.nio.charset.StandardCharsets.UTF_8).trim());
        } catch (InterruptedException e) {
            if (p != null) p.destroyForcibly();
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception e) {
            if (p != null) p.destroyForcibly();
            log.debug("runCommandWithTimeout falhou ({}): {}", command.get(0), e.getMessage());
            return Optional.empty();
        }
    }

    String jbossModulesJarPath() {
        return Path.of(wildflyHome).toAbsolutePath().normalize().resolve("jboss-modules.jar").toString();
    }

    static boolean matchesWildflyCommandLine(String commandLine, String jbossModulesJarPath, boolean ignoreCase) {
        if (commandLine == null || jbossModulesJarPath == null) return false;
        return ignoreCase
                ? commandLine.toLowerCase(java.util.Locale.ROOT).contains(jbossModulesJarPath.toLowerCase(java.util.Locale.ROOT))
                : commandLine.contains(jbossModulesJarPath);
    }

    private String effectiveServiceName() {
        return (serviceName != null && !serviceName.isBlank()) ? serviceName : "WildFly";
    }

    private void killViaTaskkill(long pid) {
        if (isLinux()) return;
        try {
            new ProcessBuilder("taskkill", "/F", "/PID", String.valueOf(pid)).start().waitFor();
            log.debug("taskkill /F /PID {} executado", pid);
        } catch (Exception e) {
            log.debug("taskkill falhou: {}", e.getMessage());
        }
    }

    @Override
    public HealthStatus healthCheck() {
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(healthCheckTimeoutSeconds))
                    .build();
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(healthCheckUrl))
                    .timeout(Duration.ofSeconds(healthCheckTimeoutSeconds))
                    .GET()
                    .build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() == 200) return HealthStatus.ok();
            return HealthStatus.unhealthy("HTTP " + response.statusCode());
        } catch (Exception e) {
            return HealthStatus.unhealthy("Health check falhou: " + e.getMessage());
        }
    }

    /**
     * Aguarda o deployment scanner confirmar que o WAR da tentativa atual foi processado.
     * Usa enabled-time como âncora temporal: só aceita status=OK com enabled-time >= deployedAt,
     * garantindo que o resultado pertence a esta tentativa e não a um deploy anterior.
     *
     * Cenários cobertos:
     *   - 404: scanner ainda não começou a processar → continua aguardando
     *   - status=OK, enabled-time < deployedAt: resultado de deploy anterior → continua aguardando
     *   - status=OK, enabled-time >= deployedAt: deployment desta tentativa concluiu → true
     *   - status=FAILED, enabled-time >= deployedAt: falha desta tentativa → false imediato
     *   - timeout: false
     */
    @Override
    public boolean waitForDeploymentReady(Instant deployedAt, int timeoutSeconds) {
        return waitForDeploymentReady(artifactName, deployedAt, timeoutSeconds);
    }

    private boolean waitForDeploymentReady(String deployment, Instant deployedAt, int timeoutSeconds) {
        long deadline = System.currentTimeMillis() + (timeoutSeconds * 1000L);
        long deployedAtMs = deployedAt.toEpochMilli();
        while (System.currentTimeMillis() < deadline) {
            DeploymentScanResult scan = queryDeploymentStatus(deployment);
            if (scan.enabledTime() >= deployedAtMs) {
                if ("OK".equals(scan.status())) {
                    log.info("Deployment {} confirmado pelo scanner: status=OK enabled-time={}", deployment, scan.enabledTime());
                    return true;
                }
                if ("FAILED".equals(scan.status())) {
                    log.error("Deployment {} falhou no scanner: status=FAILED enabled-time={}", deployment, scan.enabledTime());
                    return false;
                }
            }
            log.debug("waitForDeploymentReady: {} status={} enabled-time={} aguardando deployedAt={}",
                    deployment, scan.status(), scan.enabledTime(), deployedAtMs);
            try { Thread.sleep(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        log.warn("waitForDeploymentReady: timeout após {}s sem confirmação do scanner para {}", timeoutSeconds, deployment);
        return false;
    }

    /**
     * Aguarda o health check passar com retry, para uso logo após deploy+start.
     * Entre tentativas há uma pausa fixa de 10s.
     */
    public HealthStatus healthCheckWithRetry() {
        HealthStatus last = HealthStatus.unhealthy("nenhuma tentativa realizada");
        for (int attempt = 1; attempt <= healthCheckRetries; attempt++) {
            last = healthCheck();
            if (last.healthy()) {
                log.info("Health check OK na tentativa {}/{}", attempt, healthCheckRetries);
                return last;
            }
            log.warn("Health check tentativa {}/{} falhou: {} — url={}", attempt, healthCheckRetries, last.details(), healthCheckUrl);
            if (attempt < healthCheckRetries) {
                try { Thread.sleep(healthRetryIntervalMs); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return last; }
            }
        }
        log.error("Health check falhou em todas as {} tentativas — última falha: {}", healthCheckRetries, last.details());
        return last;
    }

    // ── Aplicações adicionais ─────────────────────────────────────────────────

    @Override
    public java.util.List<InstalledExtra> getInstalledExtras() {
        Path dir = Path.of(deployPath);
        if (!Files.isDirectory(dir)) return java.util.List.of();
        try (var entries = Files.list(dir)) {
            return entries
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.startsWith(EXTRA_MARKER_PREFIX) && n.endsWith(EXTRA_MARKER_SUFFIX);
                    })
                    .map(this::readExtraMarker)
                    .flatMap(Optional::stream)
                    // WAR removido à mão: deixa de constar como instalado e volta a ser instalado se ainda desejado
                    .filter(e -> Files.exists(dir.resolve(warName(e.artifactId()))))
                    .sorted(java.util.Comparator.comparing(InstalledExtra::artifactId))
                    .toList();
        } catch (IOException e) {
            log.warn("Não foi possível listar aplicações adicionais em {}: {}", dir, e.getMessage());
            return java.util.List.of();
        }
    }

    private Optional<InstalledExtra> readExtraMarker(Path marker) {
        try {
            InstalledExtra extra = MARKER_MAPPER.readValue(Files.readAllBytes(marker), InstalledExtra.class);
            return AdditionalArtifact.isSafeId(extra.artifactId()) ? Optional.of(extra) : Optional.empty();
        } catch (IOException e) {
            log.warn("Marcador de aplicação adicional inválido ({}): {}", marker.getFileName(), e.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public Optional<Path> getExtraArtifactPath(String artifactId) {
        if (!AdditionalArtifact.isSafeId(artifactId)) return Optional.empty();
        Path war = Path.of(deployPath, warName(artifactId));
        return Files.exists(war) ? Optional.of(war) : Optional.empty();
    }

    @Override
    public Optional<String> stageExtra(ExtraDeploy extra) {
        Artifact artifact = extra.artifact();
        String id = artifact.artifactId();
        if (!AdditionalArtifact.isSafeId(id)) {
            return Optional.of("artifactId inválido: " + id);
        }
        // Windows não diferencia maiúsculas em nomes de arquivo
        if (warName(id).equalsIgnoreCase(artifactName)) {
            return Optional.of("artifactId " + id + " colide com o WAR principal (" + artifactName + ")");
        }
        if (!Files.isDirectory(Path.of(deployPath))) {
            return Optional.of("Diretório de deployments não existe: " + deployPath + " — WildFly não provisionado?");
        }
        Path staging = stagingPath(id);
        try {
            Files.copy(artifact.localFile(), staging, StandardCopyOption.REPLACE_EXISTING);
            return Optional.empty();
        } catch (IOException e) {
            log.error("Falha ao preparar {} em {}", artifact.coordinates(), staging, e);
            deleteQuietly(staging);
            return Optional.of("Falha ao copiar artefato (" + e.getClass().getSimpleName() + "): " + e.getMessage());
        }
    }

    @Override
    public DeployResult deployExtra(ExtraDeploy extra) {
        Instant start = Instant.now();
        Artifact artifact = extra.artifact();
        String id = artifact.artifactId();
        Path target = Path.of(deployPath, warName(id));
        Path staging = stagingPath(id);
        try {
            if (Files.exists(target)) {
                // Um único backup por aplicação (os WARs têm de 50 a 90 MB)
                Files.move(target, target.resolveSibling(warName(id) + ".backup"), StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(staging, target, StandardCopyOption.REPLACE_EXISTING);
            // Mtime novo: o scanner só reavalia um WAR com .failed/.deployed se ele for mais recente que o marcador
            Files.setLastModifiedTime(target, java.nio.file.attribute.FileTime.from(Instant.now()));
            Files.write(extraMarker(id), MARKER_MAPPER.writeValueAsBytes(
                    new InstalledExtra(id, artifact.version(), FileChecksum.sha1(target), extra.healthPath())));
            log.info("Aplicação adicional {} copiada para {}", artifact.coordinates(), target);
            return DeployResult.success(artifact.version(), Duration.between(start, Instant.now()),
                    RuntimeState.STOPPED, RuntimeState.STOPPED).forArtifact(id);
        } catch (IOException e) {
            log.error("Falha ao instalar {} em {}", artifact.coordinates(), target, e);
            restoreExtraBackup(id, target);
            deleteQuietly(staging);
            return DeployResult.failure(artifact.version(), Duration.between(start, Instant.now()),
                    RuntimeState.STOPPED, RuntimeState.STOPPED,
                    "Falha ao copiar artefato (" + e.getClass().getSimpleName() + "): " + e.getMessage()).forArtifact(id);
        }
    }

    /** A troca falhou depois de mover o WAR atual para o backup: devolve a versão anterior ao lugar. */
    private void restoreExtraBackup(String id, Path target) {
        Path backup = target.resolveSibling(warName(id) + ".backup");
        if (Files.exists(target) || !Files.exists(backup)) return;
        try {
            Files.move(backup, target);
            log.info("Versão anterior de {} restaurada", id);
        } catch (IOException e) {
            log.warn("Não foi possível restaurar a versão anterior de {}: {}", id, e.getMessage());
        }
    }

    @Override
    public boolean waitForExtraReady(String artifactId, Instant deployedAt, int timeoutSeconds) {
        return waitForDeploymentReady(warName(artifactId), deployedAt, timeoutSeconds);
    }

    /**
     * Deployment OK no WildFly e, havendo {@code healthPath}, resposta HTTP 2xx, 3xx, 401 ou 403
     * (página de login ou recurso protegido também indicam a aplicação no ar).
     */
    @Override
    public HealthStatus healthCheckExtra(InstalledExtra extra) {
        String war = warName(extra.artifactId());
        String status = queryDeploymentStatus(war).status();
        if (status == null) {
            // Com o WildFly parado ou em boot o deployment também "não existe": diz o motivo real
            // (o painel consulta durante stop/start e mostrava "não encontrado" para todas as adicionais)
            String serverDown = describeServerNotRunning();
            if (serverDown != null) return HealthStatus.pending(serverDown);
        }
        if (!"OK".equals(status)) {
            return HealthStatus.unhealthy("Deployment " + war + ": "
                    + (status != null ? status : "não encontrado no WildFly") + readFailedMarker(war));
        }
        if (extra.healthPath() == null || extra.healthPath().isBlank()) return HealthStatus.ok();
        try {
            // Mesmo host e porta do WAR principal: só o caminho muda
            URI uri = URI.create(healthCheckUrl).resolve(extra.healthPath());
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(healthCheckTimeoutSeconds))
                    .build();
            HttpRequest request = HttpRequest.newBuilder().uri(uri)
                    .timeout(Duration.ofSeconds(healthCheckTimeoutSeconds)).GET().build();
            int code = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            boolean up = (code >= 200 && code < 400) || code == 401 || code == 403;
            return up ? HealthStatus.ok() : HealthStatus.unhealthy("HTTP " + code + " em " + extra.healthPath());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return HealthStatus.unhealthy("Health check interrompido");
        } catch (Exception e) {
            return HealthStatus.unhealthy("Health check falhou: " + e.getMessage());
        }
    }

    @Override
    public HealthStatus healthCheckExtraWithRetry(InstalledExtra extra) {
        HealthStatus last = HealthStatus.unhealthy("nenhuma tentativa realizada");
        for (int attempt = 1; attempt <= healthCheckRetries; attempt++) {
            last = healthCheckExtra(extra);
            if (last.healthy()) return last;
            log.warn("Health check de {} tentativa {}/{} falhou: {}",
                    extra.artifactId(), attempt, healthCheckRetries, last.details());
            if (attempt < healthCheckRetries) {
                try {
                    Thread.sleep(healthRetryIntervalMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return last;
                }
            }
        }
        return last;
    }

    /** Descrição de WildFly fora do ar ou ainda subindo; {@code null} quando o servidor está {@code running}. */
    private String describeServerNotRunning() {
        try {
            String serverState = queryManagementApi("server-state");
            if ("running".equals(serverState)) return null;
            return "aguardando WildFly (" + (serverState.isBlank() ? "estado desconhecido" : serverState) + ")";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Health check interrompido";
        } catch (Exception e) {
            return "aguardando WildFly (parado ou iniciando)";
        }
    }

    /** Início do {@code <war>.failed} gravado pelo scanner, para a causa chegar ao painel e ao central. */
    private String readFailedMarker(String war) {
        Path failed = Path.of(deployPath, war + ".failed");
        try {
            if (!Files.exists(failed)) return "";
            String text = Files.readString(failed).trim().replaceAll("\\s+", " ");
            return " — " + (text.length() > 300 ? text.substring(0, 300) + "..." : text);
        } catch (IOException e) {
            return "";
        }
    }

    private static String warName(String artifactId) {
        return artifactId + ".war";
    }

    private Path extraMarker(String artifactId) {
        return Path.of(deployPath, EXTRA_MARKER_PREFIX + artifactId + EXTRA_MARKER_SUFFIX);
    }

    // Sem extensão .war: o scanner ignora
    private Path stagingPath(String artifactId) {
        return Path.of(deployPath, "." + artifactId + ".staging");
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.debug("Não foi possível remover {}: {}", file, e.getMessage());
        }
    }

    // ── Métodos privados ──────────────────────────────────────────────────────

    /**
     * Envia o comando de shutdown via management API HTTP (POST /management).
     * Não depende do jboss-cli.sh, que não está presente no WildFly slim provisionado.
     */
    private void shutdownViaManagementApi() throws IOException, InterruptedException {
        String url = "http://localhost:" + managementPort + "/management";
        String body = "{\"operation\":\"shutdown\",\"address\":[]}";

        Optional<String> user = readWildflyEnvVar("WILDFLY_MGMT_USER");
        Optional<String> pass = readWildflyEnvVar("WILDFLY_MGMT_PASSWORD");

        HttpRequest challenge = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<Void> r1 = newManagementClient().send(challenge, HttpResponse.BodyHandlers.discarding());

        if (r1.statusCode() == 200) {
            log.info("Comando de shutdown enviado via management API");
            return;
        }
        if (r1.statusCode() != 401 || user.isEmpty() || pass.isEmpty()) {
            throw new IOException("Shutdown via management API falhou: HTTP " + r1.statusCode()
                    + (user.isEmpty() || pass.isEmpty() ? " (credenciais não configuradas)" : ""));
        }

        String wwwAuth = r1.headers().firstValue("WWW-Authenticate").orElse("");
        String authHeader = buildDigestHeader("POST", url, wwwAuth, user.get(), pass.get());

        HttpRequest authenticated = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .header("Authorization", authHeader)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<Void> r2 = newManagementClient().send(authenticated, HttpResponse.BodyHandlers.discarding());
        if (r2.statusCode() != 200) {
            throw new IOException("Shutdown via management API falhou após autenticação Digest: HTTP " + r2.statusCode()
                    + " — verifique WILDFLY_MGMT_USER e WILDFLY_MGMT_PASSWORD");
        }
        log.info("Comando de shutdown enviado via management API (com autenticação)");
    }

    boolean isLinux() {
        return System.getProperty("os.name").toLowerCase().contains("linux");
    }

    /**
     * Localiza o PID do processo WildFly desta instalação específica.
     * Filtra por processos cujo commandLine contém o caminho completo até
     * {@code {wildflyHome}/jboss-modules.jar}, evitando afetar outros processos Java
     * ou instâncias WildFly em diretórios com prefixo parecido.
     */
    OptionalLong findWildflyPid() {
        String jarPath = jbossModulesJarPath();
        boolean ignoreCase = !isLinux();
        return ProcessHandle.allProcesses()
                .filter(p -> p.info().commandLine()
                        .map(cmd -> matchesWildflyCommandLine(cmd, jarPath, ignoreCase))
                        .orElse(false))
                .mapToLong(ProcessHandle::pid)
                .findFirst();
    }

    protected boolean isProcessAlive() {
        if (findWildflyPid().isPresent()) return true;
        return findWildflyPidOnWindows().isPresent();
    }

    private boolean isManagementPortOpen() {
        try (var socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress("localhost", managementPort), 2000);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private HttpClient newManagementClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    /**
     * Executa um GET na management API com Digest Auth.
     *
     * O WildFly associa o nonce à conexão TCP que gerou o 401, portanto o request
     * autenticado deve usar uma conexão nova — por isso criamos um HttpClient por chamada.
     *
     * Retorna null se 404 (recurso não existe).
     * Retorna "running" se 401 sem credenciais configuradas (servidor vivo mas sem auth).
     */
    private String managementGet(String url) throws IOException, InterruptedException {
        Optional<String> user = readWildflyEnvVar("WILDFLY_MGMT_USER");
        Optional<String> pass = readWildflyEnvVar("WILDFLY_MGMT_PASSWORD");

        HttpRequest challenge = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(3))
                .GET()
                .build();
        HttpResponse<String> r1 = newManagementClient().send(challenge, HttpResponse.BodyHandlers.ofString());

        if (r1.statusCode() == 200) return r1.body().replaceAll("\"", "").trim();
        if (r1.statusCode() == 404) return null;
        if (r1.statusCode() != 401) return null;
        if (user.isEmpty() || pass.isEmpty()) return "running"; // servidor vivo, sem credenciais

        String wwwAuth = r1.headers().firstValue("WWW-Authenticate").orElse("");
        String authHeader = buildDigestHeader("GET", url, wwwAuth, user.get(), pass.get());

        HttpRequest authenticated = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(3))
                .header("Authorization", authHeader)
                .GET()
                .build();
        HttpResponse<String> r2 = newManagementClient().send(authenticated, HttpResponse.BodyHandlers.ofString());

        if (r2.statusCode() == 200) return r2.body().replaceAll("\"", "").trim();
        if (r2.statusCode() == 404) return null;
        return null;
    }

    /**
     * Monta o header Authorization: Digest a partir do WWW-Authenticate do challenge.
     * Suporta qop=auth (usado pelo WildFly). Algoritmo: MD5.
     */
    private String buildDigestHeader(String method, String url, String wwwAuth,
                                     String user, String pass) {
        String realm  = extractDigestParam(wwwAuth, "realm");
        String nonce  = extractDigestParam(wwwAuth, "nonce");
        String opaque = extractDigestParam(wwwAuth, "opaque");
        String qop    = extractDigestParam(wwwAuth, "qop");

        String uri = URI.create(url).getRawPath();
        String query = URI.create(url).getRawQuery();
        if (query != null) uri = uri + "?" + query;

        String cnonce = Long.toHexString(new SecureRandom().nextLong());
        String nc = "00000001";

        String ha1 = md5(user + ":" + realm + ":" + pass);
        String ha2 = md5(method + ":" + uri);
        String response = "auth".equals(qop)
                ? md5(ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":auth:" + ha2)
                : md5(ha1 + ":" + nonce + ":" + ha2);

        StringBuilder sb = new StringBuilder("Digest ")
                .append("username=\"").append(user).append("\", ")
                .append("realm=\"").append(realm).append("\", ")
                .append("nonce=\"").append(nonce).append("\", ")
                .append("uri=\"").append(uri).append("\", ")
                .append("response=\"").append(response).append("\"");
        if ("auth".equals(qop)) {
            sb.append(", qop=auth")
              .append(", nc=").append(nc)
              .append(", cnonce=\"").append(cnonce).append("\"");
        }
        if (opaque != null && !opaque.isBlank()) {
            sb.append(", opaque=\"").append(opaque).append("\"");
        }
        return sb.toString();
    }

    private static String extractDigestParam(String header, String param) {
        String search = param + "=";
        int idx = header.indexOf(search);
        if (idx < 0) return "";
        int start = idx + search.length();
        if (start < header.length() && header.charAt(start) == '"') {
            int end = header.indexOf('"', start + 1);
            return end > start ? header.substring(start + 1, end) : "";
        }
        int end = header.indexOf(',', start);
        return end > start ? header.substring(start, end).trim() : header.substring(start).trim();
    }

    private static String md5(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(input.getBytes());
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("MD5 não disponível", e);
        }
    }

    private String queryManagementApi(String attribute) throws IOException, InterruptedException {
        String url = "http://localhost:" + managementPort
                + "/management?operation=attribute&name=" + attribute;
        String result = managementGet(url);
        // null aqui significa 404 — improvável para server-state, trata como HUNG
        return result != null ? result : "";
    }

    private record DeploymentScanResult(String status, long enabledTime) {
        static DeploymentScanResult notReady() { return new DeploymentScanResult(null, -1); }
    }

    private DeploymentScanResult queryDeploymentStatus(String deployment) {
        try {
            String base = "http://localhost:" + managementPort
                    + "/management/deployment/" + deployment;
            String statusVal = managementGet(base + "?operation=attribute&name=status");
            if (statusVal == null) return DeploymentScanResult.notReady();
            String enabledTimeStr = managementGet(base + "?operation=attribute&name=enabled-time");
            long enabledTime = enabledTimeStr != null && !enabledTimeStr.isBlank()
                    ? Long.parseLong(enabledTimeStr) : -1;
            return new DeploymentScanResult(statusVal, enabledTime);
        } catch (Exception e) {
            log.debug("queryDeploymentStatus falhou: {}", e.getMessage());
            return DeploymentScanResult.notReady();
        }
    }

    /**
     * Loga o motivo do deployment ter falhado, lido do marcador {artifactName}.failed que o
     * deployment scanner escreve. Sem isso o PARTIAL não diz nada sobre a causa.
     */
    private void logDeploymentFailure() {
        Path failed = Path.of(deployPath, artifactName + ".failed");
        try {
            if (Files.exists(failed)) {
                log.error("Deployment {} falhou — conteúdo de {}:\n{}",
                        artifactName, failed.getFileName(), Files.readString(failed).trim());
            }
        } catch (IOException e) {
            log.debug("Não foi possível ler {}: {}", failed, e.getMessage());
        }
        warnAboutForeignDeployments();
    }

    /**
     * Avisa sobre outros artefatos no diretório de deployments além do gerenciado pelo agente.
     * Cenário real: instalação anterior feita à mão deixou wnfe-war-<versão>.war; o scanner sobe
     * os dois e o segundo falha com DuplicateServiceException na persistence unit — o WAR do
     * agente fica sempre FAILED e o estado, PARTIAL.
     */
    private void warnAboutForeignDeployments() {
        var managed = getInstalledExtras().stream().map(e -> warName(e.artifactId()))
                .collect(java.util.stream.Collectors.toSet());
        try (var entries = Files.list(Path.of(deployPath))) {
            var foreign = entries
                    .map(f -> f.getFileName().toString())
                    .filter(n -> {
                        String lower = n.toLowerCase();
                        return (lower.endsWith(".war") || lower.endsWith(".ear") || lower.endsWith(".jar"))
                                && !n.equals(artifactName)
                                && !managed.contains(n)
                                && !n.startsWith(artifactName + ".backup-");
                    })
                    .sorted()
                    .toList();
            if (!foreign.isEmpty()) {
                log.error("Outros artefatos presentes em {}: {} — o deployment scanner sobe todos, "
                                + "e um segundo deploy da mesma aplicação falha com DuplicateServiceException. "
                                + "Remova-os (junto com os marcadores .deployed/.failed) e reinicie o WildFly.",
                        deployPath, String.join(", ", foreign));
            }
        } catch (IOException e) {
            log.debug("Não foi possível listar {}: {}", deployPath, e.getMessage());
        }
    }

    private boolean hasFailedDeployment() {
        // Só o WAR principal: uma aplicação adicional com falha não pode tornar o runtime PARTIAL
        // (o ciclo seguinte faria forceKill e derrubaria o wnfe).
        DeploymentScanResult scan = queryDeploymentStatus(artifactName);
        // STOPPED indica deployment desabilitado — tratamos como falha para ir para PARTIAL
        return "FAILED".equals(scan.status()) || "STOPPED".equals(scan.status());
    }

    private RuntimeState detectStateWithoutNegativeCache() {
        bypassNegativePidCache.set(Boolean.TRUE);
        try {
            return detectState();
        } finally {
            bypassNegativePidCache.remove();
        }
    }

    private boolean waitForState(RuntimeState expected, int timeoutSeconds) {
        long startMs = System.currentTimeMillis();
        long deadline = startMs + (timeoutSeconds * 1000L);
        long spawnGraceDeadline = startMs + startSpawnGraceMs;
        long partialExitAllowedAt = startMs + partialGraceMs;
        RuntimeState last = null;
        boolean sawProcessAlive = false;
        int consecutiveUnseenStoppedProbes = 0;

        while (System.currentTimeMillis() < deadline) {
            // Durante transições ativas (start/stop/forceKill), nunca usa cache negativo de PID do Windows:
            // caso contrário, um probe em t=0 antes do java.exe subir congelaria STOPPED por 10s e abortaria start().
            RuntimeState current = detectStateWithoutNegativeCache();
            if (current != last) {
                log.debug("waitForState: estado={} aguardando={}", current, expected);
                last = current;
            }
            if (current == expected) return true;

            if (expected == RuntimeState.RUNNING) {
                if (current != RuntimeState.STOPPED && current != RuntimeState.UNKNOWN) {
                    sawProcessAlive = true;
                    consecutiveUnseenStoppedProbes = 0;
                }
                if (current == RuntimeState.PARTIAL && System.currentTimeMillis() > partialExitAllowedAt) {
                    log.warn("waitForState: estado terminal PARTIAL detectado enquanto aguardava RUNNING — abortando");
                    return false;
                }
                if (current == RuntimeState.STOPPED) {
                    if (sawProcessAlive) {
                        log.warn("waitForState: processo WildFly encerrou prematuramente (STOPPED após já ter iniciado) — abortando");
                        return false;
                    }
                    consecutiveUnseenStoppedProbes++;
                    if (System.currentTimeMillis() > spawnGraceDeadline
                            && consecutiveUnseenStoppedProbes >= MIN_STOPPED_PROBES_BEFORE_EARLY_EXIT) {
                        log.warn("waitForState: processo WildFly não apareceu após {}s ({} sondagens reais) — abortando",
                                (System.currentTimeMillis() - startMs) / 1000L, consecutiveUnseenStoppedProbes);
                        return false;
                    }
                }
            }
            try {
                Thread.sleep(statePollIntervalMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        log.warn("waitForState: timeout após {}s aguardando {} — estado atual: {}", timeoutSeconds, expected, last);
        return false;
    }

    // Monta string de exports shell a partir do {wildfly.home}/.env para uso no comando nohup.
    // Cada linha vira: export KEY='VALUE' (aspas simples escapam qualquer caractere especial).
    private String buildEnvExports() {
        Path envFile = Path.of(wildflyHome, ".env");
        if (!Files.exists(envFile)) return "";
        try {
            StringBuilder sb = new StringBuilder();
            for (String line : Files.readAllLines(envFile)) {
                if (line.startsWith("#") || line.isBlank()) continue;
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String key = line.substring(0, eq).trim();
                String val = line.substring(eq + 1).trim().replace("'", "'\\''");
                sb.append("export ").append(key).append("='").append(val).append("'; ");
            }
            return sb.toString();
        } catch (IOException e) {
            log.warn("Não foi possível ler {} para exports: {}", envFile, e.getMessage());
            return "";
        }
    }

    // Carrega o {wildfly.home}/.env no mapa de ambiente do ProcessBuilder (Windows).
    private void loadWildflyEnvInto(java.util.Map<String, String> env) {
        Path envFile = Path.of(wildflyHome, ".env");
        if (!Files.exists(envFile)) return;
        try {
            for (String line : Files.readAllLines(envFile)) {
                if (line.startsWith("#") || line.isBlank()) continue;
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String key = line.substring(0, eq).trim();
                String val = normalizeWildflyEnvValue(key, line.substring(eq + 1).trim());
                env.put(key, val);
            }
        } catch (IOException e) {
            log.warn("Não foi possível carregar {} no ambiente do processo: {}", envFile, e.getMessage());
        }
    }

    static String normalizeWildflyEnvValue(String key, String rawValue) {
        if (rawValue == null || rawValue.length() < 2) return rawValue;
        String upperKey = key != null ? key.toUpperCase(java.util.Locale.ROOT) : "";
        boolean isSecret = upperKey.contains("PASSWORD") || upperKey.contains("SECRET") || upperKey.contains("TOKEN");
        if (!isSecret
                && rawValue.startsWith("\"")
                && rawValue.endsWith("\"")
                && !rawValue.substring(1, rawValue.length() - 1).contains("\"")) {
            return rawValue.substring(1, rawValue.length() - 1);
        }
        return rawValue;
    }

    // Lê uma variável do {wildfly.home}/.env (formato KEY=VALUE, linhas com # ignoradas).
    private Optional<String> readWildflyEnvVar(String key) {
        Path envFile = Path.of(wildflyHome, ".env");
        if (!Files.exists(envFile)) return Optional.empty();
        try {
            for (String line : Files.readAllLines(envFile)) {
                if (line.startsWith("#") || line.isBlank()) continue;
                int eq = line.indexOf('=');
                if (eq > 0 && line.substring(0, eq).trim().equals(key)) {
                    return Optional.of(line.substring(eq + 1).trim());
                }
            }
        } catch (IOException e) {
            log.warn("Não foi possível ler {}: {}", envFile, e.getMessage());
        }
        return Optional.empty();
    }
}
