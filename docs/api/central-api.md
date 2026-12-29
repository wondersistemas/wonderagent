# API do Servidor Central

Endpoints consumidos pelo agente. Todos requerem `Authorization: Bearer <jwt-token>`,
exceto o cadastro (`/api/v1/enroll`, autenticado por chave de cadastro).
Base URL configurada em `agent.central-url`.

---

## POST /api/v1/enroll

Cadastro automático da instalação. Chamado pelo `init` (instalador com acesso embutido),
pelo comando `wonderagent enroll` e, enquanto o cadastro estiver pendente (ex.: pré-instalação
sem rede), no início de cada ciclo de poll. A instalação nasce **ativa** e sem versão definida.

**Header:** `X-Enroll-Key: <chave de cadastro>` — validada contra `wonder.enrollment.keys`
do central (lista separada por vírgula, permite rotação). Sem chaves configuradas no central
o endpoint responde `404`.

**Body:**
```json
{
  "displayName": "Cliente X - Produção",
  "machineId": "4c4c4544-0042-3510-8051-b4c04f4e4433",
  "installDir": "C:\\ProgramData\\WonderAgent",
  "agentVersion": "1.3.0",
  "serverInfo": { "...": "ver ServerInfo abaixo" }
}
```

**Resposta 200:**
```json
{ "clientId": "76a3372d8ea54dd9", "token": "<token>", "name": "Cliente X - Produção" }
```

- Mesma `machineId` + `installDir` (sem diferenciar maiúsculas) de uma instalação ativa →
  **recadastro**: mesmo `clientId`, token novo (o anterior deixa de valer). O nome só é
  trocado se não tiver sido editado no dashboard (`nameSource=agente`).
- `displayName` vazio → o central usa o hostname.
- O agente grava `agent.client-id` no `application.yaml` e `AGENT_JWT_TOKEN` no `.env`
  e remove `AGENT_ENROLL_KEY` do `.env`.

**Erros:** `401` chave inválida · `404` cadastro automático desativado no central.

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
  "additionalArtifacts": [
    {
      "artifactId": "probuswebr2",
      "version": "2.45.713",
      "warUrl": "http://192.168.0.86:8082/wnfe-releases/br/com/wonder/probuswebr2/2.45.713/probuswebr2-2.45.713.war",
      "healthPath": "/probuswebr2/sessions/login"
    }
  ],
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
| `additionalArtifacts` | array\|null | Aplicações adicionais no mesmo runtime. Ausente, vazio ou sem uma aplicação = não gerenciá-la (o que está instalado **não é removido**). `artifactId` (`[A-Za-z0-9_-]`, até 64) é o nome do WAR e o contexto; `healthPath` é relativo ao host de `driver.wildfly.health-check-url`. Definição inválida é ignorada e reportada no status. Ver [additional-apps.md](../operations/additional-apps.md) |

**Resposta 204 (sem corpo):** instalação cadastrada, mas sem desired-state completo no central
(`artifactId`, `version` ou `warUrl` vazios — caso normal logo após o cadastro automático). O agente
reporta o status e não faz nada no ciclo. Ao salvar uma versão manual sem WAR URL, o central compõe
a URL padrão do Reposilite a partir de `artifactId` + versão.

Se a instalação tiver `desiredDbVersion` ou "seguir a versão do banco" ligado, o central resolve
o último patch `2.<dbVersion>.x` no Reposilite a cada consulta.

