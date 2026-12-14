package br.com.wonder.agent.core.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class AgentConfigInitializerTest {

    @TempDir Path tempDir;

    @Test
    void writeConfiguration_geraApplicationYamlEEnvComSegredos() throws Exception {
        AgentConfigInitializer init = new AgentConfigInitializer();
        var params = new AgentConfigInitializer.InitParams(
                tempDir,
                "cliente-abc-prod-01",
                "https://deploy.wonder.com.br",
                "jwt-super-secreto",
                "PT120S",
                "http://192.168.0.86:8082",
                "wnfe-deploy",
                "repo-pass-123",
                "wnfe.war",
                "http://localhost:8080/probusweb/health",
                null,
                true,
                "WildFly",
                "jdbc:oracle:thin:@//localhost:1521/ORCL",
                "wonder",
                "oracle-pass",
                true,
                9898,
                true
        );

        var result = init.writeConfiguration(params);

        assertThat(result.yamlPath()).exists();
        assertThat(result.envPath()).exists();
        assertThat(tempDir.resolve("logs")).isDirectory();
        assertThat(tempDir.resolve("downloads")).isDirectory();

        String yaml = Files.readString(result.yamlPath());
        assertThat(yaml).contains("client-id: \"cliente-abc-prod-01\"");
        assertThat(yaml).contains("poll-interval: \"PT120S\"");
        assertThat(yaml).contains("service-mode: true");
        assertThat(yaml).contains("enabled: true");
        // Segredos não devem vazar para application.yaml
        assertThat(yaml).doesNotContain("jwt-super-secreto");
        assertThat(yaml).doesNotContain("repo-pass-123");
        assertThat(yaml).doesNotContain("oracle-pass");

        String env = Files.readString(result.envPath());
        assertThat(env).contains("AGENT_JWT_TOKEN=jwt-super-secreto");
        assertThat(env).contains("WONDER_REPO_PASSWORD=repo-pass-123");
        assertThat(env).contains("DB_URL=jdbc:oracle:thin:@//localhost:1521/ORCL");
        assertThat(env).contains("DB_USERNAME=wonder");
        assertThat(env).contains("DB_PASSWORD=oracle-pass");
        assertThat(env).contains("WILDFLY_SERVICE_MODE=true");
    }

    @Test
    void writeConfiguration_preservaVariaveisExtrasNoEnvExistente() throws Exception {
        Path existingEnv = tempDir.resolve(".env");
        Files.writeString(existingEnv, "WILDFLY_PROVISIONING_VERSION=1.2.3\nAGENT_JWT_TOKEN=old-token\n");

        AgentConfigInitializer init = new AgentConfigInitializer();
        var params = new AgentConfigInitializer.InitParams(
                tempDir, "cli-1", "https://central", "new-token", "PT300S",
                "http://repo", "user", "pass", "wnfe.war", "http://localhost/health",
                null, false, "WildFly", null, null, null, true, 9898, true);

        init.writeConfiguration(params);

        String env = Files.readString(existingEnv);
        assertThat(env).contains("WILDFLY_PROVISIONING_VERSION=1.2.3");
        assertThat(env).contains("AGENT_JWT_TOKEN=new-token");
        assertThat(env).doesNotContain("old-token");
        assertThat(env).doesNotContain("DB_URL=");
    }
}
