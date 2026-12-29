package br.com.wonder.agent.core.identity;

import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.Optional;

/**
 * Identidade do agente perante o servidor central ({@code clientId} + token Bearer).
 *
 * Inicializada a partir de {@code agent.client-id} / {@code agent.jwt-token}, mas mutável:
 * o cadastro automático ({@link EnrollmentService}) grava as credenciais no disco e atualiza
 * esta instância, sem exigir restart do serviço (a configuração do Quarkus é lida só no boot).
 */
@ApplicationScoped
public class AgentIdentity {

    /** Placeholder gravado no application.yaml antes do onboarding. */
    public static final String UNCONFIGURED_CLIENT_ID = "CONFIGURE-ME";

    @ConfigProperty(name = "agent.client-id", defaultValue = "")
    String configuredClientId;

    @ConfigProperty(name = "agent.jwt-token")
    Optional<String> configuredToken;

    private volatile String clientId;
    private volatile String token;

    @PostConstruct
    void init() {
        clientId = normalize(configuredClientId);
        token = configuredToken != null ? normalize(configuredToken.orElse(null)) : null;
    }

    /** Instância fora do CDI (testes e comandos que montam a identidade manualmente). */
    public static AgentIdentity of(String clientId, String token) {
        AgentIdentity identity = new AgentIdentity();
        identity.clientId = normalize(clientId);
        identity.token = normalize(token);
        return identity;
    }

    /** @return clientId atual; string vazia se não cadastrado */
    public String clientId() {
        String id = clientId;
        return id != null ? id : "";
    }

    public Optional<String> token() {
        return Optional.ofNullable(token);
    }

    /** Há clientId e token válidos para falar com o servidor central. */
    public boolean isEnrolled() {
        String id = clientId;
        return id != null && !UNCONFIGURED_CLIENT_ID.equalsIgnoreCase(id) && token != null;
    }

    public synchronized void update(String newClientId, String newToken) {
        this.clientId = normalize(newClientId);
        this.token = normalize(newToken);
    }

    private static String normalize(String value) {
        if (value == null) return null;
        String trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
