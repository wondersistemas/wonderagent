package br.com.wonder.agent.core.provision;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Extração de pacotes de distribuição (WildFly provisionado, JDK) removendo o diretório raiz
 * do arquivo — ex: {@code wildfly/bin/...} → {@code bin/...}.
 */
@Slf4j
final class ArchiveExtractor {

    private static final int TAR_TIMEOUT_SECONDS = 600;

    private ArchiveExtractor() {}

    /**
     * Extrai um ZIP em {@code targetDir} removendo o primeiro componente de cada entrada.
     * Rejeita entradas que escapem do diretório alvo (zip-slip) e, em sistemas POSIX,
     * restaura as permissões Unix gravadas no Central Directory.
     */
    static void extractZip(Path zipFile, Path targetDir) throws WildflyProvisioner.ProvisioningException {
        log.info("Extraindo {} → {}", zipFile.getFileName(), targetDir);
        Path target = targetDir.toAbsolutePath().normalize();
        boolean posixSupported = FileSystems.getDefault()
                .supportedFileAttributeViews().contains("posix");
        // ZipFile (em vez de ZipInputStream) lê o Central Directory e popula externalAttributes
        try (ZipFile zf = new ZipFile(zipFile.toFile())) {
            Files.createDirectories(target);
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                Path dest = target.resolve(stripFirstComponent(entry.getName())).normalize();
                if (!dest.startsWith(target)) {
                    throw new WildflyProvisioner.ProvisioningException(
                            "Entrada ZIP fora do diretório alvo: " + entry.getName(), null);
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(dest);
                } else {
                    Files.createDirectories(dest.getParent());
                    try (InputStream in = zf.getInputStream(entry)) {
                        Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
                    }
                    if (posixSupported) {
                        applyUnixPermissions(dest, entry);
                    }
                }
            }
        } catch (WildflyProvisioner.ProvisioningException e) {
            throw e;
        } catch (IOException e) {
            throw new WildflyProvisioner.ProvisioningException("Falha ao extrair ZIP: " + zipFile, e);
        }
    }

    /**
     * Extrai um {@code .tar.gz} em {@code targetDir} via {@code tar} do sistema, removendo o
     * diretório raiz. O tar preserva symlinks e permissões — necessários no JDK Linux.
     */
    static void extractTarGz(Path tarGz, Path targetDir) throws WildflyProvisioner.ProvisioningException {
        log.info("Extraindo {} → {} (tar)", tarGz.getFileName(), targetDir);
        List<String> cmd = new ArrayList<>(List.of(
                "tar", "-xzf", tarGz.toAbsolutePath().toString(),
                "-C", targetDir.toAbsolutePath().toString(),
                "--strip-components=1", "--no-same-owner"));
        Process p = null;
        try {
            Files.createDirectories(targetDir);
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            Process proc = p;
            var output = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try (var in = proc.getInputStream()) {
                    return new String(in.readAllBytes());
                } catch (IOException e) {
                    return "";
                }
            });
            if (!p.waitFor(TAR_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new WildflyProvisioner.ProvisioningException(
                        "Timeout extraindo " + tarGz + " após " + TAR_TIMEOUT_SECONDS + "s", null);
            }
            if (p.exitValue() != 0) {
                String out = output.getNow("").strip();
                throw new WildflyProvisioner.ProvisioningException(
                        "tar falhou (código " + p.exitValue() + ") extraindo " + tarGz
                                + (out.isEmpty() ? "" : ": " + out), null);
            }
        } catch (WildflyProvisioner.ProvisioningException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (p != null) p.destroyForcibly();
            throw new WildflyProvisioner.ProvisioningException("Extração interrompida: " + tarGz, e);
        } catch (IOException e) {
            throw new WildflyProvisioner.ProvisioningException("Falha ao executar tar para " + tarGz, e);
        }
    }

    private static void applyUnixPermissions(Path dest, ZipEntry entry) {
        int unixMode = readExternalAttributes(entry) & 0777;
        if (unixMode == 0) return;
        try {
            Files.setPosixFilePermissions(dest, PosixFilePermissions.fromString(octalModeToString(unixMode)));
        } catch (IOException e) {
            log.warn("Não foi possível aplicar permissões em {}: {}", dest, e.getMessage());
        }
    }

    // Lê o campo interno do ZipEntry que contém o unix mode (via ZipFile/Central Directory).
    // ZipFile armazena o campo como o unix mode word completo (ex: 0o100755 = 0x81ED).
    // As permissões são os bits 0..8 (0777 mask).
    // O nome do campo mudou entre versões do JDK:
    //   Java ≤24: "extraAttributes"  (tipo int)
    //   Java  25+: "externalFileAttributes" (tipo int)
    // Requer --add-opens java.base/java.util.zip=ALL-UNNAMED (configurado no pom e native-image.properties).
    private static int readExternalAttributes(ZipEntry entry) {
        for (String name : new String[]{"externalFileAttributes", "extraAttributes"}) {
            try {
                var field = ZipEntry.class.getDeclaredField(name);
                field.setAccessible(true);
                Object val = field.get(entry);
                if (val == null) continue;
                int raw = (int) val;
                // valor inválido/não populado (ZipInputStream deixa -1)
                if (raw == -1 || raw == 0) return 0;
                return raw & 0xFFFF;
            } catch (NoSuchFieldException ignored) {
                // tenta o próximo nome
            } catch (Exception e) {
                return 0;
            }
        }
        return 0;
    }

    // Converte modo octal (ex: 0755) para string rwx (ex: "rwxr-xr-x")
    private static String octalModeToString(int mode) {
        char[] p = new char[9];
        p[0] = (mode & 0400) != 0 ? 'r' : '-';
        p[1] = (mode & 0200) != 0 ? 'w' : '-';
        p[2] = (mode & 0100) != 0 ? 'x' : '-';
        p[3] = (mode & 0040) != 0 ? 'r' : '-';
        p[4] = (mode & 0020) != 0 ? 'w' : '-';
        p[5] = (mode & 0010) != 0 ? 'x' : '-';
        p[6] = (mode & 0004) != 0 ? 'r' : '-';
        p[7] = (mode & 0002) != 0 ? 'w' : '-';
        p[8] = (mode & 0001) != 0 ? 'x' : '-';
        return new String(p);
    }

    // Remove o primeiro segmento do path (ex: "wildfly/bin/..." → "bin/...")
    static String stripFirstComponent(String entryName) {
        int slash = entryName.indexOf('/');
        if (slash < 0 || slash == entryName.length() - 1) return entryName;
        return entryName.substring(slash + 1);
    }
}
