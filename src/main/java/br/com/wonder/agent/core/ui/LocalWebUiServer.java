package br.com.wonder.agent.core.ui;

import br.com.wonder.agent.core.db.DatabaseVersionReader;
import br.com.wonder.agent.core.poll.AgentOrchestrator;
import br.com.wonder.agent.core.provision.WildflyProvisioner;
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
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.InetSocketAddress;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Painel Web local embutido (zero dependências extras — usa jdk.httpserver).
 * Escuta exclusivamente em 127.0.0.1 para oferecer diagnóstico, logs e ações com 1 clique
 * ao time de suporte/TI no servidor Windows sem expor porta externa.
 */
@Slf4j
@ApplicationScoped
public class LocalWebUiServer {

    static final String CSRF_HEADER = "X-Wonder-Token";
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
    @Inject DatabaseVersionReader databaseVersionReader;

    @ConfigProperty(name = "agent.client-id", defaultValue = "CONFIGURE-ME")
    String clientId;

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
    private volatile String csrfToken;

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
            byte[] tokenBytes = new byte[32];
            new SecureRandom().nextBytes(tokenBytes);
            this.csrfToken = HexFormat.of().formatHex(tokenBytes);
            this.cachedStatus = null;

            InetSocketAddress addr = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port);
            HttpServer http = HttpServer.create(addr, 16);
            httpExecutor = Executors.newFixedThreadPool(4, r -> {
                Thread t = new Thread(r, "wonderagent-ui-http");
                t.setDaemon(true);
                return t;
            });
            actionExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "wonderagent-ui-action");
                t.setDaemon(true);
                return t;
            });
            statusExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "wonderagent-ui-status");
                t.setDaemon(true);
                return t;
            });
            http.setExecutor(httpExecutor);

            http.createContext("/", this::handleIndex);
            http.createContext("/api/status", this::handleStatus);
            http.createContext("/api/logs", this::handleLogs);
            http.createContext("/api/activity", this::handleActivity);
            http.createContext("/api/actions/poll", ex -> handleAction(ex, "Verificar atualização",
                    () -> orchestrator.pollNow(this::appendActivity)));
            http.createContext("/api/actions/provision", ex -> handleAction(ex, "Provisionar WildFly", () -> {
                try {
                    boolean changed = wildflyProvisioner.ensureLatestVersion(this::appendActivity);
                    if (!changed) appendActivity("WildFly já está na versão mais recente.");
                } catch (WildflyProvisioner.ProvisioningException e) {
                    appendActivity("ERRO no provisionamento: " + e.getMessage());
                }
            }));
            http.createContext("/api/actions/start", ex -> handleAction(ex, "Iniciar WildFly", () -> {
                appendActivity("Iniciando WildFly...");
                boolean ok = driver.start();
                appendActivity(ok ? "WildFly iniciado com sucesso." : "ERRO: WildFly não confirmou RUNNING no timeout.");
            }));
            http.createContext("/api/actions/stop", ex -> handleAction(ex, "Parar WildFly", () -> {
                appendActivity("Parando WildFly...");
                if (driver.stop()) {
                    appendActivity("WildFly parado com sucesso.");
                } else {
                    appendActivity("stop() expirou — tentando forceKill...");
                    boolean killed = driver.forceKill();
                    appendActivity(killed ? "WildFly encerrado forçadamente." : "AVISO: WildFly pode ainda estar rodando.");
                }
            }));

            http.start();
            this.server = http;
            this.activePort = http.getAddress().getPort();
            log.info("Painel web local disponível em http://127.0.0.1:{}", activePort);
            return true;
        } catch (IOException e) {
            log.warn("Não foi possível iniciar painel web local na porta {}: {}", port, e.getMessage());
            return false;
        }
    }

    public int getActivePort() {
        return activePort;
    }

    String getCsrfToken() {
        return csrfToken;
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
        String html = DASHBOARD_HTML.replace("__CSRF_TOKEN__", csrfToken != null ? csrfToken : "");
        sendText(ex, 200, "text/html; charset=utf-8", html);
    }

    private void handleStatus(HttpExchange ex) throws IOException {
        if (!requireValidHost(ex, true)) return;
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "Method Not Allowed"));
            return;
        }

        Map<String, Object> basePayload = resolveStatusSnapshotNonBlocking();
        Map<String, Object> payload = new LinkedHashMap<>(basePayload);
        payload.put("busy", actionBusy.get());
        payload.put("currentAction", currentAction);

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
        Optional<String> dbVersion = databaseVersionReader != null
                ? databaseVersionReader.readDbVersion()
                : Optional.empty();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("clientId", clientId);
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
        payload.put("dbVersion", dbVersion.orElse(null));
        payload.put("timestamp", Instant.now().toString());
        return new StatusSnapshot(Collections.unmodifiableMap(payload), System.currentTimeMillis());
    }

    private Map<String, Object> buildPendingStatusPayload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("clientId", clientId);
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
        payload.put("timestamp", Instant.now().toString());
        return payload;
    }

    private void handleLogs(HttpExchange ex) throws IOException {
        if (!requireValidHost(ex, true)) return;
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        int maxLines = parseLinesParam(ex.getRequestURI().getQuery(), 200);
        Path logFile = Path.of(agentHome, "logs", "agent.log");
        List<String> lines = tailLines(logFile, maxLines);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("path", logFile.toAbsolutePath().toString());
        payload.put("exists", Files.exists(logFile));
        payload.put("lines", lines);
        sendJson(ex, 200, payload);
    }

    private void handleActivity(HttpExchange ex) throws IOException {
        if (!requireValidHost(ex, true)) return;
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        List<String> snapshot;
        synchronized (activityLog) {
            snapshot = new ArrayList<>(activityLog);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("busy", actionBusy.get());
        payload.put("currentAction", currentAction);
        payload.put("lines", snapshot);
        sendJson(ex, 200, payload);
    }

    private void handleAction(HttpExchange ex, String label, Runnable task) throws IOException {
        if (!requireValidHost(ex, true)) return;
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        if (!isLocalOrigin(ex)) {
            sendJson(ex, 403, Map.of("error", "Forbidden origin"));
            return;
        }
        if (!hasValidCsrfToken(ex)) {
            sendJson(ex, 403, Map.of("error", "Invalid or missing CSRF token"));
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
                task.run();
                appendActivity("✓ Concluído: " + label);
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

    private boolean hasValidCsrfToken(HttpExchange ex) {
        String expected = this.csrfToken;
        String provided = ex.getRequestHeaders().getFirst(CSRF_HEADER);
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
     * Lê apenas o final do arquivo de log em blocos reversos (limitado a {@link #MAX_TAIL_BYTES}),
     * evitando carregar centenas de MB na memória quando {@code agent.log} cresce.
     */
    static List<String> tailLines(Path file, int maxLines) {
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

            String text = combined.toString(StandardCharsets.UTF_8);
            // Se não lemos desde o início do arquivo, descarta a primeira linha potencialmente truncada no meio
            if (pos > 0) {
                int firstNl = text.indexOf('\n');
                if (firstNl >= 0 && firstNl + 1 < text.length()) {
                    text = text.substring(firstNl + 1);
                }
            }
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
                main { max-width:1100px; margin:20px auto; padding:0 16px; display:grid; gap:16px; }
                .grid { display:grid; grid-template-columns:repeat(auto-fit,minmax(220px,1fr)); gap:12px; }
                .card { background:var(--card); border:1px solid var(--border); border-radius:10px; padding:16px; }
                .label { font-size:12px; color:var(--muted); text-transform:uppercase; letter-spacing:.04em; }
                .val { font-size:20px; font-weight:700; margin-top:6px; word-break:break-word; }
                .sub { font-size:12px; color:var(--muted); margin-top:4px; }
                .actions { display:flex; flex-wrap:wrap; gap:10px; }
                button { background:var(--pri); color:#fff; border:none; padding:10px 14px; border-radius:8px; cursor:pointer; font-weight:600; font-size:13px; }
                button.sec { background:#334155; }
                button.danger { background:#dc2626; }
                button:disabled { opacity:.5; cursor:not-allowed; }
                pre { background:#020617; border:1px solid var(--border); border-radius:8px; padding:12px; max-height:340px; overflow:auto; font-size:12px; line-height:1.45; margin:8px 0 0; white-space:pre-wrap; word-break:break-word; }
                .row { display:flex; justify-content:space-between; align-items:center; gap:8px; flex-wrap:wrap; }
                .kv { display:grid; grid-template-columns:180px 1fr; gap:6px 12px; font-size:13px; margin-top:10px; }
                .kv dt { color:var(--muted); }
                .kv dd { margin:0; word-break:break-all; }
              </style>
            </head>
            <body>
              <header>
                <div>
                  <h1>WonderAgent — Painel Local</h1>
                  <div class="sub" id="clientInfo">Carregando...</div>
                </div>
                <div>
                  <span id="stateBadge" class="badge warn">...</span>
                  <span id="healthBadge" class="badge warn">...</span>
                </div>
              </header>
              <main>
                <div class="grid">
                  <div class="card"><div class="label">Estado WildFly</div><div class="val" id="runtimeState">-</div><div class="sub" id="serviceMode">-</div></div>
                  <div class="card"><div class="label">Versão WAR</div><div class="val" id="installedVersion">-</div><div class="sub" id="healthDetails">-</div></div>
                  <div class="card"><div class="label">Versão Banco (Oracle)</div><div class="val" id="dbVersion">-</div><div class="sub">gerenciador.id_versaodb</div></div>
                  <div class="card"><div class="label">Versão Agente</div><div class="val" id="agentVersion">-</div><div class="sub" id="pollInterval">-</div></div>
                </div>

                <div class="card">
                  <div class="row">
                    <div class="label">Ações Rápidas</div>
                    <div class="sub" id="busyLabel">Pronto</div>
                  </div>
                  <div class="actions" style="margin-top:12px;">
                    <button onclick="runAction('/api/actions/poll')" id="btnPoll">Verificar Atualização Agora</button>
                    <button class="sec" onclick="runAction('/api/actions/provision')" id="btnProv">Provisionar WildFly</button>
                    <button class="sec" onclick="runAction('/api/actions/start')" id="btnStart">Iniciar WildFly</button>
                    <button class="danger" onclick="runAction('/api/actions/stop')" id="btnStop">Parar WildFly</button>
                    <button class="sec" onclick="refreshAll()">Atualizar Painel</button>
                  </div>
                  <pre id="activityBox">Nenhuma ação executada nesta sessão.</pre>
                </div>

                <div class="card">
                  <div class="row">
                    <div class="label">Logs do Agente (<span id="logPath">-</span>)</div>
                    <button class="sec" onclick="loadLogs()" style="padding:6px 10px;font-size:12px;">Recarregar Logs</button>
                  </div>
                  <pre id="logBox">Carregando logs...</pre>
                </div>

                <div class="card">
                  <div class="label">Configuração Ativa (somente leitura)</div>
                  <dl class="kv">
                    <dt>Client ID</dt><dd id="cfgClient">-</dd>
                    <dt>Servidor Central</dt><dd id="cfgCentral">-</dd>
                    <dt>Diretório do Agente</dt><dd id="cfgHome">-</dd>
                    <dt>WildFly Home</dt><dd id="cfgWf">-</dd>
                  </dl>
                </div>
              </main>
              <script>
                const CSRF_TOKEN = '__CSRF_TOKEN__';
                function setBadge(el, text, cls) { el.textContent = text; el.className = 'badge ' + cls; }
                function setButtonsDisabled(disabled) {
                  ['btnPoll','btnProv','btnStart','btnStop'].forEach(id => document.getElementById(id).disabled = disabled);
                }
                async function loadStatus() {
                  const r = await fetch('/api/status');
                  const d = await r.json();
                  document.getElementById('clientInfo').textContent = `Client: ${d.clientId} • Atualizado às ${new Date(d.timestamp).toLocaleTimeString()}`;
                  document.getElementById('runtimeState').textContent = d.runtimeState;
                  document.getElementById('serviceMode').textContent = d.serviceMode ? 'Modo Serviço Windows' : 'Modo Direto (standalone.bat)';
                  document.getElementById('installedVersion').textContent = d.installedVersion || '(não instalado)';
                  document.getElementById('healthDetails').textContent = d.healthy ? 'Health check OK' : (d.healthDetails || 'Indisponível');
                  document.getElementById('dbVersion').textContent = d.dbVersion || '(não configurado)';
                  document.getElementById('agentVersion').textContent = d.agentVersion;
                  document.getElementById('pollInterval').textContent = 'Poll: ' + d.pollInterval;
                  document.getElementById('cfgClient').textContent = d.clientId;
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
                  const r = await fetch('/api/activity');
                  const d = await r.json();
                  const box = document.getElementById('activityBox');
                  box.textContent = d.lines && d.lines.length ? d.lines.join('\\n') : 'Nenhuma ação executada nesta sessão.';
                  box.scrollTop = box.scrollHeight;
                  setButtonsDisabled(!!d.busy);
                  document.getElementById('busyLabel').textContent = d.busy ? ('Executando: ' + d.currentAction) : 'Pronto';
                }
                async function loadLogs() {
                  const r = await fetch('/api/logs?lines=200');
                  const d = await r.json();
                  document.getElementById('logPath').textContent = d.path;
                  const box = document.getElementById('logBox');
                  box.textContent = d.exists ? (d.lines.join('\\n') || '(log vazio)') : '(arquivo de log ainda não criado)';
                  box.scrollTop = box.scrollHeight;
                }
                async function runAction(url) {
                  setButtonsDisabled(true);
                  const r = await fetch(url, {
                    method: 'POST',
                    headers: { 'X-Wonder-Token': CSRF_TOKEN }
                  });
                  if (!r.ok) {
                    const err = await r.json().catch(() => ({}));
                    alert(err.error || ('Falha HTTP ' + r.status));
                  }
                  await loadActivity();
                }
                async function refreshAll() { await Promise.all([loadStatus(), loadActivity(), loadLogs()]); }
                refreshAll();
                setInterval(() => { loadActivity(); }, 3000);
                setInterval(() => { loadStatus(); }, 10000);
              </script>
            </body>
            </html>
            """;
}
