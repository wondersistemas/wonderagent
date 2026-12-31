package br.com.wonder.agent.cli.command;

import br.com.wonder.agent.core.config.AgentConfigInitializer;
import br.com.wonder.agent.core.db.DatabaseConfigService;
import br.com.wonder.agent.core.db.DatabaseVersionReader;
import br.com.wonder.agent.core.db.DbProbe;
import br.com.wonder.agent.core.identity.AgentConfigLocation;
import br.com.wonder.agent.core.identity.AgentIdentity;
import br.com.wonder.agent.core.identity.EnrollmentService;
import br.com.wonder.agent.core.offline.BundleCreator;
import br.com.wonder.agent.core.offline.BundleImporter;
import br.com.wonder.agent.core.offline.OfflineStore;
import br.com.wonder.agent.core.poll.AgentOrchestrator;
import br.com.wonder.agent.core.provision.JdkProvisioner;
import br.com.wonder.agent.core.provision.WildflyProvisioner;
import br.com.wonder.agent.core.service.ServiceAccount;
import br.com.wonder.agent.core.service.WinSwServiceManager;
import br.com.wonder.agent.core.ui.LocalWebUiServer;
import br.com.wonder.agent.core.update.AgentSelfUpdater;
import br.com.wonder.agent.model.deploy.Artifact;
import br.com.wonder.agent.model.driver.RuntimeDriver;
import br.com.wonder.agent.model.state.RuntimeState;
import io.quarkus.arc.Unremovable;
import io.quarkus.picocli.runtime.annotations.TopCommand;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.config.ConfigProvider;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import picocli.CommandLine.*;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;

/**
 * Comandos CLI do agente. Entry point: wonderagent.exe [comando]
 * Sem comando: inicia em modo serviço (bloqueante).
 *
 * Ver docs/api/agent-cli.md para referência completa.
 */
@Slf4j
@TopCommand
@Dependent
@Command(
    name = "wonderagent",
    mixinStandardHelpOptions = true,
    versionProvider = WonderAgentCommand.ConfigVersionProvider.class,
    description = "WonderAgent — agente pull de deploy on-premises",
    subcommands = {
        WonderAgentCommand.StatusCommand.class,
        WonderAgentCommand.DetectCommand.class,
        WonderAgentCommand.VerifAtualizacaoCommand.class,
        WonderAgentCommand.DownloadCommand.class,
        WonderAgentCommand.DeployCommand.class,
        WonderAgentCommand.InitCommand.class,
        WonderAgentCommand.InstallCommand.class,
        WonderAgentCommand.UninstallCommand.class,
        WonderAgentCommand.UiCommand.class,
        WonderAgentCommand.SelfUpdateCommand.class,
        WonderAgentCommand.ConfigCommand.class,
        WonderAgentCommand.DbVersionCommand.class,
        WonderAgentCommand.EnrollCommand.class,
        WonderAgentCommand.DbCheckCommand.class,
        WonderAgentCommand.DbConfigCommand.class,
        WonderAgentCommand.BundleCommand.class,
        WonderAgentCommand.ReportCommand.class,
        WonderAgentCommand.DownloadServerCommand.class,
        WonderAgentCommand.ApplyServerCommand.class,
        WonderAgentCommand.ProvisionarCommand.class,
        WonderAgentCommand.ProvisionarJdkCommand.class,
        WonderAgentCommand.StopWildflyCommand.class,
        WonderAgentCommand.StartWildflyCommand.class,
    }
)
public class WonderAgentCommand implements Runnable {

    @Inject AgentOrchestrator orchestrator;
    @Inject LocalWebUiServer localWebUiServer;

    @ConfigProperty(name = "agent.home", defaultValue = "wonderagent-data")
    String agentHome;

    @ConfigProperty(name = "agent.version", defaultValue = "1.0.0-SNAPSHOT")
    String agentVersion;

    @Option(names = "--trace", description = "Ativa log no nível TRACE para diagnóstico detalhado",
            hidden = true) // lido em Main.run() antes do CDI — mantido aqui só para o parser aceitar o arg
    boolean trace;

