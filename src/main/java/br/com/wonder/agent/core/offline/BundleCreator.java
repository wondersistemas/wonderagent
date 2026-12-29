package br.com.wonder.agent.core.offline;

import br.com.wonder.agent.core.download.ArtifactDownloader;
import br.com.wonder.agent.core.provision.JdkProvisioner;
import br.com.wonder.agent.core.provision.ReposiliteMetadataClient;
import br.com.wonder.agent.core.provision.WildflyProvisioner;
import br.com.wonder.agent.model.bundle.BundleManifest;
import br.com.wonder.agent.model.config.AdditionalArtifact;
import br.com.wonder.agent.model.deploy.Artifact;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Monta um pacote offline em uma máquina com acesso ao Reposilite ({@code wonderagent bundle create}).
 * Baixa WAR, WildFly e JDK pelos mesmos caminhos do modo online (zsync / .sha1) e grava
 * {@code wonder-bundle-*.zip} com {@code manifest.json} (SHA-256 de cada arquivo).
 */
@Slf4j
@ApplicationScoped
public class BundleCreator {

    /** Grupo Maven do WAR no Reposilite. */
    static final String WAR_GROUP_PATH = "br/com/wonder";

    /** Health check das aplicações adicionais conhecidas — mesmo catálogo de AdditionalApp no wonder-central. */
    static final Map<String, String> KNOWN_HEALTH_PATHS = Map.of(
            "probuswebr2", "/probuswebr2/sessions/login",
            "WMobileServer", "/WMobileServer/status");

    @Inject ArtifactDownloader artifactDownloader;
    @Inject WildflyProvisioner wildflyProvisioner;
    @Inject JdkProvisioner jdkProvisioner;
    @Inject ReposiliteMetadataClient metadataClient;

    @ConfigProperty(name = "download.repository.url")
    String repositoryUrl;

    @ConfigProperty(name = "download.repository.username")
    String username;

    @ConfigProperty(name = "download.repository.password")
    Optional<String> password;

    @ConfigProperty(name = "wildfly.provisioning.repo-path", defaultValue = "wnfe-releases")
    String repoPath;

    public record CreateRequest(
            String artifactId,
            String warVersion,      // explícita; ou
            String dbVersion,       // resolve o último patch 2.<dbVersion>.x
            String wildflyVersion,
            String jdkVersion,
            String jdkPlatform,     // windows-x64 (padrão) / linux-x64
            String clientId,
            String installationName,
            Path output,
            List<String> extras) {  // "<artifactId>[:<versão>]"; sem versão, o último build do mesmo banco do WAR
        public CreateRequest(String artifactId, String warVersion, String dbVersion, String wildflyVersion,
                             String jdkVersion, String jdkPlatform, String clientId, String installationName,
                             Path output) {
            this(artifactId, warVersion, dbVersion, wildflyVersion, jdkVersion, jdkPlatform, clientId,
                    installationName, output, List.of());
        }
    }

    public Path create(CreateRequest req, Consumer<String> progress) throws Exception {
        String artifactId = req.artifactId() != null && !req.artifactId().isBlank() ? req.artifactId() : "wnfe-war";
        String warVersion = req.warVersion();
        if ((warVersion == null || warVersion.isBlank()) && req.dbVersion() != null && !req.dbVersion().isBlank()) {
            progress.accept("Resolvendo último patch do WAR para dbVersion " + req.dbVersion() + "...");
            warVersion = metadataClient.resolveLatestWithPrefix(repositoryUrl, repoPath, WAR_GROUP_PATH, artifactId,
                    "2." + req.dbVersion().strip(), username, password.orElse(""));
            progress.accept("  WAR: " + warVersion);
        }
        String platform = req.jdkPlatform() != null && !req.jdkPlatform().isBlank() ? req.jdkPlatform() : "windows-x64";

        List<AdditionalArtifact> extras = resolveExtras(req, warVersion, progress);

        if (blank(warVersion) && blank(req.wildflyVersion()) && blank(req.jdkVersion()) && extras.isEmpty()) {
            throw new IllegalArgumentException(
                    "Informe ao menos --war-version/--db-version, --wildfly-version, --jdk-version ou --extra");
        }

        List<Part> parts = new ArrayList<>();
        if (!blank(warVersion)) {
            String warUrl = warUrl(artifactId, warVersion);
            progress.accept("Baixando WAR " + warVersion + "...");
            Artifact a = artifactDownloader.download(new Artifact(artifactId, warVersion, warUrl, null), progress, Optional.empty());
            parts.add(new Part(BundleManifest.TYPE_WAR, "war/" + artifactId + "-" + warVersion + ".war", a.localFile()));
        }
        for (AdditionalArtifact extra : extras) {
            progress.accept("Baixando " + extra.artifactId() + " " + extra.version() + "...");
            Artifact a = artifactDownloader.downloadExtra(extra, progress, Optional.empty());
            parts.add(new Part(BundleManifest.TYPE_EXTRA_WAR, BundleManifest.extraEntryName(extra), a.localFile()));
        }
        if (!blank(req.wildflyVersion())) {
            progress.accept("Baixando WildFly " + req.wildflyVersion() + "...");
            Path zip = wildflyProvisioner.downloadOnly(req.wildflyVersion(), progress);
            parts.add(new Part(BundleManifest.TYPE_WILDFLY, "wildfly/" + WildflyProvisioner.cacheFileName(req.wildflyVersion()), zip));
        }
        if (!blank(req.jdkVersion())) {
            progress.accept("Baixando JDK " + req.jdkVersion() + " (" + platform + ")...");
            Path archive = jdkProvisioner.downloadForPlatform(req.jdkVersion(), platform, progress);
            parts.add(new Part(BundleManifest.TYPE_JDK, "jdk/" + jdkProvisioner.cacheFileName(req.jdkVersion(), platform), archive));
        }

        Path out = req.output() != null ? req.output() : Path.of(defaultFileName(req.installationName(), warVersion));
        final String resolvedWar = warVersion;
        // Sem a URL: o WAR vai no pacote e o endereço interno do Reposilite não interessa ao destino
        List<AdditionalArtifact> manifestExtras = extras.isEmpty() ? null : extras.stream()
                .map(e -> new AdditionalArtifact(e.artifactId(), e.version(), null, e.healthPath())).toList();
        writeBundle(out, parts, files -> new BundleManifest(
                BundleManifest.formatFor(extras), Instant.now(), "wonderagent bundle create",
                blankToNull(req.clientId()), blankToNull(req.installationName()),
                artifactId, blankToNull(resolvedWar), blankToNull(req.wildflyVersion()), blankToNull(req.jdkVersion()),
                blank(req.jdkVersion()) ? null : platform, null, files, manifestExtras), progress);
        return out;
    }

