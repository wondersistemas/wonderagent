package br.com.wonder.agent.core.ui;

import br.com.wonder.agent.core.config.AgentConfigInitializer;
import br.com.wonder.agent.core.db.DatabaseConfigService;
import br.com.wonder.agent.core.db.DatabaseVersionReader;
import br.com.wonder.agent.core.db.DbProbe;
import br.com.wonder.agent.core.identity.EnrollmentService;
import br.com.wonder.agent.core.offline.BundleImporter;
import br.com.wonder.agent.core.offline.OfflineStore;
import br.com.wonder.agent.core.poll.AgentOrchestrator;
import br.com.wonder.agent.core.provision.JdkProvisioner;
import br.com.wonder.agent.core.provision.WildflyProvisioner;
import br.com.wonder.agent.core.service.WinSwServiceManager;
import br.com.wonder.agent.model.deploy.HealthStatus;
import br.com.wonder.agent.model.driver.RuntimeDriver;
import br.com.wonder.agent.model.state.RuntimeState;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import br.com.wonder.agent.core.identity.AgentIdentity;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Painel Web local embutido (zero dependências extras — usa jdk.httpserver).
 * Escuta exclusivamente em 127.0.0.1 e exige autenticação via token persistido em
 * {@code {agent.home}/.ui-token} com ACL restrita a SYSTEM e Administradores, impedindo
 * acesso por usuários locais sem privilégio em servidores multiusuário (RDP/Terminal Server).
 */
@Slf4j
@ApplicationScoped
public class LocalWebUiServer {

    public static final String AUTH_HEADER = "X-Wonder-Token";
    public static final String UI_TOKEN_FILE_NAME = ".ui-token";
    private static final Pattern VALID_TOKEN_PATTERN = Pattern.compile("^[0-9a-fA-F]{32,128}$");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final int MAX_ACTIVITY_LINES = 80;
    private static final long STATUS_CACHE_TTL_MS = 5_000L;
    private static final long INITIAL_STATUS_WAIT_MS = 2_000L;
    private static final int TAIL_CHUNK_SIZE = 8192;
    private static final int MAX_TAIL_BYTES = 2 * 1024 * 1024; // limite de 2 MB lidos do fim do arquivo

    private record StatusSnapshot(Map<String, Object> payload, long fetchedAtMs) {}

    @Inject AgentOrchestrator orchestrator;
    @Inject RuntimeDriver driver;
    @Inject WildflyProvisioner wildflyProvisioner;
    @Inject JdkProvisioner jdkProvisioner;
    @Inject DatabaseVersionReader databaseVersionReader;
    @Inject AgentConfigInitializer configInitializer;
    @Inject DatabaseConfigService databaseConfigService;
    @Inject EnrollmentService enrollmentService;
    @Inject BundleImporter bundleImporter;
    @Inject OfflineStore offlineStore;

    @ConfigProperty(name = "download.temp-dir", defaultValue = "wonderagent-data/downloads")
    String downloadTempDir;

    @ConfigProperty(name = "agent.mode", defaultValue = "online")
    String agentMode;

    @ConfigProperty(name = "agent.client-id", defaultValue = "CONFIGURE-ME")
    String clientId;

    /** clientId atualizado após cadastro automático; {@link #clientId} é o fallback (testes). */
    @Inject br.com.wonder.agent.core.identity.AgentIdentity identity;

    @ConfigProperty(name = "agent.version", defaultValue = "1.0.0-SNAPSHOT")
    String agentVersion;

    @ConfigProperty(name = "agent.central-url", defaultValue = "https://deploy.wonder.com.br")
    String centralUrl;

    @ConfigProperty(name = "agent.poll-interval", defaultValue = "PT300S")
    String pollInterval;

    @ConfigProperty(name = "agent.home", defaultValue = "wonderagent-data")
    String agentHome;

    @ConfigProperty(name = "driver.wildfly.home", defaultValue = "wonderagent-data/wildfly")
    String wildflyHome;

    @ConfigProperty(name = "driver.wildfly.service-mode", defaultValue = "false")
    boolean serviceMode;

    @ConfigProperty(name = "agent.ui.enabled", defaultValue = "true")
    boolean uiEnabled;

    @ConfigProperty(name = "agent.ui.port", defaultValue = "9898")
    int configuredPort;

    private volatile HttpServer server;
    private volatile ExecutorService httpExecutor;
    private volatile ExecutorService actionExecutor;
    private volatile ExecutorService statusExecutor;
    private volatile int activePort = -1;
    private volatile String uiAuthToken;

    private volatile StatusSnapshot cachedStatus;
    private final Object statusLock = new Object();
    private CompletableFuture<StatusSnapshot> inFlightStatus;

    private final AtomicBoolean actionBusy = new AtomicBoolean(false);
    private volatile String currentAction = null;
    private final Deque<String> activityLog = new ArrayDeque<>();

    /**
     * Inicia o painel se agent.ui.enabled=true. Falhas de bind não impedem o serviço de rodar.
     */
    public boolean startIfEnabled() {
        if (!uiEnabled) {
            log.debug("Painel web local desabilitado (agent.ui.enabled=false)");
            return false;
        }
        return start(configuredPort);
    }