**Erros:**
- `404`: clientId não cadastrado
- `401`: token inválido ou expirado (o agente orienta a recadastrar com `wonderagent enroll --force`)
- `403`: token de outra instalação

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
  "jdkVersion": "25.0.2",
  "dbStatus": "OK",
  "pendingReason": null,
  "serverInfo": {
    "hostname": "SRV-CLIENTE01",
    "fqdn": "srv-cliente01.cliente.local",
    "ipAddresses": ["10.0.0.15"],
    "osName": "Windows Server 2022",
    "osVersion": "10.0",
    "machineId": "4c4c4544-0042-3510-8051-b4c04f4e4433",
    "installDir": "C:\\ProgramData\\WonderAgent",
    "agentHome": "C:\\ProgramData\\WonderAgent",
    "wildflyHome": "C:\\ProgramData\\WonderAgent\\wildfly",
    "wildflyVersion": "1.1.0",
    "jdkVersion": "25.0.2",
    "dbHost": "//10.0.0.20:1521/ORCL",
    "runAsUser": "SYSTEM",
    "agentMode": "online"
  },
  "artifacts": [
    { "artifactId": "probuswebr2", "installedVersion": "2.45.713", "healthy": true, "healthDetails": null }
  ]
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
| `dbStatus` | string\|null | `NOT_CONFIGURED` (sem `DB_URL`), `UNREACHABLE` (falha de conexão/login, timeout 10s), `NO_VERSION` (conectou, sem `id_versaodb`), `OK` |
| `pendingReason` | string\|null | `AGUARDANDO_BANCO`: há WAR novo, mas o deploy está retido até o banco responder (`agent.deploy.require-db=true`). **Não é falha** — não gera `deploy-results` |
| `serverInfo` | object\|null | Inventário do servidor, coletado a cada ciclo (troca de IP/hostname aparece sozinha no central). `dbHost` nunca inclui usuário/senha. `machineId`: `MachineGuid` do Windows ou `/etc/machine-id` |
| `artifacts` | array\|null | Aplicações adicionais instaladas (mesmo as que o central deixou de gerenciar) e as que falharam antes do deploy neste ciclo (`installedVersion: null`, motivo em `healthDetails`). `null` = agente que ainda não as conhece |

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
  "failureReason": null,
  "artifactId": null
}
```

`artifactId`: `null` = WAR principal; preenchido = aplicação adicional. Nas adicionais, sucesso e falha são
enviados (elas não aparecem em `lastDeployResult`); no WAR principal, só a falha.
`stateBefore`/`stateAfter` são `null` quando a adicional falhou antes de o runtime ser parado.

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

## Pacote offline (`wonder-bundle-*.zip`)

Para servidores sem acesso ao central/Reposilite. Gerado pelo dashboard do central
("Baixar pacote offline" no detalhe da instalação) ou por `wonderagent bundle create`;
importado por `wonderagent bundle import`, pelo painel local ou pelo instalador.
Ver [operations/offline.md](../operations/offline.md).

```
manifest.json
war/<artifactId>-<versão>.war
extra/<artifactId>-<versão>.war          # uma por aplicação adicional
wildfly/wildfly-provisioning-<versão>-dist.zip
jdk/graalvm-community-<versão>-<windows-x64.zip|linux-x64.tar.gz>
```

```json
{
  "formatVersion": 1,
  "createdAt": "2026-12-28T12:00:00Z",
  "createdBy": "wonder-central",
  "clientId": "76a3372d8ea54dd9",
  "installationName": "Cliente X",
  "artifactId": "wnfe-war",
  "version": "2.45.9",
  "wildflyVersion": "1.1.0",
  "jdkVersion": "25.0.2",
  "jdkPlatform": "windows-x64",
  "deployConfig": null,
  "files": [
    { "path": "war/wnfe-war-2.45.9.war", "type": "war", "sha256": "<64 hex>", "size": 123456 }
  ],
  "additionalArtifacts": null
}
```

- Todo componente é opcional (pacote só com WAR é válido); `null` na versão = componente ausente.
- `additionalArtifacts`: `[{artifactId, version, warUrl: null, healthPath}]`, cada uma com exatamente um arquivo
  `type: extra-war` em `extra/<artifactId>-<versão>.war`. Só nesse caso `formatVersion` é `2`; sem
  adicionais continua `1`, aceito por agentes antigos.
- No máximo um arquivo por `type` (`war`, `wildfly`, `jdk`); SHA-256 e tamanho obrigatórios e
  conferidos na importação (arquivo divergente → pacote rejeitado, nada é aplicado).
- `formatVersion` maior que o suportado pelo agente → rejeitado (atualize o agente).
- `jdkPlatform` diferente da plataforma do servidor → rejeitado.
- `clientId` diferente do agente → apenas aviso (pacote de outra instalação).
- O `wonderagent.exe` não vai no pacote: atualização offline do agente = novo instalador.

## Relatório offline (`wonderagent report export`)

JSON importado no dashboard do central ("Importar relatório"); mantém inventário e histórico
de instalações sem rede. Rejeitado se `clientId` for de outra instalação. Reimportar o mesmo
relatório não duplica o histórico (deduplicação por `deployedAt` + `version` + `artifactId`).

```json
{
  "formatVersion": 1,
  "exportedAt": "2026-12-28T12:00:00Z",
  "clientId": "76a3372d8ea54dd9",
  "agentVersion": "1.3.0",
  "status": { "...": "mesmo body do POST /status" },
  "deployResults": [ { "...": "mesmo body do POST /deploy-results (últimos 200)" } ],
  "bundleVersion": "2.45.9",
  "bundleImportedAt": "2026-12-28T12:30:00Z"
}
```

---

## clientId

Identificador único e imutável de cada instalação. Um cliente com duas instalações
de produção tem dois `clientId` distintos. Gerado pelo central no cadastro automático
(`/api/v1/enroll`) ou no cadastro manual do dashboard, e gravado em
`application.yaml` como `agent.client-id`.

## JWT

Token de longa duração por instalação. Gerado pelo servidor central no cadastro.
Configurado em `agent.jwt-token` (`AGENT_JWT_TOKEN` no `.env`). Revogação granular:
comprometer um token não afeta outros. Recadastro na mesma máquina/pasta rotaciona o token.

## Chave de cadastro

Compartilhada, embutida no instalador no build (`packaging/windows/installer-secrets.ps1`,
fora do git). Só permite **criar/recadastrar** instalações — não dá acesso a desired-state
de outras instalações. Para revogar uma chave vazada: remova-a de `WONDER_ENROLLMENT_KEYS`
no central e gere novo instalador.
