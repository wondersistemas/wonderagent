package br.com.wonder.agent.core.deploy;

import br.com.wonder.agent.core.state.StateMachine;
import br.com.wonder.agent.model.deploy.Artifact;
import br.com.wonder.agent.model.deploy.DeployResult;
import br.com.wonder.agent.model.deploy.ExtraDeploy;
import br.com.wonder.agent.model.deploy.HealthStatus;
import br.com.wonder.agent.model.deploy.InstalledExtra;
import br.com.wonder.agent.model.driver.RuntimeDriver;
import br.com.wonder.agent.model.state.RuntimeState;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Executa o pipeline completo de deploy:
 *   detectAndRecover → stop → deploy → start → healthCheck → report
 * Aplicações adicionais entram no mesmo stop/start, com resultado próprio.
 *
 * Ver docs/architecture/state-machine.md — seção "Deploy Pipeline".
 */
@Slf4j
@ApplicationScoped
public class DeployPipeline {

    private static final int SCANNER_TIMEOUT_SECONDS = 120;

    @Inject
    StateMachine stateMachine;

    @Inject
    RuntimeDriver driver;

    /**
     * @param main   resultado do WAR principal; null se ele não fazia parte deste deploy
     * @param extras um resultado por aplicação adicional, na ordem pedida
     */
    public record PipelineResult(DeployResult main, List<DeployResult> extras) {
        public boolean success() {
            return (main == null || main.success()) && extras.stream().allMatch(DeployResult::success);
        }
    }

    /** Deploy só do WAR principal. */
    public DeployResult execute(Artifact artifact) {
        return executeAll(artifact, List.of()).main();
    }

    /**
     * Deploy do WAR principal (se {@code main} não for null) e das aplicações adicionais com um único
     * stop/start. O resultado do principal não depende do das adicionais: ele é apurado primeiro e a
     * falha de uma delas fica restrita ao próprio resultado.
     */
    public PipelineResult executeAll(Artifact main, List<ExtraDeploy> extras) {
        Instant start = Instant.now();
        List<DeployResult> extraResults = new ArrayList<>();
        if (main != null) log.info("Iniciando deploy: versão={} artefato={}", main.version(), main.artifactId());

        // Com o runtime ainda no ar: o que já falha aqui não custa restart
        List<ExtraDeploy> staged = new ArrayList<>();
        for (ExtraDeploy extra : extras) {
            log.info("Preparando aplicação adicional {}", extra.artifact().coordinates());
            Optional<String> error = driver.stageExtra(extra);
            if (error.isPresent()) {
                log.error("Aplicação adicional {} não será instalada: {}", extra.artifact().coordinates(), error.get());
                extraResults.add(extraFailure(extra, start, null, null, error.get()));
            } else {
                staged.add(extra);
            }
        }
        if (main == null && staged.isEmpty()) {
            return new PipelineResult(null, extraResults);
        }

        RuntimeState stateBefore = stateMachine.detectAndRecover();
        if (!stateMachine.canDeploy(stateBefore)) {
            String reason = "Estado inicial não permite deploy: " + stateBefore;
            log.error("Deploy abortado — {}", reason);
            failAll(extraResults, staged, start, stateBefore, stateBefore, reason);
            return new PipelineResult(mainFailure(main, start, stateBefore, stateBefore, reason), extraResults);
        }

        if (stateBefore == RuntimeState.RUNNING || stateBefore == RuntimeState.UP_TO_DATE) {
            log.info("Parando runtime antes do deploy");
            if (!driver.stop()) {
                log.warn("stop() não confirmado — tentando forceKill");
                driver.forceKill();
            }
        }

        if (main != null) {
            DeployResult deployResult = driver.deploy(main);
            if (!deployResult.success()) {
                log.error("Falha ao copiar artefato para deploy: {}", deployResult.failureReason());
                failAll(extraResults, staged, start, stateBefore, RuntimeState.STOPPED,
                        "Não aplicada: falha ao copiar o WAR principal");
                return new PipelineResult(deployResult, extraResults);
            }
        }

        List<ExtraDeploy> copied = new ArrayList<>();
        for (ExtraDeploy extra : staged) {
            DeployResult r = driver.deployExtra(extra);
            if (r.success()) copied.add(extra);
            else extraResults.add(r.forArtifact(extra.artifact().artifactId()));
        }

        // Âncora capturada imediatamente antes do start(): o enabled-time aceito pelo
        // scanner deve ser posterior a este instante, não ao Files.copy() que ocorreu
        // antes do processo WildFly existir — evita aceitar resultado de deploy anterior.
        Instant startedAt = Instant.now();
        log.info("Iniciando runtime após deploy");
        if (!driver.start()) {
            // start() também aborta antes do timeout (processo morreu, estado PARTIAL) — não afirmar timeout
            RuntimeState stateAfter = driver.detectState();
            String reason = "Runtime não atingiu RUNNING após deploy (estado atual: " + stateAfter
                    + ") — veja o agent.log e os logs do serviço do runtime";
            log.error("Deploy falhou — {}{}", reason, main != null ? " (versão=" + main.version() + ")" : "");
            if (stateAfter == RuntimeState.PARTIAL) {
                // O runtime subiu e só o WAR principal falhou: as adicionais ainda podem estar no ar
                copied.forEach(e -> extraResults.add(verifyExtra(e, start, startedAt, stateBefore)));
            } else {
                failAll(extraResults, copied, start, stateBefore, stateAfter, reason);
            }
            return new PipelineResult(mainFailure(main, start, stateBefore, stateAfter, reason), extraResults);
        }

        DeployResult mainResult = main != null ? verifyMain(main, start, startedAt, stateBefore) : null;
        if (main == null && driver.getInstalledVersion() != null) {
            // Só adicionais mudaram, mas o WAR principal também reiniciou: espera ele responder
            // para o status enviado ao final do ciclo não sair como falha durante o aquecimento.
            HealthStatus health = driver.healthCheckWithRetry();
            if (!health.healthy()) {
                log.error("WAR principal não respondeu após o restart para aplicações adicionais: {}", health.details());
            }
        }
        copied.forEach(e -> extraResults.add(verifyExtra(e, start, startedAt, stateBefore)));
        return new PipelineResult(mainResult, extraResults);
    }

