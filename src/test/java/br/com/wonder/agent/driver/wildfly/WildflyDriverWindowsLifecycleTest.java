package br.com.wonder.agent.driver.wildfly;

import br.com.wonder.agent.core.service.WinSwServiceManager.ServiceState;
import br.com.wonder.agent.model.state.RuntimeState;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Exercita os fluxos Windows do {@link WildflyDriver}:
 *   - interação entre cache negativo de PID (10s) e waitForState(RUNNING) no start()
 *   - coordenação com o SCM do Windows (STOP_PENDING e sc start código 1056 / 1060)
 *   - normalização de valores com aspas em {wildfly.home}\.env
 */
class WildflyDriverWindowsLifecycleTest {

    @TempDir Path tempDir;

    HttpServer managementServer;

    @AfterEach
    void tearDown() {
        if (managementServer != null) {
            managementServer.stop(0);
        }
    }

    @Test
    void start_windowsNativeImageComCacheNegativoAtivo_naoAbortaEnquantoJavaSobeEAguardaPorta9990() throws Exception {
        Files.writeString(tempDir.resolve("jboss-modules.jar"), "fake-jar");

        // Pré-reserva uma porta livre mantendo-a FECHADA nas primeiras sondagens (como o WildFly 36 durante o boot)
        int reservedPort;
        try (var ss = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("localhost"))) {
            reservedPort = ss.getLocalPort();
        }

        long livePid = ProcessHandle.current().pid();
        AtomicInteger cimCalls = new AtomicInteger(0);
        AtomicBoolean serverStarted = new AtomicBoolean(false);

        WildflyDriver driver = new WildflyDriver() {
            @Override
            boolean isLinux() {
                return false;
            }

            @Override
            OptionalLong findWildflyPid() {
                // Simula Native Image / serviço Windows onde ProcessHandle.info().commandLine() vem vazio
                return OptionalLong.empty();
            }

            @Override
            OptionalLong findWildflyPidViaCim() {
                int call = cimCalls.incrementAndGet();
                // Sondagem 1 (detectState passivo inicial) e sondagens 2-3 (dentro do start): java.exe ainda não subiu.
                // Na sondagem 4 (após >120ms de startSpawnGraceMs), java.exe aparece (HUNG) e abre a porta 9990 logo depois.
                if (call < 4) {
                    return OptionalLong.empty();
                }
                if (serverStarted.compareAndSet(false, true)) {
                    java.util.concurrent.CompletableFuture.runAsync(() -> {
                        try {
                            Thread.sleep(100L);
                            managementServer = HttpServer.create(new InetSocketAddress("localhost", reservedPort), 0);
                            managementServer.createContext("/management", ex -> {
                                byte[] body = "\"running\"".getBytes();
                                ex.sendResponseHeaders(200, body.length);
                                ex.getResponseBody().write(body);
                                ex.getResponseBody().close();
                            });
                            managementServer.start();
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    });
                }
                return OptionalLong.of(livePid);
            }

            @Override
            OptionalLong findWildflyPidViaWmic() {
                return OptionalLong.empty();
            }

            @Override
            void launchDirectProcess(ProcessBuilder pb, boolean waitForLauncherExit) {
                // Não executa standalone.bat real no Linux
            }
        };

        driver.wildflyHome = tempDir.toString();
        driver.managementPort = reservedPort;
        driver.deployPath = tempDir.toString();
        driver.artifactName = "wnfe.war";
        driver.startTimeoutSeconds = 5;
        driver.stopTimeoutSeconds = 2;
        driver.serviceMode = false;
        // Reduz intervalo para que o teste rode rápido mantendo startSpawnGraceMs menor que o TTL de 10s do cache negativo:
        // se waitForState usasse o cache negativo, nunca faria as sondagens 2, 3 e 4 e abortaria com STOPPED.
        driver.statePollIntervalMs = 50L;
        driver.startSpawnGraceMs = 500L;
        driver.partialGraceMs = 500L;

        // Mesmo que o painel local tenha acabado de popular o cache negativo antes/durante o boot:
        assertThat(driver.detectState()).isEqualTo(RuntimeState.STOPPED);
        int callsAfterPassiveDetect = cimCalls.get();
        // Uma segunda chamada passiva de detectState() usa o cache negativo de 10s (não reconsulta CIM)
        assertThat(driver.detectState()).isEqualTo(RuntimeState.STOPPED);
        assertThat(cimCalls.get()).isEqualTo(callsAfterPassiveDetect);

        // start() deve ignorar o cache negativo em todas as sondagens de waitForState e confirmar RUNNING
        boolean started = driver.start();

        assertThat(started).isTrue();
        assertThat(cimCalls.get()).isGreaterThanOrEqualTo(4);
    }

