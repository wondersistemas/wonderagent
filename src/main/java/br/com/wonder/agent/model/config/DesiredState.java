package br.com.wonder.agent.model.config;

/**
 * Estado desejado retornado pelo servidor central para esta instalação.
 * Ver docs/api/central-api.md — GET /api/v1/agents/{clientId}/desired-state
 */
public record DesiredState(
    String artifactId,
    String version,
    String warUrl,          // URL completa do WAR no Reposilite
    String runtimeType,
    String wildflyVersion,  // null = não gerenciar WildFly; não-null = versão desejada
    DeployConfig deployConfig,
    String agentVersion,    // null = não gerenciar auto-update do agente
    String agentUrl,        // URL do novo executável wonderagent.exe
    String agentSha256,     // SHA-256 (64 hex) do novo executável — obrigatório no fluxo automático
    String jdkVersion       // null = não gerenciar o JDK do WildFly; não-null = versão da GraalVM desejada
) {
    /** Construtor de compatibilidade para chamadas sem o campo {@code jdkVersion}. */
    public DesiredState(
            String artifactId,
            String version,
            String warUrl,
            String runtimeType,
            String wildflyVersion,
            DeployConfig deployConfig,
            String agentVersion,
            String agentUrl,
            String agentSha256) {
        this(artifactId, version, warUrl, runtimeType, wildflyVersion, deployConfig,
                agentVersion, agentUrl, agentSha256, null);
    }

    /** Construtor de compatibilidade para chamadas sem campos de auto-update do agente. */
    public DesiredState(
            String artifactId,
            String version,
            String warUrl,
            String runtimeType,
            String wildflyVersion,
            DeployConfig deployConfig) {
        this(artifactId, version, warUrl, runtimeType, wildflyVersion, deployConfig, null, null, null, null);
    }

    public record DeployConfig(
        String deployPath,
        String healthCheckUrl,
        int healthCheckTimeoutSeconds,
        int startTimeoutSeconds,
        int stopTimeoutSeconds,
        boolean rollbackOnFailure
    ) {}
}
