package br.com.wonder.agent.core.provision;

import br.com.wonder.agent.model.util.FileChecksum;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Provisiona o JDK (GraalVM Community) usado pelo WildFly a partir do Reposilite.
 *
 * Coordenadas publicadas por {@code scripts/publish-graalvm.sh}:
 * {@code br.com.wonder.jdk:graalvm-community:<versão>} com classifier {@code windows-x64} (zip)
 * ou {@code linux-x64} (tar.gz). A integridade é validada pelo {@code .sha1} que o
 * {@code mvn deploy} grava ao lado de cada arquivo.
 *
 * Cada versão é instalada em um diretório próprio ({@code {jdk.home}/graalvm-community-<v>}) —
 * nada é sobrescrito no lugar, então a instalação não exige parar o WildFly (no Windows as DLLs
 * do JDK em uso ficam travadas). A troca acontece regravando {@code JAVA_HOME} no
 * {@code {wildfly.home}/.env}, lido por todos os caminhos de start do WildFly; o novo JDK
 * passa a valer no próximo start.
 *
 * Versão: {@code JDK_PROVISIONING_VERSION} (.env) &gt; desired-state ({@code jdkVersion}) &gt;
 * última publicada no Reposilite (somente nos comandos manuais).
 */
@Slf4j
@ApplicationScoped
public class JdkProvisioner {

    static final String DIR_PREFIX = "graalvm-community-";
    static final String CURRENT_MARKER = ".current";
    static final String VERSION_MARKER = ".jdk-version";
    static final String SHA_MARKER = ".jdk-sha1";
    static final String JAVA_HOME_ENV_HEADER = "# JDK provisionado pelo WonderAgent";
    private static final int JAVA_VERSION_TIMEOUT_SECONDS = 30;
    private static final int KEEP_PREVIOUS_VERSIONS = 1;

    @ConfigProperty(name = "download.repository.url")
    String repositoryUrl;

    @ConfigProperty(name = "download.repository.username")
    String username;

    @ConfigProperty(name = "download.repository.password")
    Optional<String> password;

    @ConfigProperty(name = "download.temp-dir")
    String tempDir;

    @ConfigProperty(name = "download.connect-timeout-seconds", defaultValue = "30")
    int connectTimeoutSeconds;

    @ConfigProperty(name = "download.read-timeout-seconds", defaultValue = "120")
    int readTimeoutSeconds;

    @ConfigProperty(name = "driver.wildfly.home")
    String wildflyHome;

    @ConfigProperty(name = "jdk.provisioning.home")
    String jdkHome;

    @ConfigProperty(name = "jdk.provisioning.repo-path", defaultValue = "wnfe-releases")
    String repoPath;

    @ConfigProperty(name = "jdk.provisioning.group-path", defaultValue = "br/com/wonder/jdk")
    String groupPath;

    @ConfigProperty(name = "jdk.provisioning.artifact-id", defaultValue = "graalvm-community")
    String artifactId;

    // Versão fixada via .env — JDK_PROVISIONING_VERSION=25.0.2
    @ConfigProperty(name = "jdk.provisioning.fixed-version", defaultValue = "")
    Optional<String> fixedVersion;

    @Inject
    ReposiliteMetadataClient metadataClient;

    // visível para testes — sobrescreve a detecção de SO
    String osName = System.getProperty("os.name", "");

    JdkProvisioner() {}

    // visível para testes
    JdkProvisioner(ReposiliteMetadataClient metadataClient) {
        this.metadataClient = metadataClient;
    }

    /** Classifier do JDK para este servidor (windows-x64 / linux-x64). */
    public String platformClassifier() {
        return platform().classifier();
    }

    /** Nome do pacote do JDK no cache para este servidor (ex: graalvm-community-25.0.2-windows-x64.zip). */
    public String cacheFileName(String version) {
        return archiveFileName(version, platform());
    }

    /** Nome do pacote do JDK para um classifier arbitrário (pacotes offline gerados para outro SO). */
    public String cacheFileName(String version, String classifier) {
        return archiveFileName(version, platformFor(classifier));
    }

    static Platform platformFor(String classifier) {
        return switch (classifier) {
            case "windows-x64" -> new Platform("windows-x64", "zip");
            case "linux-x64" -> new Platform("linux-x64", "tar.gz");
            default -> throw new IllegalArgumentException("Plataforma de JDK desconhecida: " + classifier
                    + " (use windows-x64 ou linux-x64)");
        };
    }