    private DeployResult verifyMain(Artifact artifact, Instant start, Instant startedAt, RuntimeState stateBefore) {
        log.info("Aguardando confirmação do scanner para versão={}", artifact.version());
        if (!driver.waitForDeploymentReady(startedAt, SCANNER_TIMEOUT_SECONDS)) {
            String reason = "Deployment scanner não confirmou artefato dentro do timeout";
            log.error("Deploy falhou — {} (versão={})", reason, artifact.version());
            return mainFailure(artifact, start, stateBefore, driver.detectState(), reason);
        }

        HealthStatus health = driver.healthCheckWithRetry();
        if (!health.healthy()) {
            String reason = "Health check falhou após deploy: " + health.details();
            log.error("Deploy falhou — {} (versão={})", reason, artifact.version());
            return mainFailure(artifact, start, stateBefore, driver.detectState(), reason);
        }

        Duration elapsed = Duration.between(start, Instant.now());
        log.info("Deploy concluído com sucesso: versão={} duração={}s", artifact.version(), elapsed.toSeconds());
        return DeployResult.success(artifact.version(), elapsed, stateBefore, RuntimeState.RUNNING);
    }

    private DeployResult verifyExtra(ExtraDeploy extra, Instant start, Instant startedAt, RuntimeState stateBefore) {
        Artifact a = extra.artifact();
        try {
            // A saúde é consultada mesmo sem confirmação do scanner: ela traz o motivo da falha
            boolean ready = driver.waitForExtraReady(a.artifactId(), startedAt, SCANNER_TIMEOUT_SECONDS);
            InstalledExtra installed = new InstalledExtra(a.artifactId(), a.version(), null, extra.healthPath());
            HealthStatus health = ready ? driver.healthCheckExtraWithRetry(installed) : driver.healthCheckExtra(installed);
            if (ready && health.healthy()) {
                Duration elapsed = Duration.between(start, Instant.now());
                log.info("Aplicação adicional {} no ar ({}s)", a.coordinates(), elapsed.toSeconds());
                return DeployResult.success(a.version(), elapsed, stateBefore, RuntimeState.RUNNING)
                        .forArtifact(a.artifactId());
            }
            String reason = health.healthy() ? "Deployment scanner não confirmou artefato dentro do timeout"
                    : health.details();
            log.error("Aplicação adicional {} não ficou saudável: {}", a.coordinates(), reason);
            return extraFailure(extra, start, stateBefore, driver.detectState(), reason);
        } catch (RuntimeException e) {
            log.error("Erro ao verificar a aplicação adicional {}", a.coordinates(), e);
            return extraFailure(extra, start, stateBefore, driver.detectState(), "Erro ao verificar: " + e.getMessage());
        }
    }

    private static void failAll(List<DeployResult> results, List<ExtraDeploy> extras, Instant start,
                                RuntimeState before, RuntimeState after, String reason) {
        extras.forEach(e -> results.add(extraFailure(e, start, before, after, reason)));
    }

    private static DeployResult extraFailure(ExtraDeploy extra, Instant start,
                                             RuntimeState before, RuntimeState after, String reason) {
        return DeployResult.failure(extra.artifact().version(), Duration.between(start, Instant.now()),
                before, after, reason).forArtifact(extra.artifact().artifactId());
    }

    private static DeployResult mainFailure(Artifact main, Instant start,
                                            RuntimeState before, RuntimeState after, String reason) {
        return main == null ? null
                : DeployResult.failure(main.version(), Duration.between(start, Instant.now()), before, after, reason);
    }
}
