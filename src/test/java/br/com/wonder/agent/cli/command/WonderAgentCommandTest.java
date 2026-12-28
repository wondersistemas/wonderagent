package br.com.wonder.agent.cli.command;

import br.com.wonder.agent.core.config.AgentConfigInitializer;
import br.com.wonder.agent.core.poll.AgentOrchestrator;
import br.com.wonder.agent.core.provision.WildflyProvisioner;
import br.com.wonder.agent.core.service.ServiceAccount;
import br.com.wonder.agent.core.service.WinSwServiceManager;
import br.com.wonder.agent.core.update.AgentSelfUpdater;
import br.com.wonder.agent.model.deploy.HealthStatus;
import br.com.wonder.agent.model.driver.RuntimeDriver;
import br.com.wonder.agent.model.state.RuntimeState;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import picocli.CommandLine.ExitCode;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WonderAgentCommandTest {

    @Nested
    class VerifAtualizacaoCommandTest {
        @Mock AgentOrchestrator orchestrator;
        @InjectMocks WonderAgentCommand.VerifAtualizacaoCommand command;

        @Test
        void call_quandoPollNowExecuta_retornaZero() {
            when(orchestrator.pollNowWithOutcome(any())).thenReturn(AgentOrchestrator.PollOutcome.SUCCESS);
            assertThat(command.call()).isEqualTo(ExitCode.OK);
            verify(orchestrator).pollNowWithOutcome(any());
        }

        @Test
        void call_quandoPollNowPuladoPorConcorrencia_retornaExitCodeNaoZero() {
            when(orchestrator.pollNowWithOutcome(any())).thenReturn(AgentOrchestrator.PollOutcome.BUSY);
            assertThat(command.call()).isEqualTo(ExitCode.SOFTWARE);
        }

        @Test
        void call_quandoDeployFalha_retornaExitCodeNaoZero() {
            when(orchestrator.pollNowWithOutcome(any())).thenReturn(AgentOrchestrator.PollOutcome.FAILURE);
            assertThat(command.call()).isEqualTo(ExitCode.SOFTWARE);
        }
    }

    @Nested
    class StatusCommandTest {
        @Mock RuntimeDriver driver;
        @InjectMocks WonderAgentCommand.StatusCommand command;

        @Test
        void run_consultaDriverParaExibirStatus() {
            when(driver.detectState()).thenReturn(RuntimeState.RUNNING);
            when(driver.getInstalledVersion()).thenReturn("1.42.0");
            when(driver.healthCheck()).thenReturn(HealthStatus.ok());

            command.run();

            verify(driver).detectState();
            verify(driver).getInstalledVersion();
            verify(driver).healthCheck();
        }

        @Test
        void run_quandoVersaoDesconhecida_naoLancaExcecao() {
            when(driver.detectState()).thenReturn(RuntimeState.STOPPED);
            when(driver.getInstalledVersion()).thenReturn(null);
            when(driver.healthCheck()).thenReturn(HealthStatus.unhealthy("parado"));

            assertThatCode(() -> command.run()).doesNotThrowAnyException();
        }
    }

    @Nested
    class DetectCommandTest {
        @Mock RuntimeDriver driver;
        @InjectMocks WonderAgentCommand.DetectCommand command;

        @Test
        void run_consultaDriverEImprime() {
            when(driver.detectState()).thenReturn(RuntimeState.STOPPED);
            command.run();
            verify(driver).detectState();
        }
    }

    @Nested
    class InstallCommandTest {
        @Mock WinSwServiceManager serviceManager;
        @Mock AgentConfigInitializer configInitializer;
        @InjectMocks WonderAgentCommand.InstallCommand command;

        @Test
        void call_comContaDeUsuarioEWithWildfly_aplicaContaAosDoisServicosEConcedeAcl() throws Exception {
            Path fakeWinsw = Path.of("/tmp/winsw.exe");
            when(serviceManager.resolveWinswBinary(any(), any())).thenReturn(Optional.of(fakeWinsw));
            command.workDir = System.getProperty("java.io.tmpdir") + "/wa-install-test";
            command.wildflyHome = command.workDir + "/wildfly";
            command.withWildfly = true;
            command.serviceAccount = "EMPRESA\\joao";
            command.servicePassword = "pw";

            assertThat(command.call()).isEqualTo(ExitCode.OK);

            ServiceAccount expected = new ServiceAccount("EMPRESA", "joao", "pw");
            verify(serviceManager).installWildflyService(any(), any(), any(), eq(fakeWinsw), eq(false), eq(expected));
            verify(serviceManager).installAgentService(any(), any(), eq(fakeWinsw), eq(false), eq(expected));
            verify(configInitializer).grantPrincipalsAccess(any(), eq(List.of()),
                    argThat(l -> l.get(0).equals("EMPRESA\\joao")));
        }

        @Test
        void call_comContaDeUsuarioSemWildflyService_aplicaContaAoAgente() throws Exception {
            Path fakeWinsw = Path.of("/tmp/winsw.exe");
            when(serviceManager.resolveWinswBinary(any(), any())).thenReturn(Optional.of(fakeWinsw));
            command.workDir = System.getProperty("java.io.tmpdir") + "/wa-install-test";
            command.serviceAccount = ".\\maria";

            assertThat(command.call()).isEqualTo(ExitCode.OK);

            verify(serviceManager).installAgentService(any(), any(), eq(fakeWinsw), eq(false),
                    eq(new ServiceAccount(".", "maria", null)));
            verify(configInitializer).grantPrincipalsAccess(any(), any(), argThat(l -> l.contains(".\\maria")));
        }

        @Test
        void call_comContaUpn_retornaUsage() {
            command.serviceAccount = "joao@empresa.local";
            assertThat(command.call()).isEqualTo(ExitCode.USAGE);
        }

        @Test
        void call_comWinswAusente_retornaExitCodeNaoZero() {
            when(serviceManager.resolveWinswBinary(any(), any())).thenReturn(Optional.empty());
            assertThat(command.call()).isEqualTo(ExitCode.SOFTWARE);
        }

        @Test
        void call_quandoServiceManagerFalha_retornaExitCodeNaoZero() throws Exception {
            Path fakeWinsw = Path.of("/tmp/winsw.exe");
            when(serviceManager.resolveWinswBinary(any(), any())).thenReturn(Optional.of(fakeWinsw));
            doThrow(new WinSwServiceManager.ServiceException("acesso negado", null))
                    .when(serviceManager).installAgentService(any(), any(), eq(fakeWinsw), eq(false), isNull());

            assertThat(command.call()).isEqualTo(ExitCode.SOFTWARE);
        }

        @Test
        void call_comWinswPresenteEWithWildfly_registraWildflyAntesDeIniciarAgente() throws Exception {
            Path fakeWinsw = Path.of("/tmp/winsw.exe");
            when(serviceManager.resolveWinswBinary(any(), any())).thenReturn(Optional.of(fakeWinsw));
            command.withWildfly = true;
            command.startAfterInstall = true;

            assertThat(command.call()).isEqualTo(ExitCode.OK);

            // O agente inicia o primeiro poll imediatamente: o serviço WildFly precisa já estar registrado
            InOrder order = inOrder(serviceManager);
            order.verify(serviceManager).installWildflyService(any(), eq("WildFly"), any(), eq(fakeWinsw), eq(false), isNull());
            order.verify(serviceManager).installAgentService(any(), any(), eq(fakeWinsw), eq(true), isNull());
        }

        @Test
        void call_quandoRegistroDoWildflyFalha_naoIniciaAgente() throws Exception {
            Path fakeWinsw = Path.of("/tmp/winsw.exe");
            when(serviceManager.resolveWinswBinary(any(), any())).thenReturn(Optional.of(fakeWinsw));
            doThrow(new WinSwServiceManager.ServiceException("1072", null))
                    .when(serviceManager).installWildflyService(any(), any(), any(), any(), eq(false), isNull());
            command.withWildfly = true;
            command.startAfterInstall = true;

            assertThat(command.call()).isEqualTo(ExitCode.SOFTWARE);

            verify(serviceManager, never()).installAgentService(any(), any(), any(), eq(true), any());
        }
    }

    @Nested
    class UninstallCommandTest {
        @Mock WinSwServiceManager serviceManager;
        @InjectMocks WonderAgentCommand.UninstallCommand command;

        @Test
        void call_comErroNoServiceManager_retornaExitCodeNaoZero() throws Exception {
            doThrow(new WinSwServiceManager.ServiceException("erro", null))
                    .when(serviceManager).uninstallAgentService(any());
            assertThat(command.call()).isEqualTo(ExitCode.SOFTWARE);
        }

        @Test
        void call_comWithWildfly_removeAmbosServicosERetornaZero() throws Exception {
            command.withWildfly = true;
            assertThat(command.call()).isEqualTo(ExitCode.OK);
            verify(serviceManager).uninstallAgentService(any());
            verify(serviceManager).uninstallWildflyService(any(), eq("WildFly"));
        }
    }

    @Nested
    class InitCommandTest {
        @Mock AgentConfigInitializer initializer;
        @InjectMocks WonderAgentCommand.InitCommand command;

        @Test
        void call_nonInteractive_delegaAoInitializerERetornaZero(@TempDir Path tempDir) throws Exception {
            command.nonInteractive = true;
            command.targetDir = tempDir.toString();
            command.clientId = "cli-01";
            when(initializer.writeConfiguration(any(), any()))
                    .thenReturn(new AgentConfigInitializer.InitResult(
                            tempDir.resolve("application.yaml"), tempDir.resolve(".env")));

            assertThat(command.call()).isEqualTo(ExitCode.OK);

            verify(initializer).writeConfiguration(any(), any());
        }

        @Test
        void call_quandoGravacaoFalha_retornaExitCodeNaoZero(@TempDir Path tempDir) throws Exception {
            command.nonInteractive = true;
            command.targetDir = tempDir.toString();
            when(initializer.writeConfiguration(any(), any())).thenThrow(new java.io.IOException("disco cheio"));

            assertThat(command.call()).isEqualTo(ExitCode.SOFTWARE);
        }
    }

    @Nested
    class SelfUpdateCommandTest {
        @Mock AgentSelfUpdater selfUpdater;
        @InjectMocks WonderAgentCommand.SelfUpdateCommand command;

        @Test
        void call_delegaAoSelfUpdaterERetornaZero() throws Exception {
            command.url = "https://repo/wonderagent-2.0.exe";
            command.version = "2.0.0";
            when(selfUpdater.applyUpdate(eq("2.0.0"), eq("https://repo/wonderagent-2.0.exe"), isNull(), isNull(), any()))
                    .thenReturn(true);

            assertThat(command.call()).isEqualTo(ExitCode.OK);

            verify(selfUpdater).applyUpdate(eq("2.0.0"), eq("https://repo/wonderagent-2.0.exe"), isNull(), isNull(), any());
        }

        @Test
        void call_quandoSelfUpdateFalha_retornaExitCodeNaoZero() throws Exception {
            command.url = "https://repo/wonderagent-2.0.exe";
            when(selfUpdater.applyUpdate(any(), any(), any(), any(), any()))
                    .thenThrow(new AgentSelfUpdater.SelfUpdateException("hash inválido", null));

            assertThat(command.call()).isEqualTo(ExitCode.SOFTWARE);
        }
    }

    @Nested
    class DownloadServerCommandTest {
        @Mock WildflyProvisioner provisioner;
        @Mock br.com.wonder.agent.core.provision.JdkProvisioner jdkProvisioner;
        @InjectMocks WonderAgentCommand.DownloadServerCommand command;

        @Test
        void call_comVersaoExplicita_delegaAoProvisionerComVersao() throws Exception {
            command.version = "1.0.0-SNAPSHOT";
            assertThat(command.call()).isEqualTo(ExitCode.OK);
            verify(provisioner).downloadOnly(eq("1.0.0-SNAPSHOT"), any());
        }

        @Test
        void call_semVersao_delegaAoProvisionerSemVersao() throws Exception {
            command.version = null;
            assertThat(command.call()).isEqualTo(ExitCode.OK);
            verify(provisioner).downloadOnly(any(java.util.function.Consumer.class));
        }

        @Test
        void call_quandoProvisionerLancaExcecao_retornaExitCodeNaoZero() throws Exception {
            command.version = "1.0.0-SNAPSHOT";
            doThrow(new WildflyProvisioner.ProvisioningException("erro", null))
                    .when(provisioner).downloadOnly(any(String.class), any());
            assertThat(command.call()).isEqualTo(ExitCode.SOFTWARE);
        }
    }

    @Nested
    class ApplyServerCommandTest {
        @Mock WildflyProvisioner provisioner;
        @Mock br.com.wonder.agent.core.provision.JdkProvisioner jdkProvisioner;
        @InjectMocks WonderAgentCommand.ApplyServerCommand command;

        @Test
        void call_comVersaoExplicita_delegaAoProvisioner() throws Exception {
            command.version = "1.0.0-SNAPSHOT";
            assertThat(command.call()).isEqualTo(ExitCode.OK);
            verify(provisioner).applyFromCache(eq("1.0.0-SNAPSHOT"), any());
        }

        @Test
        void call_semVersao_passaNullAoProvisioner() throws Exception {
            command.version = null;
            assertThat(command.call()).isEqualTo(ExitCode.OK);
            verify(provisioner).applyFromCache(isNull(), any());
        }

        @Test
        void call_quandoProvisionerLancaExcecao_retornaExitCodeNaoZero() throws Exception {
            command.version = null;
            doThrow(new WildflyProvisioner.ProvisioningException("sem cache", null))
                    .when(provisioner).applyFromCache(any(), any());
            assertThat(command.call()).isEqualTo(ExitCode.SOFTWARE);
        }
    }

    @Nested
    class ProvisionarCommandTest {
        @Mock WildflyProvisioner provisioner;
        @Mock br.com.wonder.agent.core.provision.JdkProvisioner jdkProvisioner;
        @InjectMocks WonderAgentCommand.ProvisionarCommand command;

        @Test
        void call_comVersaoExplicita_chamaEnsureVersion() throws Exception {
            command.version = "1.0.0-SNAPSHOT";
            assertThat(command.call()).isEqualTo(ExitCode.OK);
            verify(provisioner).ensureVersion(eq("1.0.0-SNAPSHOT"), any());
        }

        @Test
        void call_semVersao_chamaEnsureLatestVersion() throws Exception {
            command.version = null;
            assertThat(command.call()).isEqualTo(ExitCode.OK);
            verify(provisioner).ensureLatestVersion(any());
        }

        @Test
        void call_quandoProvisionerLancaExcecao_retornaExitCodeNaoZero() throws Exception {
            command.version = null;
            doThrow(new WildflyProvisioner.ProvisioningException("falha", null))
                    .when(provisioner).ensureLatestVersion(any());
            assertThat(command.call()).isEqualTo(ExitCode.SOFTWARE);
        }
    }

    @Nested
    class StopWildflyLockTest {
        @Mock RuntimeDriver driver;
        @Mock AgentOrchestrator orchestrator;
        @InjectMocks WonderAgentCommand.StopWildflyCommand command;

        @Test
        void call_quandoLockEntreProcessosOcupado_retornaErroSemPararWildfly() {
            when(orchestrator.tryRunExclusive(any())).thenReturn(false);

            assertThat(command.call()).isEqualTo(ExitCode.SOFTWARE);
            org.mockito.Mockito.verifyNoInteractions(driver);
        }
    }

    @Nested
    class DownloadCommandTest {
        @Mock AgentOrchestrator orchestrator;
        @InjectMocks WonderAgentCommand.DownloadCommand command;

        @Test
        void call_adquireLockExclusivoEDelegaParaDownloadArtifactOnly() {
            when(orchestrator.tryRunExclusive(any())).thenAnswer(inv -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            when(orchestrator.downloadArtifactOnly(any())).thenReturn(true);

            assertThat(command.call()).isEqualTo(ExitCode.OK);
            verify(orchestrator).tryRunExclusive(any());
            verify(orchestrator).downloadArtifactOnly(any());
            verify(orchestrator, never()).update(any());
        }

        @Test
        void call_quandoLockOcupadoOuDownloadFalha_retornaExitCodeNaoZero() {
            when(orchestrator.tryRunExclusive(any())).thenReturn(false);
            assertThat(command.call()).isEqualTo(ExitCode.SOFTWARE);

            when(orchestrator.tryRunExclusive(any())).thenAnswer(inv -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            when(orchestrator.downloadArtifactOnly(any())).thenReturn(false);
            assertThat(command.call()).isEqualTo(ExitCode.SOFTWARE);
        }
    }
}
