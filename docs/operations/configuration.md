# Configuração — Referência do application.yaml

Localização padrão: `C:\ProgramData\WonderAgent\application.yaml`

> **Carregamento automático:** `Main.main()` verifica se existe `./application.yaml` no diretório de trabalho atual antes do boot do Quarkus (quando `quarkus.config.locations` / `QUARKUS_CONFIG_LOCATIONS` não estão definidos) e o registra via `ExternalYamlConfigSourceProvider` com ordinal 260, abaixo do `.env` (295) e das variáveis de ambiente (300) e, caso ausente no diretório atual, faz fallback automático para o `application.yaml` e `.env` ao lado do próprio `wonderagent.exe` (ajustando também o `agent.home` padrão). Assim, tanto o serviço WinSW (`<workingdirectory>C:\ProgramData\WonderAgent</workingdirectory>`) quanto invocações manuais por caminho completo a partir de outro diretório (ex.: `C:\Windows\System32> C:\ProgramData\WonderAgent\wonderagent.exe status`) carregam a configuração da instalação sem flags extras.

---

## Estrutura de diretórios

Tudo deriva de `agent.home`. A estrutura padrão após instalação (com ACL restrita a `SYSTEM` e `Administradores`):

```
C:\ProgramData\WonderAgent\          ← agent.home
  wonderagent.exe
  WonderAgentService.exe / .xml      ← wrapper WinSW do agente
  WildFlyService.exe / .xml          ← wrapper WinSW do WildFly (quando service-mode=true)
  wildfly-service-launcher.cmd       ← carrega {wildfly.home}\.env antes do standalone.bat
  application.yaml
  .env                               ← segredos e ambiente do agente (ACL: SYSTEM + Administradores)
  .ui-token                          ← token de autenticação do painel web local (ACL: SYSTEM + Administradores)
  .boot-healthy                      ← marcador gravado após boot completo (validação do self-update)
  logs\
    agent.log                        ← quarkus.log.file.path
    self-update.log                  ← log de auto-atualização do agente
  downloads\                         ← download.temp-dir
    wnfe-war-2.x.war                 ← cache para delta zsync
    wildfly-provisioning-x-dist.zip  ← cache para delta zsync do WildFly
    graalvm-community-x-windows-x64.zip (+ .sha1) ← cache do JDK (download-server / apply-server)
  jdk\                               ← jdk.provisioning.home
    .current                         ← caminho do JDK em uso (apontado pelo JAVA_HOME do WildFly)
    graalvm-community-25.0.2\        ← uma pasta por versão; mantidas a atual e a anterior
      .jdk-version / .jdk-sha1
      bin\java.exe
  wildfly\                           ← driver.wildfly.home
    .wildfly-version                 ← versão lógica do WildFly instalado
    .wildfly-sha1                    ← SHA-1 do ZIP instalado (detecção de nova build)
    .env                             ← variáveis do WildFly (geradas no provisionamento):
                                       DB_URL, DB_USER, DB_PASSWORD, WILDFLY_MGMT_USER, WILDFLY_MGMT_PASSWORD,
                                       JAVA_HOME (JDK provisionado)
    bin\
    standalone\
      deployments\                   ← driver.wildfly.deploy-path
        .wonder-version              ← versão do WAR instalado
```

Para instalar o WildFly em outro lugar, basta sobrescrever `driver.wildfly.home`
no `application.yaml` — os demais caminhos que derivam dele se ajustam automaticamente,
e atualizações via `wonderagent init` / instalador preservam esse valor e quaisquer chaves customizadas
(observação: como o merge regrava a árvore YAML estruturada, comentários `#` manuais dentro do `application.yaml` não são mantidos).

---

## .env — segredos e substituições de ambiente

Variáveis lidas pelo agente na inicialização. Localização:
`C:\ProgramData\WonderAgent\.env`

> **Precedência:** propriedades de sistema (`-D`) > variáveis de ambiente > `.env` > `application.yaml`
> da instalação > `application.yaml` embutido no executável. Qualquer chave do `application.yaml` pode ser
> sobrescrita no `.env` pelo nome em formato de variável de ambiente: maiúsculas, com `.` e `-` trocados
> por `_` (ex: `agent.central-url` → `AGENT_CENTRAL_URL=http://192.168.254.174:8090`). Isso vale também para
> os valores literais que o `init`/instalador grava no YAML (`client-id`, `central-url`, `poll-interval`...).
> Reinicie o serviço após editar o `.env`.

