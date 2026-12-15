package br.com.wonder.agent.core.provision;

import br.com.wonder.agent.model.util.FileChecksum;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class JdkProvisionerTest {

    static final String REPO_PATH = "wnfe-releases";
    static final String GROUP_PATH = "br/com/wonder/jdk";
    static final String ARTIFACT = "graalvm-community";

    @TempDir Path work;

    HttpServer server;
    final Map<String, byte[]> served = new ConcurrentHashMap<>();
    final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();
    ReposiliteMetadataClient metadataClient;
    JdkProvisioner provisioner;
    Path jdkHome;
    Path wildflyHome;
    Path cacheDir;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            hits.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
            byte[] body = served.get(path);
            if (body == null) {
                ex.sendResponseHeaders(404, -1);
            } else {
                ex.sendResponseHeaders(200, body.length);
                try (OutputStream out = ex.getResponseBody()) { out.write(body); }
            }
            ex.close();
        });
        server.start();

        jdkHome = work.resolve("jdk");
        wildflyHome = work.resolve("wildfly");
        cacheDir = work.resolve("downloads");
        metadataClient = mock(ReposiliteMetadataClient.class);
        provisioner = new JdkProvisioner(metadataClient);
        provisioner.repositoryUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        provisioner.username = "reader";
        provisioner.password = Optional.of("secret");
        provisioner.tempDir = cacheDir.toString();
        provisioner.connectTimeoutSeconds = 5;
        provisioner.readTimeoutSeconds = 5;
        provisioner.wildflyHome = wildflyHome.toString();
        provisioner.jdkHome = jdkHome.toString();
        provisioner.repoPath = REPO_PATH;
        provisioner.groupPath = GROUP_PATH;
        provisioner.artifactId = ARTIFACT;
        provisioner.fixedVersion = Optional.empty();
        provisioner.osName = "Linux";
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    // ── resolução de versão / URLs ──────────────────────────────────────────────

    @Test
    void resolveVersion_fixadaTemPrioridadeSobreDesired() {
        provisioner.fixedVersion = Optional.of(" 25.0.1 ");
        assertThat(provisioner.resolveVersion("25.0.2")).isEqualTo("25.0.1");
        assertThat(provisioner.isManaged(null)).isTrue();
    }

    @Test
    void resolveVersion_semFixadaUsaDesiredENullQuandoAmbosVazios() {
        assertThat(provisioner.resolveVersion("25.0.2")).isEqualTo("25.0.2");
        assertThat(provisioner.resolveVersion("  ")).isNull();
        assertThat(provisioner.isManaged(null)).isFalse();
    }

    @Test
    void buildArchiveUrl_usaClassifierEExtensaoDoSo() {
        String base = provisioner.repositoryUrl.replaceAll("/+$", "");
        assertThat(provisioner.buildArchiveUrl("25.0.2", provisioner.platform())).isEqualTo(base
                + "/wnfe-releases/br/com/wonder/jdk/graalvm-community/25.0.2/graalvm-community-25.0.2-linux-x64.tar.gz");

        provisioner.osName = "Windows Server 2019";
        assertThat(provisioner.buildArchiveUrl("25.0.2", provisioner.platform())).isEqualTo(base
                + "/wnfe-releases/br/com/wonder/jdk/graalvm-community/25.0.2/graalvm-community-25.0.2-windows-x64.zip");
    }

    @Test
    void ensureVersion_semVersaoDefinida_lancaExcecao() {
        assertThatThrownBy(() -> provisioner.ensureVersion(null, msg -> {}))
                .isInstanceOf(WildflyProvisioner.ProvisioningException.class)
                .hasMessageContaining("não definida");
    }

    // ── instalação (Linux: tar.gz + bin/java de mentira) ────────────────────────

    @Nested
    @EnabledOnOs({OS.LINUX, OS.MAC})
    class Instalacao {

        @Test
        void ensureVersion_instalaEApontaJavaHomePreservandoOutrasVariaveis() throws Exception {
            Files.createDirectories(wildflyHome);
            Files.writeString(wildflyHome.resolve(".env"),
                    "# Banco de dados Oracle\nDB_URL=jdbc:oracle:thin:@//db:1521/X\nWILDFLY_MGMT_USER=admin\n");
            publish("25.0.2", 0);

            boolean changed = provisioner.ensureVersion("25.0.2", msg -> {});

            Path installDir = jdkHome.resolve("graalvm-community-25.0.2");
            assertThat(changed).isTrue();
            assertThat(installDir.resolve("bin/java")).isRegularFile();
            assertThat(installDir.resolve("release")).isRegularFile();   // diretório raiz removido
            assertThat(provisioner.installedJavaHome()).contains(installDir);
            assertThat(provisioner.installedVersion()).contains("25.0.2");
            String env = Files.readString(wildflyHome.resolve(".env"));
            assertThat(env)
                    .contains("DB_URL=jdbc:oracle:thin:@//db:1521/X")
                    .contains("WILDFLY_MGMT_USER=admin")
                    .contains(JdkProvisioner.JAVA_HOME_ENV_HEADER + "\nJAVA_HOME=" + installDir.toAbsolutePath());
            assertThat(jdkHome.resolve(".staging-25.0.2")).doesNotExist();
        }

        @Test
        void ensureVersion_jaInstalada_naoBaixaDeNovoERetornaFalse() throws Exception {
            publish("25.0.2", 0);
            provisioner.ensureVersion("25.0.2", msg -> {});
            int downloads = hitsOf(archivePath("25.0.2"));

            boolean changed = provisioner.ensureVersion("25.0.2", msg -> {});

            assertThat(changed).isFalse();
            assertThat(hitsOf(archivePath("25.0.2"))).isEqualTo(downloads);
        }

        @Test
        void ensureVersion_sha1Divergente_rejeitaSemInstalarNemTocarNoEnv() throws Exception {
            publish("25.0.2", 0);
            served.put(archivePath("25.0.2") + ".sha1", "0000000000000000000000000000000000000000".getBytes());

            assertThatThrownBy(() -> provisioner.ensureVersion("25.0.2", msg -> {}))
                    .isInstanceOf(WildflyProvisioner.ProvisioningException.class)
                    .hasMessageContaining("SHA-1");

            assertThat(jdkHome.resolve("graalvm-community-25.0.2")).doesNotExist();
            assertThat(wildflyHome.resolve(".env")).doesNotExist();
            try (var files = Files.list(cacheDir)) {
                assertThat(files.map(p -> p.getFileName().toString())).noneMatch(n -> n.endsWith(".part"));
            }
        }

        @Test
        void ensureVersion_sha1RemotoAusenteENaoInstalado_falha() throws Exception {
            publish("25.0.2", 0);
            served.remove(archivePath("25.0.2") + ".sha1");

            assertThatThrownBy(() -> provisioner.ensureVersion("25.0.2", msg -> {}))
                    .isInstanceOf(WildflyProvisioner.ProvisioningException.class)
                    .hasMessageContaining("SHA-1 do JDK indisponível");
        }

        @Test
        void ensureVersion_repositorioForaDoArEVersaoInstalada_mantemSemErro() throws Exception {
            publish("25.0.2", 0);
            provisioner.ensureVersion("25.0.2", msg -> {});
            served.clear();

            assertThat(provisioner.ensureVersion("25.0.2", msg -> {})).isFalse();
        }

        @Test
        void ensureVersion_javaInvalido_falhaELimpaStaging() throws Exception {
            publish("25.0.2", 3);   // bin/java sai com código 3

            assertThatThrownBy(() -> provisioner.ensureVersion("25.0.2", msg -> {}))
                    .isInstanceOf(WildflyProvisioner.ProvisioningException.class)
                    .hasMessageContaining("java -version falhou");

            assertThat(jdkHome.resolve(".staging-25.0.2")).doesNotExist();
            assertThat(jdkHome.resolve("graalvm-community-25.0.2")).doesNotExist();
        }

        @Test
        void ensureLatestVersion_resolveViaMetadata() throws Exception {
            publish("25.0.2", 0);
            when(metadataClient.resolveLatestVersion(any(), eq(REPO_PATH), eq(GROUP_PATH), eq(ARTIFACT), any(), any()))
                    .thenReturn("25.0.2");

            assertThat(provisioner.ensureLatestVersion(msg -> {})).isTrue();
            assertThat(provisioner.installedVersion()).contains("25.0.2");
        }

        @Test
        void trocaDeVersao_mantemAtualEAnteriorERemoveAsDemais() throws Exception {
            for (String v : List.of("25.0.0", "25.0.1", "25.0.2")) {
                publish(v, 0);
                provisioner.ensureVersion(v, msg -> {});
                Thread.sleep(20); // garante mtimes distintos
            }

            assertThat(jdkHome.resolve("graalvm-community-25.0.2")).isDirectory();
            assertThat(jdkHome.resolve("graalvm-community-25.0.1")).isDirectory();
            assertThat(jdkHome.resolve("graalvm-community-25.0.0")).doesNotExist();
            assertThat(Files.readString(wildflyHome.resolve(".env")))
                    .contains("JAVA_HOME=" + jdkHome.resolve("graalvm-community-25.0.2").toAbsolutePath())
                    .doesNotContain("graalvm-community-25.0.1");
        }

        @Test
        void downloadOnlyEApplyFromCache_instalaSemAcessarRepositorio() throws Exception {
            publish("25.0.2", 0);
            provisioner.downloadOnly("25.0.2", msg -> {});
            served.clear();   // apply-server roda offline
            hits.clear();

            boolean changed = provisioner.applyFromCache(null, msg -> {});

            assertThat(changed).isTrue();
            assertThat(provisioner.installedVersion()).contains("25.0.2");
            assertThat(hits).isEmpty();
        }

        @Test
        void applyFromCache_pacoteCorrompido_falha() throws Exception {
            publish("25.0.2", 0);
            Path archive = provisioner.downloadOnly("25.0.2", msg -> {});
            Files.write(archive, "corrompido".getBytes(), java.nio.file.StandardOpenOption.APPEND);

            assertThatThrownBy(() -> provisioner.applyFromCache("25.0.2", msg -> {}))
                    .isInstanceOf(WildflyProvisioner.ProvisioningException.class)
                    .hasMessageContaining("corrompido");
        }

        @Test
        void applyFromCache_semPacoteEmCache_retornaFalseOuFalhaSeVersaoPedida() throws Exception {
            assertThat(provisioner.applyFromCache(null, msg -> {})).isFalse();
            assertThatThrownBy(() -> provisioner.applyFromCache("25.0.2", msg -> {}))
                    .isInstanceOf(WildflyProvisioner.ProvisioningException.class)
                    .hasMessageContaining("download-server");
        }
    }

    // ── ArchiveExtractor ────────────────────────────────────────────────────────

    @Test
    void extractZip_removeDiretorioRaiz() throws Exception {
        Path zip = work.resolve("jdk.zip");
        try (var zos = new ZipOutputStream(Files.newOutputStream(zip))) {
            zos.putNextEntry(new ZipEntry("graalvm-community-openjdk-25.0.2+10.1/"));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("graalvm-community-openjdk-25.0.2+10.1/bin/java.exe"));
            zos.write("MZ".getBytes());
            zos.closeEntry();
        }
        Path target = work.resolve("out");

        ArchiveExtractor.extractZip(zip, target);

        assertThat(target.resolve("bin/java.exe")).hasContent("MZ");
    }

    @Test
    void extractZip_entradaForaDoAlvo_rejeita() throws Exception {
        Path zip = work.resolve("evil.zip");
        try (var zos = new ZipOutputStream(Files.newOutputStream(zip))) {
            zos.putNextEntry(new ZipEntry("root/../../escape.txt"));
            zos.write("x".getBytes());
            zos.closeEntry();
        }

        assertThatThrownBy(() -> ArchiveExtractor.extractZip(zip, work.resolve("out")))
                .isInstanceOf(WildflyProvisioner.ProvisioningException.class)
                .hasMessageContaining("fora do diretório alvo");
        assertThat(work.getParent().resolve("escape.txt")).doesNotExist();
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    private String archivePath(String version) {
        return "/" + REPO_PATH + "/" + GROUP_PATH + "/" + ARTIFACT + "/" + version
                + "/" + ARTIFACT + "-" + version + "-linux-x64.tar.gz";
    }

    private int hitsOf(String path) {
        AtomicInteger n = hits.get(path);
        return n == null ? 0 : n.get();
    }

    /** Gera um tar.gz no formato da GraalVM (diretório raiz + bin/java) e publica com .sha1. */
    private void publish(String version, int javaExitCode) throws Exception {
        Path src = Files.createTempDirectory(work, "src");
        Path root = src.resolve("graalvm-community-openjdk-" + version + "+10.1");
        Files.createDirectories(root.resolve("bin"));
        Path java = root.resolve("bin/java");
        Files.writeString(java, "#!/bin/sh\necho 'openjdk version \"" + version + "\"' >&2\nexit " + javaExitCode + "\n");
        Files.setPosixFilePermissions(java, PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.writeString(root.resolve("release"), "JAVA_VERSION=\"" + version + "\"\n");

        Path tar = work.resolve("pkg-" + version + "-" + javaExitCode + ".tar.gz");
        run(List.of("tar", "-czf", tar.toString(), "-C", src.toString(), root.getFileName().toString()));
        byte[] bytes = Files.readAllBytes(tar);
        served.put(archivePath(version), bytes);
        served.put(archivePath(version) + ".sha1",
                (FileChecksum.sha1(tar) + "  " + tar.getFileName()).getBytes(StandardCharsets.US_ASCII));
    }

    private static void run(List<String> cmd) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(new ArrayList<>(cmd)).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        if (p.waitFor() != 0) throw new IOException("falhou: " + cmd + " — " + out);
    }
}
