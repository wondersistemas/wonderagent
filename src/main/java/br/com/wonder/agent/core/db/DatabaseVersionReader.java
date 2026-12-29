package br.com.wonder.agent.core.db;

import jakarta.enterprise.context.ApplicationScoped;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;

/**
 * Lê id_versaodb da tabela gerenciador do Oracle local.
 * Usa DriverManager diretamente — sem Agroal/Narayana, sem pool (leitura pontual por ciclo de poll).
 * Se DB_URL estiver vazio, retorna empty silenciosamente.
 *
 * As credenciais vêm de {@code db.*} no boot, mas podem ser trocadas em runtime por
 * {@link #updateSettings} (painel local / {@code db-config}) — instalações parciais
 * recebem o banco definitivo só no cliente final, sem reinstalar o agente.
 */
@Slf4j
@ApplicationScoped
public class DatabaseVersionReader {

    /** Timeout de login JDBC: um banco inacessível não pode travar o ciclo de poll. */
    static final int LOGIN_TIMEOUT_SECONDS = 10;

    @ConfigProperty(name = "db.url")
    Optional<String> jdbcUrl;

    @ConfigProperty(name = "db.username")
    Optional<String> username;

    @ConfigProperty(name = "db.password")
    Optional<String> password;

    private static final String QUERY = "SELECT id_versaodb FROM gerenciador WHERE ROWNUM = 1";

    public Optional<String> readDbVersion() {
        DbProbe probe = probe();
        return probe.isOk() ? Optional.ofNullable(probe.dbVersion()) : Optional.empty();
    }

    /** Verifica o banco configurado. Nunca lança exceção. */
    public DbProbe probe() {
        return probe(value(jdbcUrl), value(username), value(password));
    }

    /** Verifica credenciais arbitrárias (botão "Testar conexão"). Nunca lança exceção. */
    public DbProbe probe(String url, String user, String pass) {
        if (url == null || url.isBlank()) {
            log.debug("db.url não configurado — leitura de versão de banco ignorada");
            return DbProbe.notConfigured();
        }

        try {
            Class.forName("oracle.jdbc.OracleDriver");
        } catch (ClassNotFoundException e) {
            log.error("Driver Oracle não encontrado no classpath", e);
            return new DbProbe(DbProbe.Status.UNREACHABLE, null, "driver Oracle ausente");
        }

        DriverManager.setLoginTimeout(LOGIN_TIMEOUT_SECONDS);
        try (Connection conn = DriverManager.getConnection(url, user != null ? user : "", pass != null ? pass : "");
             Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(LOGIN_TIMEOUT_SECONDS);
            try (ResultSet rs = stmt.executeQuery(QUERY)) {
                if (rs.next() && rs.getString(1) != null) {
                    String version = rs.getString(1).trim();
                    log.debug("id_versaodb lido do banco: {}", version);
                    return new DbProbe(DbProbe.Status.OK, version, null);
                }
            }
            log.warn("gerenciador.id_versaodb não encontrou linhas");
            return new DbProbe(DbProbe.Status.NO_VERSION, null, null);
        } catch (SQLException e) {
            log.warn("Falha ao ler id_versaodb do banco: {}", e.getMessage());
            return new DbProbe(DbProbe.Status.UNREACHABLE, null, summarize(e));
        } catch (Exception e) {
            log.error("Falha ao ler id_versaodb do banco", e);
            return new DbProbe(DbProbe.Status.UNREACHABLE, null, summarize(e));
        }
    }

    /** Substitui as credenciais em memória (após gravar o .env). */
    public synchronized void updateSettings(String url, String user, String pass) {
        this.jdbcUrl = Optional.ofNullable(url);
        this.username = Optional.ofNullable(user);
        this.password = Optional.ofNullable(pass);
    }

    public Optional<String> configuredUrl() {
        return Optional.ofNullable(value(jdbcUrl)).filter(s -> !s.isBlank());
    }

    /** Senha atual — para "Testar conexão" sem redigitar a senha. Nunca exposta pelo painel. */
    String currentPassword() {
        return value(password);
    }

    public Optional<String> configuredUsername() {
        return Optional.ofNullable(value(username)).filter(s -> !s.isBlank());
    }

    /**
     * Host/serviço do JDBC URL, sem credenciais embutidas
     * (ex: {@code jdbc:oracle:thin:usr/pwd@//db:1521/ORCL} → {@code //db:1521/ORCL}).
     */
    public static String dbHostOf(String url) {
        if (url == null || url.isBlank()) return null;
        int at = url.lastIndexOf('@');
        return at >= 0 ? url.substring(at + 1) : url.replaceFirst("^jdbc:oracle:thin:", "");
    }

    private static String value(Optional<String> opt) {
        return opt != null ? opt.orElse(null) : null;
    }

    private static String summarize(Exception e) {
        String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        msg = msg.replaceAll("[\\r\\n]+", " ").strip();
        return msg.length() > 200 ? msg.substring(0, 200) + "..." : msg;
    }
}
