package br.com.wonder.agent.core.offline;

import br.com.wonder.agent.core.download.ArtifactDownloader;
import br.com.wonder.agent.core.identity.AgentIdentity;
import br.com.wonder.agent.core.provision.JdkProvisioner;
import br.com.wonder.agent.core.provision.WildflyProvisioner;
import br.com.wonder.agent.model.bundle.BundleManifest;
import br.com.wonder.agent.model.config.AdditionalArtifact;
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
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Importa um pacote offline ({@code wonder-bundle-*.zip}): valida o manifesto e o SHA-256 de cada
 * arquivo e copia os artefatos para o cache ({@code download.temp-dir}) com os mesmos nomes que o
 * download online gera — assim {@code WildflyProvisioner.applyFromCache}/{@code JdkProvisioner.applyFromCache}
 * e o deploy funcionam sem mudança. Por fim grava o estado desejado offline.
 *
 * Só as entradas listadas no manifesto são lidas, por nome exato (sem extração genérica: imune a zip-slip).
 */
@Slf4j
@ApplicationScoped
public class BundleImporter {

    private static final Pattern SAFE_VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final Pattern SAFE_FILE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final Set<String> KNOWN_TYPES = Set.of(
            BundleManifest.TYPE_WAR, BundleManifest.TYPE_WILDFLY, BundleManifest.TYPE_JDK,
            BundleManifest.TYPE_EXTRA_WAR);
    private static final int MAX_MANIFEST_BYTES = 1024 * 1024;

    @Inject OfflineStore store;
    @Inject JdkProvisioner jdkProvisioner;
    @Inject AgentIdentity identity;

    @ConfigProperty(name = "download.temp-dir")
    String tempDir;

    public static class BundleException extends Exception {
        public BundleException(String message) { super(message); }
        public BundleException(String message, Throwable cause) { super(message, cause); }
    }

    public OfflineDesiredState importBundle(Path bundle, Consumer<String> progress) throws BundleException {
        if (!Files.isRegularFile(bundle)) {
            throw new BundleException("Pacote não encontrado: " + bundle);
        }
        progress.accept("Importando pacote offline " + bundle.getFileName() + "...");
        try (ZipFile zip = new ZipFile(bundle.toFile())) {
            BundleManifest manifest = readManifest(zip);
            validate(manifest);
            warnIfOtherInstallation(manifest, progress);

            Path cache = Path.of(tempDir);
            Files.createDirectories(cache);
            String warFile = null;
            Map<String, String> extraFiles = new LinkedHashMap<>();

            for (BundleManifest.BundleFile f : manifest.files()) {
                ZipEntry entry = zip.getEntry(f.path());
                if (entry == null || entry.isDirectory()) {
                    throw new BundleException("Arquivo listado no manifesto ausente no pacote: " + f.path());
                }
                AdditionalArtifact extra = BundleManifest.TYPE_EXTRA_WAR.equals(f.type()) ? extraFor(manifest, f) : null;
                String targetName = extra != null ? extra.warFileName() : targetName(manifest, f);
                Path dir = extra != null
                        ? Files.createDirectories(cache.resolve(ArtifactDownloader.EXTRAS_DIR)) : cache;
                Path target = dir.resolve(targetName);
                progress.accept("  " + f.type() + ": " + f.path() + " → " + target);
                String sha1 = copyVerified(zip, entry, f, target);
                if (BundleManifest.TYPE_WAR.equals(f.type()) || BundleManifest.TYPE_JDK.equals(f.type())) {
                    // .sha1 ao lado: cache de checksum do WAR (ArtifactDownloader) e validação do JDK no applyFromCache
                    Files.writeString(target.resolveSibling(targetName + ".sha1"), sha1);
                }
                if (extra != null) extraFiles.put(extra.artifactId(), target.toAbsolutePath().toString());
                if (BundleManifest.TYPE_WAR.equals(f.type())) warFile = target.toAbsolutePath().toString();
            }

            OfflineDesiredState state = new OfflineDesiredState(manifest, Instant.now(),
                    bundle.getFileName().toString(), warFile, extraFiles);
            store.saveDesiredState(state);
            progress.accept("Pacote importado: " + describe(manifest));
            log.info("Pacote offline {} importado: {}", bundle.getFileName(), describe(manifest));
            return state;
        } catch (BundleException e) {
            throw e;
        } catch (IOException e) {
            throw new BundleException("Falha ao ler o pacote " + bundle.getFileName() + ": " + e.getMessage(), e);
        }
    }

