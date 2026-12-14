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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.timeout;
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
    void getIndex_retornaHtmlDoPainel() throws Exception {
        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(uri("/")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).contains("WonderAgent — Painel Local");
    }

    @Test
    void getStatus_retornaJsonComEstadoVersaoEDbVersion() throws Exception {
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
    }

    @Test
    void getLogs_retornaUltimasLinhasDoAgentLog() throws Exception {
        Path logsDir = tempDir.resolve("logs");
        Files.createDirectories(logsDir);
        Files.writeString(logsDir.resolve("agent.log"), "linha 1\nlinha 2\nlinha 3\n");

        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(uri("/api/logs?lines=20")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).contains("linha 1");
        assertThat(resp.body()).contains("linha 3");
    }

    @Test
    void postPoll_executaPollNowDeFormaAssincrona() throws Exception {
        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(uri("/api/actions/poll"))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(202);
        verify(orchestrator, timeout(2000)).pollNow(any());
    }

    @Test
    void postAction_comOriginExterno_retorna403() throws Exception {
        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(uri("/api/actions/poll"))
                        .header("Origin", "https://evil.example.com")
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(403);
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
