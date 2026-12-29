package br.com.wonder.agent.central;

import br.com.wonder.agent.core.identity.AgentIdentity;
import br.com.wonder.agent.model.config.DesiredState;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpCentralClientTest {

    HttpServer server;
    HttpCentralClient client;
    final AtomicInteger status = new AtomicInteger(200);
    final AtomicReference<String> body = new AtomicReference<>("");
    final AtomicReference<String> authHeader = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            authHeader.set(ex.getRequestHeaders().getFirst("Authorization"));
            byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
            int code = status.get();
            ex.sendResponseHeaders(code, code == 204 ? -1 : bytes.length);
            if (code != 204) ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.start();

        client = new HttpCentralClient();
        client.centralUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        client.identity = AgentIdentity.of("abc", "tok-123");
        client.connectTimeoutMs = 2000;
        client.readTimeoutMs = 2000;
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void fetchDesiredState_204_retornaVazio() {
        status.set(204);
        assertThat(client.fetchDesiredState("abc")).isEmpty();
        assertThat(authHeader.get()).isEqualTo("Bearer tok-123");
    }

    @Test
    void fetchDesiredState_200_desserializa() {
        body.set("{\"artifactId\":\"wnfe-war\",\"version\":\"1.42.3\",\"warUrl\":\"http://x/a.war\",\"campoNovo\":1}");
        Optional<DesiredState> desired = client.fetchDesiredState("abc");
        assertThat(desired).isPresent();
        assertThat(desired.get().version()).isEqualTo("1.42.3");
    }

    @Test
    void fetchDesiredState_401_lancaComStatusEDica() {
        status.set(401);
        assertThatThrownBy(() -> client.fetchDesiredState("abc"))
                .isInstanceOf(HttpCentralClient.CentralClientException.class)
                .hasMessageContaining("401")
                .hasMessageContaining("token inválido")
                .satisfies(e -> assertThat(((HttpCentralClient.CentralClientException) e).httpStatus()).isEqualTo(401));
    }

    @Test
    void semToken_naoEnviaAuthorization() {
        client.identity = AgentIdentity.of("abc", null);
        status.set(204);
        client.fetchDesiredState("abc");
        assertThat(authHeader.get()).isNull();
    }
}
