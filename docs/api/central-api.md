# API do Servidor Central

Endpoints consumidos pelo agente. Todos requerem `Authorization: Bearer <jwt-token>`.
Base URL configurada em `agent.central-url`.

---

## GET /api/v1/agents/{clientId}/desired-state

Retorna o estado desejado para esta instalação.

**Resposta 200:**
```json
{
  "artifactId": "wnfe-war",
  "version": "2.45.1",
  "warUrl": "http://192.168.0.86:8082/wnfe-releases/br/com/wonder/wnfe-war/2.45.1/wnfe-war-2.45.1.war",
  "runtimeType": "wildfly",
  "wildflyVersion": "1.0.0",
  "jdkVersion": "25.0.2",
  "agentVersion": "1.1.0",
  "agentUrl": "http://192.168.0.86:8082/wnfe-releases/br/com/wonder/wonderagent/1.1.0/wonderagent-1.1.0.exe",
  "agentSha256": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
  "deployConfig": {
    "deployPath": "C:/wildfly/standalone/deployments",
    "healthCheckUrl": "http://localhost:8080/probusweb/health",
    "healthCheckTimeoutSeconds": 120,
    "startTimeoutSeconds": 180,
    "stopTimeoutSeconds": 60,
    "rollbackOnFailure": false
  }
}
```

**Campos:**

| Campo | Tipo | Descrição |
|---|---|---|
| `artifactId` | string | Identificador Maven do artefato WAR |
| `version` | string | Versão desejada do WAR. Para o branch `wildfly`, segue o formato `1.<dbVersion>.<patch>` onde `dbVersion` vem do `AgentStatusReport.dbVersion` enviado pelo agente |
| `warUrl` | string | URL completa do WAR no Reposilite |
| `runtimeType` | string | Tipo de driver a usar (`wildfly`, `quarkus`) |
| `wildflyVersion` | string\|null | Versão desejada do WildFly provisionado. `null` = servidor central não gerencia o WildFly desta instalação |
| `jdkVersion` | string\|null | Versão desejada do JDK (GraalVM Community) que roda o WildFly — `br.com.wonder.jdk:graalvm-community:<versão>` no Reposilite. `null` = não gerencia o JDK (exceto se `JDK_PROVISIONING_VERSION` estiver fixado no `.env` do agente). O JDK é provisionado **antes** do WildFly; se falhar, o WildFly não é provisionado no ciclo |
| `agentVersion` | string\|null | Versão desejada do próprio `wonderagent.exe`. Opcional (`null` desativa auto-update neste ciclo) |
| `agentUrl` | string\|null | URL de download do novo `wonderagent.exe` para auto-update |
| `agentSha256` | string\|null | Checksum SHA-256 (64 hex) do novo `wonderagent.exe` (**obrigatório** quando `agentVersion`/`agentUrl` são enviados) |
| `deployConfig` | object | Parâmetros de deploy e health check |

**Erros:**
- `404`: clientId não cadastrado
- `401`: token inválido ou expirado

---

## POST /api/v1/agents/{clientId}/status

Relatório de estado enviado pelo agente a cada ciclo de poll.

**Body:**
```json
{
  "reportedAt": "2026-04-24T10:30:00Z",
  "runtimeState": "UP_TO_DATE",
  "installedVersion": "2.45.1",
  "healthy": true,
  "lastDeployAt": "2026-04-23T14:22:00Z",
  "lastDeployResult": "SUCCESS",
  "agentVersion": "1.0.0",
  "dbVersion": "42",
  "jdkVersion": "25.0.2"
}
```

**Campos:**

| Campo | Tipo | Descrição |
|---|---|---|
| `reportedAt` | string (ISO 8601) | Instante do relatório |
| `runtimeState` | string | Estado atual do runtime (`RUNNING`, `STOPPED`, etc.) |
| `installedVersion` | string | Versão do WAR instalada |
| `healthy` | boolean | Resultado do último health check |
| `lastDeployAt` | string\|null | Instante do último deploy |
| `lastDeployResult` | string\|null | `"SUCCESS"`, `"FAILURE"` ou `null` se nunca deployou |
| `agentVersion` | string | Versão do próprio agente |
| `dbVersion` | string\|null | Valor de `gerenciador.id_versaodb` lido do Oracle local. `null` se banco não configurado. O servidor central usa este valor para compor a versão correta do WAR no formato `1.<dbVersion>.<patch>` |
| `jdkVersion` | string\|null | Versão do JDK provisionado pelo agente e apontado pelo `JAVA_HOME` do WildFly. `null` se o agente não gerencia o JDK |

**Resposta:** `204 No Content`

---

## POST /api/v1/agents/{clientId}/deploy-results

Detalhe de uma tentativa de deploy. Enviado apenas quando o resultado muda
(sucesso ou falha) — não a cada ciclo.

**Body:**
```json
{
  "deployedAt": "2026-04-24T10:31:00Z",
  "version": "2.45.1",
  "success": true,
  "durationSeconds": 47,
  "stateBefore": "RUNNING",
  "stateAfter": "RUNNING",
  "failureReason": null
}
```

**Resposta:** `204 No Content`

---

## Download de artefatos

O agente baixa diretamente do Reposilite — não passa pelo servidor central.
Usa zsync para delta-transfer (baixa apenas o diff em relação ao arquivo local existente).

**WAR do wnfe:**
```
GET {warUrl}                      # campo do desired-state
GET {warUrl}.zsync                # arquivo de controle zsync
```

**WildFly provisionado** (quando `wildflyVersion != null`):
```
GET {download.repository.url}/{wildfly.provisioning.repo-path}/br/com/wonder/
    wildfly-provisioning/{version}/wildfly-provisioning-{version}-dist.zip
GET {mesmo-path}.zsync
```

**JDK do WildFly** (quando `jdkVersion != null` ou `JDK_PROVISIONING_VERSION` fixado):
```
GET {download.repository.url}/{jdk.provisioning.repo-path}/br/com/wonder/jdk/
    graalvm-community/{version}/graalvm-community-{version}-{windows-x64.zip|linux-x64.tar.gz}
GET {mesmo-path}.sha1             # gerado pelo mvn deploy — valida o download
```
Sem zsync: o pacote é baixado inteiro (muda raramente). Publicação: `scripts/publish-graalvm.sh`
(ver [operations/publishing-jdk.md](../operations/publishing-jdk.md)).

Autenticação: `download.repository.username` / `download.repository.password` (configurados via `.env`).
Arquivo de controle zsync deve estar publicado junto ao artefato principal no Reposilite.

---

## clientId

Identificador único e imutável de cada instalação. Um cliente com duas instalações
de produção tem dois `clientId` distintos. Gerado no onboarding e gravado em
`application.yaml` como `agent.client-id`.

## JWT

Token de longa duração por instalação. Gerado pelo servidor central no onboarding.
Configurado em `agent.jwt-token`. Revogação granular: comprometer um token não afeta outros.