    @Override
    public void run() {
        log.info("Iniciando WonderAgent em modo serviço");
        if (localWebUiServer != null) {
            localWebUiServer.startIfEnabled();
        }
        orchestrator.startServiceMode();
        orchestrator.startScheduler();
        writeBootHealthyMarker();
        // Bloqueia a thread main até Ctrl+C / shutdown do serviço Windows
        CountDownLatch latch = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(latch::countDown, "wonderagent-shutdown"));
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    void writeBootHealthyMarker() {
        try {
            Path home = Path.of(agentHome != null && !agentHome.isBlank() ? agentHome : "wonderagent-data");
            Files.createDirectories(home);
            Path marker = home.resolve(AgentSelfUpdater.BOOT_HEALTHY_MARKER_NAME);
            String content = "pid=" + ProcessHandle.current().pid() + "\n"
                    + "version=" + (agentVersion != null ? agentVersion : "unknown") + "\n"
                    + "startedAtEpochMs=" + System.currentTimeMillis() + "\n";
            Files.writeString(marker, content, StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("Não foi possível gravar marcador de boot saudável (.boot-healthy): {}", e.getMessage());
        }
    }

    static void enableTrace(boolean trace) {
        if (!trace) return;
        org.jboss.logmanager.LogContext ctx = org.jboss.logmanager.LogContext.getLogContext();
        org.jboss.logmanager.Logger root = ctx.getLogger("");
        root.setLevel(org.jboss.logmanager.Level.TRACE);
        for (java.util.logging.Handler h : root.getHandlers()) {
            if (h instanceof org.jboss.logmanager.ExtHandler eh) {
                eh.setLevel(org.jboss.logmanager.Level.TRACE);
            } else {
                h.setLevel(java.util.logging.Level.FINEST);
            }
        }
        System.out.println("[trace] Nível de log alterado para TRACE");
    }

    @Unremovable
    @Dependent
    @RegisterForReflection
    public static class ConfigVersionProvider implements IVersionProvider {
        @Override
        public String[] getVersion() {
            String version = ConfigProvider.getConfig()
                    .getOptionalValue("agent.version", String.class)
                    .orElse("1.0.0-SNAPSHOT");
            return new String[]{version};
        }
    }

    @Unremovable
    @Dependent
    @Command(name = "status", mixinStandardHelpOptions = true,
             description = "Mostra estado atual do runtime e versão instalada")
    static class StatusCommand implements Runnable {
        @Inject RuntimeDriver driver;

        @Override
        public void run() {
            RuntimeState state = driver.detectState();
            String version = driver.getInstalledVersion();
            System.out.printf("Estado:  %s%n", state);
            System.out.printf("Versão:  %s%n", version != null ? version : "(desconhecida)");
            System.out.printf("Saúde:   %s%n", driver.healthCheck().healthy() ? "OK" : "FALHOU");
            for (var extra : driver.getInstalledExtras()) {
                var health = driver.healthCheckExtra(extra);
                System.out.printf("%s:  %s — %s%n", extra.artifactId(), extra.version(),
                        health.healthy() ? "OK"
                                : health.pending() ? health.details() : "FALHOU (" + health.details() + ")");
            }
        }
    }

    @Unremovable
    @Dependent
    @Command(name = "detect", mixinStandardHelpOptions = true,
             description = "Detecta e imprime o estado do runtime sem agir")
    static class DetectCommand implements Runnable {
        @Inject RuntimeDriver driver;

        @Override
        public void run() {
            System.out.println(driver.detectState());
        }
    }

    @Unremovable
    @Dependent
    @Command(name = "verif_atualizacao", mixinStandardHelpOptions = true,
             description = "Executa um ciclo de poll único: verifica e aplica se necessário")
    static class VerifAtualizacaoCommand implements Callable<Integer> {
        @Inject AgentOrchestrator orchestrator;
        @Option(names = "--trace", description = "Ativa log no nível TRACE para diagnóstico detalhado",
                hidden = true) boolean trace;

        @Override
        public Integer call() {
            return orchestrator.pollNowWithOutcome(System.out::println) == AgentOrchestrator.PollOutcome.SUCCESS
                    ? ExitCode.OK : ExitCode.SOFTWARE;
        }
    }

    @Unremovable
    @Dependent
    @Command(name = "download", mixinStandardHelpOptions = true,
             description = "Consulta o servidor central e baixa nova versão se disponível (sem fazer deploy)")
    static class DownloadCommand implements Callable<Integer> {
        @Inject AgentOrchestrator orchestrator;
        @Option(names = "--trace", description = "Ativa log no nível TRACE para diagnóstico detalhado",
                hidden = true) boolean trace;

        @Override
        public Integer call() {
            try {
                return runExclusiveOrFail(orchestrator,
                        () -> orchestrator.downloadArtifactOnly(System.out::println) ? ExitCode.OK : ExitCode.SOFTWARE);
            } catch (Exception e) {
                System.err.println("ERRO ao baixar atualização: " + e.getMessage());
                return ExitCode.SOFTWARE;
            }
        }
    }

    @Unremovable
    @Dependent
    @Command(name = "deploy", mixinStandardHelpOptions = true,
             description = "Faz deploy do artefato já baixado pelo comando download")
    static class DeployCommand implements Callable<Integer> {
        @Inject AgentOrchestrator orchestrator;
        @Option(names = "--trace", description = "Ativa log no nível TRACE para diagnóstico detalhado",
                hidden = true) boolean trace;

        @ConfigProperty(name = "download.temp-dir")
        String tempDir;

        @ConfigProperty(name = "driver.wildfly.artifact-name")
        String artifactName;

        @Override
        public Integer call() {
            Path warFile;
            try {
                warFile = findWarInTempDir();
            } catch (IOException e) {
                System.err.println("ERRO ao acessar diretório de downloads: " + e.getMessage());
                return ExitCode.SOFTWARE;
            }

            if (warFile == null) {
                System.err.println("Nenhum artefato encontrado em " + tempDir + " — execute 'wonderagent download' primeiro.");
                return ExitCode.SOFTWARE;
            }

            // Extrai a versão do nome do arquivo: wnfe-war-2.5.0.war → 2.5.0
            String version = extractVersion(warFile.getFileName().toString());
            Artifact artifact = new Artifact(
                    artifactName.replace(".war", ""),
                    version,
                    null,
                    warFile
            );
            java.util.concurrent.atomic.AtomicBoolean deployed = new java.util.concurrent.atomic.AtomicBoolean(false);
            boolean ran = orchestrator.tryRunExclusive(
                    () -> deployed.set(orchestrator.deployArtifact(artifact, System.out::println)));
            if (!ran) {
                System.err.println("ERRO: outra operação do WonderAgent já está em andamento (lock "
                        + AgentOrchestrator.ORCHESTRATOR_LOCK_FILE + " ocupado).");
                return ExitCode.SOFTWARE;
            }
            return deployed.get() ? ExitCode.OK : ExitCode.SOFTWARE;
        }

        private Path findWarInTempDir() throws IOException {
            Path dir = Path.of(tempDir);
            if (!Files.isDirectory(dir)) return null;
            try (var stream = Files.list(dir)) {
                return stream
                        .filter(p -> p.getFileName().toString().endsWith(".war"))
                        .max(java.util.Comparator.comparingLong(p -> {
                            try { return Files.getLastModifiedTime(p).toMillis(); }
                            catch (IOException e) { return 0L; }
                        }))
                        .orElse(null);
            }
        }

        private static String extractVersion(String filename) {
            // wnfe-war-2.5.0.war → 2.5.0
            String withoutExt = filename.endsWith(".war") ? filename.substring(0, filename.length() - 4) : filename;
            int lastDash = withoutExt.lastIndexOf('-');
            return lastDash >= 0 ? withoutExt.substring(lastDash + 1) : withoutExt;
        }
    }

    @Unremovable
    @Dependent
    @Command(name = "init", mixinStandardHelpOptions = true,
             description = "Assistente de configuração inicial: gera application.yaml e .env (interativo ou --non-interactive)")
    static class InitCommand implements Callable<Integer> {

        @Inject AgentConfigInitializer initializer;

        @Option(names = "--dir", description = "Diretório de configuração do agente",
                defaultValue = "C:\\ProgramData\\WonderAgent")
        String targetDir;

        @Option(names = "--non-interactive", description = "Não solicita entrada no console (uso em instaladores/scripts)")
        boolean nonInteractive;

        @Option(names = "--client-id", description = "Identificador único da instalação (clientId)")
        String clientId;

        @Option(names = "--central-url", description = "URL do servidor central")
        String centralUrl;

        @Option(names = "--jwt-token", description = "Token JWT do agente (ou variável INIT_JWT_TOKEN)")
        String jwtToken;

        @Option(names = "--poll-interval", description = "Intervalo de poll ISO-8601 (ex: PT300S)")
        String pollInterval;

        @Option(names = "--repo-url", description = "URL base do Reposilite")
        String repoUrl;

        @Option(names = "--repo-user", description = "Usuário do Reposilite")
        String repoUser;

        @Option(names = "--repo-password", description = "Senha do Reposilite (ou variável INIT_REPO_PASSWORD)")
        String repoPassword;

        @Option(names = "--artifact-name", description = "Nome do arquivo WAR no WildFly")
        String artifactName;

        @Option(names = "--health-url", description = "URL de health-check da aplicação")
        String healthCheckUrl;

        @Option(names = "--wildfly-home", description = "Caminho customizado do WildFly (padrão: {agent.home}/wildfly)")
        String wildflyHome;

        @Option(names = "--service-mode", description = "Gerenciar WildFly como serviço Windows (true/false)")
        Boolean serviceMode;

        @Option(names = "--wildfly-service-name", description = "Nome do serviço Windows do WildFly")
        String wildflyServiceName;

        @Option(names = "--db-url", description = "URL JDBC Oracle (opcional)")
        String dbUrl;

        @Option(names = "--db-user", description = "Usuário Oracle (opcional)")
        String dbUser;

        @Option(names = "--db-password", description = "Senha Oracle (ou variável INIT_DB_PASSWORD)")
        String dbPassword;

        @Option(names = "--ui-enabled", description = "Habilitar painel web local em 127.0.0.1 (true/false)")
        Boolean uiEnabled;

        @Option(names = "--ui-port", description = "Porta do painel web local")
        Integer uiPort;

        @Option(names = "--acl-principal",
                description = "Conta com Controle Total na pasta do agente além de SYSTEM/Administradores "
                        + "(repetível: usuário do serviço e usuário que está instalando). Omitida: mantém a lista atual.")
        List<String> aclPrincipals;

        @Option(names = "--self-update", description = "Habilitar auto-update do agente (true/false)")
        Boolean selfUpdateEnabled;

        @Inject EnrollmentService enrollmentService;

        @Option(names = "--enroll-key",
                description = "Chave de cadastro automático no servidor central (ou variável INIT_ENROLL_KEY). "
                        + "Usada só se a instalação ainda não tiver clientId/token.")
        String enrollKey;

        @Option(names = "--display-name", description = "Nome sugerido para a instalação no cadastro automático (padrão: hostname)")
        String displayName;

        @Option(names = "--mode", description = "online (padrão) ou offline (sem acesso ao servidor central)")
        String mode;

        @Option(names = "--no-enroll", description = "Grava a chave de cadastro sem tentar cadastrar agora (o serviço tenta no próximo poll)")
        boolean noEnroll;

        @Override
        public Integer call() {
            try {
                // Aceita segredos via variável de ambiente para evitar exposição na linha de comando
                String resolvedJwt = firstNonBlank(jwtToken, System.getenv("INIT_JWT_TOKEN"), System.getenv("AGENT_JWT_TOKEN"));
                String resolvedRepoPass = firstNonBlank(repoPassword, System.getenv("INIT_REPO_PASSWORD"), System.getenv("WONDER_REPO_PASSWORD"));
                String resolvedDbPass = firstNonBlank(dbPassword, System.getenv("INIT_DB_PASSWORD"), System.getenv("DB_PASSWORD"));

                int resolvedUiPort = uiPort != null ? uiPort : 0;

                if (!nonInteractive) {
                    BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
                    System.out.println("=== Assistente de Configuração do WonderAgent ===");
                    targetDir = prompt(reader, "Diretório de instalação", targetDir);
                    Path existingYaml = Path.of(targetDir, "application.yaml");
                    clientId = prompt(reader, "Client ID (recebido da Wonder)", firstNonBlank(
                            clientId,
                            AgentConfigInitializer.readYamlValue(existingYaml, "agent", "client-id").orElse(null),
                            "CONFIGURE-ME"));
                    centralUrl = prompt(reader, "URL do Servidor Central", firstNonBlank(
                            centralUrl,
                            AgentConfigInitializer.readYamlValue(existingYaml, "agent", "central-url").orElse(null),
                            AgentConfigInitializer.DEFAULT_CENTRAL_URL));
                    resolvedJwt = prompt(reader, "Token JWT do agente (vazio mantém atual)", firstNonBlank(resolvedJwt, ""));
                    pollInterval = prompt(reader, "Intervalo de poll (ISO-8601)", firstNonBlank(
                            pollInterval,
                            AgentConfigInitializer.readYamlValue(existingYaml, "agent", "poll-interval").orElse(null),
                            AgentConfigInitializer.DEFAULT_POLL_INTERVAL));
                    repoUrl = prompt(reader, "URL do Reposilite", firstNonBlank(
                            repoUrl,
                            AgentConfigInitializer.readYamlValue(existingYaml, "download", "repository", "url").orElse(null),
                            AgentConfigInitializer.DEFAULT_REPO_URL));
                    repoUser = prompt(reader, "Usuário do Reposilite", firstNonBlank(
                            repoUser,
                            AgentConfigInitializer.readYamlValue(existingYaml, "download", "repository", "username").orElse(null),
                            AgentConfigInitializer.DEFAULT_REPO_USER));
                    resolvedRepoPass = prompt(reader, "Senha do Reposilite (vazio mantém atual)", firstNonBlank(resolvedRepoPass, ""));
                    artifactName = prompt(reader, "Nome do WAR", firstNonBlank(
                            artifactName,
                            AgentConfigInitializer.readYamlValue(existingYaml, "driver", "wildfly", "artifact-name").orElse(null),
                            AgentConfigInitializer.DEFAULT_ARTIFACT_NAME));
                    healthCheckUrl = prompt(reader, "URL de Health Check", firstNonBlank(
                            healthCheckUrl,
                            AgentConfigInitializer.readYamlValue(existingYaml, "driver", "wildfly", "health-check-url").orElse(null),
                            AgentConfigInitializer.DEFAULT_HEALTH_URL));
                    wildflyHome = prompt(reader, "WildFly Home", firstNonBlank(
                            wildflyHome,
                            AgentConfigInitializer.readYamlValue(existingYaml, "driver", "wildfly", "home").orElse(null),
                            AgentConfigInitializer.DEFAULT_WILDFLY_HOME));
                    boolean defaultSvcMode = serviceMode != null
                            ? serviceMode
                            : AgentConfigInitializer.readYamlValue(existingYaml, "driver", "wildfly", "service-mode")
                                    .map(Boolean::parseBoolean)
                                    .orElse(true);
                    serviceMode = Boolean.parseBoolean(prompt(reader, "Gerenciar WildFly como serviço Windows? (true/false)", String.valueOf(defaultSvcMode)));
                    dbUrl = prompt(reader, "JDBC URL do Oracle (vazio para ignorar)", firstNonBlank(dbUrl, ""));
                    if (dbUrl != null && !dbUrl.isBlank()) {
                        dbUser = prompt(reader, "Usuário Oracle", firstNonBlank(dbUser, ""));
                        resolvedDbPass = prompt(reader, "Senha Oracle (vazio mantém atual)", firstNonBlank(resolvedDbPass, ""));
                    }
                    int promptPort = resolvedUiPort > 0
                            ? resolvedUiPort
                            : AgentConfigInitializer.readYamlValue(existingYaml, "agent", "ui", "port")
                                    .map(s -> { try { return Integer.parseInt(s); } catch (NumberFormatException e) { return AgentConfigInitializer.DEFAULT_UI_PORT; } })
                                    .orElse(AgentConfigInitializer.DEFAULT_UI_PORT);
                    boolean defaultUi = uiEnabled != null
                            ? uiEnabled
                            : AgentConfigInitializer.readYamlValue(existingYaml, "agent", "ui", "enabled")
                                    .map(Boolean::parseBoolean)
                                    .orElse(true);
                    uiEnabled = Boolean.parseBoolean(prompt(reader, "Habilitar painel web local em 127.0.0.1:" + promptPort + "? (true/false)", String.valueOf(defaultUi)));
                    resolvedUiPort = promptPort;
                }

                var params = new AgentConfigInitializer.InitParams(
                        Path.of(targetDir),
                        clientId,
                        centralUrl,
                        resolvedJwt,
                        pollInterval,
                        repoUrl,
                        repoUser,
                        resolvedRepoPass,
                        artifactName,
                        healthCheckUrl,
                        wildflyHome,
                        serviceMode,
                        wildflyServiceName,
                        dbUrl,
                        dbUser,
                        resolvedDbPass,
                        uiEnabled,
                        resolvedUiPort,
                        selfUpdateEnabled
                );

                Path dirPath = Path.of(targetDir).toAbsolutePath().normalize();
                boolean alreadyEnrolled = isEnrolled(dirPath, resolvedJwt);

                var result = initializer.writeConfiguration(params, aclPrincipals);
                System.out.println("Configuração criada com sucesso:");
                System.out.println("  application.yaml: " + result.yamlPath());
                System.out.println("  .env:             " + result.envPath());

                String resolvedMode = normalizeMode(mode);
                String resolvedKey = firstNonBlank(enrollKey, System.getenv("INIT_ENROLL_KEY"));
                var extraEnv = new java.util.LinkedHashMap<String, String>();
                if (resolvedMode != null) extraEnv.put("AGENT_MODE", resolvedMode);
                if (displayName != null && !displayName.isBlank()) extraEnv.put("AGENT_DISPLAY_NAME", displayName.strip());
                boolean pendingEnroll = resolvedKey != null && !alreadyEnrolled;
                if (pendingEnroll) extraEnv.put(EnrollmentService.ENV_ENROLL_KEY, resolvedKey);
                if (!extraEnv.isEmpty()) {
                    initializer.updateEnvFile(result.envPath(), extraEnv, java.util.Set.of());
                }

                if (pendingEnroll && !noEnroll && !"offline".equals(resolvedMode)) {
                    String url = AgentConfigInitializer.readYamlValue(result.yamlPath(), "agent", "central-url")
                            .filter(u -> !u.contains("${"))
                            .orElse(firstNonBlank(centralUrl, AgentConfigInitializer.DEFAULT_CENTRAL_URL));
                    try {
                        var resp = enrollmentService.enroll(url, resolvedKey, displayName, dirPath, System.out::println);
                        System.out.println("Cadastrado no servidor central: " + resp.name() + " (clientId " + resp.clientId() + ")");
                    } catch (Exception e) {
                        // Não é erro de instalação: pré-instalação sem rede ou central fora do ar
                        System.out.println("AVISO: cadastro no servidor central pendente (" + e.getMessage()
                                + "). O serviço tentará novamente a cada ciclo de poll.");
                        log.warn("Cadastro automático pendente no init: {}", e.getMessage());
                    }
                } else if (pendingEnroll) {
                    System.out.println("Chave de cadastro gravada — o serviço fará o cadastro no próximo poll.");
                }
                return ExitCode.OK;
            } catch (Exception e) {
                System.err.println("ERRO ao gerar configuração: " + e.getMessage());
                log.error("Falha no comando init", e);
                return ExitCode.SOFTWARE;
            }
        }

        /** Já há clientId real no YAML e token (informado agora ou presente no .env). */
        private static boolean isEnrolled(Path dir, String tokenFromArgs) {
            String id = AgentConfigInitializer.readYamlValue(dir.resolve("application.yaml"), "agent", "client-id").orElse("");
            if (id.isBlank() || AgentIdentity.UNCONFIGURED_CLIENT_ID.equalsIgnoreCase(id) || id.contains("${")) {
                return false;
            }
            if (tokenFromArgs != null && !tokenFromArgs.isBlank()) return true;
            try {
                Path env = dir.resolve(".env");
                return Files.isRegularFile(env) && Files.readAllLines(env).stream()
                        .anyMatch(l -> l.startsWith(EnrollmentService.ENV_JWT_TOKEN + "=")
                                && l.length() > EnrollmentService.ENV_JWT_TOKEN.length() + 1);
            } catch (IOException e) {
                return false;
            }
        }

        static String normalizeMode(String mode) {
            if (mode == null || mode.isBlank()) return null;
            String m = mode.strip().toLowerCase(java.util.Locale.ROOT);
            if (!m.equals("online") && !m.equals("offline")) {
                throw new IllegalArgumentException("--mode deve ser online ou offline: " + mode);
            }
            return m;
        }

        private static String prompt(BufferedReader reader, String label, String defaultValue) throws IOException {
            String suffix = (defaultValue != null && !defaultValue.isBlank()) ? " [" + defaultValue + "]" : "";
            System.out.print(label + suffix + ": ");
            System.out.flush();
            String line = reader.readLine();
            if (line == null || line.isBlank()) return defaultValue;
            return line.trim();
        }

        private static String firstNonBlank(String... values) {
            for (String v : values) {
                if (v != null && !v.isBlank()) return v;
            }
            return null;
        }
    }

    @Unremovable
    @Dependent
    @Command(name = "install", mixinStandardHelpOptions = true,
             description = "Registra WonderAgent (e opcionalmente WildFly) como serviço Windows via WinSW")
    static class InstallCommand implements Callable<Integer> {

        @Inject WinSwServiceManager serviceManager;
        @Inject AgentConfigInitializer configInitializer;

        @Parameters(index = "0", description = "Caminho completo para o wonderagent.exe",
                    defaultValue = "C:\\ProgramData\\WonderAgent\\wonderagent.exe")
        String exePath = "C:\\ProgramData\\WonderAgent\\wonderagent.exe";

        @Option(names = "--winsw", description = "Caminho para winsw.exe (padrão: procura no diretório do agente ou PATH)")
        String winswPath;

        @Option(names = "--work-dir", description = "Diretório de trabalho do serviço (padrão: pasta do wonderagent.exe)")
        String workDir;

        @Option(names = "--with-wildfly", description = "Também registra o WildFly como serviço Windows via WinSW")
        boolean withWildfly;

        @Option(names = "--wildfly-home", description = "Diretório raiz do WildFly (padrão: driver.wildfly.home do application.yaml ou {work-dir}\\wildfly)")
        String wildflyHome;

        @Option(names = "--wildfly-service-name", description = "Nome do serviço Windows do WildFly")
        String wildflyServiceName;

        @Option(names = "--start", description = "Inicia o(s) serviço(s) imediatamente após a instalação")
        boolean startAfterInstall;

        @Option(names = "--service-account",
                description = "Conta de logon dos serviços WonderAgent e WildFly: LocalSystem (padrão de serviços) "
                        + "ou DOMINIO\\usuario / .\\usuario (ex: usuário do desktop que acessa o certificado A3). "
                        + "Omitida: mantém a conta atual dos serviços já registrados.")
        String serviceAccount;

        @Option(names = "--service-password",
                description = "Senha da conta de serviço (prefira a variável INSTALL_SERVICE_PASSWORD). "
                        + "Em atualizações, omita para manter a credencial já registrada.")
        String servicePassword;

        @Override
        public Integer call() {
            try {
                Path exe = Path.of(exePath);
                Path dir = (workDir != null && !workDir.isBlank())
                        ? Path.of(workDir)
                        : (exe.getParent() != null ? exe.getParent() : Path.of("C:\\ProgramData\\WonderAgent"));

                Optional<ServiceAccount> account;
                try {
                    account = ServiceAccount.parse(serviceAccount,
                            (servicePassword != null && !servicePassword.isEmpty())
                                    ? servicePassword : System.getenv("INSTALL_SERVICE_PASSWORD"));
                } catch (IllegalArgumentException e) {
                    System.err.println("ERRO: " + e.getMessage());
                    return ExitCode.USAGE;
                }
                // A mesma conta vale para os dois serviços (o certificado A3 fica acessível ao WildFly tanto como
                // serviço quanto como processo filho do agente)
                ServiceAccount serviceAcct = account.orElse(null);
                ServiceAccount userAccount = account.filter(a -> !a.isLocalSystem()).orElse(null);
                List<Path> extraAclDirs = new ArrayList<>();

                Optional<Path> winsw = serviceManager.resolveWinswBinary(winswPath, dir);
                if (winsw.isEmpty()) {
                    System.err.println("ERRO: winsw.exe não encontrado em " + dir + " nem no PATH.");
                    System.err.println("Copie WinSW-x64.exe como winsw.exe para " + dir + " ou informe --winsw <caminho>.");
                    return ExitCode.SOFTWARE;
                }

                // O WildFly é registrado ANTES do agente: com --start, o agente executa o primeiro poll
                // imediatamente e pode chamar `sc start <WildFly>` — o serviço precisa já existir e não pode
                // estar no meio de um stop/uninstall/reinstall do wrapper WinSW.
                if (withWildfly) {
                    Path wfHome = (wildflyHome != null && !wildflyHome.isBlank())
                            ? Path.of(wildflyHome)
                            : AgentConfigInitializer.resolveConfiguredWildflyHome(dir);
                    String effectiveWfSvc = (wildflyServiceName != null && !wildflyServiceName.isBlank())
                            ? wildflyServiceName
                            : AgentConfigInitializer.readYamlValue(dir.resolve("application.yaml"), "driver", "wildfly", "service-name")
                                    .orElse(AgentConfigInitializer.DEFAULT_SERVICE_NAME);
                    if (userAccount != null) {
                        if (!wfHome.toAbsolutePath().normalize().startsWith(dir.toAbsolutePath().normalize())) {
                            Files.createDirectories(wfHome);
                            extraAclDirs.add(wfHome);
                        }
                        grantAccess(dir, extraAclDirs, userAccount);
                    }
                    serviceManager.installWildflyService(wfHome, effectiveWfSvc, dir, winsw.get(), false, serviceAcct);
                    System.out.println("Serviço " + effectiveWfSvc + " instalado/atualizado com sucesso via WinSW.");
                }

                log.info("Instalando serviço Windows WonderAgent via WinSW: exe={} winsw={}", exe, winsw.get());
                if (userAccount != null && !withWildfly) {
                    grantAccess(dir, extraAclDirs, userAccount);
                }
                serviceManager.installAgentService(exe, dir, winsw.get(), startAfterInstall, serviceAcct);
                System.out.println("Serviço WonderAgent instalado com sucesso via WinSW.");
                account.ifPresent(a -> System.out.println("Conta de logon dos serviços: " + a.qualifiedName()));

                if (!startAfterInstall) {
                    System.out.println("Para iniciar: sc start WonderAgent");
                }
                return ExitCode.OK;
            } catch (Exception e) {
                System.err.println("Falha ao instalar serviço: " + e.getMessage());
                log.error("Falha ao instalar serviço Windows via WinSW", e);
                return ExitCode.SOFTWARE;
            }
        }

        /** Controle Total para a conta do serviço e para o usuário que está instalando (além de SYSTEM/Administradores). */
        private void grantAccess(Path directory, List<Path> extraDirs, ServiceAccount account) throws IOException {
            Files.createDirectories(directory);
            List<String> principals = new ArrayList<>();
            principals.add(account.qualifiedName());
            installingUser().ifPresent(principals::add);
            configInitializer.grantPrincipalsAccess(directory, extraDirs, principals);
            log.info("Controle Total concedido a {} em {} {}", principals, directory, extraDirs);
        }
    }

    /**
     * Usuário interativo que está executando o comando (DOMINIO/usuario a partir de USERDOMAIN/USERNAME);
     * vazio quando executado como SYSTEM/conta de máquina.
     */
    static Optional<String> installingUser() {
        String user = System.getenv("USERNAME");
        String domain = System.getenv("USERDOMAIN");
        if (user == null || user.isBlank() || user.endsWith("$") || "SYSTEM".equalsIgnoreCase(user)) {
            return Optional.empty();
        }
        return Optional.of(((domain == null || domain.isBlank()) ? "." : domain) + "\\" + user);
    }

    @Unremovable
    @Dependent
    @Command(name = "uninstall", mixinStandardHelpOptions = true,
             description = "Remove o serviço Windows WonderAgent (e opcionalmente WildFly)")
    static class UninstallCommand implements Callable<Integer> {

        @Inject WinSwServiceManager serviceManager;

        @Option(names = "--work-dir", description = "Diretório de instalação do agente",
                defaultValue = "C:\\ProgramData\\WonderAgent")
        String workDir = "C:\\ProgramData\\WonderAgent";

        @Option(names = "--with-wildfly", description = "Também remove o serviço Windows do WildFly")
        boolean withWildfly;

        @Option(names = "--wildfly-service-name", description = "Nome do serviço Windows do WildFly")
        String wildflyServiceName;

        @Override
        public Integer call() {
            try {
                Path dir = Path.of(workDir);
                log.info("Removendo serviço Windows WonderAgent via WinSW (dir={})", dir);
                serviceManager.uninstallAgentService(dir);
                System.out.println("Serviço WonderAgent removido com sucesso.");

                if (withWildfly) {
                    String effectiveWfSvc = (wildflyServiceName != null && !wildflyServiceName.isBlank())
                            ? wildflyServiceName
                            : AgentConfigInitializer.readYamlValue(dir.resolve("application.yaml"), "driver", "wildfly", "service-name")
                                    .orElse(AgentConfigInitializer.DEFAULT_SERVICE_NAME);
                    serviceManager.uninstallWildflyService(dir, effectiveWfSvc);
                    System.out.println("Serviço " + effectiveWfSvc + " removido com sucesso.");
                }
                return ExitCode.OK;
            } catch (Exception e) {
                System.err.println("Falha ao remover serviço: " + e.getMessage());
                log.error("Falha ao remover serviço Windows", e);
                return ExitCode.SOFTWARE;
            }
        }
    }

    @Unremovable
    @Dependent
    @Command(name = "ui", mixinStandardHelpOptions = true,
             description = "Inicia o painel web local (127.0.0.1) em modo interativo para diagnóstico e ações rápidas")
    static class UiCommand implements Callable<Integer> {

        @Inject LocalWebUiServer webUiServer;

        @Option(names = "--port", description = "Porta HTTP local (loopback 127.0.0.1)", defaultValue = "9898")
        int port = 9898;

        @Option(names = "--open", description = "Abre o navegador padrão automaticamente")
        boolean openBrowser;

        @Override
        public Integer call() {
            if (!webUiServer.start(port)) {
                if (openBrowser && isLocalPortOpen(port)) {
                    String existingUrl = buildAuthenticatedUiUrl(port, webUiServer.tokenFilePath());
                    System.out.println("Painel do serviço já está ativo na porta " + port + " — abrindo navegador...");
                    tryOpenBrowser(existingUrl);
                    return ExitCode.OK;
                }
                System.err.println("ERRO: não foi possível iniciar painel web na porta " + port);
                return ExitCode.SOFTWARE;
            }
            int active = webUiServer.getActivePort();
            String baseUrl = "http://127.0.0.1:" + active;
            System.out.println("Painel local disponível em: " + baseUrl);
            System.out.println("Token administrativo:       " + webUiServer.tokenFilePath().toAbsolutePath());
            System.out.println("Pressione Ctrl+C para encerrar.");
            if (openBrowser) {
                tryOpenBrowser(buildAuthenticatedUiUrl(active, webUiServer.tokenFilePath()));
            }
            CountDownLatch latch = new CountDownLatch(1);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                webUiServer.stop();
                latch.countDown();
            }, "wonderagent-ui-shutdown"));
            try {
                latch.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ExitCode.OK;
        }

