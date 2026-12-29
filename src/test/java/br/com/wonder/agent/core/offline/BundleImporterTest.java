package br.com.wonder.agent.core.offline;

import br.com.wonder.agent.model.config.AdditionalArtifact;
import br.com.wonder.agent.core.identity.AgentIdentity;
import br.com.wonder.agent.core.provision.JdkProvisioner;
import br.com.wonder.agent.model.bundle.BundleManifest;
import br.com.wonder.agent.model.util.FileChecksum;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class BundleImporterTest {

    @TempDir Path tmp;
    Path cache;
    Path home;
    BundleImporter importer;
    JdkProvisioner jdk;
    List<String> progress = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        cache = Files.createDirectories(tmp.resolve("downloads"));
        home = Files.createDirectories(tmp.resolve("home"));
        jdk = mock(JdkProvisioner.class);
        when(jdk.platformClassifier()).thenReturn("windows-x64");
        when(jdk.cacheFileName(anyString())).thenAnswer(inv -> "graalvm-community-" + inv.getArgument(0) + "-windows-x64.zip");

        importer = new BundleImporter();
        importer.store = OfflineStore.at(home);
        importer.jdkProvisioner = jdk;
        importer.identity = AgentIdentity.of("abc", "tok");
        importer.tempDir = cache.toString();
    }

    private Path source(String name, String content) throws Exception {
        Path p = tmp.resolve("src-" + name);
        Files.writeString(p, content);
        return p;
    }

    private Path bundleWith(List<BundleCreator.Part> parts, String war, String wf, String jdkV, String platform) throws Exception {
        Path out = tmp.resolve("bundle.zip");
        BundleCreator.writeBundle(out, parts, files -> new BundleManifest(1, Instant.now(), "teste", "abc", "Cliente",
                "wnfe-war", war, wf, jdkV, platform, null, files), m -> {});
        return out;
    }

    @Test
    void roundTrip_copiaParaCacheComNomesCanonicosEGravaEstado() throws Exception {
        Path bundle = bundleWith(List.of(
                new BundleCreator.Part("war", "war/wnfe-war-2.45.1.war", source("w", "conteudo-war")),
                new BundleCreator.Part("wildfly", "wildfly/qualquer-nome.zip", source("wf", "zip-wildfly")),
                new BundleCreator.Part("jdk", "jdk/graalvm.zip", source("jdk", "zip-jdk"))),
                "2.45.1", "1.0.0", "25.0.2", "windows-x64");

        OfflineDesiredState state = importer.importBundle(bundle, progress::add);

        Path war = cache.resolve("wnfe-war-2.45.1.war");
        assertThat(war).hasContent("conteudo-war");
        assertThat(cache.resolve("wnfe-war-2.45.1.war.sha1")).hasContent(FileChecksum.sha1(war));
        assertThat(cache.resolve("wildfly-provisioning-1.0.0-dist.zip")).hasContent("zip-wildfly");
        assertThat(cache.resolve("graalvm-community-25.0.2-windows-x64.zip")).hasContent("zip-jdk");
        assertThat(cache.resolve("graalvm-community-25.0.2-windows-x64.zip.sha1")).exists();
        assertThat(state.warFile()).isEqualTo(war.toAbsolutePath().toString());

        OfflineDesiredState loaded = importer.store.loadDesiredState().orElseThrow();
        assertThat(loaded.manifest().version()).isEqualTo("2.45.1");
        assertThat(loaded.manifest().wildflyVersion()).isEqualTo("1.0.0");
        assertThat(progress).anyMatch(m -> m.contains("WAR 2.45.1, WildFly 1.0.0, JDK 25.0.2"));
    }

    @Test
    void shaDivergente_rejeitaENaoDeixaArquivoNoCache() throws Exception {
        Path out = tmp.resolve("corrompido.zip");
        String manifest = """
                {"formatVersion":1,"artifactId":"wnfe-war","version":"2.0.0",
                 "files":[{"path":"war/wnfe-war-2.0.0.war","type":"war","sha256":"%s","size":3}]}
                """.formatted("0".repeat(64));
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(out))) {
            z.putNextEntry(new ZipEntry("war/wnfe-war-2.0.0.war"));
            z.write("abc".getBytes(StandardCharsets.UTF_8));
            z.putNextEntry(new ZipEntry("manifest.json"));
            z.write(manifest.getBytes(StandardCharsets.UTF_8));
        }
        assertThatThrownBy(() -> importer.importBundle(out, progress::add))
                .isInstanceOf(BundleImporter.BundleException.class).hasMessageContaining("corrompido");
        try (var files = Files.list(cache)) {
            assertThat(files.toList()).isEmpty();
        }
        assertThat(importer.store.loadDesiredState()).isEmpty();
    }

    @Test
    void jdkDeOutraPlataforma_rejeita() throws Exception {
        Path bundle = bundleWith(List.of(new BundleCreator.Part("jdk", "jdk/g.tar.gz", source("j", "x"))),
                null, null, "25.0.2", "linux-x64");
        assertThatThrownBy(() -> importer.importBundle(bundle, progress::add))
                .hasMessageContaining("linux-x64").hasMessageContaining("windows-x64");
    }

    @Test
    void nomeDeWarComCaminho_naoEscapaDoCache() throws Exception {
        Path bundle = bundleWith(List.of(new BundleCreator.Part("war", "../../evil/wnfe.war", source("w", "x"))),
                "2.0.0", null, null, null);
        importer.importBundle(bundle, progress::add);
        assertThat(cache.resolve("wnfe.war")).exists();
        assertThat(tmp.resolve("evil")).doesNotExist();
    }

    @Test
    void versaoInvalida_rejeita() throws Exception {
        Path bundle = bundleWith(List.of(new BundleCreator.Part("wildfly", "wildfly/x.zip", source("wf", "x"))),
                null, "../1.0", null, null);
        assertThatThrownBy(() -> importer.importBundle(bundle, progress::add)).hasMessageContaining("Versão inválida");
    }

    @Test
    void formatoFuturo_pedeAtualizacaoDoAgente() throws Exception {
        Path out = tmp.resolve("futuro.zip");
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(out))) {
            z.putNextEntry(new ZipEntry("manifest.json"));
            z.write("{\"formatVersion\":99,\"files\":[]}".getBytes(StandardCharsets.UTF_8));
        }
        assertThatThrownBy(() -> importer.importBundle(out, progress::add)).hasMessageContaining("atualize o WonderAgent");
    }

    @Test
    void zipSemManifesto_mensagemClara() throws Exception {
        Path out = tmp.resolve("qualquer.zip");
        try (OutputStream o = Files.newOutputStream(out); ZipOutputStream z = new ZipOutputStream(o)) {
            z.putNextEntry(new ZipEntry("x.txt"));
            z.write(1);
        }
        assertThatThrownBy(() -> importer.importBundle(out, progress::add)).hasMessageContaining("não é um pacote");
    }

    @Test
    void pacoteDeOutraInstalacao_avisaMasImporta() throws Exception {
        importer.identity = AgentIdentity.of("outro", "tok");
        Path bundle = bundleWith(List.of(new BundleCreator.Part("war", "war/wnfe-war-2.0.0.war", source("w", "x"))),
                "2.0.0", null, null, null);
        importer.importBundle(bundle, progress::add);
        assertThat(progress).anyMatch(m -> m.startsWith("AVISO") && m.contains("abc"));
    }

    @Test
    void reportExport_incluiStatusEHistorico() throws Exception {
        OfflineStore store = OfflineStore.at(home);
        store.recordDeployResult(br.com.wonder.agent.model.deploy.DeployResult.success("2.0.0",
                java.time.Duration.ofSeconds(5), br.com.wonder.agent.model.state.RuntimeState.STOPPED,
                br.com.wonder.agent.model.state.RuntimeState.RUNNING));
        store.recordStatus(new br.com.wonder.agent.model.config.AgentStatusReport(Instant.now(),
                br.com.wonder.agent.model.state.RuntimeState.RUNNING, "2.0.0", true, null, "SUCCESS", "1.3.0", "45", null));
        OfflineReport report = store.buildReport("abc", "1.3.0");
        assertThat(report.deployResults()).hasSize(1);
        assertThat(report.status().installedVersion()).isEqualTo("2.0.0");
        String json = OfflineStore.MAPPER.writeValueAsString(report);
        assertThat(OfflineStore.MAPPER.readValue(json, OfflineReport.class).clientId()).isEqualTo("abc");
    }

    // ── Aplicações adicionais (formato 2) ────────────────────────────────────

    private Path bundleComExtras(List<AdditionalArtifact> extras, List<BundleCreator.Part> parts) throws Exception {
        Path out = tmp.resolve("bundle-extras.zip");
        BundleCreator.writeBundle(out, parts, files -> new BundleManifest(BundleManifest.formatFor(extras), Instant.now(),
                "teste", "abc", "Cliente", null, null, null, null, null, null, files, extras), m -> {});
        return out;
    }

    @Test
    void extras_vaoParaSubpastaEConstamNoEstado() throws Exception {
        var r2 = new AdditionalArtifact("probuswebr2", "2.828.713", null, "/probuswebr2/sessions/login");
        var mob = new AdditionalArtifact("WMobileServer", "2.828.16.592", null, "/WMobileServer/status");
        Path bundle = bundleComExtras(List.of(r2, mob), List.of(
                new BundleCreator.Part("extra-war", "extra/probuswebr2-2.828.713.war", source("r2", "r2")),
                new BundleCreator.Part("extra-war", "extra/WMobileServer-2.828.16.592.war", source("mob", "mob"))));

        importer.importBundle(bundle, progress::add);

        Path war = cache.resolve("extras/probuswebr2-2.828.713.war");
        assertThat(war).hasContent("r2");
        OfflineDesiredState loaded = importer.store.loadDesiredState().orElseThrow();
        assertThat(loaded.warFile()).isNull();
        assertThat(loaded.manifest().formatVersion()).isEqualTo(2);
        assertThat(loaded.manifest().extras()).containsExactly(r2, mob);
        assertThat(loaded.extraWarFiles()).containsEntry("probuswebr2", war.toAbsolutePath().toString()).hasSize(2);
    }

    @Test
    void extras_inconsistentesOuPerigosos_rejeitaSemTocarNoCache() throws Exception {
        var ok = new AdditionalArtifact("app", "1.0", null, null);
        var evil = new AdditionalArtifact("../app", "1.0", null, null);
        var evilHealth = new AdditionalArtifact("app", "1.0", null, "//evil.test/x");
        var part = new BundleCreator.Part("extra-war", "extra/app-1.0.war", source("a", "a"));
        var other = new BundleCreator.Part("extra-war", "extra/outro-1.0.war", source("o", "o"));

        assertThatThrownBy(() -> importer.importBundle(bundleComExtras(List.of(evil), List.of(part)), m -> {}))
                .hasMessageContaining("artifactId inválido");
        assertThatThrownBy(() -> importer.importBundle(bundleComExtras(List.of(evilHealth), List.of(part)), m -> {}))
                .hasMessageContaining("healthPath inválido");
        assertThatThrownBy(() -> importer.importBundle(bundleComExtras(List.of(ok), List.of(part, other)), m -> {}))
                .hasMessageContaining("não corresponde");
        assertThatThrownBy(() -> importer.importBundle(bundleComExtras(List.of(ok), List.of(
                new BundleCreator.Part("jdk", "jdk/x.zip", source("j", "j")))), m -> {}))
                .hasMessageContaining("sem arquivo");
        try (var files = Files.list(cache)) {
            assertThat(files.toList()).isEmpty();
        }
    }

    @Test
    void doisArquivosDoMesmoTipo_continuaRejeitado() throws Exception {
        Path bundle = bundleWith(List.of(new BundleCreator.Part("war", "war/a-1.war", source("a", "a")),
                new BundleCreator.Part("war", "war/b-1.war", source("b", "b"))), "1", null, null, null);
        assertThatThrownBy(() -> importer.importBundle(bundle, progress::add)).hasMessageContaining("Mais de um arquivo");
    }

    @Test
    void semExtras_mantemFormato1ParaAgentesAntigos() {
        assertThat(BundleManifest.formatFor(null)).isEqualTo(1);
        assertThat(BundleManifest.formatFor(List.of())).isEqualTo(1);
        assertThat(BundleCreator.extraDbVersion(null, "2.828.5")).isEqualTo("828");
        assertThat(BundleCreator.extraDbVersion("827", "2.828.5")).isEqualTo("827");
        assertThat(BundleCreator.extraDbVersion(null, "2.999")).isNull();
    }
}