    /**
     * Baixa o pacote do JDK de qualquer plataforma (validado pelo .sha1 do Reposilite) para o cache,
     * sem instalar — usado por {@code bundle create} para montar pacotes offline para Windows a partir
     * de uma máquina Linux.
     */
    public Path downloadForPlatform(String version, String classifier, Consumer<String> progress)
            throws WildflyProvisioner.ProvisioningException {
        Platform target = platformFor(classifier);
        String url = buildArchiveUrl(version, target);
        String sha1 = readRemoteSha1(url).orElseThrow(() -> new WildflyProvisioner.ProvisioningException(
                "SHA-1 do JDK indisponível no Reposilite (" + url + ".sha1)", null));
        return downloadArchive(version, target, sha1, progress);
    }

    /** Plataforma alvo: classifier e extensão publicados no Reposilite. */
    record Platform(String classifier, String extension) {
        boolean isZip() { return "zip".equals(extension); }
    }

    // ── API pública ─────────────────────────────────────────────────────────────

    /**
     * true se o JDK deve ser gerenciado neste ciclo: há versão fixada no .env ou o
     * servidor central enviou {@code jdkVersion}.
     */
    public boolean isManaged(String desiredVersion) {
        return resolveVersion(desiredVersion) != null;
    }

    /**
     * Garante o JDK na versão desejada (ou fixada) instalado e apontado pelo JAVA_HOME do WildFly.
     *
     * @return true se o JAVA_HOME do WildFly mudou (o WildFly precisa reiniciar para usar o novo JDK)
     */
    public boolean ensureVersion(String desiredVersion, Consumer<String> progress)
            throws WildflyProvisioner.ProvisioningException {
        String version = resolveVersion(desiredVersion);
        if (version == null) {
            throw new WildflyProvisioner.ProvisioningException(
                    "Versão do JDK não definida (desired-state sem jdkVersion e JDK_PROVISIONING_VERSION vazio)", null);
        }
        Platform platform = platform();
        String url = buildArchiveUrl(version, platform);
        Path installDir = installDirFor(version);

        Optional<String> remoteSha1 = readRemoteSha1(url);
        String installedSha1 = readMarker(installDir.resolve(SHA_MARKER));

        boolean installedOk = Files.isDirectory(installDir) && (remoteSha1.isPresent()
                ? remoteSha1.get().equals(installedSha1)
                : installedSha1 != null);   // repositório indisponível: confia no que já está instalado
        if (installedOk) {
            log.debug("JDK {} já instalado em {}", version, installDir);
            markCurrent(installDir);
            return syncWildflyJavaHome(progress);
        }
        if (remoteSha1.isEmpty()) {
            throw new WildflyProvisioner.ProvisioningException(
                    "SHA-1 do JDK indisponível no Reposilite (" + url + ".sha1) — download não pode ser validado", null);
        }

        progress.accept("Provisionando JDK " + version + " (" + platform.classifier() + ")...");
        Path archive = downloadArchive(version, platform, remoteSha1.get(), progress);
        install(archive, version, platform, remoteSha1.get(), progress);
        return syncWildflyJavaHome(progress);
    }

    /** Resolve a versão (fixada ou última publicada no Reposilite) e garante instalada. */
    public boolean ensureLatestVersion(Consumer<String> progress) throws WildflyProvisioner.ProvisioningException {
        return ensureVersion(resolveFixedOrLatest(progress), progress);
    }

    /** Só baixa o pacote do JDK para o cache ({@code download.temp-dir}), sem instalar. */
    public Path downloadOnly(String version, Consumer<String> progress) throws WildflyProvisioner.ProvisioningException {
        String target = version != null ? resolveVersion(version) : resolveFixedOrLatest(progress);
        Platform platform = platform();
        String url = buildArchiveUrl(target, platform);
        String sha1 = readRemoteSha1(url).orElseThrow(() -> new WildflyProvisioner.ProvisioningException(
                "SHA-1 do JDK indisponível no Reposilite (" + url + ".sha1)", null));
        Path archive = downloadArchive(target, platform, sha1, progress);
        // Grava o SHA-1 esperado ao lado do pacote para validar no apply-server (offline)
        try {
            Files.writeString(sha1SidecarOf(archive), sha1);
        } catch (IOException e) {
            throw new WildflyProvisioner.ProvisioningException("Não foi possível gravar " + sha1SidecarOf(archive), e);
        }
        return archive;
    }