> **Barra invertida em valores:** o Quarkus lê este arquivo no formato `java.util.Properties`, em que `\` é
> caractere de escape (`ab\cd` seria lido como `abcd`). O `wonderagent init` e o instalador já gravam
> os segredos escapados (`\` → `\\`). Ao editar o `.env` manualmente, escreva `\\` para cada `\`
> literal. O `.env` do WildFly (`{driver.wildfly.home}\.env`) **não** usa esse escape — é lido pelo
> `cmd.exe`/bash e recebe o valor já resolvido.

```env
# Token de autenticação no servidor central — gravado pelo cadastro automático
# (ou informado manualmente no cadastro pelo dashboard)
AGENT_JWT_TOKEN=eyJhbGciOiJIUzI1NiJ9...

# Cadastro automático pendente (pré-instalação sem rede): o agente tenta a cada ciclo
# e remove a chave após cadastrar
# AGENT_ENROLL_KEY=<chave de cadastro>
# AGENT_DISPLAY_NAME=Cliente X - Produção

# online (padrão) | offline (sem central/Reposilite; atualizações por pacote — ver offline.md)
# AGENT_MODE=online

# Segura o deploy do WAR enquanto o banco não responde (padrão true)
# AGENT_DEPLOY_REQUIRE_DB=true

# Credenciais do Reposilite
WONDER_REPO_USERNAME=wnfe-deploy
WONDER_REPO_PASSWORD=senha-aqui

# Modo serviço Windows para o WildFly
WILDFLY_SERVICE_MODE=true
WILDFLY_SERVICE_NAME=WildFly

# Painel web local (127.0.0.1) e auto-update do agente (opcionais)
# AGENT_UI_ENABLED=true
# AGENT_UI_PORT=9898
# AGENT_SELF_UPDATE_ENABLED=true

# Conexão Oracle para leitura de gerenciador.id_versaodb (opcional).
# Se ausente, dbVersion é enviado como null ao servidor central.
# DB_URL=jdbc:oracle:thin:@//localhost:1521/ORCL
# DB_USERNAME=usuario
# DB_PASSWORD=senha

# Fixa uma versão específica do WildFly provisionado (opcional).
# Se ausente, usa a versão enviada pelo servidor central.
# WILDFLY_PROVISIONING_VERSION=1.0.0-SNAPSHOT

# Fixa a versão do JDK (GraalVM) do WildFly (opcional).
# Se ausente, usa jdkVersion enviado pelo servidor central.
# JDK_PROVISIONING_VERSION=25.0.2
```

---

## agent.*

| Propriedade | Obrigatório | Padrão | Descrição |
|---|---|---|---|
| `agent.home` | Não | `${user.dir}/wonderagent-data` (`C:/ProgramData/WonderAgent` no `init`) | Raiz de logs, downloads e WildFly padrão |
| `agent.client-id` | Sim¹ | — | Identificador único desta instalação. Vazio/`CONFIGURE-ME` + `agent.enroll-key` = cadastro automático |
| `agent.central-url` | Sim | `https://deploy.wonder.com.br` | URL base do servidor central Wonder. Gravada literalmente pelo `init`; sobrescreva com `AGENT_CENTRAL_URL` no `.env` (`CENTRAL_URL` só vale quando o YAML mantém o placeholder `${CENTRAL_URL:...}`) |
| `agent.jwt-token` | Sim¹ | `` | Token JWT desta instalação (`AGENT_JWT_TOKEN` no `.env`) |
| `agent.enroll-key` | Não | `` | Chave de cadastro automático (`AGENT_ENROLL_KEY`); removida do `.env` após o cadastro |
| `agent.display-name` | Não | `` | Nome enviado no cadastro (`AGENT_DISPLAY_NAME`); vazio = hostname |
| `agent.mode` | Não | `online` | `online` ou `offline` (`AGENT_MODE`). Offline: não fala com central/Reposilite, sem auto-update; usa o pacote importado ([offline.md](offline.md)) |
| `agent.deploy.require-db` | Não | `true` | Segura o deploy do WAR enquanto o banco não estiver `OK` (status `AGUARDANDO_BANCO`, não é falha). JDK/WildFly são provisionados e o WAR fica em cache (`AGENT_DEPLOY_REQUIRE_DB`) |
| `agent.poll-interval` | Não | `PT300S` | Intervalo entre ciclos (ISO 8601: `PT30S`, `PT5M`) |
| `agent.version` | Não | `@agent.build.version@` | Versão empacotada no build Maven (não alterar manualmente) |
| `agent.ui.enabled` | Não | `true` | Habilita o painel web local em `127.0.0.1` (`AGENT_UI_ENABLED`) |
| `agent.ui.port` | Não | `9898` | Porta loopback do painel web local (`AGENT_UI_PORT`) |
| `agent.self-update.enabled` | Não | `true` | Habilita auto-atualização automática do `wonderagent.exe` (`AGENT_SELF_UPDATE_ENABLED`) |

¹ Obrigatórios no modo online após o cadastro; com o cadastro automático são preenchidos pelo agente
(`enroll` / `init --enroll-key`). Dispensáveis no modo offline.

