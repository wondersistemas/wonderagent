package br.com.wonder.agent.core.identity;

import br.com.wonder.agent.central.CentralClient;
import br.com.wonder.agent.core.config.AgentConfigInitializer;
import br.com.wonder.agent.model.config.EnrollRequest;
import br.com.wonder.agent.model.config.EnrollResponse;
import br.com.wonder.agent.model.config.ServerInfo;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Cadastro automático da instalação no servidor central.
 *
 * O instalador grava {@code AGENT_ENROLL_KEY} no {@code .env}; enquanto o agente não tiver
 * clientId/token, cada tentativa chama {@code POST /api/v1/enroll}. Em caso de sucesso grava
 * {@code agent.client-id} no {@code application.yaml}, {@code AGENT_JWT_TOKEN} no {@code .env},
 * remove a chave de cadastro e atualiza {@link AgentIdentity} — sem restart do serviço.
 *
 * Sem rede (pré-instalação, servidor isolado) o cadastro fica pendente e é refeito no início
 * de cada ciclo de poll.
 */
@Slf4j
@ApplicationScoped
public class EnrollmentService {

    public static final String ENV_ENROLL_KEY = "AGENT_ENROLL_KEY";
    public static final String ENV_JWT_TOKEN = "AGENT_JWT_TOKEN";

    public enum Outcome {
        /** Já havia clientId e token. */
        ALREADY_ENROLLED,
        /** Não cadastrado e sem chave de cadastro — configuração manual. */
        NO_KEY,
        ENROLLED,
        /** Tentativa falhou (rede, chave recusada) — será refeita no próximo ciclo. */
        FAILED
    }

    @Inject AgentIdentity identity;
    @Inject CentralClient centralClient;
    @Inject ServerInfoCollector serverInfoCollector;
    @Inject AgentConfigInitializer configInitializer;

    @ConfigProperty(name = "agent.enroll-key")
    Optional<String> enrollKey;

    @ConfigProperty(name = "agent.display-name")
    Optional<String> displayName;

    @ConfigProperty(name = "agent.central-url", defaultValue = AgentConfigInitializer.DEFAULT_CENTRAL_URL)
    String centralUrl;

    @ConfigProperty(name = "agent.home", defaultValue = "wonderagent-data")
    String agentHome;

    @ConfigProperty(name = "agent.version", defaultValue = "1.0.0-SNAPSHOT")
    String agentVersion;

    /** A chave foi usada com sucesso neste processo (o .env já não a contém). */
    private volatile boolean keyConsumed;

    public boolean hasPendingEnrollment() {
        return !identity.isEnrolled() && currentKey().isPresent();
    }

    /** Garante o cadastro antes de falar com o central. Nunca lança exceção. */
    public Outcome ensureEnrolled(Consumer<String> progress) {
        if (identity.isEnrolled()) return Outcome.ALREADY_ENROLLED;
        Optional<String> key = currentKey();
        if (key.isEmpty()) return Outcome.NO_KEY;
        try {
            progress.accept("Cadastrando esta instalação no servidor central...");
            EnrollResponse resp = enroll(centralUrl, key.get(), displayName.orElse(null),
                    AgentConfigLocation.configDir(agentHome), progress);
            progress.accept("Instalação cadastrada no servidor central: " + resp.name()
                    + " (clientId " + resp.clientId() + ")");
            return Outcome.ENROLLED;
        } catch (Exception e) {
            log.warn("Cadastro automático pendente: {}", e.getMessage());
            progress.accept("Cadastro no servidor central pendente: " + e.getMessage());
            return Outcome.FAILED;
        }
    }

    /**
     * Cadastra explicitamente (comando {@code enroll}/{@code init}).
     *
     * @param configDir diretório onde estão o application.yaml e o .env a atualizar
     */
    public EnrollResponse enroll(String centralBaseUrl, String key, String name, Path configDir,
                                 Consumer<String> progress) {
        ServerInfo info = serverInfoCollector.collect(configDir);
        String effectiveName = name != null && !name.isBlank() ? name.strip() : info.hostname();
        EnrollRequest request = new EnrollRequest(effectiveName, info.machineId(), info.installDir(),
                agentVersion, info);

        EnrollResponse response = centralClient.enroll(centralBaseUrl, key, request);
        // Atualiza a memória primeiro: mesmo se a gravação falhar, o serviço segue funcionando
        // neste processo; como a chave continua no .env, o próximo boot recadastra (o central
        // reaproveita a instalação por machineId + installDir e rotaciona o token).
        identity.update(response.clientId(), response.token());
        keyConsumed = true;
        try {
            persist(configDir, response);
            progress.accept("Credenciais gravadas em " + configDir);
        } catch (IOException e) {
            log.error("Cadastro concluído, mas não foi possível gravar as credenciais em {}: {}",
                    configDir, e.getMessage());
            progress.accept("AVISO: cadastro concluído, mas falhou ao gravar credenciais em "
                    + configDir + ": " + e.getMessage());
        }
        log.info("Instalação cadastrada no servidor central: clientId={} nome={}",
                response.clientId(), response.name());
        return response;
    }

    void persist(Path configDir, EnrollResponse response) throws IOException {
        AgentConfigInitializer.setYamlString(configDir.resolve("application.yaml"),
                response.clientId(), "agent", "client-id");
        configInitializer.updateEnvFile(configDir.resolve(".env"),
                Map.of(ENV_JWT_TOKEN, response.token()), Set.of(ENV_ENROLL_KEY));
    }

    private Optional<String> currentKey() {
        if (keyConsumed || enrollKey == null) return Optional.empty();
        return enrollKey.map(String::strip).filter(k -> !k.isEmpty());
    }
}