    /**
     * Instala o JDK a partir do pacote no cache, sem acessar o Reposilite.
     *
     * @param version versão a aplicar; null usa o pacote mais recente do cache
     * @return true se o JAVA_HOME do WildFly mudou; false se não há JDK em cache ou já estava aplicado
     * @throws WildflyProvisioner.ProvisioningException se {@code version} foi pedida e não está em cache,
     *         ou se o pacote não confere com o SHA-1 gravado no download
     */
    public boolean applyFromCache(String version, Consumer<String> progress)
            throws WildflyProvisioner.ProvisioningException {
        Platform platform = platform();
        Path archive = findCachedArchive(version, platform);
        if (archive == null) {
            if (version != null) {
                throw new WildflyProvisioner.ProvisioningException("Pacote do JDK " + version + " não encontrado em "
                        + tempDir + " — execute download-server primeiro", null);
            }
            log.debug("Nenhum pacote de JDK em cache — apply-server segue sem alterar o JDK");
            return false;
        }
        String target = version != null ? version : versionFromArchiveName(archive.getFileName().toString(), platform);
        String expected = readMarker(sha1SidecarOf(archive));
        String actual = FileChecksum.sha1OrNull(archive);
        if (expected != null && !expected.equals(actual)) {
            throw new WildflyProvisioner.ProvisioningException("Pacote do JDK em cache corrompido ("
                    + archive.getFileName() + ": SHA-1 " + actual + " ≠ " + expected + ")", null);
        }
        Path installDir = installDirFor(target);
        if (actual != null && actual.equals(readMarker(installDir.resolve(SHA_MARKER)))) {
            progress.accept("JDK " + target + " já instalado.");
            markCurrent(installDir);
            return syncWildflyJavaHome(progress);
        }
        progress.accept("Aplicando JDK " + target + " a partir do cache...");
        install(archive, target, platform, actual, progress);
        return syncWildflyJavaHome(progress);
    }

    /**
     * Grava JAVA_HOME no {@code {wildfly.home}/.env} apontando para o JDK provisionado.
     * Não faz nada se nenhum JDK foi provisionado pelo agente.
     *
     * @return true se o .env mudou
     */
    public boolean syncWildflyJavaHome(Consumer<String> progress) throws WildflyProvisioner.ProvisioningException {
        Optional<Path> javaHome = installedJavaHome();
        if (javaHome.isEmpty()) return false;
        Path envFile = Path.of(wildflyHome, ".env");
        var vars = new LinkedHashMap<String, String>();
        vars.put("JAVA_HOME", javaHome.get().toAbsolutePath().toString());
        try {
            boolean changed = WildflyProvisioner.upsertEnvVars(envFile, JAVA_HOME_ENV_HEADER, vars);
            if (changed) {
                progress.accept("  JAVA_HOME do WildFly → " + javaHome.get().toAbsolutePath());
                log.info("JAVA_HOME do WildFly atualizado para {} em {}", javaHome.get().toAbsolutePath(), envFile);
            }
            return changed;
        } catch (IOException e) {
            throw new WildflyProvisioner.ProvisioningException("Falha ao gravar JAVA_HOME em " + envFile, e);
        }
    }

    /** Diretório do JDK provisionado atualmente em uso, se houver. */
    public Optional<Path> installedJavaHome() {
        String current = readMarker(Path.of(jdkHome, CURRENT_MARKER));
        if (current == null || current.isBlank()) return Optional.empty();
        Path dir = Path.of(current);
        return Files.isDirectory(dir) ? Optional.of(dir) : Optional.empty();
    }

    /** Versão do JDK provisionado atualmente em uso, se houver. */
    public Optional<String> installedVersion() {
        return installedJavaHome().map(dir -> readMarker(dir.resolve(VERSION_MARKER)));
    }

    // ── instalação ──────────────────────────────────────────────────────────────

