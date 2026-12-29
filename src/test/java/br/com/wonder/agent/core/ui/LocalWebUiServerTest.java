package br.com.wonder.agent.core.ui;

import br.com.wonder.agent.core.config.AgentConfigInitializer;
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
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.never;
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
        setField(uiServer, "configInitializer", new AgentConfigInitializer());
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
    void getIndex_naoVazaTokenNoHtmlEGravaUiTokenComPermissaoRestrita() throws Exception {
        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(uri("/")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).contains("WonderAgent — Painel Local");
        // Segredo administrativo NÃO pode estar no HTML público (evita leitura por usuário RDP comum)
        assertThat(resp.body()).doesNotContain(uiServer.getAuthToken());

        Path tokenFile = uiServer.tokenFilePath();
        assertThat(tokenFile).exists();
        assertThat(Files.readString(tokenFile).trim()).isEqualTo(uiServer.getAuthToken());
        if (Files.getFileAttributeView(tokenFile, PosixFileAttributeView.class) != null) {
            assertThat(Files.getPosixFilePermissions(tokenFile)).containsExactlyInAnyOrder(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE
            );
        }
    }

    @Test
    void getStatusELogs_semTokenAdministrativo_retorna401() throws Exception {
        HttpResponse<String> statusResp = http.send(
                HttpRequest.newBuilder(uri("/api/status")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(statusResp.statusCode()).isEqualTo(401);

        HttpResponse<String> logsResp = http.send(
                HttpRequest.newBuilder(uri("/api/logs")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(logsResp.statusCode()).isEqualTo(401);
    }

    @Test
    void getStatus_comTokenValido_retornaJsonEReutilizaCacheDentroDoTtl() throws Exception {
        when(driver.detectState()).thenReturn(RuntimeState.RUNNING);
        when(driver.getInstalledVersion()).thenReturn("1.42.3");
        when(driver.healthCheck()).thenReturn(HealthStatus.ok());
        when(databaseVersionReader.probe()).thenReturn(new br.com.wonder.agent.core.db.DbProbe(
                br.com.wonder.agent.core.db.DbProbe.Status.OK, "42", null));

        HttpResponse<String> resp = http.send(
                authenticatedGet("/api/status"),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).contains("\"clientId\":\"cliente-teste\"");
        assertThat(resp.body()).contains("\"runtimeState\":\"RUNNING\"");
        assertThat(resp.body()).contains("\"installedVersion\":\"1.42.3\"");
        assertThat(resp.body()).contains("\"dbVersion\":\"42\"");
        assertThat(resp.body()).contains("\"healthy\":true");

        HttpResponse<String> resp2 = http.send(
                authenticatedGet("/api/status"),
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
                authenticatedGet("/api/logs?lines=20"),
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
    void getLogs_sourceWildfly_retornaServerLogDoWildfly() throws Exception {
        Path wfLogDir = tempDir.resolve("wildfly").resolve("standalone").resolve("log");
        Files.createDirectories(wfLogDir);
        Files.writeString(wfLogDir.resolve("server.log"),
                "10:00:00,000 INFO  [org.jboss.as] WFLYSRV0025: WildFly iniciado\n", StandardCharsets.UTF_8);

        HttpResponse<String> resp = http.send(
                authenticatedGet("/api/logs?source=wildfly&lines=50"),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).contains("WFLYSRV0025");
        assertThat(resp.body()).contains("server.log");
        assertThat(resp.body()).contains("\"source\":\"wildfly\"");
    }

    @Test
    void getLogs_sourceServicoWildfly_leLogDoWrapperWinSw() throws Exception {
        Path logsDir = tempDir.resolve("logs");
        Files.createDirectories(logsDir);
        Files.writeString(logsDir.resolve("WildFlyService.err.log"), "erro de start\n", StandardCharsets.UTF_8);

        HttpResponse<String> resp = http.send(
                authenticatedGet("/api/logs?source=wildfly-service-err"),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).contains("erro de start");
    }

    @Test
    void getLogs_sourceServicoWildfly_usaLogpathDoXmlDoWrapper() throws Exception {
        Path customLogs = tempDir.resolve("outro-workdir").resolve("logs");
        Files.createDirectories(customLogs);
        Files.writeString(customLogs.resolve("WildFlyService.out.log"), "saida do wrapper\n", StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("WildFlyService.xml"),
                "<service><id>WildFly</id><logpath>" + customLogs.toAbsolutePath() + "</logpath></service>",
                StandardCharsets.UTF_8);

        HttpResponse<String> resp = http.send(
                authenticatedGet("/api/logs?source=wildfly-service-out"),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).contains("saida do wrapper");
    }

    @Test
    void tailLines_comFallback_decodificaCodepageNativaQuandoNaoForUtf8() throws Exception {
        Path cp1252 = tempDir.resolve("cp1252.log");
        Files.write(cp1252, "Não foi possível conectar\n".getBytes(java.nio.charset.Charset.forName("windows-1252")));
        Path utf8 = tempDir.resolve("utf8.log");
        Files.writeString(utf8, "Não foi possível conectar\n", StandardCharsets.UTF_8);
        java.nio.charset.Charset fallback = java.nio.charset.Charset.forName("windows-1252");

        assertThat(LocalWebUiServer.tailLines(cp1252, 10, fallback)).containsExactly("Não foi possível conectar");
        assertThat(LocalWebUiServer.tailLines(utf8, 10, fallback)).containsExactly("Não foi possível conectar");
    }

    @Test
    void getLogs_sourceDesconhecida_retorna400SemLerCaminhoArbitrario() throws Exception {
        HttpResponse<String> resp = http.send(
                authenticatedGet("/api/logs?source=..%2F..%2Fetc%2Fpasswd"),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(400);
    }

    private HttpRequest authenticatedJsonPost(String path, String json) {
        return HttpRequest.newBuilder(uri(path))
                .header("Origin", "http://127.0.0.1:" + uiServer.getActivePort())
                .header(LocalWebUiServer.AUTH_HEADER, uiServer.getAuthToken())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
    }

    @Test
    void postDbTest_retornaResultadoDoProbeSemGravar() throws Exception {
        var dbConfig = mock(br.com.wonder.agent.core.db.DatabaseConfigService.class);
        setField(uiServer, "databaseConfigService", dbConfig);
        when(dbConfig.test("jdbc:oracle:thin:@//db:1521/X", "app", "")).thenReturn(new br.com.wonder.agent.core.db.DbProbe(
                br.com.wonder.agent.core.db.DbProbe.Status.UNREACHABLE, null, "ORA-12541"));

        HttpResponse<String> resp = http.send(authenticatedJsonPost("/api/db/test",
                "{\"url\":\"jdbc:oracle:thin:@//db:1521/X\",\"user\":\"app\",\"password\":\"\"}"),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).contains("\"status\":\"UNREACHABLE\"").contains("ORA-12541");
        verify(dbConfig, never()).save(any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void postDbSave_semOriginLocal_retorna403() throws Exception {
        var dbConfig = mock(br.com.wonder.agent.core.db.DatabaseConfigService.class);
        setField(uiServer, "databaseConfigService", dbConfig);
        HttpResponse<String> resp = http.send(HttpRequest.newBuilder(uri("/api/db/save"))
                        .header(LocalWebUiServer.AUTH_HEADER, uiServer.getAuthToken())
                        .POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(403);
        verifyNoInteractions(dbConfig);
    }

    @Test
    void postDbSave_gravaSobLockDoOrquestrador() throws Exception {
        var dbConfig = mock(br.com.wonder.agent.core.db.DatabaseConfigService.class);
        setField(uiServer, "databaseConfigService", dbConfig);
        when(orchestrator.isBusy()).thenReturn(false);
        when(orchestrator.tryRunExclusive(any())).thenAnswer(inv -> {
            ((Runnable) inv.getArgument(0)).run();
            return true;
        });

        HttpResponse<String> resp = http.send(authenticatedJsonPost("/api/db/save",
                "{\"url\":\"jdbc:oracle:thin:@//db:1521/X\",\"user\":\"app\",\"password\":\"s3nha\"}"),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(202);
        verify(dbConfig, timeout(2000)).save(eq("jdbc:oracle:thin:@//db:1521/X"), eq("app"), eq("s3nha"), eq(true), any());
        Thread.sleep(150);
        HttpResponse<String> act = http.send(authenticatedGet("/api/activity"), HttpResponse.BodyHandlers.ofString());
        assertThat(act.body()).contains("Concluído: Configurar banco de dados").doesNotContain("s3nha");
    }

    @Test
    void getDb_naoExpoeSenha() throws Exception {
        when(databaseVersionReader.configuredUrl()).thenReturn(Optional.of("jdbc:oracle:thin:@//db:1521/X"));
        when(databaseVersionReader.configuredUsername()).thenReturn(Optional.of("app"));
        HttpResponse<String> resp = http.send(authenticatedGet("/api/db"), HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).contains("\"user\":\"app\"").doesNotContain("password");
    }

    @Test
    void postPoll_comOriginLocalETokenAdmin_executaPollNowDeFormaAssincrona() throws Exception {
        when(orchestrator.pollNowWithOutcome(any())).thenReturn(AgentOrchestrator.PollOutcome.SUCCESS);

        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(uri("/api/actions/poll"))
                        .header("Origin", "http://127.0.0.1:" + uiServer.getActivePort())
                        .header(LocalWebUiServer.AUTH_HEADER, uiServer.getAuthToken())
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(202);
        verify(orchestrator, timeout(2000)).pollNowWithOutcome(any());
        Thread.sleep(150);
        HttpResponse<String> act = http.send(authenticatedGet("/api/activity"), HttpResponse.BodyHandlers.ofString());
        assertThat(act.body()).contains("Concluído: Verificar atualização");
    }

    @Test
    void postPoll_quandoDeployFalha_registraFalhaEmVezDeConcluido() throws Exception {
        when(orchestrator.isBusy()).thenReturn(false);
        when(orchestrator.pollNowWithOutcome(any())).thenReturn(AgentOrchestrator.PollOutcome.FAILURE);

        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(uri("/api/actions/poll"))
                        .header("Origin", "http://127.0.0.1:" + uiServer.getActivePort())
                        .header(LocalWebUiServer.AUTH_HEADER, uiServer.getAuthToken())
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(202);
        verify(orchestrator, timeout(2000)).pollNowWithOutcome(any());

        Thread.sleep(150);
        HttpResponse<String> act = http.send(authenticatedGet("/api/activity"), HttpResponse.BodyHandlers.ofString());
        assertThat(act.body()).contains("Falhou: Verificar atualização");
        assertThat(act.body()).doesNotContain("Concluído: Verificar atualização");
    }

    @Test
    void postStart_quandoWildflyNaoSobe_registraFalhaEmVezDeConcluido() throws Exception {
        when(orchestrator.isBusy()).thenReturn(false);
        when(orchestrator.tryRunExclusive(any())).thenAnswer(inv -> {
            ((Runnable) inv.getArgument(0)).run();
            return true;
        });
        when(driver.start()).thenReturn(false);

        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(uri("/api/actions/start"))
                        .header("Origin", "http://127.0.0.1:" + uiServer.getActivePort())
                        .header(LocalWebUiServer.AUTH_HEADER, uiServer.getAuthToken())
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(202);
        verify(driver, timeout(2000)).start();

        Thread.sleep(150);
        HttpResponse<String> act = http.send(authenticatedGet("/api/activity"), HttpResponse.BodyHandlers.ofString());
        assertThat(act.body()).contains("Falhou: Iniciar WildFly");
        assertThat(act.body()).doesNotContain("Concluído: Iniciar WildFly");
    }

    @Test
    void postPoll_quandoOrchestratorRecusaNaCorrida_registraCanceladoEmVezDeConcluido() throws Exception {
        when(orchestrator.isBusy()).thenReturn(false);
        when(orchestrator.pollNowWithOutcome(any())).thenReturn(AgentOrchestrator.PollOutcome.BUSY);

        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(uri("/api/actions/poll"))
                        .header("Origin", "http://127.0.0.1:" + uiServer.getActivePort())
                        .header(LocalWebUiServer.AUTH_HEADER, uiServer.getAuthToken())
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(202);
        verify(orchestrator, timeout(2000)).pollNowWithOutcome(any());

        // Aguarda a thread da ação finalizar o registro no log de atividade
        Thread.sleep(150);
        HttpResponse<String> act = http.send(authenticatedGet("/api/activity"), HttpResponse.BodyHandlers.ofString());
        assertThat(act.body()).contains("Cancelado");
        assertThat(act.body()).doesNotContain("Concluído: Verificar atualização");
    }

    @Test
    void postStop_quandoOrchestratorJaEmPoll_retorna409ENaoParaWildflyNoMeioDoDeploy() throws Exception {
        when(orchestrator.isBusy()).thenReturn(true);

        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(uri("/api/actions/stop"))
                        .header("Origin", "http://127.0.0.1:" + uiServer.getActivePort())
                        .header(LocalWebUiServer.AUTH_HEADER, uiServer.getAuthToken())
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(409);
        verify(driver, never()).stop();
    }

    @Test
    void postStart_adquireLockExclusivoDoOrchestrator() throws Exception {
        when(orchestrator.isBusy()).thenReturn(false);
        when(orchestrator.tryRunExclusive(any())).thenAnswer(inv -> {
            Runnable r = inv.getArgument(0);
            r.run();
            return true;
        });
        when(driver.start()).thenReturn(true);

        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(uri("/api/actions/start"))
                        .header("Origin", "http://127.0.0.1:" + uiServer.getActivePort())
                        .header(LocalWebUiServer.AUTH_HEADER, uiServer.getAuthToken())
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(202);
        verify(driver, timeout(2000)).start();
        verify(orchestrator).tryRunExclusive(any());
    }

    @Test
    void postAction_semOriginOuComOriginExternoOuSemToken_rejeitaRequisicao() throws Exception {
        HttpResponse<String> externalOrigin = http.send(
                HttpRequest.newBuilder(uri("/api/actions/poll"))
                        .header("Origin", "https://evil.example.com")
                        .header(LocalWebUiServer.AUTH_HEADER, uiServer.getAuthToken())
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(externalOrigin.statusCode()).isEqualTo(403);

        HttpResponse<String> missingOrigin = http.send(
                HttpRequest.newBuilder(uri("/api/actions/poll"))
                        .header(LocalWebUiServer.AUTH_HEADER, uiServer.getAuthToken())
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(missingOrigin.statusCode()).isEqualTo(403);

        HttpResponse<String> badToken = http.send(
                HttpRequest.newBuilder(uri("/api/actions/poll"))
                        .header("Origin", "http://127.0.0.1:" + uiServer.getActivePort())
                        .header(LocalWebUiServer.AUTH_HEADER, "token-invalido")
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(badToken.statusCode()).isEqualTo(401);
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

    private HttpRequest authenticatedGet(String path) {
        return HttpRequest.newBuilder(uri(path))
                .header(LocalWebUiServer.AUTH_HEADER, uiServer.getAuthToken())
                .GET()
                .build();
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
