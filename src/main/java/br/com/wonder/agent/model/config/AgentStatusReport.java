package br.com.wonder.agent.model.config;

import br.com.wonder.agent.model.state.RuntimeState;

import java.time.Instant;
import java.util.List;

/**
 * Payload do relatório de estado enviado ao servidor central.
 * Ver docs/api/central-api.md — POST /api/v1/agents/{clientId}/status
 */
public record AgentStatusReport(
    Instant reportedAt,
    RuntimeState runtimeState,
    String installedVersion,
    boolean healthy,
    Instant lastDeployAt,
    String lastDeployResult,    // "SUCCESS", "FAILURE", null se nunca deployou
    String agentVersion,
    String dbVersion,           // id_versaodb de gerenciador; null se banco não configurado
    String jdkVersion,          // versão do JDK provisionado pelo agente; null se não gerenciado
    String dbStatus,            // NOT_CONFIGURED | UNREACHABLE | NO_VERSION | OK
    String pendingReason,       // ex: AGUARDANDO_BANCO — deploy retido sem ser falha; null se nada pendente
    ServerInfo serverInfo,
    List<ArtifactStatus> artifacts   // aplicações adicionais instaladas ou com falha de instalação
) {
    /** Construtor de compatibilidade sem status do banco, pendência e dados do servidor. */
    public AgentStatusReport(
            Instant reportedAt,
            RuntimeState runtimeState,
            String installedVersion,
            boolean healthy,
            Instant lastDeployAt,
            String lastDeployResult,
            String agentVersion,
            String dbVersion,
            String jdkVersion) {
        this(reportedAt, runtimeState, installedVersion, healthy, lastDeployAt, lastDeployResult,
                agentVersion, dbVersion, jdkVersion, null, null, null, null);
    }
}