    private void install(Path archive, String version, Platform platform, String sha1, Consumer<String> progress)
            throws WildflyProvisioner.ProvisioningException {
        Path home = Path.of(jdkHome);
        Path installDir = installDirFor(version);
        Path staging = home.resolve(".staging-" + version);
        try {
            Files.createDirectories(home);
            deleteRecursively(staging);
            progress.accept("  Extraindo JDK " + version + "...");
            if (platform.isZip()) {
                ArchiveExtractor.extractZip(archive, staging);
            } else {
                ArchiveExtractor.extractTarGz(archive, staging);
            }
            String javaVersion = validateJava(staging);
            progress.accept("  JDK validado: " + javaVersion);
            Files.writeString(staging.resolve(VERSION_MARKER), version);
            if (sha1 != null) Files.writeString(staging.resolve(SHA_MARKER), sha1);

            if (Files.exists(installDir)) {
                // Mesma versão republicada: tira a antiga do caminho antes de mover a nova.
                // Falha aqui (ex: DLL em uso no Windows) aborta sem tocar no JAVA_HOME atual.
                Path old = home.resolve(".old-" + version + "-" + System.currentTimeMillis());
                Files.move(installDir, old);
                deleteQuietly(old);
            }
            moveDir(staging, installDir);
        } catch (IOException e) {
            deleteQuietly(staging);
            throw new WildflyProvisioner.ProvisioningException(
                    "Falha ao instalar JDK " + version + " em " + installDir + ": " + e.getMessage(), e);
        } catch (WildflyProvisioner.ProvisioningException e) {
            deleteQuietly(staging);
            throw e;
        }
        markCurrent(installDir);
        pruneOldVersions(installDir);
        log.info("JDK {} instalado em {}", version, installDir);
        progress.accept("  JDK " + version + " instalado em " + installDir);
    }

    /** Executa {@code bin/java -version} e retorna a primeira linha da saída. */
    String validateJava(Path jdkDir) throws WildflyProvisioner.ProvisioningException {
        Path javaBin = jdkDir.resolve("bin").resolve(isWindows() ? "java.exe" : "java");
        if (!Files.isRegularFile(javaBin)) {
            throw new WildflyProvisioner.ProvisioningException(
                    "Pacote do JDK inválido: " + jdkDir.relativize(javaBin) + " ausente", null);
        }
        Process p = null;
        try {
            p = new ProcessBuilder(javaBin.toAbsolutePath().toString(), "-version").redirectErrorStream(true).start();
            Process proc = p;
            var output = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try (var in = proc.getInputStream()) {
                    return new String(in.readAllBytes(), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    return "";
                }
            });
            if (!p.waitFor(JAVA_VERSION_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new WildflyProvisioner.ProvisioningException(
                        "java -version não respondeu em " + JAVA_VERSION_TIMEOUT_SECONDS + "s", null);
            }
            String out = output.get(5, TimeUnit.SECONDS).strip();
            if (p.exitValue() != 0) {
                throw new WildflyProvisioner.ProvisioningException(
                        "java -version falhou (código " + p.exitValue() + "): " + out, null);
            }
            return out.lines().findFirst().orElse("(sem saída)");
        } catch (WildflyProvisioner.ProvisioningException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (p != null) p.destroyForcibly();
            throw new WildflyProvisioner.ProvisioningException("Validação do JDK interrompida", e);
        } catch (Exception e) {
            throw new WildflyProvisioner.ProvisioningException("Falha ao executar " + javaBin + " -version", e);
        }
    }

    private void markCurrent(Path installDir) throws WildflyProvisioner.ProvisioningException {
        Path marker = Path.of(jdkHome, CURRENT_MARKER);
        try {
            Files.createDirectories(marker.getParent());
            Files.writeString(marker, installDir.toAbsolutePath().toString());
        } catch (IOException e) {
            throw new WildflyProvisioner.ProvisioningException("Não foi possível escrever " + marker, e);
        }
    }

