package br.com.wonder.agent.core.update;

import br.com.wonder.agent.model.config.DesiredState;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentSelfUpdaterTest {

    @TempDir Path tempDir;

    HttpServer server;
    int port;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void checkAndApply_quandoVersaoIgual_naoDisparaAtualizacao() throws Exception {
        List<List<String>> launched = new ArrayList<>();
        AgentSelfUpdater updater = configuredUpdater(launched, true);

        DesiredState desired = new DesiredState(
                "wnfe", "2.0.0", "http://repo/wnfe.war", "wildfly", null, null,
                "1.0.0", "http://127.0.0.1:" + port + "/wonderagent.exe", null);

        boolean triggered = updater.checkAndApply(desired, msg -> {});

        assertThat(triggered).isFalse();
        assertThat(launched).isEmpty();
    }

    @Test
    void applyUpdate_baixaValidaSha256GeraScriptComRollbackEDisparaPowerShell() throws Exception {
        byte[] payload = "MZ-fake-windows-pe-binary-v2".getBytes(StandardCharsets.UTF_8);
        server.createContext("/wonderagent-2.0.0.exe", ex -> {
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.getResponseBody().close();
        });

        Path tmpFile = tempDir.resolve("expected.bin");
        Files.write(tmpFile, payload);
        String expectedSha256 = AgentSelfUpdater.sha256(tmpFile);

        Path targetExe = tempDir.resolve("wonderagent.exe");
        Files.writeString(targetExe, "old-binary");

        List<List<String>> launched = new ArrayList<>();
        AgentSelfUpdater updater = configuredUpdater(launched, true);

        boolean triggered = updater.applyUpdate(
                "2.0.0",
                "http://127.0.0.1:" + port + "/wonderagent-2.0.0.exe",
                expectedSha256,
                targetExe,
                msg -> {});

        assertThat(triggered).isTrue();
        assertThat(launched).hasSize(1);
        assertThat(launched.get(0)).contains("powershell.exe", "-ExecutionPolicy", "Bypass", "-File");

        Path scriptPath = tempDir.resolve("downloads").resolve("apply-agent-update.ps1");
        assertThat(scriptPath).exists();
        String script = Files.readString(scriptPath);
        assertThat(script).contains("Backup criado");
        assertThat(script).contains("iniciando rollback");
        assertThat(script).contains("WonderAgentService.exe");
        assertThat(script).contains(targetExe.toAbsolutePath().toString());
    }

    @Test
    void applyUpdate_quandoSha256Diverge_falhaERemoveArquivoBaixado() throws Exception {
        byte[] payload = "corrupted-binary".getBytes(StandardCharsets.UTF_8);
        server.createContext("/bad.exe", ex -> {
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.getResponseBody().close();
        });

        Path targetExe = tempDir.resolve("wonderagent.exe");
        Files.writeString(targetExe, "old-binary");

        List<List<String>> launched = new ArrayList<>();
        AgentSelfUpdater updater = configuredUpdater(launched, true);

        assertThatThrownBy(() -> updater.applyUpdate(
                "2.0.1",
                "http://127.0.0.1:" + port + "/bad.exe",
                "0000000000000000000000000000000000000000000000000000000000000000",
                targetExe,
                msg -> {}))
                .isInstanceOf(AgentSelfUpdater.SelfUpdateException.class)
                .hasMessageContaining("SHA-256 inválido");

        assertThat(launched).isEmpty();
        assertThat(tempDir.resolve("downloads").resolve("wonderagent-2.0.1.exe")).doesNotExist();
    }

    @Test
    void desiredState_deserializaJsonLegadoSemCamposDeAutoUpdateEJsonNovo() throws Exception {
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new ParameterNamesModule())
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

        String legacyJson = """
                {
                  "artifactId": "wnfe-war",
                  "version": "1.42.0",
                  "warUrl": "http://repo/wnfe.war",
                  "runtimeType": "wildfly",
                  "wildflyVersion": "1.0.0"
                }
                """;
        DesiredState legacy = mapper.readValue(legacyJson, DesiredState.class);
        assertThat(legacy.version()).isEqualTo("1.42.0");
        assertThat(legacy.agentVersion()).isNull();
        assertThat(legacy.agentUrl()).isNull();

        String newJson = """
                {
                  "artifactId": "wnfe-war",
                  "version": "1.42.0",
                  "warUrl": "http://repo/wnfe.war",
                  "runtimeType": "wildfly",
                  "wildflyVersion": "1.0.0",
                  "agentVersion": "1.2.0",
                  "agentUrl": "https://repo/wonderagent-1.2.0.exe",
                  "agentSha256": "abcdef"
                }
                """;
        DesiredState updated = mapper.readValue(newJson, DesiredState.class);
        assertThat(updated.agentVersion()).isEqualTo("1.2.0");
        assertThat(updated.agentUrl()).isEqualTo("https://repo/wonderagent-1.2.0.exe");
        assertThat(updated.agentSha256()).isEqualTo("abcdef");
    }

    private AgentSelfUpdater configuredUpdater(List<List<String>> launched, boolean windows) throws Exception {
        AgentSelfUpdater u = new AgentSelfUpdater(launched::add, windows);
        setField(u, "currentVersion", "1.0.0");
        setField(u, "agentHome", tempDir.toString());
        setField(u, "centralUrl", "https://deploy.wonder.com.br");
        setField(u, "jwtToken", Optional.empty());
        setField(u, "selfUpdateEnabled", true);
        setField(u, "tempDir", tempDir.resolve("downloads").toString());
        setField(u, "repositoryUrl", Optional.empty());
        setField(u, "repositoryUsername", Optional.empty());
        setField(u, "repositoryPassword", Optional.empty());
        return u;
    }

    private void setField(Object target, String name, Object value) throws Exception {
        var f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
