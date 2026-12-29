package br.com.wonder.agent.model.config;

/**
 * Corpo do cadastro automático: POST /api/v1/enroll (header X-Enroll-Key).
 * {@code machineId} + {@code installDir} identificam uma instalação existente: um novo
 * cadastro com os mesmos valores reaproveita a instalação e rotaciona o token.
 */
public record EnrollRequest(
    String displayName,
    String machineId,
    String installDir,
    String agentVersion,
    ServerInfo serverInfo
) {}