    /**
     * Mantém o JDK atual e o anterior (rollback manual); remove os demais e restos de
     * instalações interrompidas. Best-effort: um JDK ainda em uso no Windows não pode ser apagado.
     */
    void pruneOldVersions(Path current) {
        Path home = Path.of(jdkHome);
        try (Stream<Path> stream = Files.list(home)) {
            List<Path> dirs = stream.filter(Files::isDirectory).toList();
            dirs.stream()
                    .filter(d -> d.getFileName().toString().startsWith(".old-"))
                    .forEach(JdkProvisioner::deleteQuietly);
            dirs.stream()
                    .filter(d -> d.getFileName().toString().startsWith(DIR_PREFIX))
                    .filter(d -> !d.toAbsolutePath().normalize().equals(current.toAbsolutePath().normalize()))
                    .sorted(Comparator.comparingLong(JdkProvisioner::lastModifiedMillis).reversed())
                    .skip(KEEP_PREVIOUS_VERSIONS)
                    .forEach(d -> {
                        log.info("Removendo JDK antigo {}", d);
                        deleteQuietly(d);
                    });
        } catch (IOException e) {
            log.warn("Não foi possível limpar JDKs antigos em {}: {}", home, e.getMessage());
        }
    }

    // ── download ────────────────────────────────────────────────────────────────

    private Path downloadArchive(String version, Platform platform, String expectedSha1, Consumer<String> progress)
            throws WildflyProvisioner.ProvisioningException {
        Path outFile = Path.of(tempDir).resolve(archiveFileName(version, platform));
        if (Files.isRegularFile(outFile) && expectedSha1.equals(FileChecksum.sha1OrNull(outFile))) {
            progress.accept("  Pacote do JDK " + version + " já está em cache.");
            return outFile;
        }
        String url = buildArchiveUrl(version, platform);
        Path part = outFile.resolveSibling(outFile.getFileName() + ".part");
        log.info("Baixando JDK {} — {}", version, url);
        try {
            Files.createDirectories(outFile.getParent());
            HttpURLConnection conn = open(url);
            int status = conn.getResponseCode();
            if (status != 200) {
                throw new WildflyProvisioner.ProvisioningException(describeHttpError(status, url), null);
            }
            long total = conn.getContentLengthLong();
            try (InputStream in = conn.getInputStream(); OutputStream out = Files.newOutputStream(part)) {
                copyWithProgress(in, out, total, progress);
            }
            String actual = FileChecksum.sha1(part);
            if (!expectedSha1.equals(actual)) {
                Files.deleteIfExists(part);
                throw new WildflyProvisioner.ProvisioningException("SHA-1 do JDK baixado não confere ("
                        + actual + " ≠ " + expectedSha1 + ") — " + url, null);
            }
            Files.move(part, outFile, StandardCopyOption.REPLACE_EXISTING);
            return outFile;
        } catch (WildflyProvisioner.ProvisioningException e) {
            throw e;
        } catch (IOException e) {
            try { Files.deleteIfExists(part); } catch (IOException ignored) { /* best-effort */ }
            throw new WildflyProvisioner.ProvisioningException("Falha ao baixar JDK de " + url + ": " + e.getMessage(), e);
        }
    }