---

## driver.wildfly.*

| Propriedade | Obrigatório | Padrão | Descrição |
|---|---|---|---|
| `driver.wildfly.home` | Não | `${agent.home}/wildfly` | Diretório raiz do WildFly |
| `driver.wildfly.management-port` | Não | `9990` | Porta da management API |
| `driver.wildfly.deploy-path` | Não | `${driver.wildfly.home}/standalone/deployments` | Diretório de deployments |
| `driver.wildfly.artifact-name` | Sim | `wnfe.war` | Nome do arquivo WAR |
| `driver.wildfly.start-timeout-seconds` | Não | `300` | Timeout para confirmar `RUNNING` após start |
| `driver.wildfly.stop-timeout-seconds` | Não | `60` | Timeout para confirmar `STOPPED` após stop |
| `driver.wildfly.health-check-url` | Sim | — | URL para health check HTTP |
| `driver.wildfly.health-check-timeout-seconds` | Não | `10` | Timeout por tentativa de health check HTTP |
| `driver.wildfly.health-check-retries` | Não | `6` | Tentativas de health check pós-deploy (pausa de 10s entre elas) |
| `driver.wildfly.service-mode` | Não | `false` (`true` no `init`) | `true`: inicia/para via serviço do SO (`WILDFLY_SERVICE_MODE`); `false`: usa `standalone.bat`/`.sh` |
| `driver.wildfly.service-name` | Não | `WildFly` | Nome do serviço Windows/systemd do WildFly (`WILDFLY_SERVICE_NAME`) |

---

## quarkus.log.*

| Propriedade | Padrão | Descrição |
|---|---|---|
| `quarkus.log.level` | `INFO` | Nível de log global |
| `quarkus.log.file.enable` | `true` | Habilita log em arquivo |
| `quarkus.log.file.path` | `${agent.home}/logs/agent.log` | Caminho do arquivo de log |
| `quarkus.log.file.rotation.max-file-size` | `50M` | Tamanho máximo por arquivo |
| `quarkus.log.file.rotation.max-backup-index` | `5` | Número de backups |

---

## download.*

| Propriedade | Padrão | Descrição |
|---|---|---|
| `download.temp-dir` | `${agent.home}/downloads` | Diretório para arquivos baixados (WAR, ZIP do WildFly e staging do auto-update) |
| `download.max-retries` | `3` | Tentativas em caso de falha |
| `download.connect-timeout-seconds` | `30` | Timeout de conexão |
| `download.read-timeout-seconds` | `120` | Timeout de leitura |
| `download.repository.url` | `http://192.168.0.86:8082` | URL base do Reposilite |
| `download.repository.username` | `wnfe-deploy` | Usuário read-only (`WONDER_REPO_USERNAME`) |
| `download.repository.password` | `${WONDER_REPO_PASSWORD:}` | Senha (lida do `.env`) |

---

## wildfly.provisioning.*

Controla o download e instalação automática do WildFly provisionado.
Só é ativado quando o servidor central envia `wildflyVersion != null` no desired-state.

| Propriedade | Padrão | Descrição |
|---|---|---|
| `wildfly.provisioning.repo-path` | `wnfe-releases` | Repositório no Reposilite |
| `wildfly.provisioning.fixed-version` | `` (vazio) | Fixa uma versão específica. Se vazio, usa a versão do servidor central. Configurável via `WILDFLY_PROVISIONING_VERSION` no `.env` |

O ZIP é publicado no Reposilite como:
```
{repo-path}/br/com/wonder/wildfly-provisioning/{version}/wildfly-provisioning-{version}-dist.zip
```

Após extração, o WildFly é instalado diretamente em `driver.wildfly.home`.
A versão instalada é rastreada em `driver.wildfly.home/.wildfly-version`.

A detecção de nova build usa o SHA-1 do arquivo `.zsync` remoto do ZIP, comparado com
`.wildfly-sha1` local — o mesmo mecanismo usado para o WAR. Assim, uma nova build do mesmo
SNAPSHOT é detectada e instalada mesmo que a versão lógica não tenha mudado.
Se o SHA-1 remoto estiver indisponível, o agente confia na versão lógica em `.wildfly-version`.

---

## jdk.provisioning.*

Controla o download e instalação do JDK (GraalVM Community) que roda o WildFly.
Ativado quando o servidor central envia `jdkVersion != null` ou quando `JDK_PROVISIONING_VERSION`
está fixado no `.env`. O JDK é **pré-requisito** do WildFly: é provisionado antes dele e, se falhar,
o WildFly não é provisionado no ciclo.

