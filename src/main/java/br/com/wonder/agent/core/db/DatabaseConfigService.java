package br.com.wonder.agent.core.db;

import br.com.wonder.agent.core.config.AgentConfigInitializer;
import br.com.wonder.agent.core.identity.AgentConfigLocation;
import br.com.wonder.agent.core.provision.WildflyProvisioner;
import br.com.wonder.agent.model.driver.RuntimeDriver;
import br.com.wonder.agent.model.state.RuntimeState;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Configuração do banco Oracle em runtime — usada pelo painel local e por {@code wonderagent db-config}.
 *
 * Instalações parciais (servidor pré-instalado na Wonder e enviado ao cliente) recebem o banco
 * definitivo só no destino: aqui o técnico grava DB_URL/DB_USERNAME/DB_PASSWORD no .env do agente
 * (fonte da verdade), o agente passa a usá-las sem restart e as propaga ao .env do WildFly.
 */
@Slf4j
@ApplicationScoped
public class DatabaseConfigService {

    public static final String ENV_DB_URL = "DB_URL";
    public static final String ENV_DB_USERNAME = "DB_USERNAME";
    public static final String ENV_DB_PASSWORD = "DB_PASSWORD";

    @Inject DatabaseVersionReader reader;
    @Inject AgentConfigInitializer configInitializer;
    @Inject WildflyProvisioner wildflyProvisioner;
    @Inject RuntimeDriver driver;

    @ConfigProperty(name = "agent.home", defaultValue = "wonderagent-data")
    String agentHome;

    /** Testa credenciais sem gravar. Senha vazia usa a senha atual. */
    public DbProbe test(String url, String user, String password) {
        String pass = password != null && !password.isBlank() ? password : reader.currentPassword();
        return reader.probe(blankToNull(url), blankToNull(user), pass);
    }

    /** Situação do banco configurado. */
    public DbProbe current() {
        return reader.probe();
    }

    /**
     * Grava as credenciais. URL vazia remove a configuração de banco (volta a instalação parcial).
     * Senha vazia mantém a atual.
     *
     * @param restartWildfly reinicia o WildFly se estiver rodando e o .env dele mudou
     * @return verificação do banco com as novas credenciais
     */
    public DbProbe save(String url, String user, String password, boolean restartWildfly,
                        Consumer<String> progress) throws IOException {
        String cleanUrl = blankToNull(url);
        String cleanUser = blankToNull(user);
        String cleanPass = blankToNull(password);
        Path envFile = AgentConfigLocation.configDir(agentHome).resolve(".env");

        Map<String, String> updates = new LinkedHashMap<>();
        Set<String> removals;
        if (cleanUrl == null) {
            removals = Set.of(ENV_DB_URL, ENV_DB_USERNAME, ENV_DB_PASSWORD);
        } else {
            updates.put(ENV_DB_URL, cleanUrl);
            if (cleanUser != null) updates.put(ENV_DB_USERNAME, cleanUser);
            if (cleanPass != null) updates.put(ENV_DB_PASSWORD, cleanPass);
            removals = cleanUser == null ? Set.of(ENV_DB_USERNAME) : Set.of();
        }
        configInitializer.updateEnvFile(envFile, updates, removals);
        progress.accept("Credenciais de banco gravadas em " + envFile);

        String effectivePass = cleanPass != null ? cleanPass : (cleanUrl != null ? reader.currentPassword() : null);
        reader.updateSettings(cleanUrl, cleanUser, effectivePass);

        boolean wildflyEnvChanged = cleanUrl != null
                && wildflyProvisioner.updateDatabaseEnv(cleanUrl, cleanUser, effectivePass, progress);

        if (restartWildfly && wildflyEnvChanged && driver.detectState() == RuntimeState.RUNNING) {
            progress.accept("Reiniciando WildFly para aplicar as novas credenciais...");
            if (!driver.stop()) {
                progress.accept("AVISO: WildFly não parou — as credenciais valem a partir do próximo restart.");
            } else if (!driver.start()) {
                progress.accept("ERRO: WildFly não voltou a RUNNING — veja o agent.log.");
            } else {
                progress.accept("WildFly reiniciado.");
            }
        }

        DbProbe probe = reader.probe();
        progress.accept("Banco: " + probe.describe());
        log.info("Configuração de banco atualizada (host {}): {}", DatabaseVersionReader.dbHostOf(cleanUrl), probe.describe());
        return probe;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }
}
