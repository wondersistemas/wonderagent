package br.com.wonder.agent.core.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WinSwServiceAccountTest {

    @TempDir Path tempDir;

    @Test
    void parse_interpretaLocalSystemDominioELocal() {
        assertThat(ServiceAccount.parse(null, null)).isEmpty();
        assertThat(ServiceAccount.parse("  ", null)).isEmpty();
        assertThat(ServiceAccount.parse("LocalSystem", "x")).contains(ServiceAccount.LOCAL_SYSTEM);
        assertThat(ServiceAccount.parse("NT AUTHORITY\\SYSTEM", null)).contains(ServiceAccount.LOCAL_SYSTEM);

        ServiceAccount dom = ServiceAccount.parse("EMPRESA\\joao", "s3cr3t").orElseThrow();
        assertThat(dom.domain()).isEqualTo("EMPRESA");
        assertThat(dom.user()).isEqualTo("joao");
        assertThat(dom.hasPassword()).isTrue();
        assertThat(dom.toString()).doesNotContain("s3cr3t");

        ServiceAccount local = ServiceAccount.parse("maria", "").orElseThrow();
        assertThat(local.qualifiedName()).isEqualTo(".\\maria");
        assertThat(local.hasPassword()).isFalse();

        assertThatThrownBy(() -> ServiceAccount.parse("joao@empresa.local", "x"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void matchesStartName_normalizaPontoParaNomeDoComputador() {
        ServiceAccount local = ServiceAccount.parse(".\\maria", null).orElseThrow();
        assertThat(local.matchesStartName(".\\Maria", "SRV01")).isTrue();
        assertThat(local.matchesStartName("SRV01\\maria", "SRV01")).isTrue();
        assertThat(local.matchesStartName("OUTRO\\maria", "SRV01")).isFalse();
        assertThat(ServiceAccount.LOCAL_SYSTEM.matchesStartName("LocalSystem", "SRV01")).isTrue();
        assertThat(ServiceAccount.LOCAL_SYSTEM.matchesStartName(".\\maria", "SRV01")).isFalse();
    }

    @Test
    void installComUsuario_gravaSenhaSoDuranteInstallEDepoisRemove() throws Exception {
        Path winsw = Files.writeString(tempDir.resolve("winsw.exe"), "winsw");
        Path agent = Files.writeString(tempDir.resolve("wonderagent.exe"), "agent");
        Path xml = tempDir.resolve("WonderAgentService.xml");
        AtomicReference<String> xmlAtInstall = new AtomicReference<>();
        List<List<String>> executed = new ArrayList<>();
        List<List<String>> serviceAcl = new ArrayList<>();

        WinSwServiceManager manager = new WinSwServiceManager((cmd, dir) -> {
            if (cmd.get(0).equals("powershell.exe")) { serviceAcl.add(cmd); return 0; }
            executed.add(cmd);
            if (cmd.get(cmd.size() - 1).equals("install")) {
                xmlAtInstall.set(Files.readString(xml));
            }
            return 0;
        });

        ServiceAccount acct = ServiceAccount.parse("EMPRESA\\joao", "p<&>w").orElseThrow();
        manager.installAgentService(agent, tempDir, winsw, false, acct);

        assertThat(xmlAtInstall.get())
                .contains("<serviceaccount>")
                .contains("<domain>EMPRESA</domain>")
                .contains("<user>joao</user>")
                .contains("<password>p&lt;&amp;&gt;w</password>")
                .contains("<allowservicelogon>true</allowservicelogon>");
        String finalXml = Files.readString(xml);
        assertThat(finalXml).contains("<user>joao</user>").doesNotContain("<password>");
        assertThat(executed).extracting(c -> c.get(c.size() - 1)).containsExactly("install");
        assertThat(serviceAcl).hasSize(1);
        assertThat(serviceAcl.get(0).get(serviceAcl.get(0).size() - 1))
                .contains("'EMPRESA\\joao'")
                .contains("sc.exe sdset 'WonderAgent'")
                .contains("(A;;CCLCSWRPWPDTLOCRRC;;;")
                .doesNotContain("p<&>w");
    }

    @Test
    void installComUsuario_removeSenhaDoXmlMesmoQuandoInstallFalha() throws Exception {
        Path winsw = Files.writeString(tempDir.resolve("winsw.exe"), "winsw");
        Path agent = Files.writeString(tempDir.resolve("wonderagent.exe"), "agent");
        WinSwServiceManager manager = new WinSwServiceManager((cmd, dir) -> 1);

        ServiceAccount acct = ServiceAccount.parse(".\\joao", "segredo").orElseThrow();
        assertThatThrownBy(() -> manager.installAgentService(agent, tempDir, winsw, false, acct))
                .isInstanceOf(WinSwServiceManager.ServiceException.class);
        assertThat(Files.readString(tempDir.resolve("WonderAgentService.xml"))).doesNotContain("segredo");
    }

    @Test
    void upgradeSemSenhaComMesmoUsuario_preservaRegistroSemUninstall() throws Exception {
        Path winsw = Files.writeString(tempDir.resolve("winsw.exe"), "winsw");
        Path agent = Files.writeString(tempDir.resolve("wonderagent.exe"), "agent");
        Path wrapper = Files.writeString(tempDir.resolve("WonderAgentService.exe"), "old");
        List<List<String>> executed = new ArrayList<>();
        List<List<String>> serviceAcl = new ArrayList<>();

        WinSwServiceManager manager = new WinSwServiceManager((cmd, dir) -> {
            if (cmd.get(0).equals("powershell.exe")) { serviceAcl.add(cmd); return 0; }
            executed.add(cmd);
            return 0;
        }, (id, dir) -> WinSwServiceManager.ServiceState.STOPPED, id -> Optional.of("EMPRESA\\joao"), 0L);

        manager.installAgentService(agent, tempDir, winsw, true,
                ServiceAccount.parse("EMPRESA\\joao", null).orElseThrow());

        assertThat(executed).containsExactly(List.of(wrapper.toAbsolutePath().toString(), "start"));
        assertThat(serviceAcl).hasSize(1);
        assertThat(Files.readString(tempDir.resolve("WonderAgentService.xml"))).contains("<user>joao</user>");
    }

    @Test
    void upgradeSemContaInformada_comServicoEmUsuario_preservaRegistro() throws Exception {
        Path winsw = Files.writeString(tempDir.resolve("winsw.exe"), "winsw");
        Path agent = Files.writeString(tempDir.resolve("wonderagent.exe"), "agent");
        Files.writeString(tempDir.resolve("WonderAgentService.exe"), "old");
        List<List<String>> executed = new ArrayList<>();
        List<List<String>> serviceAcl = new ArrayList<>();

        WinSwServiceManager manager = new WinSwServiceManager((cmd, dir) -> {
            if (cmd.get(0).equals("powershell.exe")) { serviceAcl.add(cmd); return 0; }
            executed.add(cmd);
            return 0;
        }, (id, dir) -> WinSwServiceManager.ServiceState.RUNNING, id -> Optional.of(".\\joao"), 0L);

        manager.installAgentService(agent, tempDir, winsw, true, null);

        assertThat(executed).isEmpty();
    }

    @Test
    void trocaDeContaSemSenha_falhaComMensagemClara() throws Exception {
        Path winsw = Files.writeString(tempDir.resolve("winsw.exe"), "winsw");
        Path agent = Files.writeString(tempDir.resolve("wonderagent.exe"), "agent");
        Files.writeString(tempDir.resolve("WonderAgentService.exe"), "old");

        WinSwServiceManager manager = new WinSwServiceManager((cmd, dir) -> 0,
                (id, dir) -> WinSwServiceManager.ServiceState.STOPPED, id -> Optional.of("LocalSystem"), 0L);

        assertThatThrownBy(() -> manager.installAgentService(agent, tempDir, winsw, false,
                ServiceAccount.parse(".\\joao", null).orElseThrow()))
                .isInstanceOf(WinSwServiceManager.ServiceException.class)
                .hasMessageContaining("Senha obrigatória");
    }

    @Test
    void wildflyRunning_comNovaConta_reRegistraEReiniciaEmVezDePreservar() throws Exception {
        Path winsw = Files.writeString(tempDir.resolve("winsw.exe"), "winsw");
        Path wrapper = Files.writeString(tempDir.resolve("WildFlyService.exe"), "old");
        List<List<String>> executed = new ArrayList<>();
        List<List<String>> serviceAcl = new ArrayList<>();

        WinSwServiceManager manager = new WinSwServiceManager((cmd, dir) -> {
            if (cmd.get(0).equals("powershell.exe")) { serviceAcl.add(cmd); return 0; }
            executed.add(cmd);
            return 0;
        }, (id, dir) -> WinSwServiceManager.ServiceState.RUNNING, id -> Optional.of("LocalSystem"), 0L);

        manager.installWildflyService(tempDir.resolve("wildfly"), "WildFly", tempDir, winsw, false,
                ServiceAccount.parse("EMPRESA\\joao", "pw").orElseThrow());

        String w = wrapper.toAbsolutePath().toString();
        assertThat(executed).containsExactly(
                List.of(w, "stop"), List.of(w, "uninstall"), List.of(w, "install"), List.of(w, "start"));
        assertThat(Files.readString(tempDir.resolve("WildFlyService.xml")))
                .contains("<user>joao</user>").doesNotContain("<password>");
    }

    @Test
    void wildflyRunning_mesmaContaSemSenha_preservaSemInterrupcao() throws Exception {
        Path winsw = Files.writeString(tempDir.resolve("winsw.exe"), "winsw");
        Files.writeString(tempDir.resolve("WildFlyService.exe"), "old");
        List<List<String>> executed = new ArrayList<>();
        List<List<String>> serviceAcl = new ArrayList<>();

        WinSwServiceManager manager = new WinSwServiceManager((cmd, dir) -> {
            if (cmd.get(0).equals("powershell.exe")) { serviceAcl.add(cmd); return 0; }
            executed.add(cmd);
            return 0;
        }, (id, dir) -> WinSwServiceManager.ServiceState.RUNNING, id -> Optional.of("EMPRESA\\joao"), 0L);

        manager.installWildflyService(tempDir.resolve("wildfly"), "WildFly", tempDir, winsw, false,
                ServiceAccount.parse("EMPRESA\\joao", null).orElseThrow());

        assertThat(executed).isEmpty();
    }

    @Test
    void localSystem_naoAjustaDaclDoServico() throws Exception {
        Path winsw = Files.writeString(tempDir.resolve("winsw.exe"), "winsw");
        Path agent = Files.writeString(tempDir.resolve("wonderagent.exe"), "agent");
        List<List<String>> executed = new ArrayList<>();
        WinSwServiceManager manager = new WinSwServiceManager((cmd, dir) -> {
            executed.add(cmd);
            return 0;
        });

        manager.installAgentService(agent, tempDir, winsw, false, ServiceAccount.LOCAL_SYSTEM);

        assertThat(executed).noneMatch(c -> c.get(0).equals("powershell.exe"));
    }
}
