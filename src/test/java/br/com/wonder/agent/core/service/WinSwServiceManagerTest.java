package br.com.wonder.agent.core.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WinSwServiceManagerTest {

    @TempDir Path tempDir;

    @Test
    void installAgentService_geraXmlCopiaWrapperEExecutaInstallEStart() throws Exception {
        Path fakeWinsw = tempDir.resolve("winsw.exe");
        Files.writeString(fakeWinsw, "fake-winsw-binary");
        Path fakeAgent = tempDir.resolve("wonderagent.exe");
        Files.writeString(fakeAgent, "fake-agent-binary");

        List<List<String>> executed = new ArrayList<>();
        WinSwServiceManager manager = new WinSwServiceManager((cmd, dir) -> {
            executed.add(cmd);
            return 0;
        });

        manager.installAgentService(fakeAgent, tempDir, fakeWinsw, true);

        Path wrapperExe = tempDir.resolve("WonderAgentService.exe");
        Path wrapperXml = tempDir.resolve("WonderAgentService.xml");
        assertThat(wrapperExe).exists();
        assertThat(wrapperXml).exists();

        String xml = Files.readString(wrapperXml);
        assertThat(xml).contains("<id>WonderAgent</id>");
        assertThat(xml).contains("<executable>" + fakeAgent.toAbsolutePath() + "</executable>");
        assertThat(xml).contains("<stopparentprocessfirst>true</stopparentprocessfirst>");
        assertThat(xml).contains("roll-by-size");
        assertThat(xml).contains("<onfailure action=\"restart\"");

        assertThat(executed).hasSize(2);
        assertThat(executed.get(0)).containsExactly(wrapperExe.toAbsolutePath().toString(), "install");
        assertThat(executed.get(1)).containsExactly(wrapperExe.toAbsolutePath().toString(), "start");
    }

    @Test
    void installAgentService_emUpgradeQuandoWrapperJaExiste_paraDesinstalaEReinstalaIdempotente() throws Exception {
        Path fakeWinsw = tempDir.resolve("winsw.exe");
        Files.writeString(fakeWinsw, "new-winsw-binary");
        Path fakeAgent = tempDir.resolve("wonderagent.exe");
        Files.writeString(fakeAgent, "new-agent-binary");
        Path existingWrapper = tempDir.resolve("WonderAgentService.exe");
        Files.writeString(existingWrapper, "old-winsw-binary");

        List<List<String>> executed = new ArrayList<>();
        WinSwServiceManager manager = new WinSwServiceManager((cmd, dir) -> {
            executed.add(cmd);
            return 0;
        });

        manager.installAgentService(fakeAgent, tempDir, fakeWinsw, true);

        assertThat(executed).hasSize(4);
        assertThat(executed.get(0)).containsExactly(existingWrapper.toAbsolutePath().toString(), "stop");
        assertThat(executed.get(1)).containsExactly(existingWrapper.toAbsolutePath().toString(), "uninstall");
        assertThat(executed.get(2)).containsExactly(existingWrapper.toAbsolutePath().toString(), "install");
        assertThat(executed.get(3)).containsExactly(existingWrapper.toAbsolutePath().toString(), "start");
        assertThat(Files.readString(existingWrapper)).isEqualTo("new-winsw-binary");
    }

    @Test
    void installWildflyService_emUpgradeQuandoWildflyJaEstaRunning_atualizaXmlELauncherSemDerrubarServico() throws Exception {
        Path fakeWinsw = tempDir.resolve("winsw.exe");
        Files.writeString(fakeWinsw, "new-winsw");
        Path wfHome = tempDir.resolve("wildfly-custom");
        Path existingWrapper = tempDir.resolve("WildFlyService.exe");
        Files.writeString(existingWrapper, "running-wrapper");

        List<List<String>> executed = new ArrayList<>();
        WinSwServiceManager manager = new WinSwServiceManager(
                (cmd, dir) -> {
                    executed.add(cmd);
                    return 0;
                },
                (id, dir) -> WinSwServiceManager.ServiceState.RUNNING,
                10L
        );

        manager.installWildflyService(wfHome, "WildFly", tempDir, fakeWinsw, false);

        // Não deve ter executado stop nem uninstall no WildFly em produção
        assertThat(executed).isEmpty();
        assertThat(tempDir.resolve("WildFlyService.xml")).exists();
        assertThat(Files.readString(tempDir.resolve("wildfly-service-launcher.cmd")))
                .contains(wfHome.toAbsolutePath().toString());
    }

    @Test
    void installAgentService_quandoScmRetornaErro1072Temporario_aguardaERetentaAteSuceder() throws Exception {
        Path fakeWinsw = tempDir.resolve("winsw.exe");
        Files.writeString(fakeWinsw, "winsw");
        Path fakeAgent = tempDir.resolve("wonderagent.exe");
        Files.writeString(fakeAgent, "agent");

        java.util.concurrent.atomic.AtomicInteger installCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        WinSwServiceManager manager = new WinSwServiceManager(
                (cmd, dir) -> {
                    if (cmd.contains("install")) {
                        int n = installCalls.incrementAndGet();
                        return n < 3 ? 1072 : 0; // falha 2x com 1072 e sucede na 3ª
                    }
                    return 0;
                },
                (id, dir) -> WinSwServiceManager.ServiceState.NOT_INSTALLED,
                5L
        );

        manager.installAgentService(fakeAgent, tempDir, fakeWinsw, true);
        assertThat(installCalls.get()).isEqualTo(3);
    }

    @Test
    void installWildflyService_geraLauncherCmdEXmlComServiceIdCustomizado() throws Exception {
        Path fakeWinsw = tempDir.resolve("winsw.exe");
        Files.writeString(fakeWinsw, "fake-winsw-binary");
        Path wfHome = tempDir.resolve("wildfly");

        List<List<String>> executed = new ArrayList<>();
        WinSwServiceManager manager = new WinSwServiceManager((cmd, dir) -> {
            executed.add(cmd);
            return 0;
        });

        manager.installWildflyService(wfHome, "WonderWildFly", tempDir, fakeWinsw, false);

        Path launcher = tempDir.resolve("wildfly-service-launcher.cmd");
        Path wrapperXml = tempDir.resolve("WildFlyService.xml");
        assertThat(launcher).exists();
        assertThat(wrapperXml).exists();

        String cmd = Files.readString(launcher);
        assertThat(cmd).contains("setlocal disabledelayedexpansion");
        assertThat(cmd).doesNotContain("enabledelayedexpansion");
        assertThat(cmd).contains("NOPAUSE=true");
        assertThat(cmd).contains(".env");
        assertThat(cmd).contains("standalone.bat");

        String xml = Files.readString(wrapperXml);
        assertThat(xml).contains("<id>WonderWildFly</id>");
        assertThat(xml).contains(launcher.toAbsolutePath().toString());
        assertThat(executed).hasSize(1);
        assertThat(executed.get(0)).endsWith("install");
    }

    @Test
    void uninstallAgentService_quandoWrapperExiste_executaStopEUninstallViaWinSw() throws Exception {
        Path wrapperExe = tempDir.resolve("WonderAgentService.exe");
        Files.writeString(wrapperExe, "fake-winsw");

        List<List<String>> executed = new ArrayList<>();
        WinSwServiceManager manager = new WinSwServiceManager((cmd, dir) -> {
            executed.add(cmd);
            return 0;
        });

        manager.uninstallAgentService(tempDir);

        assertThat(executed).hasSize(2);
        assertThat(executed.get(0)).containsExactly(wrapperExe.toString(), "stop");
        assertThat(executed.get(1)).containsExactly(wrapperExe.toString(), "uninstall");
    }

    @Test
    void uninstallAgentService_quandoWrapperAusente_usaFallbackScExe() throws Exception {
        List<List<String>> executed = new ArrayList<>();
        WinSwServiceManager manager = new WinSwServiceManager((cmd, dir) -> {
            executed.add(cmd);
            return 0;
        });

        manager.uninstallAgentService(tempDir);

        assertThat(executed).hasSize(2);
        assertThat(executed.get(0)).containsExactly("sc", "stop", "WonderAgent");
        assertThat(executed.get(1)).containsExactly("sc", "delete", "WonderAgent");
    }

    @Test
    void installAgentService_quandoWinSwRetornaErro_lancaServiceException() throws Exception {
        Path fakeWinsw = tempDir.resolve("winsw.exe");
        Files.writeString(fakeWinsw, "fake-winsw");
        Path fakeAgent = tempDir.resolve("wonderagent.exe");
        Files.writeString(fakeAgent, "fake-agent");

        WinSwServiceManager manager = new WinSwServiceManager((cmd, dir) -> 5);

        assertThatThrownBy(() -> manager.installAgentService(fakeAgent, tempDir, fakeWinsw, false))
                .isInstanceOf(WinSwServiceManager.ServiceException.class)
                .hasMessageContaining("código 5");
    }

    @Test
    void resolveWinswBinary_encontraWinswNoDiretorioDeTrabalho() throws Exception {
        Path winsw = tempDir.resolve("winsw.exe");
        Files.writeString(winsw, "bin");

        WinSwServiceManager manager = new WinSwServiceManager((cmd, dir) -> 0);
        assertThat(manager.resolveWinswBinary(null, tempDir)).contains(winsw.toAbsolutePath());
    }

    @Test
    void xmlEscape_escapaCaracteresEspeciais() {
        assertThat(WinSwServiceManager.xmlEscape("C:\\A & B\\<test>'\""))
                .isEqualTo("C:\\A &amp; B\\&lt;test&gt;&apos;&quot;");
    }

    @Test
    void parseScQueryOutput_reconheceStopPendingStartPendingRunningStoppedENotInstalled() {
        String ptBrStopPending = """
                NOME_DO_SERVICO: WildFly
                        TIPO               : 10  WIN32_OWN_PROCESS
                        ESTADO             : 3  STOP_PENDING
                                                (STOPPABLE, NOT_PAUSABLE, ACCEPTS_SHUTDOWN)
                """;
        String enStartPending = """
                SERVICE_NAME: WildFly
                        STATE              : 2  START_PENDING
                """;
        String running = "        ESTADO             : 4  RUNNING\r\n";
        String stopped = "        STATE              : 1  STOPPED\r\n";

        assertThat(WinSwServiceManager.parseScQueryOutput(0, ptBrStopPending))
                .isEqualTo(WinSwServiceManager.ServiceState.STOP_PENDING);
        assertThat(WinSwServiceManager.parseScQueryOutput(0, enStartPending))
                .isEqualTo(WinSwServiceManager.ServiceState.START_PENDING);
        assertThat(WinSwServiceManager.parseScQueryOutput(0, running))
                .isEqualTo(WinSwServiceManager.ServiceState.RUNNING);
        assertThat(WinSwServiceManager.parseScQueryOutput(0, stopped))
                .isEqualTo(WinSwServiceManager.ServiceState.STOPPED);
        assertThat(WinSwServiceManager.parseScQueryOutput(1060, "O servico especificado nao existe (1060)"))
                .isEqualTo(WinSwServiceManager.ServiceState.NOT_INSTALLED);
    }

    @Test
    void installAgentService_aguardaServicoSairDeStopPendingAntesDeCopiarWrapper() throws Exception {
        Path fakeWinsw = tempDir.resolve("winsw.exe");
        Files.writeString(fakeWinsw, "new-winsw");
        Path fakeAgent = tempDir.resolve("wonderagent.exe");
        Files.writeString(fakeAgent, "agent");
        Path existingWrapper = tempDir.resolve("WonderAgentService.exe");
        Files.writeString(existingWrapper, "old-winsw");

        java.util.concurrent.atomic.AtomicInteger inspectCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        WinSwServiceManager manager = new WinSwServiceManager(
                (cmd, dir) -> 0,
                (id, dir) -> {
                    int n = inspectCalls.incrementAndGet();
                    if (n <= 2) return WinSwServiceManager.ServiceState.STOP_PENDING;
                    if (n == 3) return WinSwServiceManager.ServiceState.STOPPED;
                    return WinSwServiceManager.ServiceState.NOT_INSTALLED;
                },
                5L
        );

        manager.installAgentService(fakeAgent, tempDir, fakeWinsw, false);

        // Deve ter consultado até sair de STOP_PENDING antes de prosseguir com uninstall/copy
        assertThat(inspectCalls.get()).isGreaterThanOrEqualTo(4);
        assertThat(Files.readString(existingWrapper)).isEqualTo("new-winsw");
    }

    @Test
    void installWildflyService_quandoWildflyEmStartPending_preservaProcessoSemReinstalarParado() throws Exception {
        Path fakeWinsw = tempDir.resolve("winsw.exe");
        Files.writeString(fakeWinsw, "winsw");
        Path wfHome = tempDir.resolve("wildfly");
        Path existingWrapper = tempDir.resolve("WildFlyService.exe");
        Files.writeString(existingWrapper, "active-wrapper");

        List<List<String>> executed = new ArrayList<>();
        WinSwServiceManager manager = new WinSwServiceManager(
                (cmd, dir) -> {
                    executed.add(cmd);
                    return 0;
                },
                (id, dir) -> WinSwServiceManager.ServiceState.START_PENDING,
                5L
        );

        manager.installWildflyService(wfHome, "WildFly", tempDir, fakeWinsw, false);

        assertThat(executed).isEmpty();
        assertThat(tempDir.resolve("WildFlyService.xml")).exists();
    }

    @Test
    void renderWildflyLauncherCmd_carregaDotEnvViaSetEnvironmentVariableSemSetComAspasNoCmd() {
        String cmd = WinSwServiceManager.renderWildflyLauncherCmd(tempDir.resolve("wildfly"));
        assertThat(cmd).contains("[Environment]::SetEnvironmentVariable");
        assertThat(cmd).contains("[char]34");
        assertThat(cmd).contains("exit $LASTEXITCODE");
        assertThat(cmd).doesNotContain("set \"%%A=%%B\"");
    }
}
