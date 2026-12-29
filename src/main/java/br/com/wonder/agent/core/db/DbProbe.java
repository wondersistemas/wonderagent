package br.com.wonder.agent.core.db;

/**
 * Resultado da verificação do banco Oracle local.
 *
 * @param status    situação do banco
 * @param dbVersion {@code gerenciador.id_versaodb} quando {@code status == OK}
 * @param error     mensagem resumida da falha (sem credenciais); null quando OK/NOT_CONFIGURED
 */
public record DbProbe(Status status, String dbVersion, String error) {

    public enum Status {
        /** DB_URL vazio — instalação parcial, banco ainda não definido. */
        NOT_CONFIGURED,
        /** Conexão ou consulta falhou (banco fora do ar, credencial errada, rede). */
        UNREACHABLE,
        /** Conectou, mas gerenciador.id_versaodb não retornou linhas. */
        NO_VERSION,
        OK
    }

    public static DbProbe notConfigured() {
        return new DbProbe(Status.NOT_CONFIGURED, null, null);
    }

    public boolean isOk() {
        return status == Status.OK;
    }

    /** Descrição curta para painel/CLI/log. */
    public String describe() {
        return switch (status) {
            case OK -> "OK (id_versaodb=" + dbVersion + ")";
            case NOT_CONFIGURED -> "não configurado (DB_URL vazio)";
            case NO_VERSION -> "conectado, mas gerenciador.id_versaodb sem linhas";
            case UNREACHABLE -> "inacessível" + (error != null ? ": " + error : "");
        };
    }
}