    /**
     * Inicia o servidor HTTP exclusivamente em 127.0.0.1 na porta informada (0 = porta aleatória).
     */
    public synchronized boolean start(int port) {
        if (server != null) return true;
        try {
            this.uiAuthToken = loadOrCreateProtectedToken();
            this.cachedStatus = null;

            InetSocketAddress addr = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port);
            HttpServer http = HttpServer.create(addr, 16);
            httpExecutor = Executors.newFixedThreadPool(4, daemonThreads("wonderagent-ui-http"));
            actionExecutor = Executors.newSingleThreadExecutor(daemonThreads("wonderagent-ui-action"));
            statusExecutor = Executors.newSingleThreadExecutor(daemonThreads("wonderagent-ui-status"));
            http.setExecutor(httpExecutor);

            http.createContext("/", this::handleIndex);
            http.createContext("/api/status", this::handleStatus);
            http.createContext("/api/logs", this::handleLogs);
            http.createContext("/api/activity", this::handleActivity);
            http.createContext("/api/actions/poll", ex -> handleAction(ex, "Verificar atualização",
                    () -> orchestrator == null ? ActionOutcome.OK
                            : switch (orchestrator.pollNowWithOutcome(this::appendActivity)) {
                                case SUCCESS -> ActionOutcome.OK;
                                case FAILURE -> ActionOutcome.FAILED;
                                case BUSY -> ActionOutcome.BUSY;
                            }));
            http.createContext("/api/actions/provision", ex -> handleAction(ex, "Provisionar WildFly",
                    () -> runUnderOrchestratorLock(() -> {
                        try {
                            // JDK é pré-requisito: se falhar, o WildFly não é provisionado
                            if (jdkProvisioner != null && jdkProvisioner.ensureLatestVersion(this::appendActivity)) {
                                appendActivity("JAVA_HOME do WildFly atualizado — o novo JDK vale a partir do próximo start.");
                            }
                            boolean changed = wildflyProvisioner.ensureLatestVersion(this::appendActivity);
                            if (!changed) appendActivity("WildFly já está na versão mais recente.");
                            return true;
                        } catch (WildflyProvisioner.ProvisioningException e) {
                            appendActivity("ERRO no provisionamento: " + e.getMessage());
                            return false;
                        }
                    })));
            http.createContext("/api/actions/start", ex -> handleAction(ex, "Iniciar WildFly",
                    () -> runUnderOrchestratorLock(() -> {
                        appendActivity("Iniciando WildFly...");
                        boolean ok = driver.start();
                        appendActivity(ok ? "WildFly iniciado com sucesso."
                                : "ERRO: WildFly não atingiu RUNNING — veja o agent.log e os logs do serviço WildFly.");
                        return ok;
                    })));
            http.createContext("/api/actions/stop", ex -> handleAction(ex, "Parar WildFly",
                    () -> runUnderOrchestratorLock(() -> {
                        appendActivity("Parando WildFly...");
                        if (driver.stop()) {
                            appendActivity("WildFly parado com sucesso.");
                            return true;
                        }
                        appendActivity("stop() expirou — tentando forceKill...");
                        boolean killed = driver.forceKill();
                        appendActivity(killed ? "WildFly encerrado forçadamente." : "AVISO: WildFly pode ainda estar rodando.");
                        return killed;
                    })));

            http.createContext("/api/bundle/import", this::handleBundleImport);
            http.createContext("/api/offline/report", this::handleOfflineReport);
            http.createContext("/api/db", this::handleDbInfo);
            http.createContext("/api/db/test", this::handleDbTest);
            http.createContext("/api/db/save", this::handleDbSave);

            http.start();
            this.server = http;
            this.activePort = http.getAddress().getPort();
            log.info("Painel web local disponível em http://127.0.0.1:{} (token em {})",
                    activePort, tokenFilePath().toAbsolutePath());
            return true;
        } catch (IOException e) {
            log.warn("Não foi possível iniciar painel web local na porta {}: {}", port, e.getMessage());
            return false;
        }
    }

    public int getActivePort() {
        return activePort;
    }

    public Path tokenFilePath() {
        return Path.of(agentHome, UI_TOKEN_FILE_NAME);
    }

    String getAuthToken() {
        return uiAuthToken;
    }

    private String loadOrCreateProtectedToken() throws IOException {
        Path tokenFile = tokenFilePath().toAbsolutePath().normalize();
        AgentConfigInitializer aclHelper = configInitializer != null ? configInitializer : new AgentConfigInitializer();
        if (Files.isRegularFile(tokenFile)) {
            String existing = Files.readString(tokenFile, StandardCharsets.UTF_8).trim();
            if (VALID_TOKEN_PATTERN.matcher(existing).matches()) {
                aclHelper.restrictSecretFilePermissions(tokenFile);
                return existing;
            }
        }
        byte[] tokenBytes = new byte[32];
        new SecureRandom().nextBytes(tokenBytes);
        String generated = HexFormat.of().formatHex(tokenBytes);
        AgentConfigInitializer.writeRestrictedTextFile(tokenFile, generated + "\n");
        aclHelper.restrictSecretFilePermissions(tokenFile);
        return generated;
    }

    void onShutdown(@Observes ShutdownEvent event) {
        stop();
    }

    public synchronized void stop() {
        if (server != null) {
            server.stop(1);
            server = null;
            activePort = -1;
        }
        if (httpExecutor != null) {
            httpExecutor.shutdownNow();
            httpExecutor = null;
        }
        if (actionExecutor != null) {
            actionExecutor.shutdownNow();
            actionExecutor = null;
        }
        if (statusExecutor != null) {
            statusExecutor.shutdownNow();
            statusExecutor = null;
        }
        cachedStatus = null;
    }

    private void handleIndex(HttpExchange ex) throws IOException {
        if (!requireValidHost(ex, false)) return;
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendText(ex, 405, "text/plain", "Method Not Allowed");
            return;
        }
        if (!"/".equals(ex.getRequestURI().getPath())) {
            sendText(ex, 404, "text/plain", "Not Found");
            return;
        }
        // HTML estático não embute segredo nem dados sensíveis: o token deve vir de .ui-token (ACL Admin/SYSTEM)
        sendText(ex, 200, "text/html; charset=utf-8", DASHBOARD_HTML);
    }

    private void handleStatus(HttpExchange ex) throws IOException {
        if (!requireValidHost(ex, true)) return;
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        if (!requireAuthenticated(ex)) return;

        Map<String, Object> basePayload = resolveStatusSnapshotNonBlocking();
        Map<String, Object> payload = new LinkedHashMap<>(basePayload);
        boolean orchestratorBusy = orchestrator != null && orchestrator.isBusy();
        boolean busy = actionBusy.get() || orchestratorBusy;
        String activeLabel = currentAction != null
                ? currentAction
                : (orchestratorBusy ? "Ciclo automático de poll/deploy" : null);
        payload.put("busy", busy);
        payload.put("currentAction", activeLabel);

        sendJson(ex, 200, payload);
    }

    /**
     * Retorna snapshot de status sem bloquear o pool HTTP quando healthCheck/Oracle estiverem lentos.
     * Mantém no máximo 1 coleta simultânea em background e reaproveita cache por {@link #STATUS_CACHE_TTL_MS}.
     */
    private Map<String, Object> resolveStatusSnapshotNonBlocking() {
        long now = System.currentTimeMillis();
        StatusSnapshot snapshot = cachedStatus;
        if (snapshot != null) {
            if (now - snapshot.fetchedAtMs() >= STATUS_CACHE_TTL_MS) {
                triggerAsyncStatusRefresh();
            }
            return snapshot.payload();
        }

        CompletableFuture<StatusSnapshot> future = triggerAsyncStatusRefresh();
        if (future != null) {
            try {
                return future.get(INITIAL_STATUS_WAIT_MS, TimeUnit.MILLISECONDS).payload();
            } catch (TimeoutException e) {
                return buildPendingStatusPayload();
            } catch (Exception e) {
                log.debug("Falha ao coletar snapshot inicial de status: {}", e.getMessage());
                return buildPendingStatusPayload();
            }
        }
        return buildPendingStatusPayload();
    }

    private CompletableFuture<StatusSnapshot> triggerAsyncStatusRefresh() {
        ExecutorService exec = statusExecutor;
        if (exec == null || exec.isShutdown()) {
            return null;
        }
        synchronized (statusLock) {
            if (inFlightStatus != null && !inFlightStatus.isDone()) {
                return inFlightStatus;
            }
            CompletableFuture<StatusSnapshot> cf = CompletableFuture.supplyAsync(this::collectStatusSnapshot, exec);
            cf.whenComplete((res, err) -> {
                if (res != null) {
                    cachedStatus = res;
                }
                synchronized (statusLock) {
                    if (inFlightStatus == cf) {
                        inFlightStatus = null;
                    }
                }
            });
            inFlightStatus = cf;
            return cf;
        }
    }

    private StatusSnapshot collectStatusSnapshot() {
        RuntimeState state = driver.detectState();
        String installedVersion = driver.getInstalledVersion();
        HealthStatus health = driver.healthCheck();
        DbProbe db = databaseVersionReader != null ? databaseVersionReader.probe() : null;
        if (db == null) db = DbProbe.notConfigured();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("clientId", currentClientId());
        payload.put("agentVersion", agentVersion);
        payload.put("centralUrl", centralUrl);
        payload.put("pollInterval", pollInterval);
        payload.put("agentHome", agentHome);
        payload.put("wildflyHome", wildflyHome);
        payload.put("serviceMode", serviceMode);
        payload.put("runtimeState", state != null ? state.name() : RuntimeState.UNKNOWN.name());
        payload.put("installedVersion", installedVersion);
        payload.put("healthy", health != null && health.healthy());
        payload.put("healthDetails", health != null ? health.details() : "Indisponível");
        payload.put("extras", driver.getInstalledExtras().stream().map(extra -> {
            HealthStatus h = driver.healthCheckExtra(extra);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("artifactId", extra.artifactId());
            item.put("version", extra.version());
            item.put("healthy", h.healthy());
            item.put("pending", h.pending());
            item.put("details", h.details());
            return item;
        }).toList());
        payload.put("dbVersion", db.isOk() ? db.dbVersion() : null);
        payload.put("dbStatus", db.status().name());
        payload.put("dbDescription", db.describe());
        payload.put("agentMode", agentMode);
        payload.put("offlineBundle", offlineStore == null ? null : offlineStore.loadDesiredState()
                .map(d -> BundleImporter.describe(d.manifest()) + " — importado em " + d.importedAt())
                .orElse(null));
        payload.put("enrolled", identity == null || identity.isEnrolled());
        payload.put("enrollmentPending", enrollmentService != null && enrollmentService.hasPendingEnrollment());
        payload.put("jdkVersion", jdkProvisioner != null ? jdkProvisioner.installedVersion().orElse(null) : null);
        payload.put("timestamp", Instant.now().toString());
        return new StatusSnapshot(Collections.unmodifiableMap(payload), System.currentTimeMillis());
    }

    /**
     * Fixa o classloader de contexto da aplicação nas threads do painel. As threads são criadas sob
     * demanda pelo dispatcher do {@code HttpServer}, que no modo JVM não carrega o classloader do
     * Quarkus: sem isso, um bean criado de forma lazy nelas (ex: {@code AgentIdentity} no comando
     * {@code ui}) lê uma configuração vazia e a requisição morre sem resposta.
     */
    private static ThreadFactory daemonThreads(String name) {
        ClassLoader appLoader = Thread.currentThread().getContextClassLoader();
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            t.setContextClassLoader(appLoader);
            return t;
        };
    }

    private String currentClientId() {
        if (identity == null) return clientId;
        String id = identity.clientId();
        return id.isBlank() ? AgentIdentity.UNCONFIGURED_CLIENT_ID : id;
    }

    private Map<String, Object> buildPendingStatusPayload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("clientId", currentClientId());
        payload.put("agentVersion", agentVersion);
        payload.put("centralUrl", centralUrl);
        payload.put("pollInterval", pollInterval);
        payload.put("agentHome", agentHome);
        payload.put("wildflyHome", wildflyHome);
        payload.put("serviceMode", serviceMode);
        payload.put("runtimeState", "CHECKING");
        payload.put("installedVersion", null);
        payload.put("healthy", false);
        payload.put("healthDetails", "Coletando status em segundo plano...");
        payload.put("dbVersion", null);
        payload.put("jdkVersion", null);
        payload.put("timestamp", Instant.now().toString());
        return payload;
    }

    private void handleLogs(HttpExchange ex) throws IOException {
        if (!requireValidHost(ex, true)) return;
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        if (!requireAuthenticated(ex)) return;

        String query = ex.getRequestURI().getQuery();
        int maxLines = parseLinesParam(query, 200);
        String source = parseStringParam(query, "source", LOG_SOURCE_AGENT);
        Path logFile = resolveLogFile(source);
        if (logFile == null) {
            sendJson(ex, 400, Map.of("error", "Fonte de log desconhecida: " + source));
            return;
        }
        // A saída de console capturada pelo WinSW vem na codepage nativa; os demais logs são UTF-8
        boolean consoleLog = LOG_SOURCE_WILDFLY_OUT.equals(source) || LOG_SOURCE_WILDFLY_ERR.equals(source);
        List<String> lines = tailLines(logFile, maxLines, consoleLog ? nativeConsoleCharset() : null);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("source", source);
        payload.put("path", logFile.toAbsolutePath().toString());
        payload.put("exists", Files.exists(logFile));
        payload.put("lines", lines);
        sendJson(ex, 200, payload);
    }

    static final String LOG_SOURCE_AGENT = "agent";
    static final String LOG_SOURCE_WILDFLY = "wildfly";
    static final String LOG_SOURCE_WILDFLY_OUT = "wildfly-service-out";
    static final String LOG_SOURCE_WILDFLY_ERR = "wildfly-service-err";

    /**
     * Mapeia a fonte (lista fechada — o cliente nunca informa caminho) para o arquivo de log.
     * {@code null} se a fonte for desconhecida.
     */
    Path resolveLogFile(String source) {
        return switch (source) {
            case LOG_SOURCE_AGENT -> Path.of(agentHome, "logs", "agent.log");
            case LOG_SOURCE_WILDFLY -> Path.of(wildflyHome, "standalone", "log", "server.log");
            // stdout/stderr do wrapper WinSW do serviço WildFly (<logpath> do WildFlyService.xml)
            case LOG_SOURCE_WILDFLY_OUT -> resolveWildflyWrapperLogDir().resolve(WinSwServiceManager.WILDFLY_WRAPPER_NAME + ".out.log");
            case LOG_SOURCE_WILDFLY_ERR -> resolveWildflyWrapperLogDir().resolve(WinSwServiceManager.WILDFLY_WRAPPER_NAME + ".err.log");
            default -> null;
        };
    }

    private void handleActivity(HttpExchange ex) throws IOException {
        if (!requireValidHost(ex, true)) return;
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        if (!requireAuthenticated(ex)) return;

        List<String> snapshot;
        synchronized (activityLog) {
            snapshot = new ArrayList<>(activityLog);
        }
        boolean orchestratorBusy = orchestrator != null && orchestrator.isBusy();
        boolean busy = actionBusy.get() || orchestratorBusy;
        String activeLabel = currentAction != null
                ? currentAction
                : (orchestratorBusy ? "Ciclo automático de poll/deploy" : null);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("busy", busy);
        payload.put("currentAction", activeLabel);
        payload.put("lines", snapshot);
        sendJson(ex, 200, payload);
    }

    /** Resultado de uma ação do painel: define o marcador final exibido na atividade. */
    enum ActionOutcome { OK, FAILED, BUSY }

    /**
     * @param task retorna {@code true} se a ação teve sucesso
     */
    private ActionOutcome runUnderOrchestratorLock(BooleanSupplier task) {
        if (orchestrator == null) {
            return task.getAsBoolean() ? ActionOutcome.OK : ActionOutcome.FAILED;
        }
        AtomicBoolean ok = new AtomicBoolean(false);
        boolean ran = orchestrator.tryRunExclusive(() -> ok.set(task.getAsBoolean()));
        if (!ran) return ActionOutcome.BUSY;
        return ok.get() ? ActionOutcome.OK : ActionOutcome.FAILED;
    }

    private void handleAction(HttpExchange ex, String label, Supplier<ActionOutcome> task)
            throws IOException {
        if (!validateAuthenticatedPost(ex)) return;
        startAction(ex, label, task);
    }

    /** Host, método POST, Origin local e token — exigidos por toda ação que altera estado. */
    private boolean validateAuthenticatedPost(HttpExchange ex) throws IOException {
        if (!requireValidHost(ex, true)) return false;
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "Method Not Allowed"));
            return false;
        }
        if (!isLocalOrigin(ex)) {
            sendJson(ex, 403, Map.of("error", "Forbidden origin"));
            return false;
        }
        return requireAuthenticated(ex);
    }

    private void startAction(HttpExchange ex, String label, Supplier<ActionOutcome> task) throws IOException {
        if (orchestrator != null && orchestrator.isBusy()) {
            sendJson(ex, 409, Map.of("error", "Já existe um ciclo de poll/deploy em execução no orquestrador."));
            return;
        }
        if (!actionBusy.compareAndSet(false, true)) {
            sendJson(ex, 409, Map.of("error", "Já existe uma ação em andamento: " + currentAction));
            return;
        }
        currentAction = label;
        appendActivity("▶ Iniciando: " + label);
        actionExecutor.submit(() -> {
            try {
                switch (task.get()) {
                    case OK -> appendActivity("✓ Concluído: " + label);
                    case FAILED -> appendActivity("✗ Falhou: " + label);
                    case BUSY -> appendActivity("⚠ Cancelado (" + label + "): orquestrador ocupado com outro ciclo.");
                }
            } catch (Exception e) {
                log.error("Erro na ação '{}' via painel web", label, e);
                appendActivity("✗ Erro em " + label + ": " + e.getMessage());
            } finally {
                currentAction = null;
                actionBusy.set(false);
                triggerAsyncStatusRefresh();
            }
        });
        sendJson(ex, 202, Map.of("status", "accepted", "action", label));
    }

    /** Credenciais de banco enviadas pelo painel (senha nunca é devolvida). */
    record DbForm(String url, String user, String password) {}

    private static final int MAX_FORM_BYTES = 16 * 1024;

    private DbForm readDbForm(HttpExchange ex) throws IOException {
        byte[] body = ex.getRequestBody().readNBytes(MAX_FORM_BYTES + 1);
        if (body.length > MAX_FORM_BYTES) throw new IOException("Corpo da requisição muito grande");
        Map<?, ?> m = body.length == 0 ? Map.of() : MAPPER.readValue(body, Map.class);
        return new DbForm(str(m.get("url")), str(m.get("user")), str(m.get("password")));
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }

    private void handleDbInfo(HttpExchange ex) throws IOException {
        if (!"/api/db".equals(ex.getRequestURI().getPath())) {
            sendJson(ex, 404, Map.of("error", "Not Found"));
            return;
        }
        if (!requireValidHost(ex, true)) return;
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        if (!requireAuthenticated(ex)) return;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("url", databaseVersionReader != null ? databaseVersionReader.configuredUrl().orElse("") : "");
        payload.put("user", databaseVersionReader != null ? databaseVersionReader.configuredUsername().orElse("") : "");
        sendJson(ex, 200, payload);
    }

    private void handleDbTest(HttpExchange ex) throws IOException {
        if (!validateAuthenticatedPost(ex)) return;
        if (databaseConfigService == null) {
            sendJson(ex, 503, Map.of("error", "Configuração de banco indisponível"));
            return;
        }
        DbForm form;
        try {
            form = readDbForm(ex);
        } catch (IOException e) {
            sendJson(ex, 400, Map.of("error", "Requisição inválida: " + e.getMessage()));
            return;
        }
        DbProbe probe = databaseConfigService.test(form.url(), form.user(), form.password());
        sendJson(ex, 200, Map.of("status", probe.status().name(), "ok", probe.isOk(), "description", probe.describe()));
    }

    private void handleDbSave(HttpExchange ex) throws IOException {
        if (!validateAuthenticatedPost(ex)) return;
        if (databaseConfigService == null) {
            sendJson(ex, 503, Map.of("error", "Configuração de banco indisponível"));
            return;
        }
        DbForm form;
        try {
            form = readDbForm(ex);
        } catch (IOException e) {
            sendJson(ex, 400, Map.of("error", "Requisição inválida: " + e.getMessage()));
            return;
        }
        startAction(ex, "Configurar banco de dados", () -> runUnderOrchestratorLock(() -> {
            try {
                databaseConfigService.save(form.url(), form.user(), form.password(), true, this::appendActivity);
                appendActivity("Use \"Verificar Atualização Agora\" para aplicar um deploy retido aguardando o banco.");
                return true;
            } catch (IOException e) {
                appendActivity("ERRO ao gravar configuração do banco: " + e.getMessage());
                return false;
            }
        }));
    }

    /** Pacotes offline trazem WAR + WildFly + JDK: algumas centenas de MB. */
    static final long MAX_BUNDLE_BYTES = 4L * 1024 * 1024 * 1024;

    private void handleBundleImport(HttpExchange ex) throws IOException {
        if (!validateAuthenticatedPost(ex)) return;
        if (bundleImporter == null) {
            sendJson(ex, 503, Map.of("error", "Importação de pacotes indisponível"));
            return;
        }
        if (orchestrator != null && orchestrator.isBusy() || actionBusy.get()) {
            sendJson(ex, 409, Map.of("error", "Já existe uma ação ou ciclo em andamento — tente de novo em instantes."));
            return;
        }
        Path dir = Path.of(downloadTempDir);
        Files.createDirectories(dir);
        Path upload = dir.resolve("upload-" + System.currentTimeMillis() + ".zip.part");
        long total = 0;
        try (InputStream in = ex.getRequestBody(); OutputStream out = Files.newOutputStream(upload)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_BUNDLE_BYTES) throw new IOException("pacote maior que o limite de 4 GB");
                out.write(buf, 0, n);
            }
        } catch (IOException e) {
            Files.deleteIfExists(upload);
            sendJson(ex, 400, Map.of("error", "Falha no envio do pacote: " + e.getMessage()));
            return;
        }
        if (total == 0) {
            Files.deleteIfExists(upload);
            sendJson(ex, 400, Map.of("error", "Pacote vazio"));
            return;
        }
        startAction(ex, "Importar pacote offline", () -> {
            try {
                ActionOutcome imported = runUnderOrchestratorLock(() -> {
                    try {
                        bundleImporter.importBundle(upload, this::appendActivity);
                        return true;
                    } catch (BundleImporter.BundleException e) {
                        appendActivity("ERRO: " + e.getMessage());
                        return false;
                    }
                });
                if (imported != ActionOutcome.OK || orchestrator == null) return imported;
                if (!orchestrator.isOffline()) {
                    appendActivity("Agente em modo online: o pacote só pré-carregou o cache (o servidor central define a versão).");
                    return ActionOutcome.OK;
                }
                appendActivity("Aplicando pacote...");
                return switch (orchestrator.pollNowWithOutcome(this::appendActivity)) {
                    case SUCCESS -> ActionOutcome.OK;
                    case FAILURE -> ActionOutcome.FAILED;
                    case BUSY -> ActionOutcome.BUSY;
                };
            } finally {
                try { Files.deleteIfExists(upload); } catch (IOException ignored) {}
            }
        });
    }

    private void handleOfflineReport(HttpExchange ex) throws IOException {
        if (!requireValidHost(ex, true)) return;
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        if (!requireAuthenticated(ex)) return;
        if (offlineStore == null) {
            sendJson(ex, 503, Map.of("error", "Relatório offline indisponível"));
            return;
        }
        String id = currentClientId();
        if (AgentIdentity.UNCONFIGURED_CLIENT_ID.equals(id)) {
            id = offlineStore.loadDesiredState().map(d -> d.manifest().clientId()).orElse(id);
        }
        byte[] bytes = OfflineStore.MAPPER.writerWithDefaultPrettyPrinter()
                .writeValueAsBytes(offlineStore.buildReport(id, agentVersion));
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Content-Disposition",
                "attachment; filename=\"wonder-report-" + java.time.LocalDate.now() + ".json\"");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private boolean requireValidHost(HttpExchange ex, boolean jsonResponse) throws IOException {
        if (isValidHost(ex)) {
            return true;
        }
        if (jsonResponse) {
            sendJson(ex, 403, Map.of("error", "Forbidden host"));
        } else {
            sendText(ex, 403, "text/plain", "Forbidden host");
        }
        return false;
    }

    private boolean requireAuthenticated(HttpExchange ex) throws IOException {
        if (hasValidAuthToken(ex)) {
            return true;
        }
        sendJson(ex, 401, Map.of(
                "error",
                "Autenticação local obrigatória. Informe o token administrativo gravado em .ui-token (ou abra com 'wonderagent ui --open' como Administrador)."
        ));
        return false;
    }

    private boolean isValidHost(HttpExchange ex) {
        String host = ex.getRequestHeaders().getFirst("Host");
        if (host == null || host.isBlank()) return false;
        String trimmed = host.trim();
        return trimmed.equals("127.0.0.1:" + activePort)
                || trimmed.equalsIgnoreCase("localhost:" + activePort);
    }

    private boolean isLocalOrigin(HttpExchange ex) {
        String origin = ex.getRequestHeaders().getFirst("Origin");
        if (origin == null || origin.isBlank()) return false;
        String trimmed = origin.trim();
        return trimmed.equals("http://127.0.0.1:" + activePort)
                || trimmed.equalsIgnoreCase("http://localhost:" + activePort);
    }

    private boolean hasValidAuthToken(HttpExchange ex) {
        String expected = this.uiAuthToken;
        String provided = ex.getRequestHeaders().getFirst(AUTH_HEADER);
        if (expected == null || provided == null || provided.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                provided.trim().getBytes(StandardCharsets.UTF_8));
    }

    private void appendActivity(String msg) {
        String stamped = "[" + TS_FMT.format(Instant.now()) + "] " + msg;
        synchronized (activityLog) {
            activityLog.addLast(stamped);
            while (activityLog.size() > MAX_ACTIVITY_LINES) {
                activityLog.removeFirst();
            }
        }
    }

    /**
     * Decodifica como UTF-8 estrito; se houver sequência inválida e {@code fallback} for informado,
     * decodifica com {@code fallback} (saída de console do Windows em cp1252/cp850).
     */
    static String decode(byte[] bytes, int offset, Charset fallback) {
        int len = bytes.length - offset;
        if (fallback == null || StandardCharsets.UTF_8.equals(fallback)) {
            return new String(bytes, offset, len, StandardCharsets.UTF_8);
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, offset, len))
                    .toString();
        } catch (CharacterCodingException e) {
            return new String(bytes, offset, len, fallback);
        }
    }

    /**
     * Charset nativo do sistema (codepage ANSI no Windows), usado pelo console de cmd/standalone.bat/java
     * cuja saída o WinSW grava nos logs do wrapper.
     */
    static Charset nativeConsoleCharset() {
        String name = System.getProperty("native.encoding");
        if (name != null && !name.isBlank()) {
            try {
                return Charset.forName(name);
            } catch (RuntimeException ignored) {
                // cai no default abaixo
            }
        }
        return Charset.defaultCharset();
    }

    /**
     * Diretório onde o WinSW grava stdout/stderr do serviço WildFly: o {@code <logpath>} de
     * {@code WildFlyService.xml}, procurado no diretório de trabalho do serviço ({@code install --work-dir},
     * que é o CWD do agente em modo serviço), na pasta do executável e em {@code agent.home}.
     * Fallback: {@code {agent.home}/logs}.
     */
    Path resolveWildflyWrapperLogDir() {
        List<String> candidates = new ArrayList<>();
        candidates.add(System.getProperty("user.dir"));
        candidates.add(System.getProperty("wonder.default.home")); // Main.DEFAULT_HOME_PROP (pasta do .exe)
        candidates.add(agentHome);
        for (String candidate : candidates) {
            if (candidate == null || candidate.isBlank()) continue;
            Path dir;
            try {
                dir = Path.of(candidate);
            } catch (RuntimeException e) {
                continue;
            }
            Path xml = dir.resolve(WinSwServiceManager.WILDFLY_WRAPPER_NAME + ".xml");
            if (!Files.isRegularFile(xml)) continue;
            Optional<Path> logPath = readWinswLogPath(xml);
            return logPath.orElse(dir.resolve("logs"));
        }
        return Path.of(agentHome, "logs");
    }

    private static final Pattern WINSW_LOGPATH = Pattern.compile("<logpath>\\s*([^<]+?)\\s*</logpath>");

    static Optional<Path> readWinswLogPath(Path xml) {
        try {
            var m = WINSW_LOGPATH.matcher(Files.readString(xml, StandardCharsets.UTF_8));
            if (!m.find()) return Optional.empty();
            String raw = m.group(1)
                    .replace("&lt;", "<").replace("&gt;", ">")
                    .replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&");
            return Optional.of(Path.of(raw));
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * Lê apenas o final do arquivo de log em blocos reversos (limitado a {@link #MAX_TAIL_BYTES}),
     * evitando carregar centenas de MB na memória quando {@code agent.log} cresce.
     */
    static List<String> tailLines(Path file, int maxLines) {
        return tailLines(file, maxLines, null);
    }

    /**
     * Como {@link #tailLines(Path, int)}, mas quando o conteúdo não for UTF-8 válido decodifica com
     * {@code fallbackCharset} (ex: codepage ANSI/OEM do console Windows). {@code null} = sempre UTF-8.
     */
    static List<String> tailLines(Path file, int maxLines, Charset fallbackCharset) {
        if (file == null || !Files.isRegularFile(file) || maxLines <= 0) return List.of();
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            long length = raf.length();
            if (length == 0) return List.of();

            List<byte[]> chunks = new ArrayList<>();
            long pos = length;
            int totalRead = 0;
            int newlinesFound = 0;

            while (pos > 0 && totalRead < MAX_TAIL_BYTES && newlinesFound <= maxLines) {
                int toRead = (int) Math.min(TAIL_CHUNK_SIZE, Math.min(pos, MAX_TAIL_BYTES - totalRead));
                pos -= toRead;
                raf.seek(pos);
                byte[] buf = new byte[toRead];
                raf.readFully(buf);
                chunks.add(buf);
                totalRead += toRead;

                for (int i = buf.length - 1; i >= 0; i--) {
                    if (buf[i] == '\n') {
                        newlinesFound++;
                    }
                }
            }

            ByteArrayOutputStream combined = new ByteArrayOutputStream(totalRead);
            for (int i = chunks.size() - 1; i >= 0; i--) {
                combined.write(chunks.get(i));
            }

            byte[] bytes = combined.toByteArray();
            int start = 0;
            // Se não lemos desde o início do arquivo, descarta a primeira linha potencialmente truncada no meio
            // (no nível de bytes, para não decodificar um caractere multibyte cortado ao meio)
            if (pos > 0) {
                for (int i = 0; i < bytes.length; i++) {
                    if (bytes[i] == '\n') {
                        if (i + 1 < bytes.length) start = i + 1;
                        break;
                    }
                }
            }
            String text = decode(bytes, start, fallbackCharset);
            if (text.endsWith("\r\n")) {
                text = text.substring(0, text.length() - 2);
            } else if (text.endsWith("\n")) {
                text = text.substring(0, text.length() - 1);
            }
            if (text.isEmpty()) return List.of();

            String[] split = text.split("\\r?\\n", -1);
            int from = Math.max(0, split.length - maxLines);
            return Arrays.asList(split).subList(from, split.length);
        } catch (IOException e) {
            return List.of("Erro ao ler arquivo de log: " + e.getMessage());
        }
    }

    private static int parseLinesParam(String query, int defaultVal) {
        if (query == null) return defaultVal;
        for (String part : query.split("&")) {
            if (part.startsWith("lines=")) {
                try {
                    int n = Integer.parseInt(part.substring("lines=".length()));
                    return Math.max(10, Math.min(n, 2000));
                } catch (NumberFormatException ignored) {}
            }
        }
        return defaultVal;
    }

    private static String parseStringParam(String query, String name, String defaultVal) {
        if (query == null) return defaultVal;
        String prefix = name + "=";
        for (String part : query.split("&")) {
            if (part.startsWith(prefix)) {
                String v = part.substring(prefix.length()).trim();
                return v.isEmpty() ? defaultVal : v;
            }
        }
        return defaultVal;
    }

    private static void sendJson(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = MAPPER.writeValueAsBytes(body);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void sendText(HttpExchange ex, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static final String DASHBOARD_HTML = """
            <!DOCTYPE html>
            <html lang="pt-BR">
            <head>
              <meta charset="UTF-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1.0" />
              <title>WonderAgent — Painel Local</title>
              <style>
                :root { --bg:#0f172a; --card:#1e293b; --muted:#94a3b8; --text:#f8fafc; --ok:#22c55e; --warn:#f59e0b; --err:#ef4444; --pri:#3b82f6; --border:#334155; }
                * { box-sizing:border-box; }
                body { margin:0; font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif; background:var(--bg); color:var(--text); }
                header { padding:16px 24px; border-bottom:1px solid var(--border); display:flex; justify-content:space-between; align-items:center; background:#0b1220; }
                header h1 { margin:0; font-size:18px; }
                .badge { display:inline-block; padding:4px 10px; border-radius:999px; font-size:12px; font-weight:600; }
                .ok { background:rgba(34,197,94,.18); color:#86efac; border:1px solid rgba(34,197,94,.4); }
                .warn { background:rgba(245,158,11,.18); color:#fcd34d; border:1px solid rgba(245,158,11,.4); }
                .err { background:rgba(239,68,68,.18); color:#fca5a5; border:1px solid rgba(239,68,68,.4); }
                main { width:100%; margin:20px 0; padding:0 24px; display:grid; grid-template-columns:minmax(0,1fr); gap:16px; }
                #authCard { max-width:760px; width:100%; justify-self:center; }
                pre.log { white-space:pre; word-break:normal; overflow-wrap:normal; max-height:max(340px, calc(100vh - 260px)); tab-size:4; }
                pre.log.wrap { white-space:pre-wrap; overflow-wrap:anywhere; }
                .grid { display:grid; grid-template-columns:repeat(auto-fit,minmax(220px,1fr)); gap:12px; }
                .card { min-width:0; background:var(--card); border:1px solid var(--border); border-radius:10px; padding:16px; }
                .label { font-size:12px; color:var(--muted); text-transform:uppercase; letter-spacing:.04em; }
                .val { font-size:20px; font-weight:700; margin-top:6px; word-break:break-word; }
                .sub { font-size:12px; color:var(--muted); margin-top:4px; }
                .actions { display:flex; flex-wrap:wrap; gap:10px; }
                button { background:var(--pri); color:#fff; border:none; padding:10px 14px; border-radius:8px; cursor:pointer; font-weight:600; font-size:13px; }
                button.sec { background:#334155; }
                button.danger { background:#dc2626; }
                button:disabled { opacity:.5; cursor:not-allowed; }
                input[type="text"].field { background:#020617; color:var(--text); border:1px solid var(--border); border-radius:8px; padding:10px 12px; font-size:13px; min-width:min(300px,100%); flex:1; }
                input[type="password"] { background:#020617; color:var(--text); border:1px solid var(--border); border-radius:8px; padding:10px 12px; font-size:13px; min-width:min(300px,100%); flex:1; }
                pre { background:#020617; border:1px solid var(--border); border-radius:8px; padding:12px; max-height:340px; overflow:auto; font-size:12px; line-height:1.45; margin:8px 0 0; white-space:pre-wrap; word-break:break-word; }
                .row { display:flex; justify-content:space-between; align-items:center; gap:8px; flex-wrap:wrap; }
                .kv { display:grid; grid-template-columns:180px 1fr; gap:6px 12px; font-size:13px; margin-top:10px; }
                .kv dt { color:var(--muted); }
                .kv dd { margin:0; word-break:break-all; }
                .hidden { display:none !important; }
                .collapsible > .card-head { cursor:pointer; user-select:none; }
                .collapsible > .card-head > .label:first-child::before { content:'▾'; display:inline-block; width:14px; text-align:center; margin-right:2px; transition:transform .15s; }
                .collapsible.collapsed > .card-head > .label:first-child::before { transform:rotate(-90deg); }
                .collapsible.collapsed > :not(.card-head) { display:none !important; }
                .modal-backdrop { position:fixed; inset:0; background:rgba(2,6,23,.75); display:flex; align-items:center; justify-content:center; padding:16px; z-index:10; }
                .modal { width:100%; max-width:560px; box-shadow:0 20px 50px rgba(0,0,0,.5); }
                select { background:#020617; color:var(--text); border:1px solid var(--border); border-radius:8px; padding:6px 10px; font-size:12px; }
              </style>
            </head>
            <body>
              <header>
                <div>
                  <h1>WonderAgent — Painel Local</h1>
                  <div class="sub" id="clientInfo">Autenticação administrativa necessária</div>
                </div>
                <div class="row">
                  <span id="stateBadge" class="badge warn">...</span>
                  <span id="healthBadge" class="badge warn">...</span>
                  <button class="sec hidden" id="btnLogout" onclick="logout()" style="padding:6px 10px;font-size:12px;">Sair</button>
                </div>
              </header>
              <main>
                <div class="card hidden" id="authCard">
                  <div class="label">Autenticação Local (Administrador)</div>
                  <p class="sub" style="margin:8px 0 12px;font-size:13px;">
                    Informe o token administrativo gravado em <code>.ui-token</code> na pasta de instalação do agente
                    (acessível apenas a Administradores) ou abra o painel executando
                    <code>wonderagent.exe ui --open</code> em um prompt elevado.
                  </p>
                  <div class="actions">
                    <input type="password" id="tokenInput" placeholder="Cole o token de .ui-token" onkeydown="if(event.key==='Enter')saveToken()" />
                    <button onclick="saveToken()">Entrar</button>
                  </div>
                  <div class="sub" id="authError" style="color:#fca5a5;margin-top:8px;"></div>
                </div>

                <div id="dashboardContent" class="hidden" style="display:grid;grid-template-columns:minmax(0,1fr);gap:16px;">
                  <div class="grid">
                    <div class="card"><div class="label">Estado WildFly</div><div class="val" id="runtimeState">-</div><div class="sub" id="serviceMode">-</div></div>
                    <div class="card"><div class="label">Versão WAR</div><div class="val" id="installedVersion">-</div><div class="sub" id="healthDetails">-</div></div>
                    <div id="extrasCards" style="display:contents;"></div>
                    <div class="card"><div class="label">Versão Banco (Oracle)</div><div class="val" id="dbVersion">-</div><div class="sub">gerenciador.id_versaodb</div></div>
                    <div class="card"><div class="label">JDK WildFly</div><div class="val" id="jdkVersion">-</div><div class="sub">GraalVM provisionada pelo agente</div></div>
                    <div class="card"><div class="label">Versão Agente</div><div class="val" id="agentVersion">-</div><div class="sub" id="pollInterval">-</div></div>
                  </div>

                  <div class="card collapsible">
                    <div class="row card-head">
                      <div class="label">Ações Rápidas</div>
                      <div class="sub" id="busyLabel">Pronto</div>
                    </div>
                    <div class="actions" style="margin-top:12px;">
                      <button onclick="runAction('/api/actions/poll')" id="btnPoll">Verificar Atualização Agora</button>
                      <button class="sec" onclick="runAction('/api/actions/provision')" id="btnProv">Provisionar WildFly</button>
                      <button class="sec" onclick="runAction('/api/actions/start')" id="btnStart">Iniciar WildFly</button>
                      <button class="danger" onclick="runAction('/api/actions/stop')" id="btnStop">Parar WildFly</button>
                      <button class="sec" onclick="openOfflineModal()" id="btnOffline">Pacote Offline</button>
                      <button class="sec" onclick="refreshAll()">Atualizar Painel</button>
                    </div>
                    <pre id="activityBox">Nenhuma ação executada nesta sessão.</pre>
                  </div>

                  <div class="card collapsible" id="dbCard">
                    <div class="row card-head">
                      <div class="label">Banco de Dados (Oracle)</div>
                      <div class="sub" id="dbStatusLabel">-</div>
                    </div>
                    <div class="sub" id="dbPending" style="color:#fcd34d;margin-top:6px;"></div>
                    <div class="actions" style="margin-top:12px;">
                      <input type="text" class="field" id="dbUrl" placeholder="jdbc:oracle:thin:@//servidor:1521/SERVICO" autocomplete="off" />
                    </div>
                    <div class="actions" style="margin-top:8px;">
                      <input type="text" class="field" id="dbUser" placeholder="Usuário Oracle" autocomplete="off" />
                      <input type="password" id="dbPass" placeholder="Senha (vazio mantém a atual)" autocomplete="new-password" />
                    </div>
                    <div class="actions" style="margin-top:8px;">
                      <button class="sec" onclick="testDb()" id="btnDbTest">Testar Conexão</button>
                      <button onclick="saveDb()" id="btnDbSave">Salvar e Aplicar</button>
                      <span class="sub" id="dbResult"></span>
                    </div>
                  </div>

                  <div class="card collapsible">
                    <div class="row card-head">
                      <div class="label">Logs (<span id="logPath">-</span>)</div>
                      <div class="row">
                        <select id="logSource" onchange="loadLogs()">
                          <option value="agent">Agente (agent.log)</option>
                          <option value="wildfly">WildFly (server.log)</option>
                          <option value="wildfly-service-out">Serviço WildFly (stdout)</option>
                          <option value="wildfly-service-err">Serviço WildFly (stderr)</option>
                        </select>
                        <select id="logLines" onchange="loadLogs()">
                          <option value="200">200 linhas</option>
                          <option value="500">500 linhas</option>
                          <option value="1000">1000 linhas</option>
                          <option value="2000">2000 linhas</option>
                        </select>
                        <label class="sub" style="display:flex;align-items:center;gap:4px;margin:0;"><input type="checkbox" id="logWrap" onchange="applyLogWrap(true)" /> Quebrar linhas</label>
                        <label class="sub" style="display:flex;align-items:center;gap:4px;margin:0;"><input type="checkbox" id="logAuto" /> Auto</label>
                        <button class="sec" onclick="loadLogs()" style="padding:6px 10px;font-size:12px;">Recarregar Logs</button>
                      </div>
                    </div>
                    <pre id="logBox" class="log">Carregando logs...</pre>
                  </div>

                  <div class="card collapsible">
                    <div class="row card-head"><div class="label">Configuração Ativa (somente leitura)</div></div>
                    <dl class="kv">
                      <dt>Client ID</dt><dd id="cfgClient">-</dd>
                      <dt>Cadastro no Central</dt><dd id="cfgEnroll">-</dd>
                      <dt>Modo</dt><dd id="cfgMode">-</dd>
                      <dt>Servidor Central</dt><dd id="cfgCentral">-</dd>
                      <dt>Diretório do Agente</dt><dd id="cfgHome">-</dd>
                      <dt>WildFly Home</dt><dd id="cfgWf">-</dd>
                    </dl>
                  </div>
                </div>
              </main>
              <div class="modal-backdrop hidden" id="offlineModal" onclick="if(event.target===this)closeOfflineModal()">
                <div class="card modal" role="dialog" aria-modal="true" aria-labelledby="offlineModalTitle">
                  <div class="row">
                    <div class="label" id="offlineModalTitle">Pacote Offline</div>
                    <button class="sec" onclick="closeOfflineModal()" style="padding:4px 10px;font-size:12px;" aria-label="Fechar">✕</button>
                  </div>
                  <div class="sub" id="offlineInfo" style="margin-top:6px;">-</div>
                  <div class="sub" style="margin-top:6px;">Para servidores sem acesso à rede da Wonder: importe o pacote (WAR + WildFly + JDK) gerado no servidor central ou por <code>wonderagent bundle create</code>. No modo offline o pacote é aplicado em seguida.</div>
                  <div class="actions" style="margin-top:12px;">
                    <input type="file" id="bundleFile" accept=".zip" />
                  </div>
                  <div class="actions" style="margin-top:12px;">
                    <button onclick="uploadBundle()" id="btnBundle">Importar Pacote</button>
                    <button class="sec" onclick="exportReport()">Exportar Relatório</button>
                  </div>
                  <div class="sub" id="bundleResult" style="margin-top:8px;"></div>
                </div>
              </div>
              <script>
                const STORAGE_KEY = 'wonderagent_ui_token';
                (function bootstrapHashToken() {
                  if (window.location.hash && window.location.hash.startsWith('#token=')) {
                    const tok = decodeURIComponent(window.location.hash.substring('#token='.length)).trim();
                    if (tok) localStorage.setItem(STORAGE_KEY, tok);
                    history.replaceState(null, '', window.location.pathname);
                  }
                })();

                function getToken() { return (localStorage.getItem(STORAGE_KEY) || '').trim(); }
                function showAuth(errMsg) {
                  document.getElementById('authCard').classList.remove('hidden');
                  document.getElementById('dashboardContent').classList.add('hidden');
                  document.getElementById('btnLogout').classList.add('hidden');
                  document.getElementById('authError').textContent = errMsg || '';
                }
                function showDashboard() {
                  document.getElementById('authCard').classList.add('hidden');
                  document.getElementById('dashboardContent').classList.remove('hidden');
                  document.getElementById('btnLogout').classList.remove('hidden');
                }
                async function saveToken() {
                  const val = document.getElementById('tokenInput').value.trim();
                  if (!val) return;
                  localStorage.setItem(STORAGE_KEY, val);
                  document.getElementById('tokenInput').value = '';
                  await refreshAll();
                }
                function logout() {
                  localStorage.removeItem(STORAGE_KEY);
                  showAuth('');
                }
                async function apiFetch(url, opts = {}) {
                  const tok = getToken();
                  if (!tok) { showAuth(''); return null; }
                  const headers = Object.assign({}, opts.headers || {}, { 'X-Wonder-Token': tok });
                  const r = await fetch(url, Object.assign({}, opts, { headers }));
                  if (r.status === 401) {
                    showAuth('Token inválido ou expirado. Verifique o arquivo .ui-token.');
                    return null;
                  }
                  showDashboard();
                  return r;
                }
                // Painéis colapsíveis: clique no cabeçalho (fora de botões/campos) alterna o conteúdo
                document.querySelectorAll('.collapsible > .card-head').forEach(head => {
                  head.addEventListener('click', e => {
                    if (e.target.closest('button,select,input,label,a')) return;
                    head.parentElement.classList.toggle('collapsed');
                    head.parentElement.dataset.userToggled = '1';
                  });
                });
                function setBadge(el, text, cls) { el.textContent = text; el.className = 'badge ' + cls; }
                function setButtonsDisabled(disabled) {
                  ['btnPoll','btnProv','btnStart','btnStop'].forEach(id => document.getElementById(id).disabled = disabled);
                }
                async function loadStatus() {
                  const r = await apiFetch('/api/status');
                  if (!r) return;
                  const d = await r.json();
                  document.getElementById('clientInfo').textContent = `Client: ${d.clientId} • Atualizado às ${new Date(d.timestamp).toLocaleTimeString()}`;
                  document.getElementById('runtimeState').textContent = d.runtimeState;
                  document.getElementById('serviceMode').textContent = d.serviceMode ? 'Modo Serviço Windows' : 'Modo Direto (standalone.bat)';
                  document.getElementById('installedVersion').textContent = d.installedVersion || '(não instalado)';
                  document.getElementById('healthDetails').textContent = d.healthy ? 'Health check OK' : (d.healthDetails || 'Indisponível');
                  const extras = d.extras || [];
                  document.getElementById('extrasCards').replaceChildren(...extras.map(x => {
                    const card = document.createElement('div');
                    card.className = 'card';
                    const label = document.createElement('div');
                    label.className = 'label';
                    label.textContent = 'Versão ' + x.artifactId;
                    const val = document.createElement('div');
                    val.className = 'val';
                    val.textContent = x.version || '(não instalado)';
                    const sub = document.createElement('div');
                    sub.className = 'sub';
                    sub.textContent = x.healthy ? 'Health check OK'
                        : x.pending ? (x.details || 'Aguardando WildFly') : (x.details || 'Indisponível');
                    if (!x.healthy && !x.pending) sub.style.color = '#fca5a5';
                    card.append(label, val, sub);
                    return card;
                  }));
                  document.getElementById('dbVersion').textContent = d.dbVersion || '(não configurado)';
                  document.getElementById('jdkVersion').textContent = d.jdkVersion || '(não gerenciado)';
                  document.getElementById('agentVersion').textContent = d.agentVersion;
                  document.getElementById('pollInterval').textContent = 'Poll: ' + d.pollInterval;
                  document.getElementById('cfgClient').textContent = d.clientId;
                  document.getElementById('cfgEnroll').textContent = d.enrolled ? 'Cadastrado'
                      : (d.enrollmentPending ? 'Pendente — será feito no próximo ciclo com acesso ao servidor central' : 'Não cadastrado (configure client-id/token)');
                  document.getElementById('cfgMode').textContent = d.agentMode === 'offline' ? 'Offline (pacotes importados manualmente)' : 'Online';
                  document.getElementById('dbStatusLabel').textContent = d.dbDescription || '-';
                  // Banco já configurado e respondendo: painel começa colapsado (só na 1ª carga, sem sobrepor o usuário)
                  const dbCard = document.getElementById('dbCard');
                  if (!dbCard.dataset.initialized) {
                    dbCard.dataset.initialized = '1';
                    if (d.dbStatus === 'OK' && !dbCard.dataset.userToggled) dbCard.classList.add('collapsed');
                  }
                  document.getElementById('offlineInfo').textContent = d.offlineBundle
                      ? ('Último pacote: ' + d.offlineBundle) : (d.agentMode === 'offline' ? 'Nenhum pacote importado' : 'Modo online');
                  document.getElementById('dbPending').textContent = (d.dbStatus && d.dbStatus !== 'OK')
                      ? 'Sem banco funcional, o agente provisiona o servidor mas retém o deploy do WAR até o banco responder.' : '';
                  document.getElementById('cfgCentral').textContent = d.centralUrl;
                  document.getElementById('cfgHome').textContent = d.agentHome;
                  document.getElementById('cfgWf').textContent = d.wildflyHome;
                  setBadge(document.getElementById('stateBadge'), d.runtimeState,
                    d.runtimeState === 'RUNNING' ? 'ok' : ((d.runtimeState === 'STOPPED' || d.runtimeState === 'CHECKING') ? 'warn' : 'err'));
                  setBadge(document.getElementById('healthBadge'), d.healthy ? 'SAUDÁVEL' : 'SEM RESPOSTA', d.healthy ? 'ok' : 'err');
                  document.getElementById('busyLabel').textContent = d.busy ? ('Executando: ' + d.currentAction) : 'Pronto';
                  setButtonsDisabled(!!d.busy);
                }
                async function loadActivity() {
                  const r = await apiFetch('/api/activity');
                  if (!r) return;
                  const d = await r.json();
                  const box = document.getElementById('activityBox');
                  box.textContent = d.lines && d.lines.length ? d.lines.join('\\n') : 'Nenhuma ação executada nesta sessão.';
                  box.scrollTop = box.scrollHeight;
                  setButtonsDisabled(!!d.busy);
                  document.getElementById('busyLabel').textContent = d.busy ? ('Executando: ' + d.currentAction) : 'Pronto';
                }
                // Logs sem quebra de linha por padrão (rolagem horizontal); preferência guardada no navegador
                const LOG_WRAP_KEY = 'wonderagent_ui_log_wrap';
                function applyLogWrap(fromUser) {
                  const cb = document.getElementById('logWrap');
                  if (fromUser) localStorage.setItem(LOG_WRAP_KEY, cb.checked ? '1' : '0');
                  else cb.checked = localStorage.getItem(LOG_WRAP_KEY) === '1';
                  document.getElementById('logBox').classList.toggle('wrap', cb.checked);
                }
                applyLogWrap(false);
                let logSeq = 0;
                let logShownKey = null;
                async function loadLogs() {
                  const src = document.getElementById('logSource').value;
                  const n = document.getElementById('logLines').value;
                  const key = src + '|' + n;
                  const seq = ++logSeq;
                  const box = document.getElementById('logBox');
                  const pathEl = document.getElementById('logPath');
                  let r;
                  try {
                    r = await apiFetch('/api/logs?source=' + encodeURIComponent(src) + '&lines=' + n);
                  } catch (e) {
                    if (seq !== logSeq) return;
                    pathEl.textContent = '-';
                    box.textContent = 'Falha ao carregar logs: ' + e;
                    logShownKey = null;
                    return;
                  }
                  // Respostas fora de ordem (troca de fonte / auto-refresh concorrente) são descartadas
                  if (!r || seq !== logSeq) return;
                  const d = await r.json().catch(() => ({}));
                  if (seq !== logSeq) return;
                  if (!r.ok) {
                    pathEl.textContent = '-';
                    box.textContent = d.error || ('Falha HTTP ' + r.status);
                    logShownKey = null;
                    return;
                  }
                  // Só acompanha o fim do log se o usuário já estava no fim ou se a fonte mudou
                  const nearBottom = box.scrollHeight - box.scrollTop - box.clientHeight < 40;
                  const changed = logShownKey !== key;
                  const prevTop = box.scrollTop;
                  pathEl.textContent = d.path || '-';
                  const lines = Array.isArray(d.lines) ? d.lines : [];
                  box.textContent = d.exists ? (lines.join('\\n') || '(log vazio)') : '(arquivo de log ainda não criado)';
                  logShownKey = key;
                  box.scrollTop = (changed || nearBottom) ? box.scrollHeight : prevTop;
                }
                async function runAction(url) {
                  setButtonsDisabled(true);
                  const r = await apiFetch(url, { method: 'POST' });
                  if (!r) return;
                  if (!r.ok) {
                    const err = await r.json().catch(() => ({}));
                    alert(err.error || ('Falha HTTP ' + r.status));
                  }
                  await loadActivity();
                }
                let dbLoaded = false;
                async function loadDb() {
                  if (dbLoaded) return;
                  const r = await apiFetch('/api/db');
                  if (!r || !r.ok) return;
                  const d = await r.json();
                  document.getElementById('dbUrl').value = d.url || '';
                  document.getElementById('dbUser').value = d.user || '';
                  dbLoaded = true;
                }
                function dbForm() {
                  return JSON.stringify({
                    url: document.getElementById('dbUrl').value.trim(),
                    user: document.getElementById('dbUser').value.trim(),
                    password: document.getElementById('dbPass').value
                  });
                }
                async function testDb() {
                  const out = document.getElementById('dbResult');
                  out.textContent = 'Testando...';
                  document.getElementById('btnDbTest').disabled = true;
                  try {
                    const r = await apiFetch('/api/db/test', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: dbForm() });
                    if (!r) return;
                    const d = await r.json().catch(() => ({}));
                    out.textContent = r.ok ? ((d.ok ? '✓ ' : '✗ ') + d.description) : (d.error || ('Falha HTTP ' + r.status));
                  } finally {
                    document.getElementById('btnDbTest').disabled = false;
                  }
                }
                async function saveDb() {
                  const out = document.getElementById('dbResult');
                  const r = await apiFetch('/api/db/save', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: dbForm() });
                  if (!r) return;
                  const d = await r.json().catch(() => ({}));
                  out.textContent = r.ok ? 'Gravando — acompanhe em Ações Rápidas.' : (d.error || ('Falha HTTP ' + r.status));
                  if (r.ok) document.getElementById('dbPass').value = '';
                  await loadActivity();
                }
                function openOfflineModal() {
                  document.getElementById('bundleResult').textContent = '';
                  document.getElementById('offlineModal').classList.remove('hidden');
                }
                function closeOfflineModal() {
                  if (bundleUploading) return;
                  document.getElementById('offlineModal').classList.add('hidden');
                }
                document.addEventListener('keydown', e => { if (e.key === 'Escape') closeOfflineModal(); });
                let bundleUploading = false;
                async function uploadBundle() {
                  const input = document.getElementById('bundleFile');
                  const out = document.getElementById('bundleResult');
                  if (!input.files || !input.files.length) { out.textContent = 'Selecione o arquivo .zip do pacote.'; return; }
                  out.textContent = 'Enviando ' + input.files[0].name + '...';
                  document.getElementById('btnBundle').disabled = true;
                  bundleUploading = true;
                  try {
                    const r = await apiFetch('/api/bundle/import', { method: 'POST', headers: { 'Content-Type': 'application/zip' }, body: input.files[0] });
                    if (!r) return;
                    const d = await r.json().catch(() => ({}));
                    out.textContent = r.ok ? 'Pacote enviado — acompanhe em Ações Rápidas.' : (d.error || ('Falha HTTP ' + r.status));
                    if (r.ok) input.value = '';
                    await loadActivity();
                  } finally {
                    bundleUploading = false;
                    document.getElementById('btnBundle').disabled = false;
                  }
                }
                async function exportReport() {
                  const r = await apiFetch('/api/offline/report');
                  if (!r || !r.ok) return;
                  const blob = await r.blob();
                  const a = document.createElement('a');
                  a.href = URL.createObjectURL(blob);
                  a.download = 'wonder-report-' + new Date().toISOString().substring(0, 10) + '.json';
                  a.click();
                  URL.revokeObjectURL(a.href);
                }
                async function refreshAll() {
                  if (!getToken()) { showAuth(''); return; }
                  await Promise.all([loadStatus(), loadActivity(), loadLogs(), loadDb()]);
                }
                refreshAll();
                setInterval(() => { if (getToken()) loadActivity(); }, 3000);
                setInterval(() => { if (getToken()) loadStatus(); }, 10000);
                setInterval(() => { if (getToken() && document.getElementById('logAuto').checked) loadLogs(); }, 5000);
              </script>
            </body>
            </html>
            """;
}
