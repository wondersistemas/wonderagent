package br.com.wonder.agent.cli.command;

import br.com.wonder.agent.core.config.ExecutableDirDotEnvConfigSourceProvider;
import org.eclipse.microprofile.config.spi.ConfigSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MainConfigResolutionTest {

    @TempDir Path tempDir;

    private String prevConfigLocations;
    private String prevDotEnvLocation;
    private String prevDefaultHome;
    private String prevDisableProp;

    @BeforeEach
    void saveProps() {
        prevConfigLocations = System.getProperty("quarkus.config.locations");
        prevDotEnvLocation = System.getProperty(ExecutableDirDotEnvConfigSourceProvider.DOTENV_LOCATION_PROP);
        prevDefaultHome = System.getProperty(Main.DEFAULT_HOME_PROP);
        prevDisableProp = System.getProperty(Main.DISABLE_EXTERNAL_CONFIG_PROP);

        System.clearProperty("quarkus.config.locations");
        System.clearProperty(ExecutableDirDotEnvConfigSourceProvider.DOTENV_LOCATION_PROP);
        System.clearProperty(Main.DEFAULT_HOME_PROP);
        System.clearProperty(Main.DISABLE_EXTERNAL_CONFIG_PROP);
    }

    @AfterEach
    void restoreProps() {
        restoreOrClear("quarkus.config.locations", prevConfigLocations);
        restoreOrClear(ExecutableDirDotEnvConfigSourceProvider.DOTENV_LOCATION_PROP, prevDotEnvLocation);
        restoreOrClear(Main.DEFAULT_HOME_PROP, prevDefaultHome);
        restoreOrClear(Main.DISABLE_EXTERNAL_CONFIG_PROP, prevDisableProp);
    }

    private static void restoreOrClear(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @Test
    void configureExternalConfig_quandoInvocadoForaDaPastaDeInstalacao_fazFallbackParaYamlDotEnvEHomeDoExe() throws Exception {
        Path system32Cwd = Files.createDirectories(tempDir.resolve("System32"));
        Path installDir = Files.createDirectories(tempDir.resolve("ProgramData").resolve("WonderAgent"));

        Path exe = installDir.resolve("wonderagent.exe");
        Path yaml = installDir.resolve("application.yaml");
        Path dotEnv = installDir.resolve(".env");
        Files.writeString(exe, "MZ-fake");
        Files.writeString(yaml, "agent:\n  client-id: \"prod-01\"\n");
        Files.writeString(dotEnv, "AGENT_JWT_TOKEN=jwt-do-diretorio-do-exe\nDB_PASSWORD=Abc\\\\123!\"&|\n");

        Main.configureExternalConfig(system32Cwd, exe);

        assertThat(System.getProperty("quarkus.config.locations"))
                .isEqualTo(yaml.toAbsolutePath().normalize().toUri().toString());
        assertThat(System.getProperty(ExecutableDirDotEnvConfigSourceProvider.DOTENV_LOCATION_PROP))
                .isEqualTo(dotEnv.toAbsolutePath().normalize().toUri().toString());
        assertThat(System.getProperty(Main.DEFAULT_HOME_PROP))
                .isEqualTo(installDir.toAbsolutePath().normalize().toString().replace("\\", "/"));

        // Confirma que o ConfigSourceProvider carrega o .env do diretório do exe com ordinal 295 do SmallRye
        List<ConfigSource> sources = new ArrayList<>();
        new ExecutableDirDotEnvConfigSourceProvider()
                .getConfigSources(Thread.currentThread().getContextClassLoader())
                .forEach(sources::add);
        assertThat(sources).isNotEmpty();
        ConfigSource src = sources.get(0);
        assertThat(src.getOrdinal()).isEqualTo(295);
        assertThat(src.getValue("AGENT_JWT_TOKEN")).isEqualTo("jwt-do-diretorio-do-exe");
        assertThat(src.getValue("DB_PASSWORD")).isEqualTo("Abc\\123!\"&|");
    }

    @Test
    void configureExternalConfig_quandoCwdPossuiApplicationYaml_priorizaCwdSemMisturarDiretorioDoExe() throws Exception {
        Path customCwd = Files.createDirectories(tempDir.resolve("custom-cwd"));
        Path installDir = Files.createDirectories(tempDir.resolve("install"));

        Path cwdYaml = customCwd.resolve("application.yaml");
        Files.writeString(cwdYaml, "agent:\n  client-id: \"cwd-client\"\n");
        Files.writeString(installDir.resolve("wonderagent.exe"), "MZ");
        Files.writeString(installDir.resolve("application.yaml"), "agent:\n  client-id: \"exe-client\"\n");
        Files.writeString(installDir.resolve(".env"), "AGENT_JWT_TOKEN=from-exe\n");

        Main.configureExternalConfig(customCwd, installDir.resolve("wonderagent.exe"));

        assertThat(System.getProperty("quarkus.config.locations"))
                .isEqualTo(cwdYaml.toAbsolutePath().normalize().toUri().toString());
        assertThat(System.getProperty(ExecutableDirDotEnvConfigSourceProvider.DOTENV_LOCATION_PROP)).isNull();
        assertThat(System.getProperty(Main.DEFAULT_HOME_PROP)).isNull();
    }

    @Test
    void configureExternalConfig_quandoRodandoSobJavaOuComDisableFlag_naoAplicaFallbackDeExe() throws Exception {
        Path emptyCwd = Files.createDirectories(tempDir.resolve("empty"));
        Path jdkBin = Files.createDirectories(tempDir.resolve("jdk").resolve("bin"));
        Files.writeString(jdkBin.resolve("java.exe"), "MZ");
        Files.writeString(jdkBin.resolve("application.yaml"), "agent:\n  client-id: \"wrong\"\n");

        Main.configureExternalConfig(emptyCwd, jdkBin.resolve("java.exe"));
        assertThat(System.getProperty("quarkus.config.locations")).isNull();

        Path installDir = Files.createDirectories(tempDir.resolve("install2"));
        Files.writeString(installDir.resolve("wonderagent.exe"), "MZ");
        Files.writeString(installDir.resolve("application.yaml"), "agent:\n  client-id: \"prod\"\n");
        System.setProperty(Main.DISABLE_EXTERNAL_CONFIG_PROP, "true");

        Main.configureExternalConfig(emptyCwd, installDir.resolve("wonderagent.exe"));
        assertThat(System.getProperty("quarkus.config.locations")).isNull();
    }
}