    @Test
    void start_windowsServiceModeComStopPendingE1056_aguardaStoppedERetentaScStartComSucesso() throws Exception {
        managementServer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        managementServer.createContext("/management", ex -> {
            byte[] body = "\"running\"".getBytes();
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.getResponseBody().close();
        });
        managementServer.start();

        AtomicInteger stateInspectCount = new AtomicInteger(0);
        AtomicInteger scStartCalls = new AtomicInteger(0);
        AtomicBoolean processRunning = new AtomicBoolean(false);
        List<List<String>> commands = new ArrayList<>();

        WildflyDriver driver = new WildflyDriver() {
            @Override
            boolean isLinux() {
                return false;
            }

            @Override
            OptionalLong findWildflyPid() {
                return processRunning.get() ? OptionalLong.of(99999L) : OptionalLong.empty();
            }

            @Override
            ServiceState queryWindowsServiceState(String svc) {
                int n = stateInspectCount.incrementAndGet();
                // Permanece em STOP_PENDING nas 2 primeiras consultas, depois vira STOPPED
                if (processRunning.get()) return ServiceState.RUNNING;
                return n <= 2 ? ServiceState.STOP_PENDING : ServiceState.STOPPED;
            }

            @Override
            CommandResult execServiceCommand(List<String> command, int timeoutSeconds) {
                commands.add(command);
                int call = scStartCalls.incrementAndGet();
                if (call == 1 && stateInspectCount.get() <= 2) {
                    return new CommandResult(1056, "ERROR_SERVICE_ALREADY_RUNNING");
                }
                processRunning.set(true);
                return new CommandResult(0, "START_PENDING");
            }
        };

        driver.wildflyHome = tempDir.toString();
        driver.managementPort = managementServer.getAddress().getPort();
        driver.deployPath = tempDir.toString();
        driver.artifactName = "wnfe.war";
        driver.startTimeoutSeconds = 5;
        driver.serviceMode = true;
        driver.serviceName = "WildFly";
        driver.statePollIntervalMs = 40L;

        assertThat(driver.start()).isTrue();
        assertThat(commands).contains(List.of("sc.exe", "start", "WildFly"));
        assertThat(stateInspectCount.get()).isGreaterThanOrEqualTo(3);
    }

    @Test
    void start_windowsServiceModeQuandoScStartRetornaErro1060_falhaImediatamente() {
        WildflyDriver driver = new WildflyDriver() {
            @Override
            boolean isLinux() {
                return false;
            }

            @Override
            ServiceState queryWindowsServiceState(String svc) {
                return ServiceState.NOT_INSTALLED;
            }

            @Override
            CommandResult execServiceCommand(List<String> command, int timeoutSeconds) {
                return new CommandResult(1060, "O servico especificado nao existe");
            }
        };

        driver.wildflyHome = tempDir.toString();
        driver.managementPort = 9990;
        driver.deployPath = tempDir.toString();
        driver.artifactName = "wnfe.war";
        driver.startTimeoutSeconds = 10;
        driver.serviceMode = true;
        driver.serviceName = "WildFly";

        long t0 = System.currentTimeMillis();
        assertThat(driver.start()).isFalse();
        assertThat(System.currentTimeMillis() - t0).isLessThan(1500L);
    }

