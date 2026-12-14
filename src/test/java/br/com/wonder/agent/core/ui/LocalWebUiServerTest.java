package br.com.wonder.agent.core.ui;

import br.com.wonder.agent.core.db.DatabaseVersionReader;
import br.com.wonder.agent.core.poll.AgentOrchestrator;
import br.com.wonder.agent.core.provision.WildflyProvisioner;
import br.com.wonder.agent.model.deploy.HealthStatus;
import br.com.wonder.agent.model.driver.RuntimeDriver;
import br.com.wonder.agent.model.state.RuntimeState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class LocalWebUiServerTest {

    @TempDir Path tempDir;

    @Mock AgentOrchestrator orchestrator;
    @Mock RuntimeDriver driver;
    @Mock WildflyProvisioner wildflyProvisioner;
    @Mock DatabaseVersionReader databaseVersionReader;

    LocalWebUiServer uiServer;
    HttpClient http;

    @BeforeEach
    void setUp() throws Exception {
        uiServer = new LocalWebUiServer();
        setField(uiServer, "orchestrator", orchestrator);
        setField(uiServer, "driver", driver);
        setField(uiServer, "wildflyProvisioner", wildflyProvisioner);
        setField(uiServer, "databaseVersionReader", databaseVersionReader);
        setField(uiServer, "clientId", "cliente-teste");
        setField(uiServer, "agentVersion", "1.0.0");
        setField(uiServer, "centralUrl", "https://deploy.wonder.com.br");
        setField(uiServer, "pollInterval", "PT300S");
        setField(uiServer, "agentHome", tempDir.toString());
        setField(uiServer, "wildflyHome", tempDir.resolve("wildfly").toString());
        setField(uiServer, "serviceMode", true);
        setField(uiServer, "uiEnabled", true);
        setField(uiServer, "configuredPort", 0);

        assertThat(uiServer.start(0)).isTrue();
        http = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        uiServer.stop();
    }

    @Test
    void getIndex_retornaHtmlDoPainelComCsrfTokenEmbutido() throws Exception {
        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(uri("/")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).contains("WonderAgent — Painel Local");
        assertThat(resp.body()).contains(uiServer.getCsrfToken());
        assertThat(resp.body()).doesNotContain("__CSRF_TOKEN__");
    }

    @Test
    void getStatus_retornaJsonComEstadoVersaoEDbVersionEReutilizaCacheDentroDoTtl() throws Exception {
        when(driver.detectState()).thenReturn(RuntimeState.RUNNING);
        when(driver.getInstalledVersion()).thenReturn("1.42.3");
        when(driver.healthCheck()).thenReturn(HealthStatus.ok());
        when(databaseVersionReader.readDbVersion()).thenReturn(Optional.of("42"));

        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(uri("/api/status")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).contains("\"clientId\":\"cliente-teste\"");
        assertThat(resp.body()).contains("\"runtimeState\":\"RUNNING\"");
        assertThat(resp.body()).contains("\"installedVersion\":\"1.42.3\"");
        assertThat(resp.body()).contains("\"dbVersion\":\"42\"");
        assertThat(resp.body()).contains("\"healthy\":true");

        // Segunda chamada imediata usa o snapshot em cache sem acionar healthCheck() de novo
        HttpResponse<String> resp2 = http.send(
                HttpRequest.newBuilder(uri("/api/status")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(resp2.statusCode()).isEqualTo(200);
        verify(driver, times(1)).healthCheck();
    }

    @Test
    void getLogs_retornaUltimasLinhasDoAgentLogMesmoEmArquivoGrande() throws Exception {
        Path logsDir = tempDir.resolve("logs");
        Files.createDirectories(logsDir);
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 1500; i++) {
            sb.append("2026-12-14 INFO [wonderagent] linha de log número ").append(i).append("\r\n");
        }
        Path logFile = logsDir.resolve("agent.log");
        Files.writeString(logFile, sb.toString(), StandardCharsets.UTF_8);

        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(uri("/api/logs?lines=20")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).contains("linha de log número 1500");
        assertThat(resp.body()).contains("linha de log número 1481");
        assertThat(resp.body()).doesNotContain("linha de log número 1480\"");

        List<String> tailed = LocalWebUiServer.tailLines(logFile, 3);
        assertThat(tailed).hasSize(3);
        assertThat(tailed.get(2)).endsWith("1500");
    }

    @Test
    void postPoll_comOriginLocalETokenCsrf_executaPollNowDeFormaAssincrona() throws Exception {
        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(uri("/api/actions/poll"))
                        .header("Origin", "http://127.0.0.1:" + uiServer.getActivePort())
                        .header(LocalWebUiServer.CSRF_HEADER, uiServer.getCsrfToken())
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(202);
        verify(orchestrator, timeout(2000)).pollNow(any());
    }

    @Test
    void postAction_semOriginOuComOriginExternoOuSemTokenCsrf_retorna403() throws Exception {
        // 1. Origin externo
        HttpResponse<String> externalOrigin = http.send(
                HttpRequest.newBuilder(uri("/api/actions/poll"))
                        .header("Origin", "https://evil.example.com")
                        .header(LocalWebUiServer.CSRF_HEADER, uiServer.getCsrfToken())
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(externalOrigin.statusCode()).isEqualTo(403);

        // 2. Origin ausente
        HttpResponse<String> missingOrigin = http.send(
                HttpRequest.newBuilder(uri("/api/actions/poll"))
                        .header(LocalWebUiServer.CSRF_HEADER, uiServer.getCsrfToken())
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(missingOrigin.statusCode()).isEqualTo(403);

        // 3. Token CSRF ausente ou inválido
        HttpResponse<String> badCsrf = http.send(
                HttpRequest.newBuilder(uri("/api/actions/poll"))
                        .header("Origin", "http://127.0.0.1:" + uiServer.getActivePort())
                        .header(LocalWebUiServer.CSRF_HEADER, "token-invalido")
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(badCsrf.statusCode()).isEqualTo(403);
    }

    @Test
    void getLogsEStatus_comHostHeaderDnsRebinding_retorna403() throws Exception {
        try (Socket sock = new Socket("127.0.0.1", uiServer.getActivePort())) {
            OutputStream out = sock.getOutputStream();
            String rawReq = "GET /api/logs HTTP/1.1\r\n"
                    + "Host: rebind.attacker.example:" + uiServer.getActivePort() + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(rawReq.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
            String statusLine = reader.readLine();
            assertThat(statusLine).contains("403");
        }
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + uiServer.getActivePort() + path);
    }

    private void setField(Object target, String name, Object value) throws Exception {
        var f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
