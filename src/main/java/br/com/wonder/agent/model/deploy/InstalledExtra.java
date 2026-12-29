package br.com.wonder.agent.model.deploy;

/** Aplicação adicional instalada pelo agente — conteúdo do marcador gravado ao lado do WAR. */
public record InstalledExtra(
    String artifactId,
    String version,
    String sha1,
    String healthPath
) {}