    @Test
    void stop_windowsServiceMode_aguardaScmSairDeStopPendingAposTerminoDoJava() {
        AtomicInteger scmQueries = new AtomicInteger(0);

        WildflyDriver driver = new WildflyDriver() {
            @Override
            boolean isLinux() {
                return false;
            }

            @Override
            OptionalLong findWildflyPid() {
                // java.exe já morreu, mas o wrapper WinSW ainda está finalizando no SCM
                return OptionalLong.empty();
            }

            @Override
            OptionalLong findWildflyPidViaCim() {
                return OptionalLong.empty();
            }

            @Override
            OptionalLong findWildflyPidViaWmic() {
                return OptionalLong.empty();
            }

            @Override
            CommandResult execServiceCommand(List<String> command, int timeoutSeconds) {
                return new CommandResult(0, "STOP_PENDING");
            }

            @Override
            ServiceState queryWindowsServiceState(String svc) {
                int n = scmQueries.incrementAndGet();
                return n < 3 ? ServiceState.STOP_PENDING : ServiceState.STOPPED;
            }
        };

        driver.wildflyHome = tempDir.toString();
        driver.managementPort = 65500;
        driver.deployPath = tempDir.toString();
        driver.artifactName = "wnfe.war";
        driver.stopTimeoutSeconds = 5;
        driver.serviceMode = true;
        driver.serviceName = "WildFly";
        driver.statePollIntervalMs = 40L;

        assertThat(driver.stop()).isTrue();
        assertThat(scmQueries.get()).isGreaterThanOrEqualTo(3);
    }