        private static String buildAuthenticatedUiUrl(int port, Path tokenFile) {
            String base = "http://127.0.0.1:" + port;
            try {
                if (tokenFile != null && Files.isRegularFile(tokenFile)) {
                    String tok = Files.readString(tokenFile).trim();
                    if (!tok.isEmpty()) {
                        return base + "/#token=" + tok;
                    }
                }
            } catch (Exception ignored) {
                // Sem permissão de leitura em .ui-token (usuário não-admin) → abre URL sem token
            }
            return base;
        }

        private static boolean isLocalPortOpen(int port) {
            try (var sock = new java.net.Socket()) {
                sock.connect(new java.net.InetSocketAddress("127.0.0.1", port), 1000);
                return true;
            } catch (IOException e) {
                return false;
            }
        }

        private static void tryOpenBrowser(String url) {
            try {
                String os = System.getProperty("os.name", "").toLowerCase();
                if (os.contains("win")) {
                    new ProcessBuilder("cmd", "/c", "start", "", url).start();
                } else {
                    new ProcessBuilder("xdg-open", url).start();
                }
            } catch (Exception e) {
                log.debug("Não foi possível abrir navegador automaticamente: {}", e.getMessage());
            }
        }
    }

    @Unremovable
    @Dependent
    @Command(name = "self-update", mixinStandardHelpOptions = true,
             description = "Baixa nova versão do wonderagent.exe e aplica atualização com rollback automático (Windows)")
    static class SelfUpdateCommand implements Callable<Integer> {

        @Inject AgentSelfUpdater selfUpdater;

        @Option(names = "--url", required = true, description = "URL do novo executável wonderagent.exe")
        String url;

        @Option(names = "--version", description = "Versão alvo (usado no nome do arquivo em cache)", defaultValue = "manual")
        String version = "manual";

        @Option(names = "--sha256", description = "Checksum SHA-256 esperado (opcional)")
        String sha256;

        @Option(names = "--target", description = "Caminho explícito do wonderagent.exe a substituir (opcional)")
        String targetExe;

        @Override
        public Integer call() {
            try {
                Path target = (targetExe != null && !targetExe.isBlank()) ? Path.of(targetExe) : null;
                boolean triggered = selfUpdater.applyUpdate(version, url, sha256, target, System.out::println);
                if (triggered) {
                    System.out.println("Atualização agendada. Acompanhe o andamento em logs/self-update.log.");
                }
                return ExitCode.OK;
            } catch (AgentSelfUpdater.SelfUpdateException e) {
                System.err.println("ERRO no self-update: " + e.getMessage());
                log.error("Falha no self-update", e);
                return ExitCode.SOFTWARE;
            }
        }
    }

    @Unremovable
    @Dependent
    @Command(name = "db-check", mixinStandardHelpOptions = true,
             description = "Verifica a conexão com o banco Oracle configurado (DB_URL/DB_USERNAME/DB_PASSWORD)")
    static class DbCheckCommand implements Callable<Integer> {
        @Inject DatabaseConfigService databaseConfigService;

        @Override
        public Integer call() {
            DbProbe probe = databaseConfigService.current();
            System.out.println("Banco: " + probe.describe());
            return probe.isOk() ? ExitCode.OK : ExitCode.SOFTWARE;
        }
    }

    @Unremovable
    @Dependent
    @Command(name = "db-config", mixinStandardHelpOptions = true,
             description = "Grava as credenciais do banco Oracle no .env do agente, propaga ao WildFly e reinicia-o se estiver rodando. "
                     + "Usado em instalações parciais quando o banco definitivo só existe no cliente final.")
    static class DbConfigCommand implements Callable<Integer> {
        @Inject DatabaseConfigService databaseConfigService;
        @Inject AgentOrchestrator orchestrator;

        @Option(names = "--url", description = "JDBC URL (ex: jdbc:oracle:thin:@//servidor:1521/SERVICO)")
        String url;

        @Option(names = "--user", description = "Usuário Oracle")
        String user;

        @Option(names = "--password",
                description = "Senha Oracle (prefira a variável INIT_DB_PASSWORD ou o prompt; vazio mantém a atual)")
        String password;

        @Option(names = "--clear", description = "Remove a configuração de banco (volta a instalação parcial)")
        boolean clear;

        @Option(names = "--no-restart", description = "Não reinicia o WildFly após gravar")
        boolean noRestart;

        @Option(names = "--test-only", description = "Só testa as credenciais informadas, sem gravar")
        boolean testOnly;

        @Override
        public Integer call() {
            if (!clear && (url == null || url.isBlank())) {
                System.err.println("ERRO: informe --url (ou --clear para remover a configuração).");
                return ExitCode.USAGE;
            }
            String pass = firstNonBlankStatic(password, System.getenv("INIT_DB_PASSWORD"));
            if (pass == null && !clear && System.console() != null) {
                char[] typed = System.console().readPassword("Senha Oracle (vazio mantém a atual): ");
                pass = typed != null && typed.length > 0 ? new String(typed) : null;
            }
            if (testOnly) {
                DbProbe probe = databaseConfigService.test(url, user, pass);
                System.out.println("Banco: " + probe.describe());
                return probe.isOk() ? ExitCode.OK : ExitCode.SOFTWARE;
            }
            final String finalPass = pass;
            try {
                return runExclusiveOrFail(orchestrator, () -> {
                    DbProbe probe = databaseConfigService.save(clear ? null : url, clear ? null : user, finalPass,
                            !noRestart, System.out::println);
                    if (!clear && !probe.isOk()) {
                        System.out.println("AVISO: credenciais gravadas, mas o banco não respondeu — o deploy segue retido até responder.");
                    }
                    return ExitCode.OK;
                });
            } catch (Exception e) {
                System.err.println("ERRO: " + e.getMessage());
                log.error("Falha no db-config", e);
                return ExitCode.SOFTWARE;
            }
        }
    }

    @Unremovable
    @Dependent
    @Command(name = "enroll", mixinStandardHelpOptions = true,
             description = "Cadastra esta instalação no servidor central usando a chave de cadastro e grava clientId/token")
    static class EnrollCommand implements Callable<Integer> {
        @Inject EnrollmentService enrollmentService;
        @Inject AgentIdentity identity;

        @ConfigProperty(name = "agent.central-url", defaultValue = AgentConfigInitializer.DEFAULT_CENTRAL_URL)
        String centralUrl;

        @ConfigProperty(name = "agent.enroll-key")
        Optional<String> configuredKey;

        @ConfigProperty(name = "agent.display-name")
        Optional<String> configuredName;

        @ConfigProperty(name = "agent.home", defaultValue = "wonderagent-data")
        String agentHome;

        @Option(names = "--key", description = "Chave de cadastro (padrão: AGENT_ENROLL_KEY do .env ou variável INIT_ENROLL_KEY)")
        String key;

        @Option(names = "--name", description = "Nome da instalação no central (padrão: AGENT_DISPLAY_NAME ou hostname)")
        String name;

        @Option(names = "--force", description = "Recadastra mesmo se já houver clientId/token (ex: VM clonada)")
        boolean force;

        @Override
        public Integer call() {
            if (identity.isEnrolled() && !force) {
                System.out.println("Instalação já cadastrada (clientId " + identity.clientId() + "). Use --force para recadastrar.");
                return ExitCode.OK;
            }
            String resolvedKey = firstNonBlankStatic(key, System.getenv("INIT_ENROLL_KEY"),
                    configuredKey != null ? configuredKey.orElse(null) : null);
            if (resolvedKey == null) {
                System.err.println("ERRO: informe a chave de cadastro (--key, INIT_ENROLL_KEY ou AGENT_ENROLL_KEY no .env).");
                return ExitCode.USAGE;
            }
            String resolvedName = firstNonBlankStatic(name, configuredName != null ? configuredName.orElse(null) : null);
            try {
                var resp = enrollmentService.enroll(centralUrl, resolvedKey, resolvedName,
                        AgentConfigLocation.configDir(agentHome), System.out::println);
                System.out.println("Cadastrado no servidor central: " + resp.name() + " (clientId " + resp.clientId() + ")");
                System.out.println("Se o serviço WonderAgent estiver rodando, reinicie-o para usar as novas credenciais.");
                return ExitCode.OK;
            } catch (Exception e) {
                System.err.println("ERRO no cadastro: " + e.getMessage());
                log.error("Falha no enroll", e);
                return ExitCode.SOFTWARE;
            }
        }
    }

    static String firstNonBlankStatic(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.strip();
        }
        return null;
    }

    @Unremovable
    @Dependent
    @Command(name = "db-version", mixinStandardHelpOptions = true,
             description = "Lê id_versaodb do banco Oracle e imprime na saída padrão")
    static class DbVersionCommand implements Runnable {
        @Inject DatabaseVersionReader dbVersionReader;

        @Override
        public void run() {
            String version = dbVersionReader.readDbVersion()
                    .orElseThrow(() -> new RuntimeException("Falha ao ler id_versaodb do banco — verifique DB_URL, DB_USERNAME e DB_PASSWORD"));
            System.out.println(version);
        }
    }

    @Unremovable
    @Dependent
    @Command(name = "download-server", mixinStandardHelpOptions = true,
             description = "Baixa o JDK (GraalVM) e o ZIP do WildFly para o cache local (sem instalar). Usa zsync delta no WildFly se já houver versão em cache.")
    static class DownloadServerCommand implements Callable<Integer> {
        @Inject WildflyProvisioner provisioner;
        @Inject JdkProvisioner jdkProvisioner;

        @Option(names = "--version",
                description = "Versão do wildfly-provisioning a baixar. Se omitido, resolve a última versão publicada no Reposilite.")
        String version;

        @Option(names = "--jdk-version",
                description = "Versão do JDK (GraalVM) a baixar. Se omitido, usa JDK_PROVISIONING_VERSION ou a última publicada.")
        String jdkVersion;

        @Option(names = "--skip-jdk", description = "Não baixa o JDK.")
        boolean skipJdk;

        @Override
        public Integer call() {
            try {
                if (!skipJdk) {
                    jdkProvisioner.downloadOnly(jdkVersion, System.out::println);
                }
                if (version != null) {
                    provisioner.downloadOnly(version, System.out::println);
                } else {
                    provisioner.downloadOnly(System.out::println);
                }
                return ExitCode.OK;
            } catch (WildflyProvisioner.ProvisioningException e) {
                System.err.println("ERRO: " + e.getMessage());
                log.error("Falha no download-server", e);
                return ExitCode.SOFTWARE;
            }
        }
    }

    static int runExclusiveOrFail(AgentOrchestrator orchestrator, Callable<Integer> action) throws Exception {
        if (orchestrator == null) {
            return action.call();
        }
        final int[] codeHolder = new int[]{ExitCode.OK};
        final Exception[] errHolder = new Exception[1];
        boolean acquired = orchestrator.tryRunExclusive(() -> {
            try {
                codeHolder[0] = action.call();
            } catch (Exception e) {
                errHolder[0] = e;
            }
        });
        if (!acquired) {
            System.err.println("ERRO: outra operação do WonderAgent já está em andamento (lock "
                    + AgentOrchestrator.ORCHESTRATOR_LOCK_FILE + " ocupado).");
            return ExitCode.SOFTWARE;
        }
        if (errHolder[0] != null) {
            throw errHolder[0];
        }
        return codeHolder[0];
    }

    @Unremovable
    @Dependent
    @Command(name = "apply-server", mixinStandardHelpOptions = true,
             description = "Instala o JDK (se houver em cache) e extrai o ZIP do WildFly já presentes no cache local. Execute download-server antes.")
    static class ApplyServerCommand implements Callable<Integer> {
        @Inject WildflyProvisioner provisioner;
        @Inject JdkProvisioner jdkProvisioner;
        @Inject AgentOrchestrator orchestrator;

        @Option(names = "--version",
                description = "Versão a aplicar. Se omitido, usa o ZIP mais recente no cache.")
        String version;

        @Option(names = "--jdk-version",
                description = "Versão do JDK a aplicar. Se omitido, usa o pacote de JDK mais recente no cache (se houver).")
        String jdkVersion;

        @Option(names = "--skip-jdk", description = "Não aplica o JDK.")
        boolean skipJdk;

        @Override
        public Integer call() {
            try {
                return runExclusiveOrFail(orchestrator, () -> {
                    if (!skipJdk) {
                        jdkProvisioner.applyFromCache(jdkVersion, System.out::println);
                    }
                    provisioner.applyFromCache(version, System.out::println);
                    return ExitCode.OK;
                });
            } catch (Exception e) {
                System.err.println("ERRO: " + e.getMessage());
                log.error("Falha no apply-server", e);
                return ExitCode.SOFTWARE;
            }
        }
    }

    @Unremovable
    @Dependent
    @Command(name = "provisionar", mixinStandardHelpOptions = true,
             description = "Baixa e instala o JDK (GraalVM) e o WildFly (download-server + apply-server). Se já estiverem na versão correta, não faz nada.")
    static class ProvisionarCommand implements Callable<Integer> {
        @Inject WildflyProvisioner provisioner;
        @Inject JdkProvisioner jdkProvisioner;
        @Inject AgentOrchestrator orchestrator;

        @Option(names = "--version",
                description = "Versão do wildfly-provisioning. Se omitido, resolve a última versão publicada no Reposilite.")
        String version;

        @Option(names = "--jdk-version",
                description = "Versão do JDK (GraalVM). Se omitido, usa JDK_PROVISIONING_VERSION ou a última publicada.")
        String jdkVersion;

        @Option(names = "--skip-jdk", description = "Não provisiona o JDK.")
        boolean skipJdk;

        @Override
        public Integer call() {
            try {
                return runExclusiveOrFail(orchestrator, () -> {
                    // JDK é pré-requisito do WildFly: falha aqui interrompe o comando
                    if (!skipJdk) {
                        if (jdkVersion != null) {
                            jdkProvisioner.ensureVersion(jdkVersion, System.out::println);
                        } else {
                            jdkProvisioner.ensureLatestVersion(System.out::println);
                        }
                    }
                    if (version != null) {
                        provisioner.ensureVersion(version, System.out::println);
                    } else {
                        provisioner.ensureLatestVersion(System.out::println);
                    }
                    return ExitCode.OK;
                });
            } catch (Exception e) {
                System.err.println("ERRO: " + e.getMessage());
                log.error("Falha no provision", e);
                return ExitCode.SOFTWARE;
            }
        }
    }

    @Unremovable
    @Dependent
    @Command(name = "provisionar-jdk", mixinStandardHelpOptions = true,
             description = "Baixa e instala apenas o JDK (GraalVM) do WildFly e aponta JAVA_HOME no .env do WildFly. O novo JDK vale a partir do próximo start do WildFly.")
    static class ProvisionarJdkCommand implements Callable<Integer> {
        @Inject JdkProvisioner jdkProvisioner;
        @Inject AgentOrchestrator orchestrator;

        @Option(names = "--version",
                description = "Versão do JDK (GraalVM). Se omitido, usa JDK_PROVISIONING_VERSION ou a última publicada no Reposilite.")
        String version;

        @Override
        public Integer call() {
            try {
                return runExclusiveOrFail(orchestrator, () -> {
                    boolean changed = version != null
                            ? jdkProvisioner.ensureVersion(version, System.out::println)
                            : jdkProvisioner.ensureLatestVersion(System.out::println);
                    System.out.println(changed
                            ? "JAVA_HOME do WildFly atualizado — reinicie o WildFly para usar o novo JDK."
                            : "JDK já estava atualizado.");
                    return ExitCode.OK;
                });
            } catch (Exception e) {
                System.err.println("ERRO: " + e.getMessage());
                log.error("Falha no provisionar-jdk", e);
                return ExitCode.SOFTWARE;
            }
        }
    }

    @Unremovable
    @Dependent
    @Command(name = "stop-wildfly", mixinStandardHelpOptions = true,
             description = "Para o WildFly graciosamente. Se não parar no timeout, força encerramento via forceKill.")
    static class StopWildflyCommand implements Callable<Integer> {
        @Inject RuntimeDriver driver;
        @Inject AgentOrchestrator orchestrator;

        @Override
        public Integer call() {
            try {
                return runExclusiveOrFail(orchestrator, () -> {
                    System.out.println("Parando WildFly...");
                    boolean stopped = driver.stop();
                    if (stopped) {
                        System.out.println("WildFly parado com sucesso.");
                        return ExitCode.OK;
                    }
                    System.out.println("stop() expirou — tentando forceKill...");
                    boolean killed = driver.forceKill();
                    if (killed) {
                        System.out.println("WildFly encerrado forçadamente.");
                        return ExitCode.OK;
                    }
                    System.err.println("AVISO: WildFly pode ainda estar rodando — verifique manualmente.");
                    return ExitCode.SOFTWARE;
                });
            } catch (Exception e) {
                System.err.println("ERRO ao parar WildFly: " + e.getMessage());
                return ExitCode.SOFTWARE;
            }
        }
    }

    @Unremovable
    @Dependent
    @Command(name = "start-wildfly", mixinStandardHelpOptions = true,
             description = "Inicia o WildFly e aguarda confirmar RUNNING dentro do timeout configurado.")
    static class StartWildflyCommand implements Callable<Integer> {
        @Inject RuntimeDriver driver;
        @Inject AgentOrchestrator orchestrator;

        @Override
        public Integer call() {
            try {
                return runExclusiveOrFail(orchestrator, () -> {
                    System.out.println("Iniciando WildFly...");
                    boolean started = driver.start();
                    if (started) {
                        System.out.println("WildFly iniciado com sucesso.");
                        return ExitCode.OK;
                    }
                    System.err.println("ERRO: WildFly não confirmou RUNNING dentro do timeout — verifique os logs.");
                    return ExitCode.SOFTWARE;
                });
            } catch (Exception e) {
                System.err.println("ERRO ao iniciar WildFly: " + e.getMessage());
                return ExitCode.SOFTWARE;
            }
        }
    }

    @Unremovable
    @Dependent
    @Command(name = "bundle", mixinStandardHelpOptions = true,
             description = "Pacotes offline (WAR + WildFly + JDK) para servidores sem acesso à rede da Wonder",
             subcommands = {BundleCommand.ImportCommand.class, BundleCommand.CreateCommand.class})
    static class BundleCommand implements Runnable {
        @Spec Model.CommandSpec spec;

        @Override public void run() { spec.commandLine().usage(System.out); }

        @Unremovable
        @Dependent
        @Command(name = "import", mixinStandardHelpOptions = true,
                 description = "Valida (SHA-256) e importa um pacote offline para o cache; com --apply, aplica em seguida")
        static class ImportCommand implements Callable<Integer> {
            @Inject BundleImporter importer;
            @Inject AgentOrchestrator orchestrator;

            @Parameters(index = "0", description = "Arquivo wonder-bundle-*.zip")
            Path bundle;

            @Option(names = "--apply", description = "Executa o ciclo logo após importar (provisiona e deploya; modo offline)")
            boolean apply;

            @Override
            public Integer call() {
                try {
                    int code = runExclusiveOrFail(orchestrator, () -> {
                        importer.importBundle(bundle, System.out::println);
                        return ExitCode.OK;
                    });
                    if (code != ExitCode.OK || !apply) {
                        if (code == ExitCode.OK && !orchestrator.isOffline()) {
                            System.out.println("Agente em modo online: o pacote só pré-carrega o cache; o servidor central continua definindo a versão.");
                        }
                        return code;
                    }
                    if (!orchestrator.isOffline()) {
                        System.out.println("Agente em modo online (AGENT_MODE=online): --apply ignorado — o próximo poll usa o servidor central.");
                        return ExitCode.OK;
                    }
                    return switch (orchestrator.pollNowWithOutcome(System.out::println)) {
                        case SUCCESS -> ExitCode.OK;
                        case FAILURE, BUSY -> ExitCode.SOFTWARE;
                    };
                } catch (Exception e) {
                    System.err.println("ERRO: " + e.getMessage());
                    if (e instanceof br.com.wonder.agent.core.offline.BundleImporter.BundleException) {
                        log.warn("Pacote offline rejeitado: {}", e.getMessage()); // erro esperado, sem stack trace
                    } else {
                        log.error("Falha no bundle import", e);
                    }
                    return ExitCode.SOFTWARE;
                }
            }
        }

        @Unremovable
        @Dependent
        @Command(name = "create", mixinStandardHelpOptions = true,
                 description = "Gera um pacote offline baixando do Reposilite (rode numa máquina com acesso)")
        static class CreateCommand implements Callable<Integer> {
            @Inject BundleCreator creator;

            @Option(names = "--artifact-id", description = "Artefato do WAR (padrão: wnfe-war)", defaultValue = "wnfe-war")
            String artifactId;

            @Option(names = "--war-version", description = "Versão do WAR")
            String warVersion;

            @Option(names = "--db-version", description = "Resolve o último patch do WAR para esta versão de banco (2.<db>.x)")
            String dbVersion;

            @Option(names = "--wildfly-version", description = "Versão do wildfly-provisioning a incluir")
            String wildflyVersion;

            @Option(names = "--jdk-version", description = "Versão do JDK (GraalVM) a incluir")
            String jdkVersion;

            @Option(names = "--jdk-platform", description = "Plataforma do JDK: windows-x64 (padrão) ou linux-x64",
                    defaultValue = "windows-x64")
            String jdkPlatform;

            @Option(names = "--extra", description = "Aplicação adicional a incluir: <artifactId>[:<versão>] "
                    + "(ex: probuswebr2, WMobileServer:2.828.16.592). Sem versão, usa a última do mesmo banco do WAR. Repetível")
            java.util.List<String> extras = new java.util.ArrayList<>();

            @Option(names = "--client-id", description = "Instalação de destino (só informativo — o importador avisa se divergir)")
            String clientId;

            @Option(names = "--name", description = "Nome da instalação de destino (usado no nome do arquivo)")
            String name;

            @Option(names = {"-o", "--out"}, description = "Arquivo de saída (padrão: wonder-bundle-<nome>-<versão>-<data>.zip)")
            Path out;

            @Override
            public Integer call() {
                try {
                    Path result = creator.create(new BundleCreator.CreateRequest(artifactId, warVersion, dbVersion,
                            wildflyVersion, jdkVersion, jdkPlatform, clientId, name, out, extras), System.out::println);
                    System.out.println("Copie " + result.toAbsolutePath() + " para o servidor e importe pelo painel local "
                            + "ou com: wonderagent bundle import <arquivo> --apply");
                    return ExitCode.OK;
                } catch (IllegalArgumentException e) {
                    System.err.println("ERRO: " + e.getMessage());
                    return ExitCode.USAGE;
                } catch (Exception e) {
                    System.err.println("ERRO: " + e.getMessage());
                    log.error("Falha no bundle create", e);
                    return ExitCode.SOFTWARE;
                }
            }
        }
    }

    @Unremovable
    @Dependent
    @Command(name = "report", mixinStandardHelpOptions = true,
             description = "Relatórios do modo offline", subcommands = ReportCommand.ExportCommand.class)
    static class ReportCommand implements Runnable {
        @Spec Model.CommandSpec spec;

        @Override public void run() { spec.commandLine().usage(System.out); }

        @Unremovable
        @Dependent
        @Command(name = "export", mixinStandardHelpOptions = true,
                 description = "Exporta status e histórico de deploys (JSON) para importar no dashboard do servidor central")
        static class ExportCommand implements Callable<Integer> {
            @Inject OfflineStore store;
            @Inject AgentIdentity identity;

            @ConfigProperty(name = "agent.version", defaultValue = "1.0.0-SNAPSHOT")
            String agentVersion;

            @Option(names = {"-o", "--out"}, description = "Arquivo de saída (padrão: wonder-report-<data>.json; '-' = stdout)")
            String out;

            @Override
            public Integer call() {
                try {
                    String clientId = identity.isEnrolled() ? identity.clientId()
                            : store.loadDesiredState().map(d -> d.manifest().clientId()).orElse(identity.clientId());
                    var report = store.buildReport(clientId, agentVersion);
                    byte[] json = OfflineStore.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(report);
                    if ("-".equals(out)) {
                        System.out.write(json);
                        System.out.println();
                        return ExitCode.OK;
                    }
                    Path target = Path.of(out != null ? out : "wonder-report-" + java.time.LocalDate.now() + ".json");
                    Files.write(target, json);
                    System.out.println("Relatório gravado em " + target.toAbsolutePath()
                            + " — importe no detalhe da instalação no servidor central.");
                    return ExitCode.OK;
                } catch (Exception e) {
                    System.err.println("ERRO: " + e.getMessage());
                    return ExitCode.SOFTWARE;
                }
            }
        }
    }

    @Unremovable
    @Dependent
    @Command(name = "config", mixinStandardHelpOptions = true,
             description = "Operações de configuração",
             subcommands = ConfigCommand.ShowCommand.class)
    static class ConfigCommand implements Runnable {
        @Spec Model.CommandSpec spec;

        @Override public void run() { spec.commandLine().usage(System.out); }

        @Unremovable
        @Dependent
        @Command(name = "show", mixinStandardHelpOptions = true,
                 description = "Exibe a configuração ativa")
        static class ShowCommand implements Runnable {
            @Override
            public void run() {
                String[] keys = {
                    "agent.client-id",
                    "agent.version",
                    "agent.home",
                    "agent.poll-interval",
                    "agent.central-url",
                    "agent.ui.enabled",
                    "agent.ui.port",
                    "agent.self-update.enabled",
                    "driver.type",
                    "driver.wildfly.home",
                    "driver.wildfly.management-port",
                    "driver.wildfly.deploy-path",
                    "driver.wildfly.artifact-name",
                    "driver.wildfly.health-check-url",
                    "driver.wildfly.service-mode",
                    "driver.wildfly.service-name",
                    "download.repository.url",
                    "download.repository.username",
                    "download.temp-dir",
                    "download.max-retries",
                    "db.url",
                    "db.username",
                };
                System.out.println("=== Configuração ativa ===");
                var config = ConfigProvider.getConfig();
                for (String key : keys) {
                    String value = config.getOptionalValue(key, String.class)
                            .map(v -> key.contains("password") || key.contains("token") ? "***" : v)
                            .orElse("(não definido)");
                    System.out.printf("  %-45s %s%n", key, value);
                }
            }
        }
    }
}
