package br.com.wonder.agent.core.identity;

import br.com.wonder.agent.core.config.ExternalYamlConfigSourceProvider;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Resolve o diretório com o {@code application.yaml} e o {@code .env} efetivamente usados pelo
 * processo — destino das gravações feitas em runtime (cadastro automático, configuração do banco).
 */
public final class AgentConfigLocation {

    private AgentConfigLocation() {}

    /**
     * Ordem: YAML externo registrado pelo {@code Main} ({@code wonder.config.location}) →
     * {@code ./application.yaml} → {@code agent.home}.
     */
    public static Path configDir(String agentHome) {
        String location = System.getProperty(ExternalYamlConfigSourceProvider.LOCATION_PROP);
        if (location != null && !location.isBlank()) {
            try {
                Path yaml = location.startsWith("file:") ? Path.of(URI.create(location)) : Path.of(location);
                if (yaml.getParent() != null) return yaml.toAbsolutePath().normalize().getParent();
            } catch (Exception ignored) {
                // cai para os próximos candidatos
            }
        }
        Path cwd = Path.of("").toAbsolutePath().normalize();
        if (Files.isRegularFile(cwd.resolve("application.yaml"))) return cwd;
        String home = agentHome != null && !agentHome.isBlank() ? agentHome : "wonderagent-data";
        return Path.of(home).toAbsolutePath().normalize();
    }
}
