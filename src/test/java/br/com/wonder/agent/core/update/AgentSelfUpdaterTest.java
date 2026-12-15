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
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentSelfUpdaterTest {

    @TempDir Path tempDir;

    HttpServer server;
    int port;

    HttpServer externalServer;
    int externalPort;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        server.start();

        externalServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        externalPort = externalServer.getAddress().getPort();
        externalServer.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        externalServer.stop(0);
    }

    @Test
    void checkAndApply_quandoVersaoIgual_naoDisparaAtualizacao() throws Exception {
        List<List<String>> launched = new ArrayList<>();
        AgentSelfUpdater updater = configuredUpdater(launched, true);

        DesiredState desired = new DesiredState(
                "wnfe", "2.0.0", "http://repo/wnfe.war", "wildfly", null, null,
                "1.0.0", "http://127.0.0.1:" + port + "/wonderagent.exe",
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");

        boolean triggered = updater.checkAndApply(desired, msg -> {});

        assertThat(triggered).isFalse();
        assertThat(launched).isEmpty();
    }

    @Test
    void checkAndApply_quandoSha256Ausente_recusaAutoUpdateAutomatico() throws Exception {
        List<List<String>> launched = new ArrayList<>();
        AgentSelfUpdater updater = configuredUpdater(launched, true);

        DesiredState desired = new DesiredState(
                "wnfe", "2.0.0", "http://repo/wnfe.war", "wildfly", null, null,
                "1.2.0", "http://127.0.0.1:" + port + "/wonderagent-1.2.0.exe", null);

        List<String> messages = new ArrayList<>();
        boolean triggered = updater.checkAndApply(desired, messages::add);

        assertThat(triggered).isFalse();
        assertThat(launched).isEmpty();
        assertThat(messages).anyMatch(m -> m.contains("agentSha256"));
    }

    @Test
    void applyUpdate_semSha256EUrlForaDeOrigemConfiavel_recusaDownload() throws Exception {
        Path targetExe = tempDir.resolve("wonderagent.exe");
        Files.writeString(targetExe, "old-binary");

        List<List<String>> launched = new ArrayList<>();
        AgentSelfUpdater updater = configuredUpdater(launched, true);

        assertThatThrownBy(() -> updater.applyUpdate(
                "manual",
                "http://127.0.0.1:" + externalPort + "/untrusted.exe",
                null,
                targetExe,
                msg -> {}))
                .isInstanceOf(AgentSelfUpdater.SelfUpdateException.class)
                .hasMessageContaining("sem SHA-256 recusada");
    }

    @Test
    void applyUpdate_baixaValidaSha256GeraScriptComRollbackEDisparaForaDaArvoreViaWmi() throws Exception {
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
        assertThat(launched.get(0)).contains("powershell.exe", "-ExecutionPolicy", "Bypass", "-Command");
        assertThat(String.join(" ", launched.get(0)))
                .contains("Invoke-CimMethod -ClassName Win32_Process -MethodName Create");

        Path scriptPath = tempDir.resolve("downloads").resolve("apply-agent-update.ps1");
        assertThat(scriptPath).exists();
        byte[] rawBytes = Files.readAllBytes(scriptPath);
        // Garante UTF-8 BOM (EF BB BF) para compatibilidade com Windows PowerShell 5.1
        assertThat(rawBytes).startsWith((byte) 0xEF, (byte) 0xBB, (byte) 0xBF);

        String script = Files.readString(scriptPath, StandardCharsets.UTF_8);
        assertThat(script).contains("Backup criado");
        assertThat(script).contains("Confirm-AgentHealthyBoot");
        assertThat(script).contains(".boot-healthy");
        assertThat(script).contains("iniciando rollback");
        assertThat(script).doesNotContain("—");
        assertThat(script).contains("WonderAgentService.exe");
        assertThat(script).contains(targetExe.toAbsolutePath().toString());
    }

    @Test
    void renderUpdateScript_comCaminhosAscii_geraTemplate100PorCentoAscii() {
        String rendered = AgentSelfUpdater.renderUpdateScript(
                Path.of("C:/ProgramData/WonderAgent/wonderagent.exe"),
                Path.of("C:/ProgramData/WonderAgent/downloads/wonderagent-1.2.0.exe"),
                Path.of("C:/ProgramData/WonderAgent"),
                Path.of("C:/ProgramData/WonderAgent/logs/self-update.log"),
                "WonderAgent",
                1234L
        );
        assertThat(rendered.chars().allMatch(ch -> ch < 128))
                .as("Template PowerShell deve ser estritamente ASCII para evitar mojibake em CP1252")
                .isTrue();
    }

    @Test
    void applyUpdate_semSha256ComRedirectParaOutraOrigem_recusaAtualizacao() throws Exception {
        server.createContext("/redir-no-sha.exe", ex -> {
            ex.getResponseHeaders().set("Location", "http://127.0.0.1:" + externalPort + "/untrusted.exe");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        byte[] payload = "MZ-untrusted".getBytes(StandardCharsets.UTF_8);
        externalServer.createContext("/untrusted.exe", ex -> {
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.getResponseBody().close();
        });

        Path targetExe = tempDir.resolve("wonderagent.exe");
        Files.writeString(targetExe, "old-binary");

        List<List<String>> launched = new ArrayList<>();
        AgentSelfUpdater updater = configuredUpdater(launched, true);
        setField(updater, "centralUrl", "http://127.0.0.1:" + port);

        assertThatThrownBy(() -> updater.applyUpdate(
                "manual",
                "http://127.0.0.1:" + port + "/redir-no-sha.exe",
                null,
                targetExe,
                msg -> {}))
                .isInstanceOf(AgentSelfUpdater.SelfUpdateException.class)
                .hasMessageContaining("redirecionamento para origem não confiável");
        assertThat(launched).isEmpty();
    }

    @Test
    void checkAndApply_quandoProbeVersionRetornaVazio_falhaENaoDisparaScript() throws Exception {
        byte[] payload = "MZ-silent-binary".getBytes(StandardCharsets.UTF_8);
        server.createContext("/silent.exe", ex -> {
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.getResponseBody().close();
        });
        Path tmp = tempDir.resolve("silent.bin");
        Files.write(tmp, payload);
        String sha = AgentSelfUpdater.sha256(tmp);
        Files.writeString(tempDir.resolve("wonderagent.exe"), "old-binary");

        List<List<String>> launched = new ArrayList<>();
        AgentSelfUpdater updater = new AgentSelfUpdater(launched::add, (exe, dir) -> "", Clock.systemUTC(), true);
        configureFields(updater);

        DesiredState desired = new DesiredState(
                "wnfe", "2.0.0", "http://repo/wnfe.war", "wildfly", null, null,
                "1.2.0", "http://127.0.0.1:" + port + "/silent.exe", sha);

        assertThat(updater.checkAndApply(desired, msg -> {})).isFalse();
        assertThat(launched).isEmpty();
    }

    @Test
    void attachAuthHeader_comparaOrigemExataENaoVazaEmPrefixoEnganosoNemRedirectExterno() throws Exception {
        byte[] payload = "MZ-redirected-binary".getBytes(StandardCharsets.UTF_8);
        Path tmpFile = tempDir.resolve("redir.bin");
        Files.write(tmpFile, payload);
        String expectedSha256 = AgentSelfUpdater.sha256(tmpFile);

        AtomicReference<String> centralAuthSeen = new AtomicReference<>();
        AtomicReference<String> externalAuthSeen = new AtomicReference<>();

        server.createContext("/agent.exe", ex -> {
            centralAuthSeen.set(ex.getRequestHeaders().getFirst("Authorization"));
            ex.getResponseHeaders().set("Location", "http://127.0.0.1:" + externalPort + "/bucket/agent.exe");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        externalServer.createContext("/bucket/agent.exe", ex -> {
            externalAuthSeen.set(ex.getRequestHeaders().getFirst("Authorization"));
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.getResponseBody().close();
        });

        Path targetExe = tempDir.resolve("wonderagent.exe");
        Files.writeString(targetExe, "old-binary");

        List<List<String>> launched = new ArrayList<>();
        AgentSelfUpdater updater = configuredUpdater(launched, true);
        setField(updater, "centralUrl", "http://127.0.0.1:" + port);
        setField(updater, "jwtToken", Optional.of("secret-jwt"));

        // 1) Prefixo falso de host não deve receber o Bearer JWT
        HttpRequest.Builder spoofReq = HttpRequest.newBuilder(URI.create("https://deploy.wonder.com.br.attacker.net/x.exe"));
        setField(updater, "centralUrl", "https://deploy.wonder.com.br");
        updater.attachAuthHeaderIfMatching(URI.create("https://deploy.wonder.com.br.attacker.net/x.exe"), spoofReq);
        assertThat(spoofReq.build().headers().firstValue("Authorization")).isEmpty();

        // 2) Redirect para outra origem (porta diferente) não deve propagar Authorization
        setField(updater, "centralUrl", "http://127.0.0.1:" + port);
        boolean triggered = updater.applyUpdate(
                "2.1.0",
                "http://127.0.0.1:" + port + "/agent.exe",
                expectedSha256,
                targetExe,
                msg -> {});

        assertThat(triggered).isTrue();
        assertThat(centralAuthSeen.get()).isEqualTo("Bearer secret-jwt");
        assertThat(externalAuthSeen.get()).isNull();
    }

    @Test
    void checkAndApply_aplicaBackoffAposTentativaAnteriorERecusaVersaoEmpacotadaDivergente() throws Exception {
        byte[] payload = "MZ-binary-wrong-version".getBytes(StandardCharsets.UTF_8);
        server.createContext("/wonderagent-1.2.0.exe", ex -> {
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.getResponseBody().close();
        });

        Path tmpFile = tempDir.resolve("v120.bin");
        Files.write(tmpFile, payload);
        String sha256 = AgentSelfUpdater.sha256(tmpFile);

        Files.writeString(tempDir.resolve("wonderagent.exe"), "old-binary");

        List<List<String>> launched = new ArrayList<>();
        Instant t0 = Instant.parse("2026-12-14T12:00:00Z");
        AtomicReference<Instant> nowRef = new AtomicReference<>(t0);
        Clock testClock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return nowRef.get(); }
        };

        // Probe reporta 1.1.0 quando o central pediu 1.2.0 → deve recusar e gravar tentativa para backoff
        AgentSelfUpdater mismatchUpdater = new AgentSelfUpdater(
                launched::add, (exe, dir) -> "1.1.0", testClock, true);
        configureFields(mismatchUpdater);

        DesiredState desired = new DesiredState(
                "wnfe", "2.0.0", "http://repo/wnfe.war", "wildfly", null, null,
                "1.2.0", "http://127.0.0.1:" + port + "/wonderagent-1.2.0.exe", sha256);

        assertThat(mismatchUpdater.checkAndApply(desired, msg -> {})).isFalse();
        assertThat(launched).isEmpty();

        // Próximo poll 5 minutos depois: deve pular por backoff sem nem tentar aplicar novamente
        nowRef.set(t0.plus(Duration.ofMinutes(5)));
        AgentSelfUpdater validProbeUpdater = new AgentSelfUpdater(
                launched::add, (exe, dir) -> "1.2.0", testClock, true);
        configureFields(validProbeUpdater);

        List<String> backoffMsgs = new ArrayList<>();
        assertThat(validProbeUpdater.checkAndApply(desired, backoffMsgs::add)).isFalse();
        assertThat(launched).isEmpty();
        assertThat(backoffMsgs).anyMatch(m -> m.contains("backoff"));

        // Após expirar 1h de backoff, nova tentativa com probe válido deve suceder
        nowRef.set(t0.plus(Duration.ofMinutes(65)));
        assertThat(validProbeUpdater.checkAndApply(desired, msg -> {})).isTrue();
        assertThat(launched).hasSize(1);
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

    @Test
    void extractVersionFromProbeOutput_ignoraLinhasDeLogQuarkusERetornaVersaoLimpa() {
        String raw = """
                2026-12-14 17:35:06,915 INFO  [io.quarkus] (main) wonderagent 1.2.0 started
                1.2.0
                2026-12-14 17:35:07,081 INFO  [io.quarkus] (main) wonderagent stopped in 0.022s
                """;
        assertThat(AgentSelfUpdater.extractVersionFromProbeOutput(raw)).isEqualTo("1.2.0");
    }

    @Test
    void isDowngradeEScriptDeDowngrade_naoExigeBootMarkerEMantemTemplateAscii() throws Exception {
        assertThat(AgentSelfUpdater.isDowngrade("1.2.0", "1.1.9")).isTrue();
        assertThat(AgentSelfUpdater.isDowngrade("1.1.0", "1.1.0-SNAPSHOT")).isTrue();
        assertThat(AgentSelfUpdater.isDowngrade("1.1.0", "1.1.0")).isFalse();
        assertThat(AgentSelfUpdater.isDowngrade("1.1.0", "1.2.0")).isFalse();
        assertThat(AgentSelfUpdater.isDowngrade("1.1.0", "manual")).isFalse();

        byte[] payload = "MZ-downgrade-binary".getBytes(StandardCharsets.UTF_8);
        server.createContext("/wonderagent-0.9.0.exe", ex -> {
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.getResponseBody().close();
        });
        Path tmp = tempDir.resolve("v090.bin");
        Files.write(tmp, payload);
        String sha = AgentSelfUpdater.sha256(tmp);
        Path targetExe = tempDir.resolve("wonderagent.exe");
        Files.writeString(targetExe, "v1.0.0-binary");

        List<List<String>> launched = new ArrayList<>();
        AgentSelfUpdater updater = configuredUpdater(launched, true);

        boolean triggered = updater.applyUpdate(
                "0.9.0",
                "http://127.0.0.1:" + port + "/wonderagent-0.9.0.exe",
                sha,
                targetExe,
                msg -> {});

        assertThat(triggered).isTrue();
        String script = Files.readString(tempDir.resolve("downloads").resolve("apply-agent-update.ps1"), StandardCharsets.UTF_8);
        assertThat(script).contains("$RequireBootMarker = $false");
        String withoutBom = script.startsWith("\uFEFF") ? script.substring(1) : script;
        // Se tempDir for ASCII, o script inteiro deve continuar 100% ASCII
        if (tempDir.toString().chars().allMatch(c -> c < 128)) {
            assertThat(withoutBom.chars().allMatch(c -> c < 128)).isTrue();
        }
    }

    @Test
    void runVersionProbeCommand_quandoBinarioTravaComStdoutAberto_respeitaTimeoutEEncerraProcesso() {
        if (!System.getProperty("os.name", "").toLowerCase().contains("linux")) {
            return;
        }
        long start = System.currentTimeMillis();
        assertThatThrownBy(() -> AgentSelfUpdater.runVersionProbeCommand(
                List.of("sh", "-c", "sleep 10"),
                tempDir,
                300L))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("Timeout");
        assertThat(System.currentTimeMillis() - start).isLessThan(3000L);
    }

    @Test
    void applyUpdate_comTargetEmOutroDiretorioETempDirCustomizado_restringeAclDoTempDirEUsaBootMarkerDoTarget()
            throws Exception {
        byte[] payload = "MZ-target-dir-binary".getBytes(StandardCharsets.UTF_8);
        server.createContext("/wonderagent-2.2.0.exe", ex -> {
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.getResponseBody().close();
        });
        Path tmp = tempDir.resolve("v220.bin");
        Files.write(tmp, payload);
        String sha = AgentSelfUpdater.sha256(tmp);

        // Simula CWD / agentHome incorreto (ex: C:\Windows\System32\wonderagent-data) e tempDir fora de agentHome
        Path wrongCwdHome = Files.createDirectories(tempDir.resolve("System32").resolve("wonderagent-data"));
        Path realInstallDir = Files.createDirectories(tempDir.resolve("ProgramData").resolve("WonderAgent"));
        Path customTempDir = tempDir.resolve("custom-staging");
        Path targetExe = realInstallDir.resolve("wonderagent.exe");
        Files.writeString(targetExe, "old-binary");

        List<List<String>> launched = new ArrayList<>();
        List<Path> hardenedDirs = new ArrayList<>();
        AgentSelfUpdater updater = new AgentSelfUpdater(
                launched::add,
                (exe, dir) -> "2.2.0",
                Clock.systemUTC(),
                hardenedDirs::add,
                true
        );
        configureFields(updater);
        setField(updater, "agentHome", wrongCwdHome.toString());
        setField(updater, "tempDir", customTempDir.toString());

        boolean triggered = updater.applyUpdate(
                "2.2.0",
                "http://127.0.0.1:" + port + "/wonderagent-2.2.0.exe",
                sha,
                targetExe,
                msg -> {});

        assertThat(triggered).isTrue();
        assertThat(hardenedDirs).containsExactly(customTempDir.toAbsolutePath().normalize());

        String script = Files.readString(customTempDir.resolve("apply-agent-update.ps1"), StandardCharsets.UTF_8);
        Path expectedBootMarker = realInstallDir.resolve(AgentSelfUpdater.BOOT_HEALTHY_MARKER_NAME)
                .toAbsolutePath().normalize();
        Path expectedLogFile = realInstallDir.resolve("logs").resolve("self-update.log")
                .toAbsolutePath().normalize();
        assertThat(script).contains(expectedBootMarker.toString());
        assertThat(script).contains(expectedLogFile.toString());
        assertThat(script).doesNotContain(wrongCwdHome.toString());
    }

    @Test
    void applyUpdate_quandoRestricaoDeAclDoStagingFalha_abortaFailClosedAntesDoDownload() throws Exception {
        AtomicBoolean downloadAttempted = new AtomicBoolean(false);
        server.createContext("/never-called.exe", ex -> {
            downloadAttempted.set(true);
            ex.sendResponseHeaders(200, 2);
            ex.getResponseBody().write(new byte[]{'M', 'Z'});
            ex.getResponseBody().close();
        });

        Path targetExe = tempDir.resolve("wonderagent.exe");
        Files.writeString(targetExe, "old");

        List<List<String>> launched = new ArrayList<>();
        AgentSelfUpdater updater = new AgentSelfUpdater(
                launched::add,
                null,
                Clock.systemUTC(),
                dir -> { throw new java.io.IOException("icacls falhou (codigo 5)"); },
                true
        );
        configureFields(updater);

        assertThatThrownBy(() -> updater.applyUpdate(
                "manual",
                "http://127.0.0.1:" + port + "/never-called.exe",
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                targetExe,
                msg -> {}))
                .isInstanceOf(AgentSelfUpdater.SelfUpdateException.class)
                .hasMessageContaining("restringir permissões do diretório de staging");

        assertThat(downloadAttempted.get()).isFalse();
        assertThat(launched).isEmpty();
    }

    private AgentSelfUpdater configuredUpdater(List<List<String>> launched, boolean windows) throws Exception {
        AgentSelfUpdater u = new AgentSelfUpdater(launched::add, windows);
        configureFields(u);
        return u;
    }

    private void configureFields(AgentSelfUpdater u) throws Exception {
        setField(u, "currentVersion", "1.0.0");
        setField(u, "agentHome", tempDir.toString());
        setField(u, "centralUrl", "https://deploy.wonder.com.br");
        setField(u, "jwtToken", Optional.empty());
        setField(u, "selfUpdateEnabled", true);
        setField(u, "tempDir", tempDir.resolve("downloads").toString());
        setField(u, "repositoryUrl", Optional.empty());
        setField(u, "repositoryUsername", Optional.empty());
        setField(u, "repositoryPassword", Optional.empty());
    }

    private void setField(Object target, String name, Object value) throws Exception {
        var f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