    private static void copyWithProgress(InputStream in, OutputStream out, long total, Consumer<String> progress)
            throws IOException {
        byte[] buf = new byte[64 * 1024];
        long done = 0;
        int lastDecile = -1;
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            done += n;
            if (total > 0) {
                int decile = (int) (done * 10 / total);
                if (decile != lastDecile) {
                    lastDecile = decile;
                    progress.accept("  Download do JDK: " + (decile * 10) + "% (" + (done / (1024 * 1024)) + " MB)");
                }
            }
        }
    }

    /** Lê o {@code .sha1} publicado pelo Maven ao lado do pacote; vazio se indisponível. */
    Optional<String> readRemoteSha1(String archiveUrl) {
        String url = archiveUrl + ".sha1";
        try {
            HttpURLConnection conn = open(url);
            if (conn.getResponseCode() != 200) {
                log.warn("SHA-1 do JDK indisponível: HTTP {} — {}", conn.getResponseCode(), url);
                return Optional.empty();
            }
            try (InputStream in = conn.getInputStream()) {
                String body = new String(in.readNBytes(256), StandardCharsets.US_ASCII).strip();
                String hex = body.split("\\s+")[0].toLowerCase(Locale.ROOT);
                if (hex.matches("[0-9a-f]{40}")) return Optional.of(hex);
                log.warn("Conteúdo inválido em {}: '{}'", url, body);
                return Optional.empty();
            }
        } catch (IOException e) {
            log.warn("Não foi possível ler {}: {}", url, e.getMessage());
            return Optional.empty();
        }
    }

    private HttpURLConnection open(String url) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
        conn.setConnectTimeout(connectTimeoutSeconds * 1000);
        conn.setReadTimeout(readTimeoutSeconds * 1000);
        if (username != null && !username.isBlank()) {
            String creds = Base64.getEncoder().encodeToString(
                    (username + ":" + password.orElse("")).getBytes(StandardCharsets.UTF_8));
            conn.setRequestProperty("Authorization", "Basic " + creds);
        }
        return conn;
    }

    private static String describeHttpError(int status, String url) {
        return switch (status) {
            case 401, 403 -> "Acesso negado ao Reposilite (" + url + ") — verifique WONDER_REPO_USERNAME/PASSWORD";
            case 404 -> "JDK não encontrado no Reposilite: " + url + " — publique com scripts/publish-graalvm.sh";
            default -> "Resposta inesperada do Reposilite HTTP " + status + " — " + url;
        };
    }

    // ── resolução de versão / nomes ─────────────────────────────────────────────

    String resolveVersion(String desiredVersion) {
        Optional<String> fixed = fixedVersion.map(String::strip).filter(v -> !v.isEmpty());
        if (fixed.isPresent()) return fixed.get();
        return desiredVersion != null && !desiredVersion.isBlank() ? desiredVersion.strip() : null;
    }

    private String resolveFixedOrLatest(Consumer<String> progress) throws WildflyProvisioner.ProvisioningException {
        String fixed = resolveVersion(null);
        if (fixed != null) return fixed;
        progress.accept("Consultando versão mais recente do JDK no Reposilite...");
        String latest = metadataClient.resolveLatestVersion(
                repositoryUrl, repoPath, groupPath, artifactId, username, password.orElse(""));
        progress.accept("Versão mais recente do JDK: " + latest);
        return latest;
    }

    Platform platform() {
        return isWindows() ? new Platform("windows-x64", "zip") : new Platform("linux-x64", "tar.gz");
    }

    private boolean isWindows() {
        return osName.toLowerCase(Locale.ROOT).contains("win");
    }

    String archiveFileName(String version, Platform platform) {
        return artifactId + "-" + version + "-" + platform.classifier() + "." + platform.extension();
    }

    String buildArchiveUrl(String version, Platform platform) {
        // http://host/wnfe-releases/br/com/wonder/jdk/graalvm-community/25.0.2/graalvm-community-25.0.2-linux-x64.tar.gz
        return repositoryUrl.strip().replaceAll("/+$", "") + "/" + repoPath + "/" + groupPath
                + "/" + artifactId + "/" + version + "/" + archiveFileName(version, platform);
    }

    Path installDirFor(String version) {
        return Path.of(jdkHome, DIR_PREFIX + version);
    }

    private Path findCachedArchive(String version, Platform platform) {
        Path dir = Path.of(tempDir);
        if (!Files.isDirectory(dir)) return null;
        String suffix = "-" + platform.classifier() + "." + platform.extension();
        try (Stream<Path> stream = Files.list(dir)) {
            return stream
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        if (!name.startsWith(artifactId + "-") || !name.endsWith(suffix)) return false;
                        return version == null || name.equals(archiveFileName(version, platform));
                    })
                    .max(Comparator.comparingLong(JdkProvisioner::lastModifiedMillis))
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    private String versionFromArchiveName(String filename, Platform platform) {
        String prefix = artifactId + "-";
        String suffix = "-" + platform.classifier() + "." + platform.extension();
        return filename.substring(prefix.length(), filename.length() - suffix.length());
    }

    private static Path sha1SidecarOf(Path archive) {
        return archive.resolveSibling(archive.getFileName() + ".sha1");
    }

    // ── utilitários de arquivo ──────────────────────────────────────────────────

    private static String readMarker(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.readString(file).strip() : null;
        } catch (IOException e) {
            log.warn("Não foi possível ler {}: {}", file, e.getMessage());
            return null;
        }
    }

    private static long lastModifiedMillis(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private static void moveDir(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to);
        }
    }

    static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            // Files.walk não segue symlinks: links do JDK Linux são apagados, não seus alvos
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static void deleteQuietly(Path dir) {
        try {
            deleteRecursively(dir);
        } catch (IOException e) {
            log.warn("Não foi possível remover {}: {}", dir, e.getMessage());
        }
    }
}
