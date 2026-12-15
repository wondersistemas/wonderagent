package br.com.wonder.agent.core.poll;

import br.com.wonder.agent.central.CentralClient;
import br.com.wonder.agent.core.db.DatabaseVersionReader;
import br.com.wonder.agent.core.deploy.DeployPipeline;
import br.com.wonder.agent.core.download.ArtifactDownloader;
import br.com.wonder.agent.core.download.ZsyncChecksumReader;
import br.com.wonder.agent.core.provision.JdkProvisioner;
import br.com.wonder.agent.core.provision.WildflyProvisioner;
import br.com.wonder.agent.core.update.AgentSelfUpdater;
import br.com.wonder.agent.model.config.AgentStatusReport;
import br.com.wonder.agent.model.config.DesiredState;
import br.com.wonder.agent.model.deploy.Artifact;
import br.com.wonder.agent.model.deploy.DeployResult;
import br.com.wonder.agent.model.driver.RuntimeDriver;
import br.com.wonder.agent.model.state.RuntimeState;
import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Loop principal do agente.
 * Executa no intervalo configurado em agent.poll-interval-seconds.
 *
 * Fluxo: fetchDesiredState → compareVersions → [download e deploy se necessário] → reportStatus
 */
@Slf4j
@ApplicationScoped
public class AgentOrchestrator {

    public static final String ORCHESTRATOR_LOCK_FILE = ".orchestrator.lock";

    /** Resultado de um ciclo manual de poll. */
    public enum PollOutcome {
        /** Ciclo executou e terminou sem falha (inclui "já está na última versão"). */
        SUCCESS,
        /** Ciclo executou mas alguma etapa (consulta, download, provisionamento ou deploy) falhou. */
        FAILURE,
        /** Ciclo não executou: outro ciclo em andamento ou shutdown. */
        BUSY
    }

    @Inject CentralClient centralClient;
    @Inject DeployPipeline deployPipeline;
    @Inject RuntimeDriver driver;
    @Inject ArtifactDownloader artifactDownloader;
    @Inject WildflyProvisioner wildflyProvisioner;
    @Inject JdkProvisioner jdkProvisioner;
    @Inject DatabaseVersionReader databaseVersionReader;
    @Inject ZsyncChecksumReader zsyncChecksumReader;
    @Inject AgentSelfUpdater selfUpdater;

    @ConfigProperty(name = "agent.client-id")
    String clientId;

    @ConfigProperty(name = "agent.version")
    String agentVersion;

    @ConfigProperty(name = "agent.poll-interval", defaultValue = "PT300S")
    String pollInterval;

    @ConfigProperty(name = "agent.home", defaultValue = "wonderagent-data")
    String agentHome;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Object fileLockMonitor = new Object();

