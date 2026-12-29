package br.com.wonder.agent.core.offline;

import br.com.wonder.agent.model.config.AgentStatusReport;
import br.com.wonder.agent.model.deploy.DeployResult;

import java.time.Instant;
import java.util.List;

/**
 * Relatório exportado por um agente offline ({@code wonderagent report export}) para ser
 * importado no dashboard do wonder-central — mantém o inventário mesmo sem rede.
 */
public record OfflineReport(
    int formatVersion,
    Instant exportedAt,
    String clientId,
    String agentVersion,
    AgentStatusReport status,
    List<DeployResult> deployResults,
    String bundleVersion,       // versão do WAR do último pacote importado
    Instant bundleImportedAt
) {
    public static final int CURRENT_FORMAT = 1;
}