    public static String describe(BundleManifest m) {
        StringBuilder sb = new StringBuilder();
        if (m.version() != null) sb.append("WAR ").append(m.version());
        if (m.wildflyVersion() != null) sb.append(sb.isEmpty() ? "" : ", ").append("WildFly ").append(m.wildflyVersion());
        if (m.jdkVersion() != null) sb.append(sb.isEmpty() ? "" : ", ").append("JDK ").append(m.jdkVersion());
        for (AdditionalArtifact e : m.extras()) {
            sb.append(sb.isEmpty() ? "" : ", ").append(e.artifactId()).append(' ').append(e.version());
        }
        return sb.isEmpty() ? "(vazio)" : sb.toString();
    }

    private BundleManifest readManifest(ZipFile zip) throws IOException, BundleException {
        ZipEntry entry = zip.getEntry(BundleManifest.MANIFEST_ENTRY);
        if (entry == null) {
            throw new BundleException("Arquivo não é um pacote do WonderAgent (sem " + BundleManifest.MANIFEST_ENTRY + ")");
        }
        try (InputStream in = zip.getInputStream(entry)) {
            byte[] bytes = in.readNBytes(MAX_MANIFEST_BYTES + 1);
            if (bytes.length > MAX_MANIFEST_BYTES) throw new BundleException("manifest.json grande demais");
            return OfflineStore.MAPPER.readValue(bytes, BundleManifest.class);
        }
    }

    void validate(BundleManifest m) throws BundleException {
        if (m.formatVersion() < 1 || m.formatVersion() > BundleManifest.CURRENT_FORMAT) {
            throw new BundleException("Formato de pacote " + m.formatVersion() + " não suportado por esta versão do agente"
                    + " (suportado: até " + BundleManifest.CURRENT_FORMAT + ") — atualize o WonderAgent");
        }
        if (m.files() == null || m.files().isEmpty()) {
            throw new BundleException("Pacote sem arquivos");
        }
        for (BundleManifest.BundleFile f : m.files()) {
            if (f.type() == null || !KNOWN_TYPES.contains(f.type())) {
                throw new BundleException("Tipo de arquivo desconhecido no pacote: " + f.type());
            }
            if (f.sha256() == null || !f.sha256().matches("[0-9a-fA-F]{64}")) {
                throw new BundleException("SHA-256 ausente ou inválido para " + f.path());
            }
            if (!BundleManifest.TYPE_EXTRA_WAR.equals(f.type())
                    && m.files().stream().filter(o -> f.type().equals(o.type())).count() > 1) {
                throw new BundleException("Mais de um arquivo do tipo " + f.type() + " no pacote");
            }
        }
        validateExtras(m);
        requireVersion(m, BundleManifest.TYPE_WAR, m.version());
        requireVersion(m, BundleManifest.TYPE_WILDFLY, m.wildflyVersion());
        requireVersion(m, BundleManifest.TYPE_JDK, m.jdkVersion());
        if (m.file(BundleManifest.TYPE_WAR).isPresent() && (m.artifactId() == null || m.artifactId().isBlank())) {
            throw new BundleException("Pacote com WAR mas sem artifactId");
        }
        if (m.file(BundleManifest.TYPE_JDK).isPresent()) {
            String mine = jdkProvisioner.platformClassifier();
            if (m.jdkPlatform() != null && !mine.equals(m.jdkPlatform())) {
                throw new BundleException("O JDK do pacote é para " + m.jdkPlatform() + ", mas este servidor é " + mine
                        + " — gere o pacote com --jdk-platform " + mine);
            }
        }
    }