    private String warUrl(String artifactId, String version) {
        return repositoryUrl.stripTrailing().replaceAll("/+$", "") + "/" + repoPath + "/" + WAR_GROUP_PATH
                + "/" + artifactId + "/" + version + "/" + artifactId + "-" + version + ".war";
    }

    private List<AdditionalArtifact> resolveExtras(CreateRequest req, String warVersion, Consumer<String> progress)
            throws Exception {
        if (req.extras() == null) return List.of();
        List<AdditionalArtifact> result = new ArrayList<>();
        for (String spec : req.extras()) {
            String[] parts = spec.strip().split(":", 2);
            String id = parts[0];
            String version = parts.length > 1 ? parts[1] : null;
            if (!AdditionalArtifact.isSafeId(id)) throw new IllegalArgumentException("--extra inválido: " + spec);
            if (result.stream().anyMatch(e -> e.artifactId().equalsIgnoreCase(id))) {
                throw new IllegalArgumentException("--extra repetido: " + id);
            }
            if (blank(version)) {
                String db = extraDbVersion(req.dbVersion(), warVersion);
                if (db == null) {
                    throw new IllegalArgumentException("Informe a versão em --extra " + id
                            + ":<versão> ou use --db-version/--war-version");
                }
                version = metadataClient.resolveLatestWithPrefix(repositoryUrl, repoPath, WAR_GROUP_PATH, id,
                        "2." + db, username, password.orElse(""));
                progress.accept("  " + id + ": " + version);
            }
            AdditionalArtifact extra = new AdditionalArtifact(id, version, warUrl(id, version), KNOWN_HEALTH_PATHS.get(id));
            if (extra.validationError() != null) throw new IllegalArgumentException(extra.validationError());
            result.add(extra);
        }
        return List.copyOf(result);
    }

    /** Versão do banco das adicionais: a informada ou o segundo segmento da versão do WAR (2.<db>.<patch>). */
    static String extraDbVersion(String dbVersion, String warVersion) {
        if (!blank(dbVersion)) return dbVersion.strip();
        if (blank(warVersion)) return null;
        String[] seg = warVersion.split("[.]");
        return seg.length >= 3 && "2".equals(seg[0]) ? seg[1] : null;
    }

    record Part(String type, String entryName, Path source) {}

    /**
     * Grava o ZIP: arquivos primeiro (calculando SHA-256 no caminho), manifesto por último.
     * O importador lê pelo diretório central do ZIP, então a ordem não importa.
     */
    static void writeBundle(Path out, List<Part> parts,
                            java.util.function.Function<List<BundleManifest.BundleFile>, BundleManifest> manifestFactory,
                            Consumer<String> progress) throws IOException {
        Path abs = out.toAbsolutePath().normalize();
        if (abs.getParent() != null) Files.createDirectories(abs.getParent());
        Path tmp = abs.resolveSibling(abs.getFileName() + ".part");
        List<BundleManifest.BundleFile> files = new ArrayList<>();
        try (OutputStream fos = Files.newOutputStream(tmp); ZipOutputStream zos = new ZipOutputStream(fos)) {
            // Artefatos já são compactados (WAR/ZIP/tar.gz): STORED-like via nível 0 poupa CPU
            zos.setLevel(0);
            for (Part p : parts) {
                progress.accept("  Empacotando " + p.entryName());
                zos.putNextEntry(new ZipEntry(p.entryName()));
                MessageDigest sha256 = sha256();
                long size = 0;
                try (InputStream in = Files.newInputStream(p.source())) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        sha256.update(buf, 0, n);
                        zos.write(buf, 0, n);
                        size += n;
                    }
                }
                zos.closeEntry();
                files.add(new BundleManifest.BundleFile(p.entryName(), p.type(),
                        HexFormat.of().formatHex(sha256.digest()), size));
            }
            zos.setLevel(java.util.zip.Deflater.DEFAULT_COMPRESSION);
            zos.putNextEntry(new ZipEntry(BundleManifest.MANIFEST_ENTRY));
            zos.write(OfflineStore.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifestFactory.apply(files)));
            zos.closeEntry();
        } catch (IOException e) {
            Files.deleteIfExists(tmp);
            throw e;
        }
        Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING);
        progress.accept("Pacote gerado: " + abs + " (" + Files.size(abs) / (1024 * 1024) + " MB)");
    }

    static String defaultFileName(String installationName, String warVersion) {
        String name = installationName != null && !installationName.isBlank()
                ? installationName.strip().replaceAll("[^A-Za-z0-9._-]+", "-") : "generico";
        return "wonder-bundle-" + name + (warVersion != null ? "-" + warVersion : "") + "-" + LocalDate.now() + ".zip";
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String blankToNull(String s) {
        return blank(s) ? null : s.strip();
    }
}
