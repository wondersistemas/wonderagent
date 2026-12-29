package br.com.wonder.agent.core.poll;

import br.com.wonder.agent.model.deploy.InstalledExtra;
import br.com.wonder.agent.model.deploy.ExtraDeploy;
import br.com.wonder.agent.model.config.ArtifactStatus;
import br.com.wonder.agent.model.config.AdditionalArtifact;
import br.com.wonder.agent.central.CentralClient;
import br.com.wonder.agent.core.db.DatabaseVersionReader;
import br.com.wonder.agent.core.deploy.DeployPipeline;
import br.com.wonder.agent.core.download.ArtifactDownloader;
import br.com.wonder.agent.core.download.ZsyncChecksumReader;
import br.com.wonder.agent.core.provision.WildflyProvisioner;
import br.com.wonder.agent.model.config.AgentStatusReport;
import br.com.wonder.agent.model.config.DesiredState;
import br.com.wonder.agent.model.deploy.Artifact;
import br.com.wonder.agent.model.deploy.DeployResult;
import br.com.wonder.agent.model.deploy.HealthStatus;
import br.com.wonder.agent.model.driver.RuntimeDriver;
import br.com.wonder.agent.model.state.RuntimeState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AgentOrchestratorTest {

    @Mock CentralClient centralClient;
    @Mock DeployPipeline deployPipeline;
    @Mock RuntimeDriver driver;
    @Mock ArtifactDownloader artifactDownloader;
    @Mock WildflyProvisioner wildflyProvisioner;
    @Mock br.com.wonder.agent.core.provision.JdkProvisioner jdkProvisioner;
    @Mock DatabaseVersionReader databaseVersionReader;
    @Mock ZsyncChecksumReader zsyncChecksumReader;
    @Mock br.com.wonder.agent.core.update.AgentSelfUpdater selfUpdater;
    @InjectMocks AgentOrchestrator orchestrator;

    DesiredState desiredState;

    @BeforeEach
    void setUp() throws Exception {
        setField(orchestrator, "clientId", "cliente-abc");
        setField(orchestrator, "agentVersion", "1.0.0-SNAPSHOT");
        lenient().when(databaseVersionReader.readDbVersion()).thenReturn(java.util.Optional.empty());
        lenient().when(databaseVersionReader.probe()).thenReturn(br.com.wonder.agent.core.db.DbProbe.notConfigured());
        orchestrator.startServiceMode();

        desiredState = new DesiredState(
                "wnfe", "2.5.0",
                "https://wonderpublic.s3.sa-east-1.amazonaws.com/pacotes/5/wnfe-war-2.5.0.war",
                "wildfly",
                null,
                new DesiredState.DeployConfig(
                        "C:/wildfly/standalone/deployments",
                        "http://localhost:8080/probusweb/health",
                        30, 180, 60, false));
    }

    @Test
    void poll_quandoVersaoJaInstalada_naoDeployaEReportaStatus() {
        when(centralClient.fetchDesiredState("cliente-abc")).thenReturn(java.util.Optional.of(desiredState));
        when(driver.getInstalledVersion()).thenReturn("2.5.0");
        when(driver.detectState()).thenReturn(RuntimeState.RUNNING);
        when(driver.healthCheck()).thenReturn(HealthStatus.ok());
        // checksum indisponível → confia na versão
        when(zsyncChecksumReader.readSha1(any())).thenReturn(java.util.Optional.empty());

        orchestrator.poll();

        verify(deployPipeline, never()).execute(any());
        verify(centralClient).reportStatus(eq("cliente-abc"), any(AgentStatusReport.class));
    }

    @Test
    void poll_quandoVersaoIgualEChecksumConfere_naoFazDeploy() throws Exception {
        String sha1 = "4e1243bd22c66e76c2ba9eddc1f91394e57f9f83";
        when(centralClient.fetchDesiredState("cliente-abc")).thenReturn(java.util.Optional.of(desiredState));
        when(driver.getInstalledVersion()).thenReturn("2.5.0");
        when(driver.getInstalledChecksum()).thenReturn(java.util.Optional.of(sha1));
        when(zsyncChecksumReader.readSha1(any())).thenReturn(java.util.Optional.of(sha1));
        when(driver.detectState()).thenReturn(RuntimeState.RUNNING);
        when(driver.healthCheck()).thenReturn(HealthStatus.ok());

        orchestrator.poll();

        verify(deployPipeline, never()).execute(any());
    }

    @Test
    void poll_quandoVersaoIgualMasChecksumDiverge_forcaDownloadEDeploy() throws Exception {
        when(centralClient.fetchDesiredState("cliente-abc")).thenReturn(java.util.Optional.of(desiredState));
        when(driver.getInstalledVersion()).thenReturn("2.5.0").thenReturn("2.5.0");
        when(driver.getInstalledChecksum()).thenReturn(java.util.Optional.of("checksum-corrompido"));
        when(zsyncChecksumReader.readSha1(any())).thenReturn(java.util.Optional.of("checksum-remoto-correto"));
        when(artifactDownloader.download(any(), any(), any())).thenAnswer(inv ->
                ((Artifact) inv.getArgument(0)).withLocalFile(java.nio.file.Path.of("/tmp/wnfe-war-2.5.0.war")));
        when(deployPipeline.execute(any())).thenReturn(
                DeployResult.success("2.5.0", java.time.Duration.ofSeconds(10),
                        RuntimeState.STOPPED, RuntimeState.RUNNING));
        when(driver.detectState()).thenReturn(RuntimeState.RUNNING);
        when(driver.healthCheck()).thenReturn(HealthStatus.ok());

        orchestrator.poll();

        verify(artifactDownloader).download(any(), any(), any());
        verify(deployPipeline).execute(any());
    }

    @Test
    void poll_quandoVersaoIgualEChecksumRemotoIndisponivel_naoFazDeploy() throws Exception {
        when(centralClient.fetchDesiredState("cliente-abc")).thenReturn(java.util.Optional.of(desiredState));
        when(driver.getInstalledVersion()).thenReturn("2.5.0");
        when(driver.getInstalledChecksum()).thenReturn(java.util.Optional.of("sha1-local"));
        when(zsyncChecksumReader.readSha1(any())).thenReturn(java.util.Optional.empty());
        when(driver.detectState()).thenReturn(RuntimeState.RUNNING);
        when(driver.healthCheck()).thenReturn(HealthStatus.ok());

        orchestrator.poll();

        verify(deployPipeline, never()).execute(any());
    }

    @Test
    void poll_quandoVersaoIgualEChecksumLocalAusenteECacheAusente_forcaDownloadEDeploy() throws Exception {
        when(centralClient.fetchDesiredState("cliente-abc")).thenReturn(java.util.Optional.of(desiredState));
        when(driver.getInstalledVersion()).thenReturn("2.5.0").thenReturn("2.5.0");
        when(driver.getInstalledChecksum()).thenReturn(java.util.Optional.empty());
        when(artifactDownloader.readCachedSha1(any())).thenReturn(java.util.Optional.empty());
        when(zsyncChecksumReader.readSha1(any())).thenReturn(java.util.Optional.of("checksum-remoto"));
        when(artifactDownloader.download(any(), any(), any())).thenAnswer(inv ->
                ((Artifact) inv.getArgument(0)).withLocalFile(java.nio.file.Path.of("/tmp/wnfe-war-2.5.0.war")));
        when(deployPipeline.execute(any())).thenReturn(
                DeployResult.success("2.5.0", java.time.Duration.ofSeconds(10),
                        RuntimeState.STOPPED, RuntimeState.RUNNING));
        when(driver.detectState()).thenReturn(RuntimeState.RUNNING);
        when(driver.healthCheck()).thenReturn(HealthStatus.ok());

        orchestrator.poll();

        verify(artifactDownloader).download(any(), any(), any());
        verify(deployPipeline).execute(any());
    }

    @Test
    void poll_quandoVersaoIgualEChecksumLocalAusenteMasCacheConfere_naoFazDownload() throws Exception {
        String sha1 = "abc123";
        when(centralClient.fetchDesiredState("cliente-abc")).thenReturn(java.util.Optional.of(desiredState));
        when(driver.getInstalledVersion()).thenReturn("2.5.0");
        when(driver.getInstalledChecksum()).thenReturn(java.util.Optional.empty());
        when(artifactDownloader.readCachedSha1(any())).thenReturn(java.util.Optional.of(sha1));
        when(zsyncChecksumReader.readSha1(any())).thenReturn(java.util.Optional.of(sha1));
        when(driver.detectState()).thenReturn(RuntimeState.RUNNING);
        when(driver.healthCheck()).thenReturn(HealthStatus.ok());

        orchestrator.poll();

        verify(artifactDownloader, never()).download(any(), any(), any());
        verify(deployPipeline, never()).execute(any());
    }

    @Test
    void poll_quandoVersaoDesatualizada_baixaEFazDeploy() throws Exception {
        when(centralClient.fetchDesiredState("cliente-abc")).thenReturn(java.util.Optional.of(desiredState));
        when(driver.getInstalledVersion()).thenReturn("2.4.0").thenReturn("2.5.0");
        when(artifactDownloader.download(any(), any(), any())).thenAnswer(inv ->
                ((Artifact) inv.getArgument(0)).withLocalFile(Path.of("/tmp/wnfe-war-2.5.0.war")));
        when(deployPipeline.execute(any())).thenReturn(
                DeployResult.success("2.5.0", Duration.ofSeconds(45),
                        RuntimeState.STOPPED, RuntimeState.RUNNING));
        when(driver.detectState()).thenReturn(RuntimeState.RUNNING);
        when(driver.healthCheck()).thenReturn(HealthStatus.ok());

        orchestrator.poll();

        verify(artifactDownloader).download(any(), any(), any());
        verify(deployPipeline).execute(any());
        verify(centralClient).reportStatus(eq("cliente-abc"), any());
    }

    @Test
    void poll_quandoDownloadFalha_reportaStatusSemDeploy() throws Exception {
        when(centralClient.fetchDesiredState("cliente-abc")).thenReturn(java.util.Optional.of(desiredState));
        when(driver.getInstalledVersion()).thenReturn("2.4.0");
        when(artifactDownloader.download(any(), any(), any()))
                .thenThrow(new ArtifactDownloader.DownloadException("S3 indisponível", new Exception()));
        when(driver.detectState()).thenReturn(RuntimeState.RUNNING);
        when(driver.healthCheck()).thenReturn(HealthStatus.ok());

        orchestrator.poll();

        verify(deployPipeline, never()).execute(any());
        verify(centralClient).reportStatus(eq("cliente-abc"), any());
    }

    @Test
    void poll_quandoDeployFalha_reportaDeployResult() throws Exception {
        DeployResult falha = DeployResult.failure("2.5.0", Duration.ofSeconds(10),
                RuntimeState.STOPPED, RuntimeState.STOPPED, "Falha ao copiar artefato");

        when(centralClient.fetchDesiredState("cliente-abc")).thenReturn(java.util.Optional.of(desiredState));
        when(driver.getInstalledVersion()).thenReturn("2.4.0").thenReturn("2.4.0");
        when(artifactDownloader.download(any(), any(), any())).thenAnswer(inv ->
                ((Artifact) inv.getArgument(0)).withLocalFile(Path.of("/tmp/wnfe-war-2.5.0.war")));
        when(deployPipeline.execute(any())).thenReturn(falha);
        when(driver.detectState()).thenReturn(RuntimeState.STOPPED);
        when(driver.healthCheck()).thenReturn(HealthStatus.unhealthy("Serviço parado"));

        orchestrator.poll();

        verify(centralClient).reportDeployResult(eq("cliente-abc"), eq(falha));
    }

    @Test
    void poll_quandoStatusReport_inclueVersaoDoAgente() throws Exception {
        when(centralClient.fetchDesiredState("cliente-abc")).thenReturn(java.util.Optional.of(desiredState));
        when(driver.getInstalledVersion()).thenReturn("2.5.0");
        when(driver.detectState()).thenReturn(RuntimeState.RUNNING);
        when(driver.healthCheck()).thenReturn(HealthStatus.ok());

        orchestrator.poll();

        ArgumentCaptor<AgentStatusReport> captor = ArgumentCaptor.forClass(AgentStatusReport.class);
        verify(centralClient).reportStatus(eq("cliente-abc"), captor.capture());

        AgentStatusReport report = captor.getValue();
        assertThat(report.agentVersion()).isEqualTo("1.0.0-SNAPSHOT");
        assertThat(report.installedVersion()).isEqualTo("2.5.0");
        assertThat(report.runtimeState()).isEqualTo(RuntimeState.RUNNING);
        assertThat(report.healthy()).isTrue();
    }

    @Test
    void poll_quandoCentralSemVersaoDefinida_naoDeployaEReportaStatus() {
        when(centralClient.fetchDesiredState("cliente-abc")).thenReturn(java.util.Optional.empty());
        when(driver.getInstalledVersion()).thenReturn(null);
        when(driver.healthCheck()).thenReturn(HealthStatus.unhealthy("parado"));

        var mensagens = new java.util.ArrayList<String>();
        AgentOrchestrator.PollOutcome outcome = orchestrator.pollNowWithOutcome(mensagens::add);

        assertThat(outcome).isEqualTo(AgentOrchestrator.PollOutcome.SUCCESS);
        assertThat(mensagens).contains(AgentOrchestrator.NO_DESIRED_STATE_MESSAGE);
        verify(centralClient).reportStatus(eq("cliente-abc"), any(AgentStatusReport.class));
        verifyNoInteractions(deployPipeline, artifactDownloader, wildflyProvisioner, selfUpdater);
    }

    @Test
    void poll_comBancoInacessivelERequireDb_retemDeploySemFalha() throws Exception {
        setField(orchestrator, "requireDb", true);
        when(databaseVersionReader.probe()).thenReturn(new br.com.wonder.agent.core.db.DbProbe(
                br.com.wonder.agent.core.db.DbProbe.Status.UNREACHABLE, null, "ORA-12541"));
        when(centralClient.fetchDesiredState("cliente-abc")).thenReturn(java.util.Optional.of(desiredState));
        when(driver.getInstalledVersion()).thenReturn(null);
        when(artifactDownloader.download(any(), any(), any())).thenAnswer(inv ->
                ((Artifact) inv.getArgument(0)).withLocalFile(java.nio.file.Path.of("/tmp/wnfe-war-2.5.0.war")));
        when(driver.detectState()).thenReturn(RuntimeState.STOPPED);
        when(driver.healthCheck()).thenReturn(HealthStatus.unhealthy("parado"));

        AgentOrchestrator.PollOutcome outcome = orchestrator.pollNowWithOutcome(m -> {});

        assertThat(outcome).isEqualTo(AgentOrchestrator.PollOutcome.SUCCESS);
        verify(deployPipeline, never()).execute(any());
        verify(centralClient, never()).reportDeployResult(any(), any());
        ArgumentCaptor<AgentStatusReport> captor = ArgumentCaptor.forClass(AgentStatusReport.class);
        verify(centralClient).reportStatus(eq("cliente-abc"), captor.capture());
        assertThat(captor.getValue().pendingReason()).isEqualTo(AgentOrchestrator.PENDING_DB);
        assertThat(captor.getValue().dbStatus()).isEqualTo("UNREACHABLE");
    }

    @Test
    void poll_comBancoOkERequireDb_deploya() throws Exception {
        setField(orchestrator, "requireDb", true);
        when(databaseVersionReader.probe()).thenReturn(new br.com.wonder.agent.core.db.DbProbe(
                br.com.wonder.agent.core.db.DbProbe.Status.OK, "42", null));
        when(centralClient.fetchDesiredState("cliente-abc")).thenReturn(java.util.Optional.of(desiredState));
        when(driver.getInstalledVersion()).thenReturn(null);
        when(artifactDownloader.download(any(), any(), any())).thenAnswer(inv ->
                ((Artifact) inv.getArgument(0)).withLocalFile(java.nio.file.Path.of("/tmp/wnfe-war-2.5.0.war")));
        when(deployPipeline.execute(any())).thenReturn(
                DeployResult.success("2.5.0", Duration.ofSeconds(10), RuntimeState.STOPPED, RuntimeState.RUNNING));
        when(driver.detectState()).thenReturn(RuntimeState.RUNNING);
        when(driver.healthCheck()).thenReturn(HealthStatus.ok());

        assertThat(orchestrator.pollNowWithOutcome(m -> {})).isEqualTo(AgentOrchestrator.PollOutcome.SUCCESS);
        verify(deployPipeline).execute(any());
    }

    @Test
    void poll_comCadastroPendenteQueFalha_naoConsultaCentral() throws Exception {
        var enrollment = mock(br.com.wonder.agent.core.identity.EnrollmentService.class);
        when(enrollment.ensureEnrolled(any())).thenReturn(br.com.wonder.agent.core.identity.EnrollmentService.Outcome.FAILED);
        setField(orchestrator, "enrollmentService", enrollment);

        assertThat(orchestrator.pollNowWithOutcome(m -> {})).isEqualTo(AgentOrchestrator.PollOutcome.FAILURE);
        verify(centralClient, never()).fetchDesiredState(any());
    }

    private br.com.wonder.agent.core.offline.OfflineStore offlineStoreWith(Path home, Path war, String warVersion,
                                                                           String wildflyVersion) throws Exception {
        var store = br.com.wonder.agent.core.offline.OfflineStore.at(home);
        var manifest = new br.com.wonder.agent.model.bundle.BundleManifest(1, java.time.Instant.now(), "teste", null, null,
                "wnfe-war", warVersion, wildflyVersion, null, null, null, java.util.List.of());
        store.saveDesiredState(new br.com.wonder.agent.core.offline.OfflineDesiredState(manifest, java.time.Instant.now(),
                "b.zip", war != null ? war.toString() : null));
        return store;
    }

    @Test
    void offline_semPacote_naoFalaComCentral() throws Exception {
        Path home = Files.createTempDirectory("offline-home");
        setField(orchestrator, "agentMode", "offline");
        setField(orchestrator, "offlineStore", br.com.wonder.agent.core.offline.OfflineStore.at(home));
        when(driver.detectState()).thenReturn(RuntimeState.STOPPED);
        when(driver.healthCheck()).thenReturn(HealthStatus.unhealthy("parado"));

        var msgs = new java.util.ArrayList<String>();
        assertThat(orchestrator.pollNowWithOutcome(msgs::add)).isEqualTo(AgentOrchestrator.PollOutcome.SUCCESS);
        assertThat(msgs).contains(AgentOrchestrator.NO_BUNDLE_MESSAGE);
        verifyNoInteractions(centralClient, selfUpdater, artifactDownloader);
        assertThat(br.com.wonder.agent.core.offline.OfflineStore.at(home).lastStatus()).isPresent();
    }

    @Test
    void offline_comPacote_provisionaDoCacheEDeployaWarLocal() throws Exception {
        Path home = Files.createTempDirectory("offline-home");
        Path war = Files.createTempFile("wnfe-war-2.6.0", ".war");
        setField(orchestrator, "agentMode", "offline");
        setField(orchestrator, "offlineStore", offlineStoreWith(home, war, "2.6.0", "1.1.0"));
        when(driver.detectState()).thenReturn(RuntimeState.RUNNING);
        when(driver.healthCheck()).thenReturn(HealthStatus.ok());
        when(driver.getInstalledVersion()).thenReturn("2.5.0");
        when(wildflyProvisioner.applyFromCache(eq("1.1.0"), any())).thenReturn(false);
        when(deployPipeline.execute(any())).thenReturn(
                DeployResult.success("2.6.0", Duration.ofSeconds(10), RuntimeState.RUNNING, RuntimeState.RUNNING));

        assertThat(orchestrator.pollNowWithOutcome(m -> {})).isEqualTo(AgentOrchestrator.PollOutcome.SUCCESS);

        ArgumentCaptor<Artifact> art = ArgumentCaptor.forClass(Artifact.class);
        verify(deployPipeline).execute(art.capture());
        assertThat(art.getValue().localFile()).isEqualTo(war);
        assertThat(art.getValue().version()).isEqualTo("2.6.0");
        verify(wildflyProvisioner).applyFromCache(eq("1.1.0"), any());
        verify(wildflyProvisioner, never()).ensureVersion(any(), any());
        verifyNoInteractions(centralClient, artifactDownloader);
        var store = br.com.wonder.agent.core.offline.OfflineStore.at(home);
        assertThat(store.deployResults()).hasSize(1);
    }

    @Test
    void offline_warJaInstaladoComMesmoChecksum_naoDeploya() throws Exception {
        Path home = Files.createTempDirectory("offline-home");
        Path war = Files.createTempFile("wnfe-war-2.6.0", ".war");
        Files.writeString(war, "conteudo");
        setField(orchestrator, "agentMode", "offline");
        setField(orchestrator, "offlineStore", offlineStoreWith(home, war, "2.6.0", null));
        when(driver.detectState()).thenReturn(RuntimeState.RUNNING);
        when(driver.healthCheck()).thenReturn(HealthStatus.ok());
        when(driver.getInstalledVersion()).thenReturn("2.6.0");
        when(driver.getInstalledChecksum()).thenReturn(java.util.Optional.of(
                br.com.wonder.agent.model.util.FileChecksum.sha1(war)));

        assertThat(orchestrator.pollNowWithOutcome(m -> {})).isEqualTo(AgentOrchestrator.PollOutcome.SUCCESS);
        verify(deployPipeline, never()).execute(any());
    }

    @Test
    void poll_quandoCentralClientLancaExcecao_naoPropaga() {
        when(centralClient.fetchDesiredState("cliente-abc"))
                .thenThrow(new RuntimeException("Servidor central indisponível"));

        orchestrator.poll();

        verify(centralClient, never()).reportStatus(any(), any());
    }

    @Test
    void poll_semModoServico_naoExecutaCiclo() throws Exception {
        // Nova instância sem startServiceMode()
        AgentOrchestrator semServico = new AgentOrchestrator();
        setField(semServico, "centralClient", centralClient);
        setField(semServico, "deployPipeline", deployPipeline);
        setField(semServico, "artifactDownloader", artifactDownloader);
        setField(semServico, "clientId", "cliente-abc");
        setField(semServico, "agentVersion", "1.0.0-SNAPSHOT");

        semServico.poll();

        verifyNoInteractions(centralClient, deployPipeline, artifactDownloader);
    }

    @Test
    void pollNow_quandoCicloJaEmExecucao_naoExecutaEmParaleloNemLimpaFlagRunning() throws Exception {
        java.util.concurrent.CountDownLatch insideFirstPoll = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowFirstPollFinish = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger concurrentCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger maxConcurrent = new java.util.concurrent.atomic.AtomicInteger(0);

        when(centralClient.fetchDesiredState("cliente-abc")).thenAnswer(inv -> {
            int cur = concurrentCalls.incrementAndGet();
            maxConcurrent.accumulateAndGet(cur, Math::max);
            insideFirstPoll.countDown();
            allowFirstPollFinish.await(5, java.util.concurrent.TimeUnit.SECONDS);
            concurrentCalls.decrementAndGet();
            return java.util.Optional.of(desiredState);
        });
        when(driver.getInstalledVersion()).thenReturn("2.5.0");
        when(driver.detectState()).thenReturn(RuntimeState.RUNNING);
        when(driver.healthCheck()).thenReturn(HealthStatus.ok());
        when(zsyncChecksumReader.readSha1(any())).thenReturn(java.util.Optional.empty());

        Thread scheduledThread = new Thread(orchestrator::poll);
        scheduledThread.start();
        assertThat(insideFirstPoll.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

        // Dispara pollNow enquanto poll() ainda está em execução
        java.util.List<String> progressMsgs = new java.util.ArrayList<>();
        orchestrator.pollNow(progressMsgs::add);

        // Um segundo poll() agendado também não pode entrar porque o primeiro ainda segura running=true
        orchestrator.poll();

        allowFirstPollFinish.countDown();
        scheduledThread.join(3000);

        assertThat(maxConcurrent.get()).isEqualTo(1);
        assertThat(progressMsgs).anyMatch(m -> m.contains("em andamento"));
        verify(centralClient, times(1)).fetchDesiredState("cliente-abc");
    }

    @Test
    void tryRunExclusive_quandoOutroProcessoSeguraLockDeArquivo_bloqueiaExecucaoEIndicaBusy(
            @org.junit.jupiter.api.io.TempDir Path sharedHome) throws Exception {
        setField(orchestrator, "agentHome", sharedHome.toString());
        Path lockFile = sharedHome.resolve(AgentOrchestrator.ORCHESTRATOR_LOCK_FILE);

        // Inicia um segundo processo JVM segurando FileLock exclusivo em .orchestrator.lock
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Path helperSrc = sharedHome.resolve("HoldLock.java");
        Files.writeString(helperSrc, """
                import java.nio.channels.*;
                import java.nio.file.*;
                public class HoldLock {
                    public static void main(String[] args) throws Exception {
                        try (FileChannel ch = FileChannel.open(Path.of(args[0]),
                                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                             FileLock lock = ch.lock()) {
                            System.out.println("LOCKED");
                            System.out.flush();
                            Thread.sleep(10000);
                        }
                    }
                }
                """);

        Process holder = new ProcessBuilder(javaBin, helperSrc.toString(), lockFile.toString())
                .redirectErrorStream(true)
                .start();
        try {
            var reader = new java.io.BufferedReader(new java.io.InputStreamReader(holder.getInputStream()));
            assertThat(reader.readLine()).isEqualTo("LOCKED");

            assertThat(orchestrator.isBusy()).isTrue();
            java.util.concurrent.atomic.AtomicBoolean ran = new java.util.concurrent.atomic.AtomicBoolean(false);
            assertThat(orchestrator.tryRunExclusive(() -> ran.set(true))).isFalse();
            assertThat(ran.get()).isFalse();
        } finally {
            holder.destroyForcibly();
            holder.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
        }

        // Assim que o outro processo termina, o SO libera o FileLock e tryRunExclusive volta a funcionar
        assertThat(orchestrator.isBusy()).isFalse();
        java.util.concurrent.atomic.AtomicBoolean ranAfter = new java.util.concurrent.atomic.AtomicBoolean(false);
        assertThat(orchestrator.tryRunExclusive(() -> ranAfter.set(true))).isTrue();
        assertThat(ranAfter.get()).isTrue();
    }

    @Test
    void isBusy_chamadoConcorrentementeNaMesmaJvm_nuncaCancelaTryRunExclusivePorFalsoLock(
            @org.junit.jupiter.api.io.TempDir Path sharedHome) throws Exception {
        setField(orchestrator, "agentHome", sharedHome.toString());
        // Garante que o arquivo .orchestrator.lock já existe para exercitar isCrossProcessLockHeldByOther()
        assertThat(orchestrator.tryRunExclusive(() -> {})).isTrue();

        java.util.concurrent.atomic.AtomicBoolean keepPollingBusy = new java.util.concurrent.atomic.AtomicBoolean(true);
        Thread busyPoller = new Thread(() -> {
            while (keepPollingBusy.get()) {
                orchestrator.isBusy();
            }
        });
        busyPoller.start();
        try {
            for (int i = 0; i < 150; i++) {
                boolean ok = orchestrator.tryRunExclusive(() -> {});
                assertThat(ok).as("Iteração %d não pode falhar por OverlappingFileLockException do próprio processo", i)
                        .isTrue();
            }
        } finally {
            keepPollingBusy.set(false);
            busyPoller.join(2000);
        }
    }

    @Test
    void downloadArtifactOnly_baixaApenasWarSemDispararSelfUpdateNemProvisionarWildfly() throws Exception {
        DesiredState desiredWithAgentAndWf = new DesiredState(
                "wnfe", "2.6.0",
                "https://wonderpublic.s3.sa-east-1.amazonaws.com/pacotes/5/wnfe-war-2.6.0.war",
                "wildfly",
                "1.2.0",
                null,
                "9.9.9",
                "https://deploy.wonder.com.br/wonderagent-9.9.9.exe",
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        when(centralClient.fetchDesiredState("cliente-abc")).thenReturn(java.util.Optional.of(desiredWithAgentAndWf));
        when(driver.getInstalledVersion()).thenReturn("2.5.0");
        when(artifactDownloader.download(any(), any(), any())).thenAnswer(inv ->
                ((Artifact) inv.getArgument(0)).withLocalFile(Path.of("/tmp/wnfe-war-2.6.0.war")));

        boolean ok = orchestrator.downloadArtifactOnly(msg -> {});

        assertThat(ok).isTrue();
        verify(artifactDownloader).download(any(), any(), any());
        verifyNoInteractions(selfUpdater, wildflyProvisioner, deployPipeline);
    }

    @Test
    void downloadArtifactOnly_quandoDownloadFalha_retornaFalse() throws Exception {
        when(centralClient.fetchDesiredState("cliente-abc")).thenReturn(java.util.Optional.of(desiredState));
        when(driver.getInstalledVersion()).thenReturn("2.4.0");
        when(artifactDownloader.download(any(), any(), any()))
                .thenThrow(new ArtifactDownloader.DownloadException("rede indisponível", new Exception()));

        assertThat(orchestrator.downloadArtifactOnly(msg -> {})).isFalse();
        verifyNoInteractions(selfUpdater, wildflyProvisioner);
    }

    private DesiredState desiredWithJdk(String wildflyVersion) {
        return new DesiredState(
                "wnfe", "2.5.0",
                "https://wonderpublic.s3.sa-east-1.amazonaws.com/pacotes/5/wnfe-war-2.5.0.war",
                "wildfly", wildflyVersion, null, null, null, null, "25.0.2");
    }

    @Test
    void pollNow_falhaNoJdk_naoProvisionaWildflyNemDeploya() throws Exception {
        when(centralClient.fetchDesiredState("cliente-abc")).thenReturn(java.util.Optional.of(desiredWithJdk("1.2.0")));
        when(jdkProvisioner.isManaged("25.0.2")).thenReturn(true);
        when(jdkProvisioner.ensureVersion(eq("25.0.2"), any()))
                .thenThrow(new WildflyProvisioner.ProvisioningException("404 no Reposilite", null));
        when(driver.detectState()).thenReturn(RuntimeState.STOPPED);
        when(driver.getInstalledVersion()).thenReturn("2.4.0");
        when(artifactDownloader.download(any(), any(), any())).thenAnswer(inv ->
                ((Artifact) inv.getArgument(0)).withLocalFile(Path.of("/tmp/wnfe-war-2.5.0.war")));

        var outcome = orchestrator.pollNowWithOutcome(msg -> {});

        assertThat(outcome).isEqualTo(AgentOrchestrator.PollOutcome.FAILURE);
        verifyNoInteractions(wildflyProvisioner);
        verify(deployPipeline, never()).execute(any());
    }

    @Test
    void pollNow_jdkProvisionadoAntesDoWildfly() throws Exception {
        when(centralClient.fetchDesiredState("cliente-abc")).thenReturn(java.util.Optional.of(desiredWithJdk("1.2.0")));
        when(jdkProvisioner.isManaged("25.0.2")).thenReturn(true);
        when(driver.detectState()).thenReturn(RuntimeState.STOPPED);
        when(driver.getInstalledVersion()).thenReturn("2.5.0");
        when(driver.healthCheck()).thenReturn(HealthStatus.ok());
        when(zsyncChecksumReader.readSha1(any())).thenReturn(java.util.Optional.empty());

        orchestrator.pollNowWithOutcome(msg -> {});

        var inOrder = inOrder(jdkProvisioner, wildflyProvisioner);
        inOrder.verify(jdkProvisioner).ensureVersion(eq("25.0.2"), any());
        inOrder.verify(wildflyProvisioner).ensureVersion(eq("1.2.0"), any());
    }

    @Test
    void pollNow_jdkMudouComWildflyRodandoESemDeploy_reiniciaWildfly() throws Exception {
        when(centralClient.fetchDesiredState("cliente-abc")).thenReturn(java.util.Optional.of(desiredWithJdk(null)));
        when(jdkProvisioner.isManaged("25.0.2")).thenReturn(true);
        when(jdkProvisioner.ensureVersion(eq("25.0.2"), any())).thenReturn(true);
        var state = new java.util.concurrent.atomic.AtomicReference<>(RuntimeState.RUNNING);
        when(driver.detectState()).thenAnswer(inv -> state.get());
        when(driver.stop()).thenAnswer(inv -> { state.set(RuntimeState.STOPPED); return true; });
        when(driver.start()).thenAnswer(inv -> { state.set(RuntimeState.RUNNING); return true; });
        when(driver.getInstalledVersion()).thenReturn("2.5.0");
        when(driver.healthCheck()).thenReturn(HealthStatus.ok());
        when(zsyncChecksumReader.readSha1(any())).thenReturn(java.util.Optional.empty());

        var outcome = orchestrator.pollNowWithOutcome(msg -> {});

        assertThat(outcome).isEqualTo(AgentOrchestrator.PollOutcome.SUCCESS);
        var inOrder = inOrder(jdkProvisioner, driver);
        inOrder.verify(jdkProvisioner).ensureVersion(eq("25.0.2"), any());
        inOrder.verify(driver).stop();
        inOrder.verify(driver).start();
        verify(deployPipeline, never()).execute(any());
    }

    @Test
    void pollNow_jdkInalterado_naoReiniciaWildfly() throws Exception {
        when(centralClient.fetchDesiredState("cliente-abc")).thenReturn(java.util.Optional.of(desiredWithJdk(null)));
        when(jdkProvisioner.isManaged("25.0.2")).thenReturn(true);
        when(jdkProvisioner.ensureVersion(eq("25.0.2"), any())).thenReturn(false);
        when(driver.detectState()).thenReturn(RuntimeState.RUNNING);
        when(driver.getInstalledVersion()).thenReturn("2.5.0");
        when(driver.healthCheck()).thenReturn(HealthStatus.ok());
        when(zsyncChecksumReader.readSha1(any())).thenReturn(java.util.Optional.empty());

        orchestrator.pollNowWithOutcome(msg -> {});

        verify(driver, never()).stop();
        verify(driver, never()).start();
    }

    private void setField(Object target, String fieldName, Object value) throws Exception {
        var field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    // ── Aplicações adicionais ────────────────────────────────────────────────

    private static final String R2_URL = "http://repo.test/probuswebr2/2.828.713/probuswebr2-2.828.713.war";

    private DesiredState desiredWithExtras(AdditionalArtifact... extras) {
        return new DesiredState("wnfe", "2.5.0", desiredState.warUrl(), "wildfly", null, null, null, null, null, null,
                java.util.List.of(extras));
    }

    private static AdditionalArtifact r2() {
        return new AdditionalArtifact("probuswebr2", "2.828.713", R2_URL, "/probuswebr2/sessions/login");
    }

    /** wnfe já na versão desejada, runtime no ar. */
    private void mainUpToDate(DesiredState desired) {
        when(centralClient.fetchDesiredState("cliente-abc")).thenReturn(java.util.Optional.of(desired));
        lenient().when(driver.getInstalledVersion()).thenReturn("2.5.0");
        lenient().when(driver.detectState()).thenReturn(RuntimeState.RUNNING);
        lenient().when(driver.healthCheck()).thenReturn(HealthStatus.ok());
        lenient().when(zsyncChecksumReader.readSha1(any())).thenReturn(java.util.Optional.empty());
    }

    private void downloadExtraOk() throws Exception {
        when(artifactDownloader.downloadExtra(any(), any(), any())).thenAnswer(i -> {
            AdditionalArtifact e = i.getArgument(0);
            return new Artifact(e.artifactId(), e.version(), e.warUrl(), Path.of("/tmp/" + e.warFileName()));
        });
    }

    private static DeployResult extraOk() {
        return DeployResult.success("2.828.713", Duration.ofSeconds(3), RuntimeState.RUNNING, RuntimeState.RUNNING)
                .forArtifact("probuswebr2");
    }

    private AgentStatusReport reportedStatus() {
        ArgumentCaptor<AgentStatusReport> c = ArgumentCaptor.forClass(AgentStatusReport.class);
        verify(centralClient).reportStatus(eq("cliente-abc"), c.capture());
        return c.getValue();
    }

    @Test
    void extra_soEleMudou_deployaSemOPrincipalEReportaResultado() throws Exception {
        mainUpToDate(desiredWithExtras(r2()));
        setField(orchestrator, "requireDb", false);
        downloadExtraOk();
        when(deployPipeline.executeAll(any(), any())).thenReturn(
                new DeployPipeline.PipelineResult(null, java.util.List.of(extraOk())));

        assertThat(orchestrator.pollNowWithOutcome(m -> {})).isEqualTo(AgentOrchestrator.PollOutcome.SUCCESS);

        ArgumentCaptor<java.util.List<ExtraDeploy>> extras = ArgumentCaptor.captor();
        verify(deployPipeline).executeAll(org.mockito.ArgumentMatchers.isNull(), extras.capture());
        assertThat(extras.getValue()).singleElement().satisfies(e -> {
            assertThat(e.artifact().artifactId()).isEqualTo("probuswebr2");
            assertThat(e.healthPath()).isEqualTo("/probuswebr2/sessions/login");
        });
        ArgumentCaptor<DeployResult> sent = ArgumentCaptor.forClass(DeployResult.class);
        verify(centralClient).reportDeployResult(eq("cliente-abc"), sent.capture());
        assertThat(sent.getValue().artifactId()).isEqualTo("probuswebr2");
        assertThat(reportedStatus().lastDeployResult()).isNull(); // não se confunde com deploy do principal
    }

    @Test
    void extra_naVersaoEChecksumDesejados_naoReinicia() throws Exception {
        mainUpToDate(desiredWithExtras(r2()));
        when(driver.getInstalledExtras()).thenReturn(java.util.List.of(
                new InstalledExtra("probuswebr2", "2.828.713", "abc", "/x")));
        when(zsyncChecksumReader.readSha1(R2_URL.replace(".war", ".zsync"))).thenReturn(java.util.Optional.of("abc"));
        when(driver.healthCheckExtra(any())).thenReturn(HealthStatus.unhealthy("HTTP 500"));

        assertThat(orchestrator.pollNowWithOutcome(m -> {})).isEqualTo(AgentOrchestrator.PollOutcome.SUCCESS);

        verifyNoInteractions(deployPipeline);
        assertThat(reportedStatus().artifacts()).containsExactly(
                new ArtifactStatus("probuswebr2", "2.828.713", false, "HTTP 500"));
    }

    @Test
    void extra_downloadFalha_principalEhDeployadoNormalmente() throws Exception {
        mainUpToDate(desiredWithExtras(r2()));
        when(driver.getInstalledVersion()).thenReturn("2.4.0");
        setField(orchestrator, "requireDb", false);
        when(artifactDownloader.download(any(), any(), any())).thenAnswer(i -> i.getArgument(0));
        when(artifactDownloader.downloadExtra(any(), any(), any()))
                .thenThrow(new ArtifactDownloader.DownloadException("404 no Reposilite", null));
        when(deployPipeline.execute(any())).thenReturn(
                DeployResult.success("2.5.0", Duration.ofSeconds(1), RuntimeState.RUNNING, RuntimeState.RUNNING));

        // O ciclo é reportado como falho, mas o wnfe foi instalado
        assertThat(orchestrator.pollNowWithOutcome(m -> {})).isEqualTo(AgentOrchestrator.PollOutcome.FAILURE);

        verify(deployPipeline).execute(any());
        AgentStatusReport status = reportedStatus();
        assertThat(status.lastDeployResult()).isEqualTo("SUCCESS");
        assertThat(status.artifacts()).containsExactly(
                new ArtifactStatus("probuswebr2", null, false, "404 no Reposilite"));
    }

    @Test
    void extra_definicaoMaliciosa_ignoradaSemDownload() throws Exception {
        mainUpToDate(desiredWithExtras(
                new AdditionalArtifact("../../bin/x", "1", R2_URL, null),
                new AdditionalArtifact("app", "../1", R2_URL, null),
                new AdditionalArtifact("app", "1", R2_URL, "//evil.test/")));

        assertThat(orchestrator.pollNowWithOutcome(m -> {})).isEqualTo(AgentOrchestrator.PollOutcome.FAILURE);

        verify(artifactDownloader, never()).downloadExtra(any(), any(), any());
        verifyNoInteractions(deployPipeline);
    }

    @Test
    void extra_semBanco_ficaRetida() throws Exception {
        mainUpToDate(desiredWithExtras(r2()));
        setField(orchestrator, "requireDb", true);
        downloadExtraOk();

        assertThat(orchestrator.pollNowWithOutcome(m -> {})).isEqualTo(AgentOrchestrator.PollOutcome.SUCCESS);

        verifyNoInteractions(deployPipeline);
        assertThat(reportedStatus().pendingReason()).isEqualTo(AgentOrchestrator.PENDING_DB);
    }

    @Test
    void extra_desligadaNoCentral_continuaInstaladaEReportada() {
        mainUpToDate(desiredState); // desired-state de central antigo ou app desligada: sem additionalArtifacts
        when(driver.getInstalledExtras()).thenReturn(java.util.List.of(
                new InstalledExtra("probuswebr2", "2.828.713", "abc", "/x")));
        when(driver.healthCheckExtra(any())).thenReturn(HealthStatus.ok());

        assertThat(orchestrator.pollNowWithOutcome(m -> {})).isEqualTo(AgentOrchestrator.PollOutcome.SUCCESS);

        verifyNoInteractions(deployPipeline);
        assertThat(reportedStatus().artifacts()).extracting(ArtifactStatus::artifactId).containsExactly("probuswebr2");
    }
}
