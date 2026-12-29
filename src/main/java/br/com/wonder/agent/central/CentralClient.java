package br.com.wonder.agent.central;

import br.com.wonder.agent.model.config.AgentStatusReport;
import br.com.wonder.agent.model.config.DesiredState;
import br.com.wonder.agent.model.config.EnrollRequest;
import br.com.wonder.agent.model.config.EnrollResponse;
import br.com.wonder.agent.model.deploy.DeployResult;

import java.util.Optional;

/**
 * Cliente REST para o servidor central.
 * Implementado por HttpCentralClient usando java.net.http.HttpClient.
 * Configurado via agent.central-url e agent.jwt-token em application.yaml.
 *
 * Ver docs/api/central-api.md para contrato completo dos endpoints.
 */
public interface CentralClient {

    /**
     * @return o desired-state, ou vazio quando o central responde 204 (instalação cadastrada,
     *         mas ainda sem versão definida pelo operador)
     */
    Optional<DesiredState> fetchDesiredState(String clientId);

    void reportStatus(String clientId, AgentStatusReport report);

    void reportDeployResult(String clientId, DeployResult result);

    /**
     * Cadastro automático: POST {centralUrl}/api/v1/enroll com header {@code X-Enroll-Key}.
     * A URL é explícita porque o {@code init} cadastra antes de a configuração gravada ser carregada.
     */
    EnrollResponse enroll(String centralUrl, String enrollKey, EnrollRequest request);
}
