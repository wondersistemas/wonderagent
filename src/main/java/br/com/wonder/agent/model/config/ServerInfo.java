package br.com.wonder.agent.model.config;

import java.util.List;

/**
 * Dados do servidor onde o agente roda, enviados no cadastro e a cada relatório de status
 * para que o servidor central mantenha o inventário atualizado (ex: IP definitivo após a
 * pré-instalação). Nunca contém segredos.
 * Ver docs/api/central-api.md.
 */
public record ServerInfo(
    String hostname,
    String fqdn,
    List<String> ipAddresses,
    String osName,
    String osVersion,
    String machineId,        // MachineGuid (Windows) ou /etc/machine-id (Linux)
    String installDir,       // diretório de configuração do agente (application.yaml/.env)
    String agentHome,
    String wildflyHome,
    String wildflyVersion,   // versão do wildfly-provisioning instalada; null se não provisionado
    String jdkVersion,       // versão do JDK provisionado; null se não gerenciado
    String dbHost,           // host/serviço do JDBC URL, sem credenciais; null se banco não configurado
    String runAsUser,        // conta Windows que executa o agente
    String agentMode         // "online" | "offline"
) {}
