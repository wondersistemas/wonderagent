package br.com.wonder.agent.cli.command;

import br.com.wonder.agent.core.config.ExecutableDirDotEnvConfigSourceProvider;
import br.com.wonder.agent.core.config.ExternalYamlConfigSourceProvider;
import io.quarkus.picocli.runtime.PicocliRunner;
import io.quarkus.runtime.Quarkus;
import io.quarkus.runtime.QuarkusApplication;
import io.quarkus.runtime.annotations.QuarkusMain;
import jakarta.inject.Inject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;

/**
 * Entry point customizado para garantir encoding correto no console do Windows.
 * Lê o codepage ativo via "chcp" para usar exatamente o encoding que o CMD espera.
 * Sem isso, caracteres acentuados saem corrompidos (UTF-8 vs CP850/CP1252).
 */
@QuarkusMain
public class Main implements QuarkusApplication {

    @Inject
    PicocliRunner picocliRunner;

    public static final String DEFAULT_HOME_PROP = "wonder.default.home";
    public static final String DISABLE_EXTERNAL_CONFIG_ENV = "WONDER_DISABLE_EXTERNAL_CONFIG";
    public static final String DISABLE_EXTERNAL_CONFIG_PROP = "wonder.disable.external.config";

    /**
     * Carrega ./application.yaml (e ./.env) do diretório de trabalho ou, quando ausentes no CWD
     * (ex: execução via caminho completo C:\ProgramData\WonderAgent\wonderagent.exe a partir de
     * C:\Windows\System32), faz fallback automático para o diretório do próprio executável nativo.
     */
    public static void main(String... args) {
        configureExternalConfig(Path.of(""), resolveCurrentExecutablePath().orElse(null));
        Quarkus.run(Main.class, args);
    }

    static void configureExternalConfig(Path cwd, Path executablePath) {
        if ("true".equalsIgnoreCase(System.getenv(DISABLE_EXTERNAL_CONFIG_ENV))
                || "true".equalsIgnoreCase(System.getProperty(DISABLE_EXTERNAL_CONFIG_PROP))) {
            return;
        }
        boolean explicitConfigLocations = System.getProperty("quarkus.config.locations") != null
                || System.getenv("QUARKUS_CONFIG_LOCATIONS") != null;

        Path normalizedCwd = (cwd != null ? cwd : Path.of("")).toAbsolutePath().normalize();
        Path cwdYaml = normalizedCwd.resolve("application.yaml");
        Path cwdConfigYaml = normalizedCwd.resolve("config").resolve("application.yaml");
        Path cwdDotEnv = normalizedCwd.resolve(".env");
        boolean cwdHasYaml = Files.isRegularFile(cwdYaml) || Files.isRegularFile(cwdConfigYaml);

        // O YAML externo é registrado via ExternalYamlConfigSourceProvider (ordinal 260), e não via
        // quarkus.config.locations, para que .env e variáveis de ambiente possam sobrescrevê-lo.
        boolean externalYamlSet = explicitConfigLocations
                || System.getProperty(ExternalYamlConfigSourceProvider.LOCATION_PROP) != null;

        if (!externalYamlSet && Files.isRegularFile(cwdYaml)) {
            System.setProperty(ExternalYamlConfigSourceProvider.LOCATION_PROP, cwdYaml.toUri().toString());
            externalYamlSet = true;
        }

        Path exeDir = resolveNativeExecutableDir(executablePath);
        if (exeDir == null) {
            return;
        }

        Path exeYaml = exeDir.resolve("application.yaml");
        Path exeDotEnv = exeDir.resolve(".env");
        Path exeWrapperXml = exeDir.resolve("WonderAgentService.xml");
        boolean exeDirIsInstallHome = Files.isRegularFile(exeYaml)
                || Files.isRegularFile(exeDotEnv)
                || Files.isRegularFile(exeWrapperXml);

        if (!cwdHasYaml && !externalYamlSet && Files.isRegularFile(exeYaml)) {
            System.setProperty(ExternalYamlConfigSourceProvider.LOCATION_PROP, exeYaml.toUri().toString());
        }
        if (!cwdHasYaml
                && !Files.isRegularFile(cwdDotEnv)
                && Files.isRegularFile(exeDotEnv)
                && System.getProperty(ExecutableDirDotEnvConfigSourceProvider.DOTENV_LOCATION_PROP) == null) {
            System.setProperty(ExecutableDirDotEnvConfigSourceProvider.DOTENV_LOCATION_PROP,
                    exeDotEnv.toUri().toString());
        }
        if (!cwdHasYaml
                && !Files.isRegularFile(cwdDotEnv)
                && exeDirIsInstallHome
                && System.getProperty(DEFAULT_HOME_PROP) == null) {
            System.setProperty(DEFAULT_HOME_PROP, exeDir.toString().replace("\\", "/"));
        }
    }

    static Optional<Path> resolveCurrentExecutablePath() {
        return ProcessHandle.current().info().command().map(Path::of);
    }

    static Path resolveNativeExecutableDir(Path executablePath) {
        if (executablePath == null) {
            return null;
        }
        Path fileName = executablePath.getFileName();
        if (fileName == null) {
            return null;
        }
        String lower = fileName.toString().toLowerCase(Locale.ROOT);
        if ("java".equals(lower) || "java.exe".equals(lower) || "javaw.exe".equals(lower)) {
            return null;
        }
        Path parent = executablePath.toAbsolutePath().normalize().getParent();
        return (parent != null && Files.isDirectory(parent)) ? parent : null;
    }

    @Override
    public int run(String... args) throws Exception {
        applyConsoleEncoding();
        WonderAgentCommand.enableTrace(containsTrace(args));
        return picocliRunner.run(args);
    }

    private static boolean containsTrace(String[] args) {
        for (String arg : args) {
            if ("--trace".equals(arg)) return true;
        }
        return false;
    }

    private static void applyConsoleEncoding() {
        if (!System.getProperty("os.name", "").toLowerCase().contains("win")) return;
        try {
            Charset consoleCharset = detectWindowsConsoleCharset();
            System.setOut(new PrintStream(System.out, true, consoleCharset));
            System.setErr(new PrintStream(System.err, true, consoleCharset));
        } catch (Exception ignored) {}
    }

    // Executa "chcp" e parseia "Página de código ativa: 850" ou "Active code page: 850"
    private static Charset detectWindowsConsoleCharset() throws Exception {
        Process process = new ProcessBuilder("cmd", "/c", "chcp")
                .redirectErrorStream(true)
                .start();
        String output;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream()))) {
            output = reader.readLine();
        }
        process.waitFor();

        if (output != null) {
            // extrai o número no final da linha: "... : 850"
            String trimmed = output.trim();
            int colon = trimmed.lastIndexOf(':');
            if (colon >= 0) {
                String cpNum = trimmed.substring(colon + 1).trim();
                try {
                    return Charset.forName("cp" + cpNum);
                } catch (Exception ignored) {}
            }
        }
        // fallback: CP850 é o codepage OEM padrão do CMD em instalações pt-BR
        return Charset.forName("cp850");
    }
}