| Propriedade | Padrão | Descrição |
|---|---|---|
| `jdk.provisioning.home` | `${agent.home}/jdk` | Raiz das instalações de JDK |
| `jdk.provisioning.repo-path` | `wnfe-releases` | Repositório no Reposilite |
| `jdk.provisioning.group-path` | `br/com/wonder/jdk` | groupId em formato de caminho |
| `jdk.provisioning.artifact-id` | `graalvm-community` | artifactId publicado |
| `jdk.provisioning.fixed-version` | `` (vazio) | Fixa a versão. Configurável via `JDK_PROVISIONING_VERSION` no `.env` |

Publicado no Reposilite (por `scripts/publish-graalvm.sh`, ver [publishing-jdk.md](publishing-jdk.md)) como:
```
{repo-path}/br/com/wonder/jdk/graalvm-community/{version}/graalvm-community-{version}-windows-x64.zip
{repo-path}/br/com/wonder/jdk/graalvm-community/{version}/graalvm-community-{version}-linux-x64.tar.gz
```

Funcionamento:
- O download é validado pelo `.sha1` publicado pelo Maven; o mesmo SHA-1 detecta republicação da mesma versão.
- Cada versão é extraída em `{home}\graalvm-community-<versão>` (via pasta `.staging-*` + `java -version`
  antes de ativar). Nada é sobrescrito no lugar, então a instalação não exige parar o WildFly.
- A ativação grava `JAVA_HOME` no `{driver.wildfly.home}\.env` — lido pelo driver, pelo
  `wildfly-service-launcher.cmd` (WinSW) e pelos scripts init.d. Se o WildFly estava rodando, o ciclo de
  poll o reinicia (ou o próprio deploy do WAR, se houver um).
- São mantidas a versão atual e a anterior (rollback manual: editar `JAVA_HOME` no `.env` do WildFly);
  as demais são removidas (best-effort — no Windows uma pasta ainda em uso fica para a próxima limpeza).
- No Linux, a extração usa o `tar` do sistema (preserva symlinks e permissões).

---

## db.*

Conexão Oracle local para leitura de `gerenciador.id_versaodb`.
O valor é enviado ao servidor central no `AgentStatusReport` para que ele possa
compor a versão correta do WAR no formato `1.<dbVersion>.<patch>`.

Se `db.url` estiver vazio, a leitura é silenciosamente ignorada e `dbVersion` é `null` no report.

| Propriedade | Obrigatório | Padrão | Descrição |
|---|---|---|---|
| `db.url` | Não | `` (vazio) | JDBC URL do Oracle local. Ex: `jdbc:oracle:thin:@//localhost:1521/ORCL`. Lido de `${DB_URL}` no `.env` |
| `db.username` | Não | `` (vazio) | Usuário Oracle. Lido de `${DB_USERNAME}` no `.env` |
| `db.password` | Não | `` (vazio) | Senha Oracle. Lido de `${DB_PASSWORD}` no `.env` |

### Propagação para o WildFly

A cada provisionamento (`provisionar`, `apply-server` ou provisionamento automático
no poll loop) essas credenciais são gravadas no `.env` do WildFly
(`{driver.wildfly.home}\.env`), que o driver (ou `wildfly-service-launcher.cmd` em modo serviço)
carrega como variáveis de ambiente antes de iniciar o servidor — é assim que o `standalone.xml`
provisionado resolve o datasource:

| `.env` do agente | `.env` do WildFly |
|---|---|
| `DB_URL` | `DB_URL` |
| `DB_USERNAME` | `DB_USER` (nome esperado pelo `standalone.xml`) |
| `DB_PASSWORD` | `DB_PASSWORD` |

O `.env` do agente é a fonte da verdade: valores alterados nele sobrescrevem os do
WildFly no próximo provisionamento. Variáveis vazias ou ausentes no agente não apagam
o que já estiver no `.env` do WildFly, e as demais linhas do arquivo são preservadas.

---

## Exemplo mínimo (instalação padrão)

WildFly em `C:\ProgramData\WonderAgent\wildfly` — segredos ficam no `.env`:

```yaml
agent:
  client-id: "cliente-abc-prod-01"
  central-url: "https://deploy.wonder.com.br"
  home: "C:/ProgramData/WonderAgent"

driver:
  wildfly:
    artifact-name: "wnfe.war"
    health-check-url: "http://localhost:8080/probusweb/seam/resource/probusrest/health"
    service-mode: true
    service-name: "WildFly"
```

## Exemplo com WildFly em caminho customizado

```yaml
agent:
  client-id: "cliente-abc-prod-01"
  central-url: "https://deploy.wonder.com.br"
  home: "C:/ProgramData/WonderAgent"

driver:
  wildfly:
    home: "D:/servidores/wildfly-36"
    artifact-name: "wnfe.war"
    health-check-url: "http://localhost:8080/probusweb/seam/resource/probusrest/health"
    service-mode: true
    service-name: "WonderWildFly"
```
