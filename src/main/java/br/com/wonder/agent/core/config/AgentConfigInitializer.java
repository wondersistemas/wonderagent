package br.com.wonder.agent.core.config;

import jakarta.enterprise.context.ApplicationScoped;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Gera e atualiza os arquivos de configuração do WonderAgent (application.yaml e .env).
 * Usado tanto pelo comando interativo `wonderagent init` quanto pelo instalador Windows (Inno Setup)
 * em modo `--non-interactive`.
 */
@Slf4j
@ApplicationScoped
public class AgentConfigInitializer {

    // Well-known SIDs independentes do idioma do Windows:
    // S-1-5-18     = NT AUTHORITY\SYSTEM (ou SISTEMA)
    // S-1-5-32-544 = BUILTIN\Administrators (ou Administradores)
    public static final String SID_SYSTEM = "*S-1-5-18:F";
    public static final String SID_ADMINISTRATORS = "*S-1-5-32-544:F";
    public static final String SID_SYSTEM_INHERIT = "*S-1-5-18:(OI)(CI)F";
    public static final String SID_ADMINISTRATORS_INHERIT = "*S-1-5-32-544:(OI)(CI)F";

    @FunctionalInterface
    public interface AclCommandRunner {
        int run(List<String> command) throws IOException, InterruptedException;
    }

    private final AclCommandRunner aclRunner;
    private final boolean windowsOverride;
    private final boolean useWindowsOverride;

    public AgentConfigInitializer() {
        this.aclRunner = AgentConfigInitializer::defaultRunAclCommand;
        this.useWindowsOverride = false;
        this.windowsOverride = false;
    }

    // Visível para testes unitários
    AgentConfigInitializer(AclCommandRunner aclRunner, boolean simulateWindows) {
        this.aclRunner = aclRunner;
        this.useWindowsOverride = true;
        this.windowsOverride = simulateWindows;
    }

    public static int defaultRunAclCommand(List<String> cmd) throws IOException, InterruptedException {
        Process proc = new ProcessBuilder(cmd)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        if (!proc.waitFor(15, TimeUnit.SECONDS)) {
            proc.destroyForcibly();
            return -1;
        }
        return proc.exitValue();
    }

    public record InitParams(
            Path targetDir,
            String clientId,
            String centralUrl,
            String jwtToken,
            String pollInterval,
            String repoUrl,
            String repoUsername,
            String repoPassword,
            String artifactName,
            String healthCheckUrl,
            String wildflyHome,
            boolean serviceMode,
            String serviceName,
            String dbUrl,
            String dbUsername,
            String dbPassword,
            boolean uiEnabled,
            int uiPort,
            boolean selfUpdateEnabled
    ) {}

    public record InitResult(Path yamlPath, Path envPath) {}

    public InitResult writeConfiguration(InitParams params) throws IOException {
        Path dir = params.targetDir().toAbsolutePath().normalize();
        Path logsDir = dir.resolve("logs");
        Path downloadsDir = dir.resolve("downloads");
        Files.createDirectories(dir);
        Files.createDirectories(logsDir);
        Files.createDirectories(downloadsDir);

        // Restringe a ACL do diretório raiz e subpastas ANTES de criar .env / binários,
        // eliminando a herança permissiva de C:\ProgramData (Users CreateFiles + CREATOR OWNER)
        // e evitando janela TOCTOU onde segredos recém-gravados pudessem ser lidos por Users.
        restrictDirectoryPermissions(dir);
        restrictDirectoryPermissions(logsDir);
        restrictDirectoryPermissions(downloadsDir);

        Path yamlPath = dir.resolve("application.yaml");
        Path envPath = dir.resolve(".env");

        Files.writeString(yamlPath, renderApplicationYaml(params, dir), StandardCharsets.UTF_8);
        writeEnvFile(envPath, buildEnvVars(params));
        restrictSecretFilePermissions(envPath);

        log.info("Configuração gravada com permissões restritas em {} e {}", yamlPath, envPath);
        return new InitResult(yamlPath, envPath);
    }

