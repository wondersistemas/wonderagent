package br.com.wonder.agent.core.offline;

import br.com.wonder.agent.model.config.AgentStatusReport;
import br.com.wonder.agent.model.deploy.DeployResult;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import jakarta.enterprise.context.ApplicationScoped;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Estado local do modo offline em {@code {agent.home}/offline/}:
 * <ul>
 *   <li>{@code desired-state.json} — último pacote importado</li>
 *   <li>{@code status.json} — último relatório de status (o que iria ao central)</li>
 *   <li>{@code deploy-results.jsonl} — histórico de deploys (um JSON por linha)</li>
 * </ul>
 * Base do {@code report export}, levado de volta ao central por outro meio.
 */
@Slf4j
@ApplicationScoped
public class OfflineStore {

    static final String DIR = "offline";
    static final String DESIRED_STATE_FILE = "desired-state.json";
    static final String STATUS_FILE = "status.json";
    static final String DEPLOY_RESULTS_FILE = "deploy-results.jsonl";
    static final int MAX_DEPLOY_RESULTS = 200;

    public static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .registerModule(new ParameterNamesModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    @ConfigProperty(name = "agent.home", defaultValue = "wonderagent-data")
    String agentHome;

    public static OfflineStore at(Path agentHome) {
        OfflineStore store = new OfflineStore();
        store.agentHome = agentHome.toString();
        return store;
    }

    Path dir() {
        return Path.of(agentHome, DIR);
    }

    public Optional<OfflineDesiredState> loadDesiredState() {
        return read(dir().resolve(DESIRED_STATE_FILE), OfflineDesiredState.class);
    }

    public void saveDesiredState(OfflineDesiredState state) throws IOException {
        write(dir().resolve(DESIRED_STATE_FILE), state);
    }

    public void recordStatus(AgentStatusReport report) {
        try {
            write(dir().resolve(STATUS_FILE), report);
        } catch (IOException e) {
            log.warn("Não foi possível gravar status offline: {}", e.getMessage());
        }
    }

    public Optional<AgentStatusReport> lastStatus() {
        return read(dir().resolve(STATUS_FILE), AgentStatusReport.class);
    }

    public synchronized void recordDeployResult(DeployResult result) {
        Path file = dir().resolve(DEPLOY_RESULTS_FILE);
        try {
            Files.createDirectories(dir());
            List<String> lines = Files.exists(file)
                    ? new ArrayList<>(Files.readAllLines(file, StandardCharsets.UTF_8)) : new ArrayList<>();
            lines.add(MAPPER.writeValueAsString(result));
            if (lines.size() > MAX_DEPLOY_RESULTS) {
                lines = new ArrayList<>(lines.subList(lines.size() - MAX_DEPLOY_RESULTS, lines.size()));
            }
            Files.write(file, lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("Não foi possível gravar resultado de deploy offline: {}", e.getMessage());
        }
    }

    public List<DeployResult> deployResults() {
        Path file = dir().resolve(DEPLOY_RESULTS_FILE);
        if (!Files.exists(file)) return List.of();
        List<DeployResult> results = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try {
                    results.add(MAPPER.readValue(line, DeployResult.class));
                } catch (IOException e) {
                    log.debug("Linha inválida em {}: {}", file, e.getMessage());
                }
            }
        } catch (IOException e) {
            log.warn("Não foi possível ler {}: {}", file, e.getMessage());
        }
        return results;
    }

    public OfflineReport buildReport(String clientId, String agentVersion) {
        Optional<OfflineDesiredState> desired = loadDesiredState();
        return new OfflineReport(
                OfflineReport.CURRENT_FORMAT,
                Instant.now(),
                clientId,
                agentVersion,
                lastStatus().orElse(null),
                deployResults(),
                desired.map(d -> d.manifest().version()).orElse(null),
                desired.map(OfflineDesiredState::importedAt).orElse(null));
    }

    private <T> Optional<T> read(Path file, Class<T> type) {
        if (!Files.isRegularFile(file)) return Optional.empty();
        try {
            return Optional.of(MAPPER.readValue(file.toFile(), type));
        } catch (IOException e) {
            log.warn("Arquivo offline inválido {}: {}", file, e.getMessage());
            return Optional.empty();
        }
    }

    private void write(Path file, Object value) throws IOException {
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(value),
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
