package br.com.wonder.agent.core.config;

import jakarta.enterprise.context.ApplicationScoped;
import lombok.extern.slf4j.Slf4j;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.representer.Representer;
import org.yaml.snakeyaml.resolver.Resolver;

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
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Gera e atualiza os arquivos de configuração do WonderAgent (application.yaml e .env).
 * Usado tanto pelo comando interativo `wonderagent init` quanto pelo instalador Windows (Inno Setup)
 * em modo `--non-interactive`.
 *
 * Em upgrades, faz merge profundo do `application.yaml` existente para preservar caminhos
 * customizados (`driver.wildfly.home`, `driver.wildfly.health-check-url`) e quaisquer ajustes
 * feitos manualmente pelo operador (timeouts, portas, níveis de log, etc.).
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

    public static final String DEFAULT_CENTRAL_URL = "https://deploy.wonder.com.br";
    public static final String DEFAULT_POLL_INTERVAL = "PT300S";
    public static final String DEFAULT_REPO_URL = "http://192.168.0.86:8082";
    public static final String DEFAULT_REPO_USER = "wnfe-deploy";
    public static final String DEFAULT_ARTIFACT_NAME = "wnfe.war";
    public static final String DEFAULT_HEALTH_URL = "http://localhost:8080/probusweb/seam/resource/probusrest/health";
    public static final String DEFAULT_WILDFLY_HOME = "${agent.home}/wildfly";
    public static final String DEFAULT_SERVICE_NAME = "WildFly";
    public static final int DEFAULT_UI_PORT = 9898;

    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\$\\{([^}:]+)(?::([^}]*))?}");

    @FunctionalInterface
    public interface AclCommandRunner {
        int run(List<String> command) throws IOException, InterruptedException;
    }

    private final AclCommandRunner aclRunner;
    private final boolean windowsOverride;
    private final boolean useWindowsOverride;
    private final java.util.function.Supplier<List<String>> principalsSupplier;

    public AgentConfigInitializer() {
        this.aclRunner = AgentConfigInitializer::defaultRunAclCommand;
        this.useWindowsOverride = false;
        this.windowsOverride = false;
        this.principalsSupplier = AgentConfigInitializer::configuredPrincipals;
    }

    // Visível para testes unitários
    AgentConfigInitializer(AclCommandRunner aclRunner, boolean simulateWindows) {
        this(aclRunner, simulateWindows, List::of);
    }

    AgentConfigInitializer(AclCommandRunner aclRunner, boolean simulateWindows,
                           java.util.function.Supplier<List<String>> principalsSupplier) {
        this.aclRunner = aclRunner;
        this.useWindowsOverride = true;
        this.windowsOverride = simulateWindows;
        this.principalsSupplier = principalsSupplier;
    }

    public static AgentConfigInitializer forTesting(AclCommandRunner aclRunner, boolean simulateWindows) {
        return new AgentConfigInitializer(aclRunner, simulateWindows);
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
            Boolean serviceMode,
            String serviceName,
            String dbUrl,
            String dbUsername,
            String dbPassword,
            Boolean uiEnabled,
            int uiPort,
            Boolean selfUpdateEnabled
    ) {
        public InitParams(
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
        ) {
            this(targetDir, clientId, centralUrl, jwtToken, pollInterval, repoUrl, repoUsername,
                    repoPassword, artifactName, healthCheckUrl, wildflyHome,
                    Boolean.valueOf(serviceMode), serviceName, dbUrl, dbUsername, dbPassword,
                    Boolean.valueOf(uiEnabled), uiPort, Boolean.valueOf(selfUpdateEnabled));
        }
    }

    public record InitResult(Path yamlPath, Path envPath) {}

    public InitResult writeConfiguration(InitParams params) throws IOException {
        return writeConfiguration(params, null);
    }

    /**
     * @param aclPrincipals contas que recebem Controle Total junto com SYSTEM e Administradores (usuário do
     *                      serviço e usuário que está instalando). {@code null} mantém a lista atual de
     *                      {@code agent.acl.principals}; contas removidas da lista perdem as ACEs explícitas.
     */
    public InitResult writeConfiguration(InitParams params, List<String> aclPrincipals) throws IOException {
        Path dir = params.targetDir().toAbsolutePath().normalize();
        Path logsDir = dir.resolve("logs");
        Path downloadsDir = dir.resolve("downloads");
        Files.createDirectories(dir);
        Files.createDirectories(logsDir);
        Files.createDirectories(downloadsDir);

        Path yamlPath = dir.resolve("application.yaml");
        Path envPath = dir.resolve(".env");
        Map<String, Object> existingYaml = loadYamlMapIfExists(yamlPath);
        List<String> previousPrincipals = readAclPrincipals(existingYaml);
        List<String> principals = aclPrincipals != null ? sanitizePrincipals(aclPrincipals) : previousPrincipals;

        // Restringe a ACL do diretório raiz e subpastas ANTES de criar .env / binários,
        // eliminando a herança permissiva de C:\ProgramData (Users CreateFiles + CREATOR OWNER)
        // e evitando janela TOCTOU onde segredos recém-gravados pudessem ser lidos por Users.
        restrictDirectoryPermissions(dir, principals);
        restrictDirectoryPermissions(logsDir, principals);
        restrictDirectoryPermissions(downloadsDir, principals);
        revokeRemovedPrincipals(dir, previousPrincipals, principals);

        String renderedYaml = renderMergedApplicationYaml(params, dir, withAclPrincipals(existingYaml, principals));
        Files.writeString(yamlPath, renderedYaml, StandardCharsets.UTF_8);

        // Resolve o service-name e service-mode efetivos (preservando os do YAML existente caso não informados) para o .env
        String effectiveServiceName = firstNonBlank(
                params.serviceName(),
                getNestedString(existingYaml, "driver", "wildfly", "service-name"),
                DEFAULT_SERVICE_NAME
        );
        boolean effectiveServiceMode = resolveBoolean(
                params.serviceMode(),
                getNestedObject(existingYaml, "driver", "wildfly", "service-mode"),
                true
        );
        writeEnvFile(envPath, buildEnvVars(params, effectiveServiceMode, effectiveServiceName));
        restrictSecretFilePermissions(envPath, principals);
        Path uiToken = dir.resolve(".ui-token");
        if (Files.isRegularFile(uiToken)) {
            restrictSecretFilePermissions(uiToken, principals);
        }

        log.info("Configuração gravada com permissões restritas em {} e {}", yamlPath, envPath);
        return new InitResult(yamlPath, envPath);
    }

    public static String renderApplicationYaml(InitParams p, Path baseDir) {
        return renderMergedApplicationYaml(p, baseDir, Map.of());
    }

    /**
     * Faz merge profundo das configurações informadas sobre um mapa YAML pré-existente,
     * preservando chaves customizadas (ex: start-timeout-seconds, management-port, quarkus.log.*)
     * e mantendo driver.wildfly.home / health-check-url existentes quando omitidos em {@code p}.
     */
    public static String renderMergedApplicationYaml(InitParams p, Path baseDir, Map<String, Object> existingRoot) {
        Map<String, Object> root = deepCopyMap(existingRoot);
        String homeNormalized = sanitizeSingleLine(baseDir.toAbsolutePath().toString()).replace("\\", "/");

        Map<String, Object> agent = ensureSection(root, "agent");
        putResolvedString(agent, "client-id", p.clientId(), "CONFIGURE-ME");
        putResolvedString(agent, "central-url", p.centralUrl(), DEFAULT_CENTRAL_URL);
        putResolvedString(agent, "poll-interval", p.pollInterval(), DEFAULT_POLL_INTERVAL);
        if (p.targetDir() != null || !agent.containsKey("home")) {
            agent.put("home", homeNormalized);
        }

        Map<String, Object> ui = ensureSection(agent, "ui");
        ui.put("enabled", resolveBoolean(p.uiEnabled(), ui.get("enabled"), true));
        if (p.uiPort() > 0) {
            ui.put("port", p.uiPort());
        } else if (!ui.containsKey("port")) {
            ui.put("port", DEFAULT_UI_PORT);
        }

        Map<String, Object> selfUpdate = ensureSection(agent, "self-update");
        selfUpdate.put("enabled", resolveBoolean(p.selfUpdateEnabled(), selfUpdate.get("enabled"), true));

        Map<String, Object> driver = ensureSection(root, "driver");
        if (!driver.containsKey("type")) {
            driver.put("type", "wildfly");
        }
        Map<String, Object> wildfly = ensureSection(driver, "wildfly");
        String normalizedWfHome = (p.wildflyHome() != null && !p.wildflyHome().isBlank())
                ? sanitizeSingleLine(p.wildflyHome()).replace("\\", "/")
                : null;
        putResolvedString(wildfly, "home", normalizedWfHome, DEFAULT_WILDFLY_HOME);
        putResolvedString(wildfly, "artifact-name", p.artifactName(), DEFAULT_ARTIFACT_NAME);
        putResolvedString(wildfly, "health-check-url", p.healthCheckUrl(), DEFAULT_HEALTH_URL);
        wildfly.put("service-mode", resolveBoolean(p.serviceMode(), wildfly.get("service-mode"), true));
        putResolvedString(wildfly, "service-name", p.serviceName(), DEFAULT_SERVICE_NAME);

        Map<String, Object> download = ensureSection(root, "download");
        Map<String, Object> repository = ensureSection(download, "repository");
        putResolvedString(repository, "url", p.repoUrl(), DEFAULT_REPO_URL);
        putResolvedString(repository, "username", p.repoUsername(), DEFAULT_REPO_USER);

        StringBuilder sb = new StringBuilder();
        sb.append("# Gerado por wonderagent init\n");
        dumpYamlMap(sb, root, 0, true);
        return sb.toString();
    }

    /**
     * Lê um valor escalar aninhado de um arquivo application.yaml (ex: "driver", "wildfly", "home").
     */
    public static Optional<String> readYamlValue(Path yamlFile, String... keys) {
        Map<String, Object> root = loadYamlMapIfExists(yamlFile);
        String val = getNestedString(root, keys);
        return (val != null && !val.isBlank()) ? Optional.of(val.trim()) : Optional.empty();
    }

    /**
     * Resolve o diretório {@code agent.home} configurado em {@code {workDir}/application.yaml}
     * (ou retorna {@code workDir} normalizado quando o YAML não existir ou mantiver placeholder não resolvido).
     */
    public static Path resolveConfiguredAgentHome(Path workDir) {
        if (workDir == null) {
            return Path.of("wonderagent-data").toAbsolutePath().normalize();
        }
        Path normalizedWorkDir = workDir.toAbsolutePath().normalize();
        Path yaml = normalizedWorkDir.resolve("application.yaml");
        Optional<String> raw = readYamlValue(yaml, "agent", "home");
        if (raw.isEmpty()) {
            return normalizedWorkDir;
        }
        String workDirSlash = normalizedWorkDir.toString().replace("\\", "/");
        Map<String, String> dotEnv = new LinkedHashMap<>(readDotEnvMap(normalizedWorkDir.resolve(".env")));
        dotEnv.putIfAbsent("user.dir", workDirSlash);
        dotEnv.putIfAbsent("wonder.default.home", workDirSlash);
        String expanded = expandPlaceholders(raw.get(), workDirSlash, dotEnv);
        if (expanded.contains("${")) {
            return normalizedWorkDir;
        }
        return Path.of(expanded).toAbsolutePath().normalize();
    }

    /**
     * Resolve o diretório {@code driver.wildfly.home} configurado em {@code {workDir}/application.yaml},
     * expandindo {@code ${agent.home}} e demais placeholders {@code ${VAR:default}} (via propriedades de
     * sistema, variáveis de ambiente ou {@code {workDir}/.env}). Caso persista placeholder não resolvido,
     * faz fallback seguro para {@code {workDir}/wildfly}.
     */
    public static Path resolveConfiguredWildflyHome(Path workDir) {
        Path yaml = workDir.resolve("application.yaml");
        Optional<String> raw = readYamlValue(yaml, "driver", "wildfly", "home");
        if (raw.isEmpty()) {
            return workDir.resolve("wildfly");
        }
        String agentHomeStr = readYamlValue(yaml, "agent", "home")
                .orElseGet(() -> workDir.toAbsolutePath().toString().replace("\\", "/"));
        Map<String, String> dotEnv = readDotEnvMap(workDir.resolve(".env"));
        String expanded = expandPlaceholders(raw.get(), agentHomeStr, dotEnv);
        if (expanded.contains("${")) {
            log.warn("Placeholder não resolvido em driver.wildfly.home ('{}') — usando fallback {}/wildfly",
                    raw.get(), workDir);
            return workDir.resolve("wildfly");
        }
        return Path.of(expanded);
    }

    private static String expandPlaceholders(String input, String agentHomeStr, Map<String, String> dotEnv) {
        String current = input.replace("${agent.home}", agentHomeStr);
        Matcher m = PLACEHOLDER_PATTERN.matcher(current);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String key = m.group(1).trim();
            String defVal = m.group(2);
            String resolved = System.getProperty(key);
            if (resolved == null || resolved.isBlank()) {
                resolved = System.getenv(key);
            }
            if ((resolved == null || resolved.isBlank()) && dotEnv != null) {
                resolved = dotEnv.get(key);
            }
            if ((resolved == null || resolved.isBlank()) && defVal != null) {
                resolved = defVal;
            }
            if (resolved != null) {
                m.appendReplacement(sb, Matcher.quoteReplacement(resolved));
            } else {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
            }
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static Map<String, String> readDotEnvMap(Path envFile) {
        if (envFile == null || !Files.isRegularFile(envFile)) {
            return Map.of();
        }
        // Mesmo formato (java.util.Properties) usado pelo Quarkus ao ler o .env, incluindo escapes de '\'
        Map<String, String> vars = new LinkedHashMap<>();
        try (var reader = Files.newBufferedReader(envFile, StandardCharsets.UTF_8)) {
            java.util.Properties props = new java.util.Properties();
            props.load(reader);
            props.forEach((k, v) -> vars.put(String.valueOf(k).trim(), String.valueOf(v).trim()));
        } catch (IOException | IllegalArgumentException ignored) {}
        return vars;
    }

    static Map<String, Object> loadYamlMapIfExists(Path yamlFile) {
        if (yamlFile == null || !Files.isRegularFile(yamlFile)) {
            return Map.of();
        }
        try {
            Object loaded = createStringPreservingYaml().load(Files.readString(yamlFile, StandardCharsets.UTF_8));
            if (loaded instanceof Map<?, ?> rawMap) {
                return castToStringMap(rawMap);
            }
        } catch (Exception e) {
            log.warn("Não foi possível parsear {} existente para merge (recriando): {}", yamlFile, e.getMessage());
        }
        return Map.of();
    }

    private static Yaml createStringPreservingYaml() {
        LoaderOptions loaderOpts = new LoaderOptions();
        DumperOptions dumperOpts = new DumperOptions();
        Resolver noTimestampResolver = new Resolver() {
            @Override
            protected void addImplicitResolvers() {
                addImplicitResolver(Tag.BOOL, BOOL, "yYnNtTfFoO", 10);
                addImplicitResolver(Tag.INT, INT, "-+0123456789", 10);
                addImplicitResolver(Tag.FLOAT, FLOAT, "-+0123456789.", 10);
                addImplicitResolver(Tag.MERGE, MERGE, "<", 10);
                addImplicitResolver(Tag.NULL, NULL, "~nN\0", 10);
                addImplicitResolver(Tag.NULL, EMPTY, null, 10);
                // Omite Tag.TIMESTAMP para que datas ISO (ex: 2024-01-01) permaneçam String
            }
        };
        return new Yaml(new SafeConstructor(loaderOpts), new Representer(dumperOpts), dumperOpts, loaderOpts, noTimestampResolver);
    }

    private static List<Object> deepCopyList(List<?> list) {
        List<Object> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof Map<?, ?> nested) {
                out.add(castToStringMap(nested));
            } else if (item instanceof List<?> subList) {
                out.add(deepCopyList(subList));
            } else {
                out.add(item);
            }
        }
        return out;
    }

    private static Map<String, Object> castToStringMap(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (source == null) return copy;
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            if (entry.getKey() == null) continue;
            String key = String.valueOf(entry.getKey());
            Object val = entry.getValue();
            if (val instanceof Map<?, ?> nested) {
                copy.put(key, castToStringMap(nested));
            } else if (val instanceof List<?> list) {
                copy.put(key, deepCopyList(list));
            } else {
                copy.put(key, val);
            }
        }
        return copy;
    }

    private static Map<String, Object> deepCopyMap(Map<String, Object> source) {
        return castToStringMap(source);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> ensureSection(Map<String, Object> parent, String key) {
        Object existing = parent.get(key);
        if (existing instanceof Map<?, ?> map) {
            Map<String, Object> typed = (Map<String, Object>) map;
            return typed;
        }
        Map<String, Object> created = new LinkedHashMap<>();
        parent.put(key, created);
        return created;
    }

    private static void putResolvedString(Map<String, Object> target, String key,
                                          String explicitValue, String defaultIfMissing) {
        if (explicitValue != null) {
            String clean = sanitizeSingleLine(explicitValue).trim();
            if (!clean.isBlank()) {
                target.put(key, clean);
                return;
            }
        }
        Object existing = target.get(key);
        if (existing != null && !String.valueOf(existing).isBlank()) {
            return;
        }
        target.put(key, defaultIfMissing);
    }

    private static Object getNestedObject(Map<String, Object> root, String... keys) {
        Object cur = root;
        for (String k : keys) {
            if (!(cur instanceof Map<?, ?> map)) {
                return null;
            }
            cur = map.get(k);
        }
        return cur;
    }

    private static String getNestedString(Map<String, Object> root, String... keys) {
        Object cur = getNestedObject(root, keys);
        return cur != null ? String.valueOf(cur) : null;
    }

    private static boolean resolveBoolean(Boolean explicitValue, Object existingValue, boolean defaultIfMissing) {
        if (explicitValue != null) {
            return explicitValue;
        }
        if (existingValue instanceof Boolean b) {
            return b;
        }
        if (existingValue != null) {
            String s = String.valueOf(existingValue).trim();
            if ("true".equalsIgnoreCase(s)) return true;
            if ("false".equalsIgnoreCase(s)) return false;
        }
        return defaultIfMissing;
    }

    @SuppressWarnings("unchecked")
    private static void dumpYamlMap(StringBuilder sb, Map<String, Object> map, int indent, boolean blankBetweenTopSections) {
        String pad = " ".repeat(indent);
        int idx = 0;
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            if (blankBetweenTopSections && indent == 0 && idx > 0) {
                sb.append("\n");
            }
            idx++;
            String key = formatYamlKey(entry.getKey());
            Object val = entry.getValue();
            if (val instanceof Map<?, ?> nested) {
                Map<String, Object> nestedTyped = (Map<String, Object>) nested;
                if (nestedTyped.isEmpty()) {
                    sb.append(pad).append(key).append(": {}\n");
                } else {
                    sb.append(pad).append(key).append(":\n");
                    dumpYamlMap(sb, nestedTyped, indent + 2, false);
                }
            } else if (val instanceof List<?> list) {
                if (list.isEmpty()) {
                    sb.append(pad).append(key).append(": []\n");
                } else {
                    sb.append(pad).append(key).append(":\n");
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> itemMap) {
                            dumpYamlListMapItem(sb, (Map<String, Object>) itemMap, indent + 2);
                        } else {
                            sb.append(pad).append("  - ").append(formatYamlScalar(item)).append("\n");
                        }
                    }
                }
            } else {
                sb.append(pad).append(key).append(": ").append(formatYamlScalar(val)).append("\n");
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void dumpYamlListMapItem(StringBuilder sb, Map<String, Object> itemMap, int listIndent) {
        String dashPad = " ".repeat(listIndent);
        String contPad = " ".repeat(listIndent + 2);
        if (itemMap.isEmpty()) {
            sb.append(dashPad).append("- {}\n");
            return;
        }
        boolean first = true;
        for (Map.Entry<String, Object> e : itemMap.entrySet()) {
            String prefix = first ? (dashPad + "- ") : contPad;
            first = false;
            String k = formatYamlKey(e.getKey());
            Object v = e.getValue();
            if (v instanceof Map<?, ?> nested) {
                Map<String, Object> nestedTyped = (Map<String, Object>) nested;
                if (nestedTyped.isEmpty()) {
                    sb.append(prefix).append(k).append(": {}\n");
                } else {
                    sb.append(prefix).append(k).append(":\n");
                    dumpYamlMap(sb, nestedTyped, listIndent + 4, false);
                }
            } else if (v instanceof List<?> subList) {
                if (subList.isEmpty()) {
                    sb.append(prefix).append(k).append(": []\n");
                } else {
                    sb.append(prefix).append(k).append(":\n");
                    for (Object sub : subList) {
                        if (sub instanceof Map<?, ?> subMap) {
                            dumpYamlListMapItem(sb, (Map<String, Object>) subMap, listIndent + 4);
                        } else {
                            sb.append(contPad).append("  - ").append(formatYamlScalar(sub)).append("\n");
                        }
                    }
                }
            } else {
                sb.append(prefix).append(k).append(": ").append(formatYamlScalar(v)).append("\n");
            }
        }
    }

    private static String formatYamlKey(String key) {
        if (key.matches("^[A-Za-z0-9._-]+$")) {
            return key;
        }
        return yamlQuote(key);
    }

    private static String formatYamlScalar(Object val) {
        if (val == null) return "null";
        if (val instanceof Boolean || val instanceof Number) {
            return String.valueOf(val);
        }
        return yamlQuote(String.valueOf(val));
    }

    private static Map<String, String> buildEnvVars(InitParams p, boolean effectiveServiceMode, String effectiveServiceName) {
        Map<String, String> vars = new LinkedHashMap<>();
        putIfNotBlank(vars, "AGENT_JWT_TOKEN", p.jwtToken());
        putIfNotBlank(vars, "WONDER_REPO_PASSWORD", p.repoPassword());
        putIfNotBlank(vars, "DB_URL", p.dbUrl());
        putIfNotBlank(vars, "DB_USERNAME", p.dbUsername());
        putIfNotBlank(vars, "DB_PASSWORD", p.dbPassword());
        vars.put("WILDFLY_SERVICE_MODE", String.valueOf(effectiveServiceMode));
        putIfNotBlank(vars, "WILDFLY_SERVICE_NAME", effectiveServiceName);
        return vars;
    }

    /**
     * Atualiza as chaves gerenciadas no .env preservando quaisquer variáveis extras existentes
     * (por exemplo, WILDFLY_PROVISIONING_VERSION ou segredos anteriores deixados em branco no upgrade).
     * Em sistemas POSIX, grava em arquivo temporário criado já com modo 0600 e substitui atomicamente.
     */
    static void writeEnvFile(Path envFile, Map<String, String> updates) throws IOException {
        writeEnvFile(envFile, updates, Set.of());
    }

    /** Como {@link #writeEnvFile(Path, Map)}, removendo também as chaves em {@code removals}. */
    static void writeEnvFile(Path envFile, Map<String, String> updates, Set<String> removals) throws IOException {
        List<String> existing = Files.exists(envFile) ? Files.readAllLines(envFile, StandardCharsets.UTF_8) : List.of();
        List<String> out = new ArrayList<>();
        for (String line : existing) {
            String key = extractKey(line);
            if (key != null && (updates.containsKey(key) || removals.contains(key))) {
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
            String cleanVal = escapeDotEnvValue(sanitizeSingleLine(v));
            if (!cleanKey.isEmpty()) {
                out.add(cleanKey + "=" + cleanVal);
            }
        });
        String content = String.join("\n", out) + "\n";
        writeRestrictedTextFile(envFile, content);
    }

    /**
     * Atualiza chaves do {@code .env} em runtime (cadastro automático, configuração do banco pelo painel),
     * preservando as demais linhas, e reaplica a ACL restrita ao arquivo.
     */
    public void updateEnvFile(Path envFile, Map<String, String> updates, Set<String> removals) throws IOException {
        writeEnvFile(envFile, updates, removals != null ? removals : Set.of());
        restrictSecretFilePermissions(envFile);
    }

    /**
     * Grava um único valor escalar no {@code application.yaml} (ex: {@code agent.client-id} após o
     * cadastro automático), preservando as demais chaves.
     */
    public static void setYamlString(Path yamlFile, String value, String... keys) throws IOException {
        if (keys.length == 0) throw new IllegalArgumentException("keys vazio");
        Map<String, Object> root = deepCopyMap(loadYamlMapIfExists(yamlFile));
        Map<String, Object> section = root;
        for (int i = 0; i < keys.length - 1; i++) {
            section = ensureSection(section, keys[i]);
        }
        section.put(keys[keys.length - 1], sanitizeSingleLine(value));
        StringBuilder sb = new StringBuilder();
        sb.append("# Gerado por wonderagent init\n");
        dumpYamlMap(sb, root, 0, true);
        Files.writeString(yamlFile, sb.toString(), StandardCharsets.UTF_8);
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
        restrictDirectoryPermissions(directory, principalsSupplier.get());
    }

    /** Como {@link #restrictDirectoryPermissions(Path)}, concedendo também Controle Total herdável às contas informadas. */
    public void restrictDirectoryPermissions(Path directory, List<String> principals) throws IOException {
        if (isWindows()) {
            List<String> cmd = new ArrayList<>(List.of(
                    "icacls.exe",
                    directory.toAbsolutePath().toString(),
                    "/inheritance:r",
                    "/grant:r",
                    SID_SYSTEM_INHERIT,
                    SID_ADMINISTRATORS_INHERIT
            ));
            for (String p : sanitizePrincipals(principals)) {
                cmd.add(p + ":(OI)(CI)F");
            }
            runIcaclsOrThrow(cmd, directory);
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
        restrictSecretFilePermissions(secretFile, principalsSupplier.get());
    }

    /** Como {@link #restrictSecretFilePermissions(Path)}, concedendo também Controle Total às contas informadas. */
    public void restrictSecretFilePermissions(Path secretFile, List<String> principals) throws IOException {
        if (isWindows()) {
            List<String> cmd = new ArrayList<>(List.of(
                    "icacls.exe",
                    secretFile.toAbsolutePath().toString(),
                    "/inheritance:r",
                    "/grant:r",
                    SID_SYSTEM,
                    SID_ADMINISTRATORS
            ));
            for (String p : sanitizePrincipals(principals)) {
                cmd.add(p + ":F");
            }
            runIcaclsOrThrow(cmd, secretFile);
            return;
        }
        PosixFileAttributeView posix = Files.getFileAttributeView(secretFile, PosixFileAttributeView.class);
        if (posix != null) {
            Files.setPosixFilePermissions(secretFile, PosixFilePermissions.fromString("rw-------"));
        }
    }

    /**
     * Concede Controle Total às contas informadas sem remover as demais ACEs: herdável nos diretórios
     * (raiz do agente, WildFly fora dela) e explícito nos arquivos com herança removida ({@code .env},
     * {@code .ui-token}). Também grava as contas em {@code agent.acl.principals} do application.yaml do agente,
     * para que as ACLs reaplicadas em tempo de execução (self-update, .ui-token) as preservem. No-op fora do Windows.
     */
    public void grantPrincipalsAccess(Path agentDir, List<Path> extraDirs, List<String> principals) throws IOException {
        List<String> accounts = sanitizePrincipals(principals);
        if (accounts.isEmpty()) {
            return;
        }
        Path dir = agentDir.toAbsolutePath().normalize();
        Path yaml = dir.resolve("application.yaml");
        if (Files.isRegularFile(yaml)) {
            Map<String, Object> root = loadYamlMapIfExists(yaml);
            List<String> merged = new ArrayList<>(readAclPrincipals(root));
            for (String a : accounts) {
                if (merged.stream().noneMatch(m -> m.equalsIgnoreCase(a))) merged.add(a);
            }
            StringBuilder sb = new StringBuilder("# Gerado por wonderagent init\n");
            dumpYamlMap(sb, withAclPrincipals(root, merged), 0, true);
            Files.writeString(yaml, sb.toString(), StandardCharsets.UTF_8);
        }
        if (!isWindows()) {
            return;
        }
        List<Path> dirs = new ArrayList<>();
        dirs.add(dir);
        if (extraDirs != null) dirs.addAll(extraDirs);
        for (Path d : dirs) {
            if (!Files.isDirectory(d)) continue;
            List<String> cmd = new ArrayList<>(List.of("icacls.exe", d.toAbsolutePath().toString(), "/grant"));
            accounts.forEach(a -> cmd.add(a + ":(OI)(CI)F"));
            runIcaclsOrThrow(cmd, d);
        }
        for (String secret : List.of(".env", ".ui-token")) {
            Path f = dir.resolve(secret);
            if (!Files.isRegularFile(f)) continue;
            List<String> cmd = new ArrayList<>(List.of("icacls.exe", f.toAbsolutePath().toString(), "/grant"));
            accounts.forEach(a -> cmd.add(a + ":F"));
            runIcaclsOrThrow(cmd, f);
        }
    }

    /** Remove as ACEs explícitas de contas que saíram de {@code agent.acl.principals} (ex: volta para LocalSystem). */
    private void revokeRemovedPrincipals(Path dir, List<String> previous, List<String> current) throws IOException {
        if (!isWindows()) return;
        for (String old : previous) {
            if (current.stream().anyMatch(c -> c.equalsIgnoreCase(old))) continue;
            for (Path target : List.of(dir, dir.resolve(".env"), dir.resolve(".ui-token"))) {
                if (!Files.exists(target)) continue;
                runIcaclsOrThrow(List.of("icacls.exe", target.toAbsolutePath().toString(), "/remove:g", old), target);
            }
            log.info("Permissões explícitas de {} removidas de {}", old, dir);
        }
    }

    /** Contas extras de ACL configuradas no application.yaml de {@code agent.home} (vazio se indisponível). */
    private static List<String> configuredPrincipals() {
        try {
            Optional<String> home = org.eclipse.microprofile.config.ConfigProvider.getConfig()
                    .getOptionalValue("agent.home", String.class);
            if (home.isEmpty() || home.get().isBlank()) return List.of();
            return readAclPrincipals(loadYamlMapIfExists(Path.of(home.get()).resolve("application.yaml")));
        } catch (Exception e) {
            return List.of();
        }
    }

    static List<String> readAclPrincipals(Map<String, Object> root) {
        Object raw = getNestedObject(root, "agent", "acl", "principals");
        if (raw instanceof List<?> list) {
            return sanitizePrincipals(list.stream().map(o -> o == null ? null : String.valueOf(o)).toList());
        }
        if (raw instanceof String str) {
            return sanitizePrincipals(List.of(str.split(",")));
        }
        return List.of();
    }

    private static Map<String, Object> withAclPrincipals(Map<String, Object> root, List<String> principals) {
        Map<String, Object> copy = deepCopyMap(root);
        Map<String, Object> agent = ensureSection(copy, "agent");
        if (principals.isEmpty()) {
            Object acl = agent.get("acl");
            if (acl instanceof Map<?, ?> aclMap) {
                aclMap.remove("principals");
                if (aclMap.isEmpty()) agent.remove("acl");
            }
            return copy;
        }
        ensureSection(agent, "acl").put("principals", new ArrayList<Object>(principals));
        return copy;
    }

    /**
     * Normaliza contas para uso no icacls: remove vazias, duplicadas, LocalSystem/SYSTEM (já cobertos pelo SID)
     * e valores com caracteres que alterariam a sintaxe {@code conta:permissão}.
     */
    static List<String> sanitizePrincipals(List<String> principals) {
        List<String> out = new ArrayList<>();
        if (principals == null) return out;
        for (String raw : principals) {
            if (raw == null) continue;
            String p = sanitizeSingleLine(raw).strip();
            if (p.isEmpty() || p.contains(":") || p.contains("\"") || p.contains("*")) continue;
            String lower = p.toLowerCase(Locale.ROOT);
            if (lower.equals("localsystem") || lower.equals("system") || lower.endsWith("\\system")
                    || lower.endsWith("\\sistema") || lower.endsWith("$")) continue;
            if (out.stream().noneMatch(o -> o.equalsIgnoreCase(p))) out.add(p);
        }
        return out;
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

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null) {
                String sanitized = sanitizeSingleLine(v).trim();
                if (!sanitized.isBlank()) {
                    return sanitized;
                }
            }
        }
        return "";
    }

    static String sanitizeSingleLine(String value) {
        if (value == null) return "";
        return value.replace("\r", "").replace("\n", "").replace("\0", "");
    }

    /**
     * O Quarkus lê o .env do agente via SmallRye {@code DotEnvConfigSourceProvider}, que usa o formato
     * {@link java.util.Properties}: {@code \} é caractere de escape (ex: {@code ab\cd} viraria {@code abcd}
     * e {@code \n} uma quebra de linha). Escapa a barra invertida para que segredos cheguem intactos.
     * Não usar para o .env do WildFly, que é lido pelo cmd.exe/bash sem esse tratamento.
     */
    static String escapeDotEnvValue(String value) {
        if (value == null) return "";
        return value.replace("\\", "\\\\");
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