    public static String renderApplicationYaml(InitParams p, Path baseDir) {
        String homeNormalized = sanitizeSingleLine(baseDir.toAbsolutePath().toString()).replace("\\", "/");
        String poll = nonBlank(p.pollInterval(), "PT300S");
        String central = nonBlank(p.centralUrl(), "https://deploy.wonder.com.br");
        String artifact = nonBlank(p.artifactName(), "wnfe.war");
        String health = nonBlank(p.healthCheckUrl(), "http://localhost:8080/probusweb/seam/resource/probusrest/health");
        String repoUrl = nonBlank(p.repoUrl(), "http://192.168.0.86:8082");
        String repoUser = nonBlank(p.repoUsername(), "wnfe-deploy");
        String wfHome = (p.wildflyHome() != null && !p.wildflyHome().isBlank())
                ? sanitizeSingleLine(p.wildflyHome()).replace("\\", "/")
                : "${agent.home}/wildfly";
        String svcName = nonBlank(p.serviceName(), "WildFly");

        StringBuilder sb = new StringBuilder();
        sb.append("# Gerado por wonderagent init\n");
        sb.append("agent:\n");
        sb.append("  client-id: ").append(yamlQuote(nonBlank(p.clientId(), "CONFIGURE-ME"))).append("\n");
        sb.append("  central-url: ").append(yamlQuote(central)).append("\n");
        sb.append("  poll-interval: ").append(yamlQuote(poll)).append("\n");
        sb.append("  home: ").append(yamlQuote(homeNormalized)).append("\n");
        sb.append("  ui:\n");
        sb.append("    enabled: ").append(p.uiEnabled()).append("\n");
        sb.append("    port: ").append(p.uiPort() > 0 ? p.uiPort() : 9898).append("\n");
        sb.append("  self-update:\n");
        sb.append("    enabled: ").append(p.selfUpdateEnabled()).append("\n");
        sb.append("\n");
        sb.append("driver:\n");
        sb.append("  type: \"wildfly\"\n");
        sb.append("  wildfly:\n");
        sb.append("    home: ").append(yamlQuote(wfHome)).append("\n");
        sb.append("    artifact-name: ").append(yamlQuote(artifact)).append("\n");
        sb.append("    health-check-url: ").append(yamlQuote(health)).append("\n");
        sb.append("    service-mode: ").append(p.serviceMode()).append("\n");
        sb.append("    service-name: ").append(yamlQuote(svcName)).append("\n");
        sb.append("\n");
        sb.append("download:\n");
        sb.append("  repository:\n");
        sb.append("    url: ").append(yamlQuote(repoUrl)).append("\n");
        sb.append("    username: ").append(yamlQuote(repoUser)).append("\n");
        return sb.toString();
    }

    private static Map<String, String> buildEnvVars(InitParams p) {
        Map<String, String> vars = new LinkedHashMap<>();
        putIfNotBlank(vars, "AGENT_JWT_TOKEN", p.jwtToken());
        putIfNotBlank(vars, "WONDER_REPO_PASSWORD", p.repoPassword());
        putIfNotBlank(vars, "DB_URL", p.dbUrl());
        putIfNotBlank(vars, "DB_USERNAME", p.dbUsername());
        putIfNotBlank(vars, "DB_PASSWORD", p.dbPassword());
        vars.put("WILDFLY_SERVICE_MODE", String.valueOf(p.serviceMode()));
        if (p.serviceName() != null && !p.serviceName().isBlank()) {
            putIfNotBlank(vars, "WILDFLY_SERVICE_NAME", p.serviceName());
        }
        return vars;
    }

    /**
     * Atualiza as chaves gerenciadas no .env preservando quaisquer variáveis extras existentes
     * (por exemplo, WILDFLY_PROVISIONING_VERSION ou segredos anteriores deixados em branco no upgrade).
     * Em sistemas POSIX, grava em arquivo temporário criado já com modo 0600 e substitui atomicamente.
     */
    static void writeEnvFile(Path envFile, Map<String, String> updates) throws IOException {
        List<String> existing = Files.exists(envFile) ? Files.readAllLines(envFile, StandardCharsets.UTF_8) : List.of();
        List<String> out = new ArrayList<>();
        for (String line : existing) {
            String key = extractKey(line);
            if (key != null && updates.containsKey(key)) {
                continue;
            }
            if (line.strip().equals("# Segredos e ambiente gerenciados pelo WonderAgent")) {
                continue;
            }
            out.add(sanitizeSingleLine(line));
        }
        while (!out.isEmpty() && out.get(out.size() - 1).isBlank()) {
            out.remove(out.size() - 1);
        }
        if (!out.isEmpty()) {
            out.add("");
        }
        out.add("# Segredos e ambiente gerenciados pelo WonderAgent");
        updates.forEach((k, v) -> {
            String cleanKey = sanitizeEnvKey(k);
            String cleanVal = sanitizeSingleLine(v);
            if (!cleanKey.isEmpty()) {
                out.add(cleanKey + "=" + cleanVal);
            }
        });
        String content = String.join("\n", out) + "\n";
        writeRestrictedTextFile(envFile, content);
    }

