package br.com.wonder.agent.core.db;

import br.com.wonder.agent.core.config.AgentConfigInitializer;
import br.com.wonder.agent.core.provision.WildflyProvisioner;
import br.com.wonder.agent.model.driver.RuntimeDriver;
import br.com.wonder.agent.model.state.RuntimeState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DatabaseConfigServiceTest {

    @TempDir Path dir;

    DatabaseConfigService service;
    DatabaseVersionReader reader;
    WildflyProvisioner wildfly;
    RuntimeDriver driver;

    @BeforeEach
    void setUp() throws Exception {
        Files.writeString(dir.resolve(".env"), "AGENT_JWT_TOKEN=tok\nDB_PASSWORD=antiga\n");
        reader = spy(new DatabaseVersionReader());
        reader.jdbcUrl = Optional.empty();
        reader.username = Optional.empty();
        reader.password = Optional.of("antiga");
        doReturn(new DbProbe(DbProbe.Status.OK, "42", null)).when(reader).probe();
        wildfly = mock(WildflyProvisioner.class);
        driver = mock(RuntimeDriver.class);

        service = new DatabaseConfigService();
        service.reader = reader;
        service.configInitializer = AgentConfigInitializer.forTesting(cmd -> 0, false);
        service.wildflyProvisioner = wildfly;
        service.driver = driver;
        service.agentHome = dir.toString();
    }

    @Test
    void save_gravaEnvMantemSenhaAtualEReiniciaWildflyQuandoEnvMuda() throws Exception {
        when(wildfly.updateDatabaseEnv(any(), any(), any(), any())).thenReturn(true);
        when(driver.detectState()).thenReturn(RuntimeState.RUNNING);
        when(driver.stop()).thenReturn(true);
        when(driver.start()).thenReturn(true);

        DbProbe probe = service.save("jdbc:oracle:thin:@//db:1521/X", "app", "", true, m -> {});

        assertThat(probe.isOk()).isTrue();
        String env = Files.readString(dir.resolve(".env"));
        assertThat(env).contains("DB_URL=jdbc:oracle:thin:@//db:1521/X").contains("DB_USERNAME=app")
                .contains("DB_PASSWORD=antiga").contains("AGENT_JWT_TOKEN=tok");
        assertThat(reader.configuredUrl()).contains("jdbc:oracle:thin:@//db:1521/X");
        verify(wildfly).updateDatabaseEnv(eq("jdbc:oracle:thin:@//db:1521/X"), eq("app"), eq("antiga"), any());
        verify(driver).stop();
        verify(driver).start();
    }

    @Test
    void save_semRestart_naoMexeNoWildfly() throws Exception {
        when(wildfly.updateDatabaseEnv(any(), any(), any(), any())).thenReturn(true);
        service.save("jdbc:oracle:thin:@//db:1521/X", "app", "nova", false, m -> {});
        assertThat(Files.readString(dir.resolve(".env"))).contains("DB_PASSWORD=nova");
        verifyNoInteractions(driver);
    }

    @Test
    void save_urlVazia_removeConfiguracaoDeBanco() throws Exception {
        Files.writeString(dir.resolve(".env"), "AGENT_JWT_TOKEN=tok\nDB_URL=x\nDB_USERNAME=u\nDB_PASSWORD=p\n");
        service.save("", null, null, true, m -> {});
        String env = Files.readString(dir.resolve(".env"));
        assertThat(env).contains("AGENT_JWT_TOKEN=tok").doesNotContain("DB_URL").doesNotContain("DB_PASSWORD");
        assertThat(reader.configuredUrl()).isEmpty();
        verify(wildfly, never()).updateDatabaseEnv(any(), any(), any(), any());
    }

    @Test
    void test_senhaVazia_usaSenhaAtual() {
        doReturn(DbProbe.notConfigured()).when(reader).probe(any(), any(), any());
        service.test("jdbc:oracle:thin:@//db:1521/X", "app", "");
        verify(reader).probe("jdbc:oracle:thin:@//db:1521/X", "app", "antiga");
    }
}
