package br.com.wonder.agent.model.deploy;

/** WAR adicional já baixado, pronto para o deploy. */
public record ExtraDeploy(Artifact artifact, String healthPath) {}
