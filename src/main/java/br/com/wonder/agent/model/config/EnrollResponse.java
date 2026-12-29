package br.com.wonder.agent.model.config;

/** Resposta do cadastro automático: credenciais da instalação no servidor central. */
public record EnrollResponse(
    String clientId,
    String token,
    String name
) {}