    /** Cada aplicação adicional tem exatamente um arquivo, e vice-versa. */
    private static void validateExtras(BundleManifest m) throws BundleException {
        Set<String> expected = new HashSet<>();
        Set<String> ids = new HashSet<>();
        for (AdditionalArtifact extra : m.extras()) {
            String invalid = extra == null ? "entrada vazia" : extra.validationError();
            if (invalid != null) throw new BundleException("Aplicação adicional inválida no pacote: " + invalid);
            if (!ids.add(extra.artifactId().toLowerCase(Locale.ROOT))) {
                throw new BundleException("Aplicação adicional repetida no pacote: " + extra.artifactId());
            }
            expected.add(BundleManifest.extraEntryName(extra));
        }
        for (BundleManifest.BundleFile f : m.files()) {
            if (BundleManifest.TYPE_EXTRA_WAR.equals(f.type()) && !expected.remove(f.path())) {
                throw new BundleException("Arquivo " + f.path() + " não corresponde a uma aplicação adicional do manifesto");
            }
        }
        if (!expected.isEmpty()) {
            throw new BundleException("Aplicação adicional sem arquivo no pacote: " + String.join(", ", expected));
        }
    }

    private static AdditionalArtifact extraFor(BundleManifest m, BundleManifest.BundleFile f) throws BundleException {
        return m.extras().stream().filter(e -> BundleManifest.extraEntryName(e).equals(f.path())).findFirst()
                .orElseThrow(() -> new BundleException("Aplicação adicional não encontrada no manifesto: " + f.path()));
    }

    private static void requireVersion(BundleManifest m, String type, String version) throws BundleException {
        if (m.file(type).isEmpty()) return;
        if (version == null || !SAFE_VERSION.matcher(version).matches()) {
            throw new BundleException("Versão inválida ou ausente para " + type + ": " + version);
        }
    }

    private String targetName(BundleManifest m, BundleManifest.BundleFile f) throws BundleException {
        return switch (f.type()) {
            case BundleManifest.TYPE_WILDFLY -> WildflyProvisioner.cacheFileName(m.wildflyVersion());
            case BundleManifest.TYPE_JDK -> jdkProvisioner.cacheFileName(m.jdkVersion());
            default -> {
                String name = Path.of(f.path().replace('\\', '/')).getFileName().toString();
                if (!SAFE_FILE.matcher(name).matches() || !name.toLowerCase(Locale.ROOT).endsWith(".war")) {
                    throw new BundleException("Nome de WAR inválido no pacote: " + f.path());
                }
                yield name;
            }
        };
    }

    /** Copia validando tamanho e SHA-256; grava em arquivo temporário e move só se conferir. @return SHA-1 */
    private static String copyVerified(ZipFile zip, ZipEntry entry, BundleManifest.BundleFile f, Path target)
            throws IOException, BundleException {
        Path tmp = target.resolveSibling(target.getFileName() + ".importing");
        MessageDigest sha256;
        MessageDigest sha1;
        try {
            sha256 = MessageDigest.getInstance("SHA-256");
            sha1 = MessageDigest.getInstance("SHA-1");
        } catch (Exception e) {
            throw new IOException(e);
        }
        long total = 0;
        try (InputStream in = zip.getInputStream(entry);
             OutputStream out = Files.newOutputStream(tmp)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                sha256.update(buf, 0, n);
                sha1.update(buf, 0, n);
                out.write(buf, 0, n);
                total += n;
            }
        } catch (IOException e) {
            Files.deleteIfExists(tmp);
            throw e;
        }
        String actual = HexFormat.of().formatHex(sha256.digest());
        if (!actual.equalsIgnoreCase(f.sha256()) || (f.size() > 0 && f.size() != total)) {
            Files.deleteIfExists(tmp);
            throw new BundleException("Arquivo corrompido no pacote: " + f.path()
                    + " (SHA-256 " + actual + " ≠ " + f.sha256() + ") — copie o pacote novamente");
        }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        return HexFormat.of().formatHex(sha1.digest());
    }

    private void warnIfOtherInstallation(BundleManifest m, Consumer<String> progress) {
        if (m.clientId() == null || identity == null || !identity.isEnrolled()) return;
        if (!m.clientId().equals(identity.clientId())) {
            progress.accept("AVISO: pacote gerado para a instalação " + m.clientId()
                    + (m.installationName() != null ? " (" + m.installationName() + ")" : "")
                    + ", mas este agente é " + identity.clientId() + ". Importando mesmo assim.");
        }
    }
}