    // Só true quando iniciado como serviço (WonderAgentCommand.run()).
    // Subcomandos single-shot (check, update, deploy) nunca ativam o scheduler.
    private final AtomicBoolean serviceMode = new AtomicBoolean(false);

    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);

    private volatile ScheduledExecutorService scheduler;

    void onShutdown(@Observes ShutdownEvent event) {
        shuttingDown.set(true);
        log.debug("Shutdown detectado — novos ciclos de poll serão bloqueados");
        ScheduledExecutorService s = scheduler;
        if (s != null) {
            s.shutdownNow();
        }
    }

    /**
     * Ativa o modo serviço — apenas seta a flag.
     * O scheduler é iniciado por {@link #startScheduler()}.
     * Separado para facilitar testes: testes chamam startServiceMode() sem disparar threads reais.
     */
    public void startServiceMode() {
        serviceMode.set(true);
    }

    /**
     * Inicia o ScheduledExecutorService do poll loop.
     * Chamado pelo WonderAgentCommand.run() após startServiceMode().
     */
    public void startScheduler() {
        long intervalSeconds = parsePollIntervalSeconds();
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "wonderagent-poll");
            t.setDaemon(false);
            return t;
        });
        // Primeiro ciclo imediato, depois repete no intervalo configurado
        scheduler.scheduleWithFixedDelay(this::poll, 0, intervalSeconds, TimeUnit.SECONDS);
        log.info("Modo serviço ativo — poll a cada {}s", intervalSeconds);
    }

    /**
     * Indica se há um ciclo de poll, deploy ou ação exclusiva em execução neste processo
     * ou em outro processo do WonderAgent compartilhando o mesmo {@code agent.home}.
     */
    public boolean isBusy() {
        if (running.get()) {
            return true;
        }
        return isCrossProcessLockHeldByOther();
    }

    /**
     * Executa uma ação exclusiva compartilhando tanto o lock em memória ({@code running})
     * quanto o lock de sistema operacional em {@code {agent.home}/.orchestrator.lock}
     * ({@link FileChannel#tryLock()}), impedindo que dois processos (ex: serviço Windows
     * e {@code wonderagent ui --port X}) disputem o WildFly ao mesmo tempo.
     *
     * @return {@code true} se o lock foi adquirido e a ação executou; {@code false} se ocupado ou em shutdown.
     */
    public boolean tryRunExclusive(Runnable action) {
        if (shuttingDown.get()) {
            return false;
        }
        if (!running.compareAndSet(false, true)) {
            return false;
        }
        FileChannel lockChannel = null;
        FileLock fileLock = null;
        try {
            if (agentHome != null && !agentHome.isBlank()) {
                Path lockPath = Path.of(agentHome, ORCHESTRATOR_LOCK_FILE).toAbsolutePath().normalize();
                if (lockPath.getParent() != null) {
                    Files.createDirectories(lockPath.getParent());
                }
                // Sincroniza com isCrossProcessLockHeldByOther() para que um probe rápido de isBusy()
                // dentro da mesma JVM nunca provoque OverlappingFileLockException espúrio aqui.
                synchronized (fileLockMonitor) {
                    lockChannel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    try {
                        fileLock = lockChannel.tryLock();
                    } catch (OverlappingFileLockException e) {
                        fileLock = null;
                    } catch (IOException e) {
                        log.debug("Não foi possível adquirir lock de arquivo {}: {}", lockPath, e.getMessage());
                        fileLock = null;
                    }
                    if (fileLock == null) {
                        try { lockChannel.close(); } catch (IOException ignored) {}
                        lockChannel = null;
                    }
                }
                if (fileLock == null) {
                    log.info("Operação exclusiva bloqueada: outro processo do WonderAgent detém {}", lockPath);
                    return false;
                }
            }
            action.run();
            return true;
        } catch (IOException e) {
            log.warn("Falha ao preparar lock entre processos em {}: {}", agentHome, e.getMessage());
            return false;
        } finally {
            synchronized (fileLockMonitor) {
                if (fileLock != null) {
                    try { fileLock.release(); } catch (IOException ignored) {}
                }
                if (lockChannel != null) {
                    try { lockChannel.close(); } catch (IOException ignored) {}
                }
            }
            running.set(false);
        }
    }

    private boolean isCrossProcessLockHeldByOther() {
        if (agentHome == null || agentHome.isBlank()) {
            return false;
        }
        Path lockPath = Path.of(agentHome, ORCHESTRATOR_LOCK_FILE).toAbsolutePath().normalize();
        if (!Files.isRegularFile(lockPath)) {
            return false;
        }
        synchronized (fileLockMonitor) {
            if (running.get()) {
                return true;
            }
            try (FileChannel ch = FileChannel.open(lockPath, StandardOpenOption.WRITE)) {
                try (FileLock probe = ch.tryLock()) {
                    return probe == null;
                } catch (OverlappingFileLockException e) {
                    return true;
                }
            } catch (IOException e) {
                return false;
            }
        }
    }

    /**
     * Executa um ciclo imediato bloqueando enquanto roda.
     *
     * @return {@code true} se o ciclo executou; {@code false} se já havia outro ciclo em andamento.
     */
    public boolean pollNow() {
        return pollNow(msg -> {});
    }

    /**
     * Executa um ciclo imediato. {@code progress} recebe mensagens de andamento
     * para exibição no console (ex: CLI check) ou no painel web local.
     *
     * @return {@code true} se o ciclo executou; {@code false} se ignorado por concorrência ou shutdown.
     */
    public boolean pollNow(Consumer<String> progress) {
        return pollNowWithOutcome(progress) != PollOutcome.BUSY;
    }

    /**
     * Como {@link #pollNow(Consumer)}, mas distingue ciclo concluído com sucesso de ciclo que executou
     * e falhou — necessário para o painel web e a CLI não reportarem "concluído" após um deploy com erro.
     */
    public PollOutcome pollNowWithOutcome(Consumer<String> progress) {
        if (shuttingDown.get()) {
            log.debug("Shutdown em curso — pollNow ignorado");
            progress.accept("Encerramento em curso — ciclo cancelado.");
            return PollOutcome.BUSY;
        }
        AtomicBoolean succeeded = new AtomicBoolean(false);
        boolean ran = tryRunExclusive(() -> succeeded.set(doPoll(progress)));
        if (!ran) {
            log.info("Ciclo de poll já em execução — solicitação manual ignorada (clientId={})", clientId);
            progress.accept("Já existe um ciclo de verificação/deploy em andamento.");
            return PollOutcome.BUSY;
        }
        return succeeded.get() ? PollOutcome.SUCCESS : PollOutcome.FAILURE;
    }

    void poll() {
        if (!serviceMode.get()) {
            log.debug("Modo serviço inativo — poll ignorado");
            return;
        }
        if (shuttingDown.get()) {
            log.debug("Shutdown em curso — ciclo de poll cancelado");
            return;
        }
        boolean ran = tryRunExclusive(() -> {
            log.debug("Iniciando ciclo de poll — clientId={}", clientId);
            if (!doPoll(msg -> {})) {
                log.warn("Ciclo de poll terminou com falha — clientId={}", clientId);
            }
        });
        if (!ran) {
            log.debug("Ciclo anterior (ou outro processo) ainda em execução, pulando — clientId={}", clientId);
        }
    }

    /**
     * Ciclo completo de verificação do poll: consulta o servidor central, verifica auto-update do agente,
     * provisiona o WildFly se solicitado e baixa o WAR se houver nova versão.
     *
     * @return o artefato baixado, ou vazio se já está na última versão (ou se auto-update foi iniciado)
     */
    public Optional<Artifact> update(Consumer<String> progress) {
        return checkForUpdate(progress).artifact();
    }

    /**
     * @param restartRuntime o WildFly estava rodando e foi parado pelo provisionamento (JDK ou
     *                       WildFly) — precisa ser reiniciado se nenhum deploy o fizer
     */
    private record UpdateOutcome(boolean succeeded, Optional<Artifact> artifact, boolean restartRuntime) {
        UpdateOutcome(boolean succeeded, Optional<Artifact> artifact) { this(succeeded, artifact, false); }
        static UpdateOutcome failed() { return new UpdateOutcome(false, Optional.empty()); }
    }

    private UpdateOutcome checkForUpdate(Consumer<String> progress) {
        try {
            progress.accept("Verificando versão disponível no servidor central...");
            DesiredState desired = centralClient.fetchDesiredState(clientId);

            if (selfUpdater != null && selfUpdater.checkAndApply(desired, progress)) {
                progress.accept("Auto-update do agente iniciado — encerrando ciclo atual.");
                return new UpdateOutcome(true, Optional.empty());
            }

            ProvisioningOutcome prov = provisionRuntime(desired, progress);

            WarDownloadOutcome war = checkAndDownloadWar(desired, true, progress);
            return new UpdateOutcome(war.succeeded() && !prov.failed(), war.artifact(), prov.restartRuntime());
        } catch (Exception e) {
            log.error("Erro ao verificar atualização", e);
            progress.accept("ERRO: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            return UpdateOutcome.failed();
        }
    }

    private record ProvisioningOutcome(boolean failed, boolean restartRuntime) {}

    /**
     * Provisiona o JDK e, em seguida, o WildFly. O JDK é pré-requisito: se falhar, o WildFly
     * não é provisionado neste ciclo. Quando o JAVA_HOME muda com o WildFly rodando, ele é
     * parado aqui — o novo JDK só vale após restart, feito pelo deploy ou ao fim do ciclo.
     */
    private ProvisioningOutcome provisionRuntime(DesiredState desired, Consumer<String> progress) {
        boolean manageJdk = jdkProvisioner != null && jdkProvisioner.isManaged(desired.jdkVersion());
        boolean manageWildfly = desired.wildflyVersion() != null;
        if (!manageJdk && !manageWildfly) return new ProvisioningOutcome(false, false);

        boolean wasRunning = driver.detectState() == RuntimeState.RUNNING;
        boolean failed = false;
        boolean jdkChanged = false;
        boolean wildflyChanged = false;

        if (manageJdk) {
            try {
                jdkChanged = jdkProvisioner.ensureVersion(desired.jdkVersion(), progress);
            } catch (WildflyProvisioner.ProvisioningException e) {
                log.error("Falha ao provisionar JDK {}: {}", desired.jdkVersion(), e.getMessage());
                progress.accept("ERRO no provisionamento do JDK " + desired.jdkVersion() + ": " + e.getMessage());
                failed = true;
            }
        }

        if (manageWildfly) {
            if (failed) {
                progress.accept("Provisionamento do WildFly " + desired.wildflyVersion()
                        + " adiado: o JDK é pré-requisito e falhou.");
            } else {
                try {
                    wildflyChanged = wildflyProvisioner.ensureVersion(desired.wildflyVersion(), progress);
                } catch (WildflyProvisioner.ProvisioningException e) {
                    log.error("Falha ao provisionar WildFly {}: {}", desired.wildflyVersion(), e.getMessage());
                    progress.accept("ERRO no provisionamento do WildFly " + desired.wildflyVersion()
                            + ": " + e.getMessage());
                    failed = true;
                }
            }
        }

        if (jdkChanged && wasRunning && !wildflyChanged) {
            // O reprovisionamento do WildFly já para o runtime; aqui só o JDK mudou.
            progress.accept("JDK alterado — parando WildFly para reiniciar com o novo JAVA_HOME...");
            if (!driver.stop()) {
                log.warn("WildFly não parou após troca de JDK — continua no JDK anterior até o próximo restart");
                progress.accept("AVISO: WildFly não parou; o novo JDK vale a partir do próximo restart.");
                return new ProvisioningOutcome(failed, false);
            }
        }
        return new ProvisioningOutcome(failed, wasRunning && (jdkChanged || wildflyChanged));
    }

    /**
     * Consulta o servidor central e pré-baixa apenas o artefato WAR para {@code download.temp-dir}
     * quando houver nova versão, sem disparar auto-update do agente nem provisionamento do WildFly.
     * Usado pelo subcomando CLI {@code wonderagent download}.
     *
     * @return {@code true} se o artefato foi baixado ou já estava atualizado; {@code false} em caso de falha
     */
    public boolean downloadArtifactOnly(Consumer<String> progress) {
        try {
            progress.accept("Verificando versão disponível no servidor central...");
            DesiredState desired = centralClient.fetchDesiredState(clientId);
            return checkAndDownloadWar(desired, false, progress).succeeded();
        } catch (Exception e) {
            log.error("Erro ao baixar atualização do artefato", e);
            progress.accept("ERRO: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            return false;
        }
    }

    private record WarDownloadOutcome(boolean succeeded, Optional<Artifact> artifact) {}

    private WarDownloadOutcome checkAndDownloadWar(DesiredState desired, boolean reportToCentral,
                                                   Consumer<String> progress) {
        String installedVersion = driver.getInstalledVersion();
        log.trace("update: desiredVersion={} installedVersion={} warUrl={}",
                desired.version(), installedVersion, desired.warUrl());

        if (desired.version().equals(installedVersion)) {
            String zsyncUrl = desired.warUrl().replaceAll("\\.war$", ".zsync");
            log.trace("Versões iguais — verificando checksum via .zsync: {}", zsyncUrl);

            Optional<String> remoteChecksum = zsyncChecksumReader.readSha1(zsyncUrl);
            Optional<String> localChecksum  = driver.getInstalledChecksum()
                    .or(() -> artifactDownloader.readCachedSha1(desired.warUrl()));
            log.trace("Checksum remoto: {} | Checksum local (deploy+cache): {}",
                    remoteChecksum.orElse("ausente"), localChecksum.orElse("ausente"));

            boolean checksumMatch = remoteChecksum.isPresent() && localChecksum.isPresent()
                    && remoteChecksum.get().equals(localChecksum.get());
            boolean remoteUnavailable = remoteChecksum.isEmpty();

            if (checksumMatch) {
                log.debug("Versão {} e checksum SHA-1 conferem — sem atualização necessária", installedVersion);
                progress.accept("Já está na última versão: " + installedVersion);
                if (reportToCentral) reportStatus(desired.version(), null);
                return new WarDownloadOutcome(true, Optional.empty());
            }

            if (remoteUnavailable) {
                log.debug("Checksum remoto indisponível — confiando apenas na versão {}", installedVersion);
                progress.accept("Já está na última versão: " + installedVersion);
                if (reportToCentral) reportStatus(desired.version(), null);
                return new WarDownloadOutcome(true, Optional.empty());
            }

            // checksum remoto disponível mas local ausente (deploy manual ou versão anterior do agente)
            // ou checksums divergem — força re-download
            if (localChecksum.isEmpty()) {
                log.warn("Checksum local ausente para versão {} — forçando re-download para garantir integridade",
                        installedVersion);
                progress.accept("Checksum local ausente para versão " + installedVersion + " — forçando re-download");
            } else {
                log.warn("Versão {} instalada mas checksum diverge (remote={} local={}) — forçando re-deploy",
                        installedVersion, remoteChecksum.get(), localChecksum.get());
                progress.accept("Checksum diverge para versão " + installedVersion + " — forçando re-download");
            }
        }

        log.info("Atualização disponível: {} → {}", installedVersion, desired.version());
        if (installedVersion == null) {
            progress.accept("Nova versão disponível: " + desired.version() + " (nenhuma versão instalada)");
        } else {
            progress.accept("Nova versão disponível: " + installedVersion + " → " + desired.version());
        }
        progress.accept("Iniciando download...");

        try {
            Artifact artifact = artifactDownloader.download(toArtifact(desired), progress,
                    driver.getInstalledArtifactPath());
            progress.accept("Download concluído.");
            return new WarDownloadOutcome(true, Optional.of(artifact));
        } catch (ArtifactDownloader.DownloadException e) {
            log.error("Falha no download do artefato: {}", e.getMessage(), e);
            progress.accept("ERRO no download: " + e.getMessage());
            if (reportToCentral) reportStatus(installedVersion, null);
            return new WarDownloadOutcome(false, Optional.empty());
        }
    }

    /**
     * Executa o deploy de um artefato já baixado.
     *
     * @return {@code true} se o deploy terminou com sucesso
     */
    public boolean deployArtifact(Artifact artifact, Consumer<String> progress) {
        try {
            progress.accept("Aplicando deploy...");
            DeployResult result = deployPipeline.execute(artifact);
            String finalVersion = driver.getInstalledVersion();
            if (result.success()) {
                progress.accept("Nova versão instalada com sucesso: " + finalVersion);
            } else {
                String reason = result.failureReason() != null ? ": " + result.failureReason() : "";
                progress.accept("FALHA no deploy da versão " + artifact.version() + reason);
            }
            reportStatus(finalVersion, result);
            return result.success();
        } catch (Exception e) {
            log.error("Erro inesperado ao fazer deploy da versão {}", artifact.version(), e);
            progress.accept("ERRO: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            return false;
        }
    }

    /** @return {@code true} se o ciclo terminou sem falha */
    private boolean doPoll(Consumer<String> progress) {
        UpdateOutcome outcome = checkForUpdate(progress);
        if (outcome.succeeded() && outcome.artifact().isPresent()) {
            // O DeployPipeline reinicia o runtime — cobre também o restart pós-provisionamento
            return deployArtifact(outcome.artifact().get(), progress);
        }
        if (outcome.restartRuntime() && driver.detectState() != RuntimeState.RUNNING) {
            progress.accept("Reiniciando WildFly após provisionamento...");
            if (!driver.start()) {
                log.error("WildFly não voltou a RUNNING após provisionamento");
                progress.accept("ERRO: WildFly não atingiu RUNNING após o provisionamento — veja o agent.log.");
                return false;
            }
            progress.accept("WildFly reiniciado.");
        }
        return outcome.succeeded();
    }

    private void reportStatus(String installedVersion, DeployResult lastResult) {
        RuntimeState state = driver.detectState();
        boolean healthy = driver.healthCheck().healthy();
        String dbVersion = databaseVersionReader.readDbVersion().orElse(null);

        AgentStatusReport report = new AgentStatusReport(
                Instant.now(),
                state,
                installedVersion,
                healthy,
                lastResult != null ? lastResult.deployedAt() : null,
                lastResult != null ? (lastResult.success() ? "SUCCESS" : "FAILURE") : null,
                agentVersion,
                dbVersion,
                jdkProvisioner != null ? jdkProvisioner.installedVersion().orElse(null) : null
        );

        try {
            centralClient.reportStatus(clientId, report);
        } catch (Exception e) {
            log.warn("Falha ao reportar status ao servidor central: {}", e.getMessage());
        }

        if (lastResult != null && !lastResult.success()) {
            try {
                centralClient.reportDeployResult(clientId, lastResult);
            } catch (Exception e) {
                log.warn("Falha ao reportar resultado de deploy ao servidor central: {}", e.getMessage());
            }
        }
    }

    private Artifact toArtifact(DesiredState desired) {
        return new Artifact(
                desired.artifactId(),
                desired.version(),
                desired.warUrl(),
                null  // localFile será preenchido por ArtifactDownloader
        );
    }

    private long parsePollIntervalSeconds() {
        try {
            return Duration.parse(pollInterval).getSeconds();
        } catch (Exception e) {
            log.warn("Formato inválido para agent.poll-interval '{}', usando 300s", pollInterval);
            return 300L;
        }
    }
}