    /**
     * Cria ou substitui um arquivo sensível já com permissões 0600 em sistemas POSIX
     * (evitando janela em que o arquivo exista com umask padrão antes do chmod).
     */
    public static void writeRestrictedTextFile(Path target, String content) throws IOException {
        Path parent = target.toAbsolutePath().normalize().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        PosixFileAttributeView posixParent = parent != null
                ? Files.getFileAttributeView(parent, PosixFileAttributeView.class)
                : null;
        if (posixParent != null) {
            Set<PosixFilePermission> perms = PosixFilePermissions.fromString("rw-------");
            Path tmp = Files.createTempFile(parent, ".wonder-sec-", ".tmp",
                    PosixFilePermissions.asFileAttribute(perms));
            try {
                Files.writeString(tmp, content, StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
                Files.setPosixFilePermissions(tmp, perms);
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (IOException e) {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
                throw e;
            }
        }
        Files.writeString(target, content, StandardCharsets.UTF_8);
    }

    /**
     * Restringe permissões de um diretório para SYSTEM e Administradores (com herança OI/CI no Windows,
     * ou modo 0700 em POSIX). Lança IOException se a aplicação da ACL falhar no Windows (fail-closed).
     */
    public void restrictDirectoryPermissions(Path directory) throws IOException {
        if (isWindows()) {
            runIcaclsOrThrow(List.of(
                    "icacls.exe",
                    directory.toAbsolutePath().toString(),
                    "/inheritance:r",
                    "/grant:r",
                    SID_SYSTEM_INHERIT,
                    SID_ADMINISTRATORS_INHERIT
            ), directory);
            return;
        }
        PosixFileAttributeView posix = Files.getFileAttributeView(directory, PosixFileAttributeView.class);
        if (posix != null) {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        }
    }

    /**
     * Restringe permissões de leitura/escrita de um arquivo sensível (.env, .ui-token):
     *   - No Windows: remove herança e concede acesso apenas a SYSTEM e Administradores via icacls (fail-closed).
     *   - Em sistemas POSIX (Linux/macOS): aplica modo 0600 (rw-------).
     */
    public void restrictSecretFilePermissions(Path secretFile) throws IOException {
        if (isWindows()) {
            runIcaclsOrThrow(List.of(
                    "icacls.exe",
                    secretFile.toAbsolutePath().toString(),
                    "/inheritance:r",
                    "/grant:r",
                    SID_SYSTEM,
                    SID_ADMINISTRATORS
            ), secretFile);
            return;
        }
        PosixFileAttributeView posix = Files.getFileAttributeView(secretFile, PosixFileAttributeView.class);
        if (posix != null) {
            Files.setPosixFilePermissions(secretFile, PosixFilePermissions.fromString("rw-------"));
        }
    }

    private void runIcaclsOrThrow(List<String> cmd, Path target) throws IOException {
        try {
            int rc = aclRunner.run(cmd);
            if (rc != 0) {
                throw new IOException("icacls.exe retornou código " + rc
                        + " ao restringir permissões de segurança em " + target
                        + " (execute como Administrador)");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrompido ao restringir ACL de " + target, e);
        }
    }

    private boolean isWindows() {
        if (useWindowsOverride) return windowsOverride;
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static String extractKey(String line) {
        String s = line.strip();
        if (s.isEmpty() || s.startsWith("#")) return null;
        int eq = s.indexOf('=');
        return eq > 0 ? s.substring(0, eq).strip() : null;
    }

    private static void putIfNotBlank(Map<String, String> map, String key, String value) {
        if (value != null) {
            String sanitized = sanitizeSingleLine(value).trim();
            if (!sanitized.isBlank()) {
                map.put(key, sanitized);
            }
        }
    }

    private static String nonBlank(String value, String fallback) {
        if (value != null) {
            String sanitized = sanitizeSingleLine(value).trim();
            if (!sanitized.isBlank()) {
                return sanitized;
            }
        }
        return fallback;
    }

    static String sanitizeSingleLine(String value) {
        if (value == null) return "";
        return value.replace("\r", "").replace("\n", "").replace("\0", "");
    }

    private static String sanitizeEnvKey(String key) {
        if (key == null) return "";
        return sanitizeSingleLine(key).replace("=", "").trim();
    }

    static String yamlQuote(String value) {
        String escaped = sanitizeSingleLine(value)
                .replace("\\", "\\\\")
                .replace("\"", "\\\"");
        return "\"" + escaped + "\"";
    }
}
