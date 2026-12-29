package br.com.wonder.agent.core.deploy;

import static org.mockito.ArgumentMatchers.eq;
import java.util.Optional;
import java.util.List;
import br.com.wonder.agent.model.deploy.ExtraDeploy;
import br.com.wonder.agent.core.state.StateMachine;
import br.com.wonder.agent.model.deploy.Artifact;
import br.com.wonder.agent.model.deploy.DeployResult;
import br.com.wonder.agent.model.deploy.HealthStatus;
import br.com.wonder.agent.model.driver.RuntimeDriver;
import br.com.wonder.agent.model.state.RuntimeState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DeployPipelineTest {

    @Mock StateMachine stateMachine;
    @Mock RuntimeDriver driver;
    @InjectMocks DeployPipeline pipeline;

    Artifact artifact;

    @BeforeEach
    void setUp() {
        artifact = new Artifact("wnfe", "2.5.0",
                "https://wonderpublic.s3.sa-east-1.amazonaws.com/pacotes/5/wnfe-war-2.5.0.war",
                Path.of("/tmp/wnfe-war-2.5.0.war"));
    }

    @Test
    void execute_quandoStopped_deployaSemParar() {
        when(stateMachine.detectAndRecover()).thenReturn(RuntimeState.STOPPED);
        when(stateMachine.canDeploy(RuntimeState.STOPPED)).thenReturn(true);
        when(driver.deploy(artifact)).thenReturn(
                DeployResult.success("2.5.0", Duration.ofSeconds(1), RuntimeState.STOPPED, RuntimeState.STOPPED));
        when(driver.start()).thenReturn(true);
        when(driver.waitForDeploymentReady(any(), anyInt())).thenReturn(true);
        when(driver.healthCheckWithRetry()).thenReturn(HealthStatus.ok());

        DeployResult result = pipeline.execute(artifact);

        assertThat(result.success()).isTrue();
        verify(driver, never()).stop();
        verify(driver).deploy(artifact);
        verify(driver).start();
    }

    @Test
    void execute_quandoRunning_paraAntesDeDeployar() {
        when(stateMachine.detectAndRecover()).thenReturn(RuntimeState.RUNNING);
        when(stateMachine.canDeploy(RuntimeState.RUNNING)).thenReturn(true);
        when(driver.stop()).thenReturn(true);
        when(driver.deploy(artifact)).thenReturn(
                DeployResult.success("2.5.0", Duration.ofSeconds(1), RuntimeState.STOPPED, RuntimeState.STOPPED));
        when(driver.start()).thenReturn(true);
        when(driver.waitForDeploymentReady(any(), anyInt())).thenReturn(true);
        when(driver.healthCheckWithRetry()).thenReturn(HealthStatus.ok());

        DeployResult result = pipeline.execute(artifact);

        assertThat(result.success()).isTrue();
        verify(driver).stop();
        verify(driver).deploy(artifact);
    }

    @Test
    void execute_quandoUpToDate_paraAntesDeDeployar() {
        when(stateMachine.detectAndRecover()).thenReturn(RuntimeState.UP_TO_DATE);
        when(stateMachine.canDeploy(RuntimeState.UP_TO_DATE)).thenReturn(true);
        when(driver.stop()).thenReturn(true);
        when(driver.deploy(artifact)).thenReturn(
                DeployResult.success("2.5.0", Duration.ofSeconds(1), RuntimeState.STOPPED, RuntimeState.STOPPED));
        when(driver.start()).thenReturn(true);
        when(driver.waitForDeploymentReady(any(), anyInt())).thenReturn(true);
        when(driver.healthCheckWithRetry()).thenReturn(HealthStatus.ok());

        pipeline.execute(artifact);

        verify(driver).stop();
    }

    @Test
    void execute_quandoStopFalha_tentaForceKill() {
        when(stateMachine.detectAndRecover()).thenReturn(RuntimeState.RUNNING);
        when(stateMachine.canDeploy(RuntimeState.RUNNING)).thenReturn(true);
        when(driver.stop()).thenReturn(false);
        when(driver.deploy(artifact)).thenReturn(
                DeployResult.success("2.5.0", Duration.ofSeconds(1), RuntimeState.STOPPED, RuntimeState.STOPPED));
        when(driver.start()).thenReturn(true);
        when(driver.waitForDeploymentReady(any(), anyInt())).thenReturn(true);
        when(driver.healthCheckWithRetry()).thenReturn(HealthStatus.ok());

        pipeline.execute(artifact);

        verify(driver).forceKill();
    }

    @Test
    void execute_quandoEstadoNaoPermiteDeploy_retornaFalha() {
        when(stateMachine.detectAndRecover()).thenReturn(RuntimeState.UNKNOWN);
        when(stateMachine.canDeploy(RuntimeState.UNKNOWN)).thenReturn(false);

        DeployResult result = pipeline.execute(artifact);

        assertThat(result.success()).isFalse();
        assertThat(result.failureReason()).contains("UNKNOWN");
        verify(driver, never()).deploy(any());
    }

    @Test
    void execute_quandoDeployFalha_retornaFalhaSemIniciar() {
        when(stateMachine.detectAndRecover()).thenReturn(RuntimeState.STOPPED);
        when(stateMachine.canDeploy(RuntimeState.STOPPED)).thenReturn(true);
        when(driver.deploy(artifact)).thenReturn(
                DeployResult.failure("2.5.0", Duration.ofSeconds(1),
                        RuntimeState.STOPPED, RuntimeState.STOPPED, "Disco cheio"));

        DeployResult result = pipeline.execute(artifact);

        assertThat(result.success()).isFalse();
        assertThat(result.failureReason()).isEqualTo("Disco cheio");
        verify(driver, never()).start();
    }

    @Test
    void execute_quandoStartFalha_retornaFalha() {
        when(stateMachine.detectAndRecover()).thenReturn(RuntimeState.STOPPED);
        when(stateMachine.canDeploy(RuntimeState.STOPPED)).thenReturn(true);
        when(driver.deploy(artifact)).thenReturn(
                DeployResult.success("2.5.0", Duration.ofSeconds(1), RuntimeState.STOPPED, RuntimeState.STOPPED));
        when(driver.start()).thenReturn(false);
        when(driver.detectState()).thenReturn(RuntimeState.STOPPED);

        DeployResult result = pipeline.execute(artifact);

        assertThat(result.success()).isFalse();
        assertThat(result.failureReason()).contains("não atingiu RUNNING").contains("STOPPED");
        verify(driver, never()).healthCheckWithRetry();
    }

    @Test
    void execute_quandoScannerNaoConfirma_retornaFalhaSemHealthCheck() {
        when(stateMachine.detectAndRecover()).thenReturn(RuntimeState.STOPPED);
        when(stateMachine.canDeploy(RuntimeState.STOPPED)).thenReturn(true);
        when(driver.deploy(artifact)).thenReturn(
                DeployResult.success("2.5.0", Duration.ofSeconds(1), RuntimeState.STOPPED, RuntimeState.STOPPED));
        when(driver.start()).thenReturn(true);
        when(driver.waitForDeploymentReady(any(), anyInt())).thenReturn(false);
        when(driver.detectState()).thenReturn(RuntimeState.RUNNING);

        DeployResult result = pipeline.execute(artifact);

        assertThat(result.success()).isFalse();
        assertThat(result.failureReason()).contains("scanner");
        verify(driver, never()).healthCheckWithRetry();
    }

    @Test
    void execute_quandoHealthCheckFalha_retornaFalha() {
        when(stateMachine.detectAndRecover()).thenReturn(RuntimeState.STOPPED);
        when(stateMachine.canDeploy(RuntimeState.STOPPED)).thenReturn(true);
        when(driver.deploy(artifact)).thenReturn(
                DeployResult.success("2.5.0", Duration.ofSeconds(1), RuntimeState.STOPPED, RuntimeState.STOPPED));
        when(driver.start()).thenReturn(true);
        when(driver.waitForDeploymentReady(any(), anyInt())).thenReturn(true);
        when(driver.healthCheckWithRetry()).thenReturn(HealthStatus.unhealthy("HTTP 503"));
        when(driver.detectState()).thenReturn(RuntimeState.RUNNING);

        DeployResult result = pipeline.execute(artifact);

        assertThat(result.success()).isFalse();
        assertThat(result.failureReason()).contains("HTTP 503");
    }

    // ── Aplicações adicionais ────────────────────────────────────────────────

    private static ExtraDeploy extra(String id, String version) {
        return new ExtraDeploy(new Artifact(id, version, null, Path.of("/tmp/" + id + ".war")), "/" + id + "/ok");
    }

    private static DeployResult copied(String version) {
        return DeployResult.success(version, Duration.ZERO, RuntimeState.STOPPED, RuntimeState.STOPPED);
    }

    private void runtimeRunning() {
        lenient().when(stateMachine.detectAndRecover()).thenReturn(RuntimeState.RUNNING);
        lenient().when(stateMachine.canDeploy(RuntimeState.RUNNING)).thenReturn(true);
        lenient().when(driver.stop()).thenReturn(true);
        lenient().when(driver.start()).thenReturn(true);
        lenient().when(driver.stageExtra(any())).thenReturn(Optional.empty());
        lenient().when(driver.deploy(artifact)).thenReturn(copied("2.5.0"));
        lenient().when(driver.deployExtra(any())).thenAnswer(i ->
                copied(((ExtraDeploy) i.getArgument(0)).artifact().version()));
        lenient().when(driver.waitForDeploymentReady(any(), anyInt())).thenReturn(true);
        lenient().when(driver.waitForExtraReady(any(), any(), anyInt())).thenReturn(true);
        lenient().when(driver.healthCheckWithRetry()).thenReturn(HealthStatus.ok());
        lenient().when(driver.healthCheckExtraWithRetry(any())).thenReturn(HealthStatus.ok());
    }

    @Test
    void executeAll_principalEAdicionais_umUnicoRestart() {
        runtimeRunning();

        var r = pipeline.executeAll(artifact, List.of(extra("probuswebr2", "2.828.713"), extra("WMobileServer", "2.828.16.592")));

        assertThat(r.success()).isTrue();
        assertThat(r.main().artifactId()).isNull();
        assertThat(r.extras()).extracting(DeployResult::artifactId).containsExactly("probuswebr2", "WMobileServer");
        verify(driver, times(1)).stop();
        verify(driver, times(1)).start();
    }

    @Test
    void executeAll_soAdicional_reiniciaSemTocarNoPrincipal() {
        runtimeRunning();
        when(driver.getInstalledVersion()).thenReturn("2.5.0");

        var r = pipeline.executeAll(null, List.of(extra("probuswebr2", "2.828.713")));

        assertThat(r.main()).isNull();
        assertThat(r.success()).isTrue();
        verify(driver, never()).deploy(any());
        verify(driver, times(1)).start();
        verify(driver).healthCheckWithRetry(); // espera o wnfe voltar antes de reportar
    }

    @Test
    void executeAll_adicionalNaoSobe_principalContinuaComSucesso() {
        runtimeRunning();
        when(driver.waitForExtraReady(eq("probuswebr2"), any(), anyInt())).thenReturn(false);
        when(driver.healthCheckExtra(any())).thenReturn(HealthStatus.unhealthy("Deployment probuswebr2.war: FAILED"));

        var r = pipeline.executeAll(artifact, List.of(extra("probuswebr2", "2.828.713"), extra("WMobileServer", "2.828.16.592")));

        assertThat(r.main().success()).isTrue();
        assertThat(r.success()).isFalse();
        assertThat(r.extras().get(0).success()).isFalse();
        assertThat(r.extras().get(0).failureReason()).contains("FAILED");
        assertThat(r.extras().get(1).success()).isTrue();
        verify(driver, never()).forceKill();
    }

    @Test
    void executeAll_preparoDeTodasFalha_naoParaORuntime() {
        when(driver.stageExtra(any())).thenReturn(Optional.of("disco cheio"));

        var r = pipeline.executeAll(null, List.of(extra("probuswebr2", "2.828.713")));

        assertThat(r.extras()).singleElement().satisfies(e -> {
            assertThat(e.success()).isFalse();
            assertThat(e.failureReason()).isEqualTo("disco cheio");
        });
        verify(driver, never()).stop();
        verify(driver, never()).start();
        verifyNoInteractions(stateMachine);
    }

    @Test
    void executeAll_copiaDaAdicionalFalha_runtimeVoltaEPrincipalTemSucesso() {
        runtimeRunning();
        doReturn(DeployResult.failure("2.828.713", Duration.ZERO,
                RuntimeState.STOPPED, RuntimeState.STOPPED, "AccessDenied")).when(driver).deployExtra(any());

        var r = pipeline.executeAll(artifact, List.of(extra("probuswebr2", "2.828.713")));

        assertThat(r.main().success()).isTrue();
        assertThat(r.extras().get(0).artifactId()).isEqualTo("probuswebr2");
        assertThat(r.extras().get(0).success()).isFalse();
        verify(driver).start();
        verify(driver, never()).waitForExtraReady(any(), any(), anyInt());
    }

    @Test
    void executeAll_soPrincipalFalhaNoBoot_adicionalEhVerificada() {
        runtimeRunning();
        when(driver.start()).thenReturn(false);
        when(driver.detectState()).thenReturn(RuntimeState.PARTIAL);

        var r = pipeline.executeAll(artifact, List.of(extra("WMobileServer", "2.828.16.592")));

        assertThat(r.main().success()).isFalse();
        assertThat(r.extras().get(0).success()).isTrue();
    }
}