    private HttpServer startManagementStub() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/management", ex -> {
            byte[] body = "\"running\"".getBytes();
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.getResponseBody().close();
        });
        server.start();
        return server;
    }

    @Test
    void stop_windowsServiceMode_usaShutdownViaManagementApiSemScStop() throws Exception {
        managementServer = startManagementStub();
        AtomicBoolean javaAlive = new AtomicBoolean(true);
        AtomicInteger shutdownCalls = new AtomicInteger();
        List<List<String>> commands = new ArrayList<>();

        WildflyDriver driver = new WildflyDriver() {
            @Override boolean isLinux() { return false; }
            @Override OptionalLong findWildflyPid() {
                return javaAlive.get() ? OptionalLong.of(ProcessHandle.current().pid()) : OptionalLong.empty();
            }
            @Override OptionalLong findWildflyPidViaCim() { return OptionalLong.empty(); }
            @Override OptionalLong findWildflyPidViaWmic() { return OptionalLong.empty(); }
            @Override void requestManagementShutdown() {
                shutdownCalls.incrementAndGet();
                javaAlive.set(false);
                managementServer.stop(0);
            }
            @Override CommandResult execServiceCommand(List<String> command, int timeoutSeconds) {
                commands.add(command);
                return new CommandResult(0, "");
            }
            @Override ServiceState queryWindowsServiceState(String svc) {
                return javaAlive.get() ? ServiceState.RUNNING : ServiceState.STOPPED;
            }
        };
        driver.wildflyHome = tempDir.toString();
        driver.managementPort = managementServer.getAddress().getPort();
        driver.deployPath = tempDir.toString();
        driver.artifactName = "wnfe.war";
        driver.stopTimeoutSeconds = 5;
        driver.serviceMode = true;
        driver.serviceName = "WildFly";
        driver.statePollIntervalMs = 40L;

        assertThat(driver.stop()).isTrue();
        assertThat(shutdownCalls.get()).isEqualTo(1);
        assertThat(commands).doesNotContain(List.of("sc.exe", "stop", "WildFly"));
    }

    @Test
    void stop_windowsServiceMode_shutdownViaApiFalha_usaScStop() throws Exception {
        managementServer = startManagementStub();
        AtomicBoolean javaAlive = new AtomicBoolean(true);
        List<List<String>> commands = new ArrayList<>();

        WildflyDriver driver = new WildflyDriver() {
            @Override boolean isLinux() { return false; }
            @Override OptionalLong findWildflyPid() {
                return javaAlive.get() ? OptionalLong.of(ProcessHandle.current().pid()) : OptionalLong.empty();
            }
            @Override OptionalLong findWildflyPidViaCim() { return OptionalLong.empty(); }
            @Override OptionalLong findWildflyPidViaWmic() { return OptionalLong.empty(); }
            @Override void requestManagementShutdown() throws java.io.IOException {
                throw new java.io.IOException("HTTP 401");
            }
            @Override CommandResult execServiceCommand(List<String> command, int timeoutSeconds) {
                commands.add(command);
                if (command.equals(List.of("sc.exe", "stop", "WildFly"))) javaAlive.set(false);
                return new CommandResult(0, "");
            }
            @Override ServiceState queryWindowsServiceState(String svc) {
                return javaAlive.get() ? ServiceState.RUNNING : ServiceState.STOPPED;
            }
        };
        driver.wildflyHome = tempDir.toString();
        driver.managementPort = managementServer.getAddress().getPort();
        driver.deployPath = tempDir.toString();
        driver.artifactName = "wnfe.war";
        driver.stopTimeoutSeconds = 5;
        driver.serviceMode = true;
        driver.serviceName = "WildFly";
        driver.statePollIntervalMs = 40L;

        assertThat(driver.stop()).isTrue();
        assertThat(commands).contains(List.of("sc.exe", "stop", "WildFly"));
    }

    @Test
    void start_windowsServiceMode_servicoParadoComWildflyOrfao_encerraOrfaoAntesDoScStart() throws Exception {
        managementServer = startManagementStub();
        AtomicBoolean orphanAlive = new AtomicBoolean(true);
        AtomicBoolean serviceRunning = new AtomicBoolean(false);
        List<String> events = new ArrayList<>();

        WildflyDriver driver = new WildflyDriver() {
            @Override boolean isLinux() { return false; }
            @Override OptionalLong findWildflyPid() {
                return orphanAlive.get() || serviceRunning.get()
                        ? OptionalLong.of(ProcessHandle.current().pid()) : OptionalLong.empty();
            }
            @Override OptionalLong findWildflyPidViaCim() { return OptionalLong.empty(); }
            @Override OptionalLong findWildflyPidViaWmic() { return OptionalLong.empty(); }
            @Override void requestManagementShutdown() {
                events.add("shutdown");
                orphanAlive.set(false);
            }
            @Override CommandResult execServiceCommand(List<String> command, int timeoutSeconds) {
                events.add(String.join(" ", command));
                serviceRunning.set(true);
                return new CommandResult(0, "START_PENDING");
            }
            @Override ServiceState queryWindowsServiceState(String svc) {
                return serviceRunning.get() ? ServiceState.RUNNING : ServiceState.STOPPED;
            }
        };
        driver.wildflyHome = tempDir.toString();
        driver.managementPort = managementServer.getAddress().getPort();
        driver.deployPath = tempDir.toString();
        driver.artifactName = "wnfe.war";
        driver.startTimeoutSeconds = 5;
        driver.stopTimeoutSeconds = 5;
        driver.serviceMode = true;
        driver.serviceName = "WildFly";
        driver.statePollIntervalMs = 40L;

        assertThat(driver.start()).isTrue();
        assertThat(events).containsExactly("shutdown", "sc.exe start WildFly");
    }

    @Test
    void start_windowsServiceMode_orfaoQueNaoMorre_naoChamaScStart() {
        List<List<String>> commands = new ArrayList<>();

        WildflyDriver driver = new WildflyDriver() {
            @Override boolean isLinux() { return false; }
            @Override OptionalLong findWildflyPid() { return OptionalLong.of(ProcessHandle.current().pid()); }
            @Override OptionalLong findWildflyPidViaCim() { return OptionalLong.empty(); }
            @Override OptionalLong findWildflyPidViaWmic() { return OptionalLong.empty(); }
            @Override public boolean forceKill() { return false; }
            @Override CommandResult execServiceCommand(List<String> command, int timeoutSeconds) {
                commands.add(command);
                return new CommandResult(0, "");
            }
            @Override ServiceState queryWindowsServiceState(String svc) { return ServiceState.STOPPED; }
        };
        driver.wildflyHome = tempDir.toString();
        driver.managementPort = 65500;
        driver.deployPath = tempDir.toString();
        driver.artifactName = "wnfe.war";
        driver.startTimeoutSeconds = 5;
        driver.serviceMode = true;
        driver.serviceName = "WildFly";
        driver.statePollIntervalMs = 40L;

        assertThat(driver.start()).isFalse();
        assertThat(commands).isEmpty();
    }

    @Test
    void normalizeWildflyEnvValue_removeAspasExternasDeOpcoesMasPreservaSenhasComAspas() {
        assertThat(WildflyDriver.normalizeWildflyEnvValue("JAVA_OPTS", "\"-Xms1g -Xmx2g\""))
                .isEqualTo("-Xms1g -Xmx2g");
        assertThat(WildflyDriver.normalizeWildflyEnvValue("DB_PASSWORD", "ab\"c&whoami"))
                .isEqualTo("ab\"c&whoami");
        assertThat(WildflyDriver.normalizeWildflyEnvValue("DB_PASSWORD", "\"senhaComAspasExternas\""))
                .isEqualTo("\"senhaComAspasExternas\"");
    }
}
