package br.com.wonder.agent.core.identity;

import br.com.wonder.agent.central.CentralClient;
import br.com.wonder.agent.central.HttpCentralClient;
import br.com.wonder.agent.core.config.AgentConfigInitializer;
import br.com.wonder.agent.model.config.EnrollRequest;
import br.com.wonder.agent.model.config.EnrollResponse;
import br.com.wonder.agent.model.config.ServerInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EnrollmentServiceTest {

    @TempDir Path dir;

    EnrollmentService service;
    CentralClient central;
    ServerInfoCollector collector;

    @BeforeEach
    void setUp() throws Exception {
        Files.writeString(dir.resolve("application.yaml"), """
                agent:
                  client-id: "CONFIGURE-ME"
                  central-url: "https://central.exemplo"
                driver:
                  wildfly:
                    artifact-name: "wnfe.war"
                """);
        Files.writeString(dir.resolve(".env"), """
                WONDER_REPO_PASSWORD=segredo
                AGENT_ENROLL_KEY=chave-123
                """);

        central = mock(CentralClient.class);
        collector = mock(ServerInfoCollector.class);
        when(collector.collect(any(Path.class))).thenReturn(new ServerInfo("SRV01", "srv01.local",
                List.of("10.0.0.5"), "Windows Server 2022", "10.0", "guid-1", dir.toString(), dir.toString(),
                null, null, null, null, "svc", "online"));

        service = new EnrollmentService();
        service.identity = AgentIdentity.of("CONFIGURE-ME", null);
        service.centralClient = central;
        service.serverInfoCollector = collector;
        service.configInitializer = AgentConfigInitializer.forTesting(cmd -> 0, false);
        service.enrollKey = Optional.of("chave-123");
        service.displayName = Optional.empty();
        service.centralUrl = "https://central.exemplo";
        service.agentHome = dir.toString();
        service.agentVersion = "1.2.0";
    }

    @Test
    void ensureEnrolled_gravaCredenciaisERemoveChave() throws Exception {
        when(central.enroll(eq("https://central.exemplo"), eq("chave-123"), any()))
                .thenReturn(new EnrollResponse("abc123", "tok-xyz", "SRV01"));

        EnrollmentService.Outcome outcome = service.ensureEnrolled(m -> {});

        assertThat(outcome).isEqualTo(EnrollmentService.Outcome.ENROLLED);
        assertThat(service.identity.clientId()).isEqualTo("abc123");
        assertThat(service.identity.isEnrolled()).isTrue();
        assertThat(AgentConfigInitializer.readYamlValue(dir.resolve("application.yaml"), "agent", "client-id"))
                .contains("abc123");
        assertThat(AgentConfigInitializer.readYamlValue(dir.resolve("application.yaml"), "agent", "central-url"))
                .contains("https://central.exemplo");
        String env = Files.readString(dir.resolve(".env"));
        assertThat(env).contains("AGENT_JWT_TOKEN=tok-xyz").contains("WONDER_REPO_PASSWORD=segredo")
                .doesNotContain("AGENT_ENROLL_KEY");

        ArgumentCaptor<EnrollRequest> req = ArgumentCaptor.forClass(EnrollRequest.class);
        verify(central).enroll(any(), any(), req.capture());
        assertThat(req.getValue().displayName()).isEqualTo("SRV01");
        assertThat(req.getValue().machineId()).isEqualTo("guid-1");
        assertThat(req.getValue().agentVersion()).isEqualTo("1.2.0");

        // chave consumida: próximas chamadas não recadastram
        assertThat(service.ensureEnrolled(m -> {})).isEqualTo(EnrollmentService.Outcome.ALREADY_ENROLLED);
        verify(central, times(1)).enroll(any(), any(), any());
    }

    @Test
    void ensureEnrolled_falhaDeRede_retornaFailedEMantemChave() throws Exception {
        when(central.enroll(any(), any(), any()))
                .thenThrow(new HttpCentralClient.CentralClientException("Connection refused", null));

        assertThat(service.ensureEnrolled(m -> {})).isEqualTo(EnrollmentService.Outcome.FAILED);
        assertThat(service.identity.isEnrolled()).isFalse();
        assertThat(Files.readString(dir.resolve(".env"))).contains("AGENT_ENROLL_KEY=chave-123");
        assertThat(service.hasPendingEnrollment()).isTrue();
    }

    @Test
    void ensureEnrolled_jaCadastrado_naoChamaCentral() {
        service.identity = AgentIdentity.of("abc", "tok");
        assertThat(service.ensureEnrolled(m -> {})).isEqualTo(EnrollmentService.Outcome.ALREADY_ENROLLED);
        verifyNoInteractions(central);
    }

    @Test
    void ensureEnrolled_semChave_retornaNoKey() {
        service.enrollKey = Optional.of("  ");
        assertThat(service.ensureEnrolled(m -> {})).isEqualTo(EnrollmentService.Outcome.NO_KEY);
        verifyNoInteractions(central);
    }

    @Test
    void displayNameInformado_temPrioridadeSobreHostname() {
        when(central.enroll(any(), any(), any())).thenReturn(new EnrollResponse("abc", "tok", "Cliente X"));
        service.enroll("https://central.exemplo", "chave-123", "Cliente X - Produção", dir, m -> {});
        ArgumentCaptor<EnrollRequest> req = ArgumentCaptor.forClass(EnrollRequest.class);
        verify(central).enroll(any(), any(), req.capture());
        assertThat(req.getValue().displayName()).isEqualTo("Cliente X - Produção");
    }

    @Test
    void parseRegMachineGuid_extraiValor() {
        String out = "\r\nHKEY_LOCAL_MACHINE\\SOFTWARE\\Microsoft\\Cryptography\r\n"
                + "    MachineGuid    REG_SZ    3F2504E0-4F89-11D3-9A0C-0305E82C3301\r\n";
        assertThat(ServerInfoCollector.parseRegMachineGuid(out))
                .contains("3f2504e0-4f89-11d3-9a0c-0305e82c3301");
    }

    @Test
    void dbHostOf_removeCredenciais() {
        assertThat(br.com.wonder.agent.core.db.DatabaseVersionReader.dbHostOf(
                "jdbc:oracle:thin:usr/pwd@//db.local:1521/ORCL")).isEqualTo("//db.local:1521/ORCL");
        assertThat(br.com.wonder.agent.core.db.DatabaseVersionReader.dbHostOf(
                "jdbc:oracle:thin:@//db:1521/X")).isEqualTo("//db:1521/X");
        assertThat(br.com.wonder.agent.core.db.DatabaseVersionReader.dbHostOf("")).isNull();
    }
}
