package br.com.wonder.agent.model.config;

/**
 * Situação de uma aplicação adicional no relatório de status.
 *
 * @param installedVersion null = ainda não instalada (ex: falha no download, descrita em {@code healthDetails})
 */
public record ArtifactStatus(
    String artifactId,
    String installedVersion,
    boolean healthy,
    String healthDetails
) {}
