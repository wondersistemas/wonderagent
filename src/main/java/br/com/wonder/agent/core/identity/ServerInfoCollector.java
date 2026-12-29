package br.com.wonder.agent.core.identity;

import br.com.wonder.agent.core.db.DatabaseVersionReader;
import br.com.wonder.agent.core.provision.JdkProvisioner;
import br.com.wonder.agent.core.provision.WildflyProvisioner;
import br.com.wonder.agent.model.config.ServerInfo;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Coleta os dados do servidor enviados ao central ({@link ServerInfo}). Barato o bastante
 * para rodar a cada ciclo de poll; nunca lança exceção — campos indisponíveis ficam null.
 */
@Slf4j
@ApplicationScoped
public class ServerInfoCollector {

    @Inject WildflyProvisioner wildflyProvisioner;
    @Inject JdkProvisioner jdkProvisioner;
    @Inject DatabaseVersionReader databaseVersionReader;

    @ConfigProperty(name = "agent.home", defaultValue = "wonderagent-data")
    String agentHome;

    @ConfigProperty(name = "agent.mode", defaultValue = "online")
    String agentMode;

    private volatile String cachedMachineId;

    public ServerInfo collect() {
        return collect(AgentConfigLocation.configDir(agentHome));
    }

    /** @param installDir diretório de configuração do agente (application.yaml/.env) */
    public ServerInfo collect(Path installDir) {
        String hostname = safe(ServerInfoCollector::localHostname);
        return new ServerInfo(
                hostname,
                safe(ServerInfoCollector::localFqdn),
                safeList(ServerInfoCollector::ipAddresses),
                System.getProperty("os.name"),
                System.getProperty("os.version"),
                machineId(),
                installDir != null ? installDir.toAbsolutePath().normalize().toString() : null,
                absolute(agentHome),
                wildflyProvisioner != null ? absolute(wildflyProvisioner.wildflyHome()) : null,
                wildflyProvisioner != null ? wildflyProvisioner.installedVersion().orElse(null) : null,
                jdkProvisioner != null ? jdkProvisioner.installedVersion().orElse(null) : null,
                databaseVersionReader != null
                        ? databaseVersionReader.configuredUrl().map(DatabaseVersionReader::dbHostOf).orElse(null)
                        : null,
                System.getProperty("user.name"),
                agentMode);
    }

    /** Identificador estável da máquina — sobrevive a troca de IP/hostname. */
    public String machineId() {
        String id = cachedMachineId;
        if (id == null) {
            id = readMachineId().orElse(null);
            cachedMachineId = id;
        }
        return id;
    }

    static Optional<String> readMachineId() {
        try {
            if (isWindows()) {
                Process p = new ProcessBuilder("reg", "query",
                        "HKLM\\SOFTWARE\\Microsoft\\Cryptography", "/v", "MachineGuid")
                        .redirectErrorStream(true).start();
                String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                if (!p.waitFor(10, TimeUnit.SECONDS)) p.destroyForcibly();
                return parseRegMachineGuid(out);
            }
            for (String f : List.of("/etc/machine-id", "/var/lib/dbus/machine-id")) {
                Path path = Path.of(f);
                if (Files.isReadable(path)) {
                    String v = Files.readString(path).strip();
                    if (!v.isEmpty()) return Optional.of(v);
                }
            }
        } catch (IOException e) {
            log.debug("Não foi possível ler o identificador da máquina: {}", e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return Optional.empty();
    }

    /** Extrai o valor de {@code reg query ... /v MachineGuid} ("MachineGuid    REG_SZ    xxxx"). */
    static Optional<String> parseRegMachineGuid(String regOutput) {
        if (regOutput == null) return Optional.empty();
        for (String line : regOutput.split("\\R")) {
            String t = line.strip();
            if (t.startsWith("MachineGuid")) {
                String[] parts = t.split("\\s+");
                if (parts.length >= 3) return Optional.of(parts[parts.length - 1].toLowerCase(Locale.ROOT));
            }
        }
        return Optional.empty();
    }

    static List<String> ipAddresses() throws IOException {
        List<String> ips = new ArrayList<>();
        for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) continue;
            for (InetAddress addr : Collections.list(nic.getInetAddresses())) {
                if (addr.isLoopbackAddress() || addr.isLinkLocalAddress()) continue;
                String host = addr.getHostAddress();
                if (addr instanceof Inet6Address) {
                    int pct = host.indexOf('%');
                    if (pct >= 0) host = host.substring(0, pct);
                }
                ips.add(host);
            }
        }
        // IPv4 primeiro: é o que o operador procura no dashboard
        ips.sort((a, b) -> Boolean.compare(a.contains(":"), b.contains(":")));
        return ips;
    }

    private static String localHostname() throws IOException {
        String env = System.getenv("COMPUTERNAME");
        if (env != null && !env.isBlank()) return env;
        return InetAddress.getLocalHost().getHostName();
    }

    private static String localFqdn() throws IOException {
        return InetAddress.getLocalHost().getCanonicalHostName();
    }

    private static String absolute(String path) {
        if (path == null || path.isBlank()) return null;
        try {
            return Path.of(path).toAbsolutePath().normalize().toString();
        } catch (Exception e) {
            return path;
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private interface IoSupplier<T> { T get() throws IOException; }

    private static String safe(IoSupplier<String> s) {
        try {
            return s.get();
        } catch (Exception e) {
            return null;
        }
    }

    private static List<String> safeList(IoSupplier<List<String>> s) {
        try {
            return s.get();
        } catch (Exception e) {
            return List.of();
        }
    }
}
