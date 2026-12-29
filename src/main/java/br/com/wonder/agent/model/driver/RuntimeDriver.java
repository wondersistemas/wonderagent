package br.com.wonder.agent.model.driver;

import br.com.wonder.agent.model.deploy.Artifact;
import br.com.wonder.agent.model.deploy.DeployResult;
import br.com.wonder.agent.model.deploy.ExtraDeploy;
import br.com.wonder.agent.model.deploy.HealthStatus;
import br.com.wonder.agent.model.deploy.InstalledExtra;
import br.com.wonder.agent.model.state.RuntimeState;

/**
 * Contrato que todo driver de runtime deve implementar.
 *
 * Regras:
 * - detectState() nunca assume — sempre verifica o estado real.
 * - Nenhum método de ação (deploy, start, stop) é chamado sem detectState() prévio.
 * - forceKill() é reservado para estados HUNG e PARTIAL.
 *
 * Ver docs/architecture/driver-interface.md para guia de implementação.
 * Ver docs/development/adding-a-driver.md para passo a passo de novo driver.
 */
public interface RuntimeDriver {

    /** Identificador do tipo: "wildfly", "quarkus", "proxy". */
    String getRuntimeType();

    /**
     * Detecta o estado real do runtime sem efeitos colaterais.
     * Nunca lança exceção — encapsula falhas em UNKNOWN ou HUNG.
     */
    RuntimeState detectState();

    /** Retorna a versão do artefato atualmente instalado, ou null se não detectável. */
    String getInstalledVersion();

    /**
     * Retorna o SHA-1 (hex, minúsculas) do artefato atualmente instalado,
     * ou Optional.empty() se não disponível.
     * Usado para verificar integridade quando a versão não mudou.
     */
    default java.util.Optional<String> getInstalledChecksum() {
        return java.util.Optional.empty();
    }

    /**
     * Retorna o path do artefato instalado no runtime (ex: deployments/wnfe.war),
     * ou Optional.empty() se não disponível.
     * Usado pelo downloader como base para delta zsync quando não há cache local.
     */
    default java.util.Optional<java.nio.file.Path> getInstalledArtifactPath() {
        return java.util.Optional.empty();
    }

    /** Realiza o deploy do artefato. Assume que o runtime está STOPPED. */
    DeployResult deploy(Artifact artifact);

    /** Inicia o runtime. Retorna true se confirmado como RUNNING dentro do timeout. */
    boolean start();

    /** Para o runtime graciosamente. Retorna true se confirmado como STOPPED. */
    boolean stop();

    /**
     * Força encerramento do processo (kill -9 equivalente).
     * Usar apenas quando stop() falhar ou estado for HUNG/PARTIAL.
     */
    boolean forceKill();

    /** Verifica saúde da aplicação (endpoint HTTP, porta, etc.). */
    HealthStatus healthCheck();

    /**
     * Aguarda o health check passar com retry, para uso logo após deploy+start
     * enquanto o runtime ainda está inicializando o artefato.
     * Implementação padrão: uma única tentativa (sem retry).
     * Drivers podem sobrescrever para retry configurável.
     */
    default HealthStatus healthCheckWithRetry() {
        return healthCheck();
    }

    /**
     * Aguarda o runtime confirmar que o artefato da tentativa atual foi processado
     * com sucesso. O parâmetro {@code deployedAt} ancora a verificação ao instante
     * em que o artefato foi copiado, descartando resultados de deploys anteriores.
     *
     * Retorna true se o deployment foi confirmado como OK dentro do timeout.
     * Implementação padrão: retorna true imediatamente (sem verificação extra).
     * Drivers que fazem deploy assíncrono devem sobrescrever.
     */
    default boolean waitForDeploymentReady(java.time.Instant deployedAt, int timeoutSeconds) {
        return true;
    }

    // ── Aplicações adicionais (WARs além do principal) ───────────────────────
    // Opcionais: drivers que não suportam mantêm os padrões e o deploy delas falha com mensagem clara,
    // sem afetar o artefato principal.

    /** Aplicações adicionais instaladas pelo agente, lidas dos marcadores (não consulta o runtime). */
    default java.util.List<InstalledExtra> getInstalledExtras() {
        return java.util.List.of();
    }

    /** WAR instalado de uma aplicação adicional — base para o delta zsync. */
    default java.util.Optional<java.nio.file.Path> getExtraArtifactPath(String artifactId) {
        return java.util.Optional.empty();
    }

    /**
     * Valida e copia o WAR para uma área de preparação, com o runtime ainda no ar. Assim os erros
     * comuns (nome inválido, disco cheio, permissão) aparecem sem custar um restart.
     *
     * @return motivo da falha, ou vazio se está pronto para {@link #deployExtra}
     */
    default java.util.Optional<String> stageExtra(ExtraDeploy extra) {
        return java.util.Optional.of("O driver " + getRuntimeType() + " não suporta aplicações adicionais");
    }

    /** Publica o WAR preparado por {@link #stageExtra}. Assume que o runtime está STOPPED. */
    default DeployResult deployExtra(ExtraDeploy extra) {
        throw new UnsupportedOperationException("aplicações adicionais");
    }

    /** Como {@link #waitForDeploymentReady}, para uma aplicação adicional. */
    default boolean waitForExtraReady(String artifactId, java.time.Instant deployedAt, int timeoutSeconds) {
        return true;
    }

    /** Saúde de uma aplicação adicional. Nunca altera o estado do runtime nem lança exceção. */
    default HealthStatus healthCheckExtra(InstalledExtra extra) {
        return HealthStatus.unhealthy("não suportado pelo driver " + getRuntimeType());
    }

    /** {@link #healthCheckExtra} com retry, para uso logo após o deploy. */
    default HealthStatus healthCheckExtraWithRetry(InstalledExtra extra) {
        return healthCheckExtra(extra);
    }
}
