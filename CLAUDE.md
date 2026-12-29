# CLAUDE.md — WonderAgent

Guia para Claude Code ao trabalhar neste repositório.

## O que é

Agente pull de deploy on-premises para servidores Windows de clientes da Wonder.
Roda como serviço Windows (GraalVM Native Image — sem JVM), busca periodicamente
o estado desejado de um servidor central via HTTPS e aplica atualizações de forma autônoma.

Contexto mais amplo: a Wonder mantém múltiplas instalações on-premises (WildFly + Oracle)
em servidores Windows de clientes. O acesso é indireto (RDP, às vezes com VPN por cliente)
— ferramentas push como Ansible não são viáveis. O agente resolve isso com modelo pull.

## Decisões já tomadas (não reabrir sem motivo)

- **Pull model**: o agente inicia toda comunicação. Servidor central nunca conecta no agente.
- **GraalVM Native Image**: `.exe` único, sem JVM no servidor do cliente.
- **Quarkus**: framework base — Native Image first-class, CDI familiar, serve como lab de migração futura do app principal (wnfe).
- **Windows 64**: única plataforma alvo.
- **WinSW**: gerencia o `.exe` (e opcionalmente o WildFly) como serviço Windows (substituiu o NSSM).
- **Instalador Inno Setup**: `packaging/windows/wonderagent.iss` gera instalador `.exe` único com wizard gráfico.
- **Sem container**: certificados A3 (PKCS#11) usam keystore nativa do Windows — container não é viável.
- **Java 21**: versão do compilador para este projeto.

## Restrições importantes

- Certificados A3 via PKCS#11 com keystore nativa do Windows impedem containerização.
- Auto-update do `wonderagent.exe` via `AgentSelfUpdater` (PowerShell desacoplado com backup e rollback automático), disparado por `DesiredState.agentVersion`/`agentUrl` ou `wonderagent self-update`.
- Toda comunicação com o servidor central é HTTPS de saída (porta 443) — sem porta de entrada aberta no servidor do cliente.

## Estrutura do projeto

Projeto Maven único (sem sub-módulos). Pacotes Java sob `src/main/java/br/com/wonder/agent/`:

```
model/        ← DTOs, enums, interfaces, FileChecksum
model/driver/ ← interface RuntimeDriver
central/      ← CentralClient REST (MicroProfile Rest Client)
core/         ← StateMachine, DeployPipeline, AgentOrchestrator (poll loop)
driver/       ← WildflyDriver, DriverProducer (+ futuros QuarkusDriver, ProxyDriver)
cli/command/  ← Entry point Picocli (WonderAgentCommand, Main)
```

## Estado atual da implementação

### Implementado
- Interfaces e DTOs completos em `model/`
- `StateMachine` com `detectAndRecover()`
- `DeployPipeline` com sequência completa (stop → deploy → start → healthCheck)
- `AgentOrchestrator` com `@Scheduled` poll loop
- `WildflyDriver` com detecção via management API (porta 9990), deploy por cópia de arquivo, start/stop via CLI e `forceKill` via `taskkill`
- `CentralClient` MicroProfile Rest Client
- `WonderAgentCommand` com todos os subcomandos Picocli
- `application.yaml` com todas as propriedades documentadas
- Profile `native` no `pom.xml` para build do `.exe`
- `ArtifactDownloader` com download via zsync (delta transfer) de S3 público
- `DatabaseVersionReader` com leitura de `gerenciador.id_versaodb` via `DriverManager` direto (sem Agroal/pool); usa `quarkus-jdbc-oracle` apenas para incluir o driver Oracle no Native Image corretamente; retorna `Optional.empty()` sem exceção se banco não configurado
- `AgentStatusReport` inclui campo `dbVersion` — enviado ao servidor central para que ele componha a versão do WAR no formato `1.<dbVersion>.<patch>` (branch `wildfly`)
- Conexão Oracle configurável via `.env`: `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` — mapeados para propriedades `db.*` no `application.yaml`; leitura ignorada quando `DB_URL` está vazio
- Credenciais de banco do `.env` do agente são propagadas para `{wildfly.home}/.env` (`DB_URL`, `DB_USER`, `DB_PASSWORD`) em todo provisionamento — inclusive `apply-server`; o `.env` do agente é a fonte da verdade e o upsert preserva as demais linhas. O usuário admin da management API é recriado quando a extração do ZIP zera o `mgmt-users.properties`
- Provisionamento do JDK do WildFly (`JdkProvisioner`): GraalVM Community publicada no Reposilite por `scripts/publish-graalvm.sh` como `br.com.wonder.jdk:graalvm-community:<v>` (classifiers `windows-x64` .zip / `linux-x64` .tar.gz, validada pelo `.sha1` do Maven). Versão: `JDK_PROVISIONING_VERSION` > `DesiredState.jdkVersion` > latest (só nos comandos manuais). Instala em `{agent.home}/jdk/graalvm-community-<v>` (staging + `java -version`, sem sobrescrever no lugar, mantém atual + anterior) e grava `JAVA_HOME` no `{wildfly.home}/.env`. É pré-requisito do WildFly: provisionado antes, e falha impede o provisionamento do WildFly no ciclo; se o `JAVA_HOME` muda com o WildFly rodando, o poll o reinicia. No Linux a extração usa o `tar` do sistema (symlinks). Extração ZIP compartilhada em `ArchiveExtractor`
- `DriverProducer` com seleção de driver via CDI `Instance<RuntimeDriver>` + `@Named`
- Comandos `install` e `uninstall` via **WinSW** (`WinSwServiceManager`) com suporte opcional ao serviço Windows do WildFly (`--with-wildfly`)
- Conta de logon do serviço (`install --service-account`, `ServiceAccount`): `LocalSystem` ou usuário específico (certificado A3 no perfil do usuário do desktop). Aplicada aos dois serviços (agente e WildFly). `<serviceaccount>` WinSW v2 com `allowservicelogon`; a senha só fica no XML durante o `install`. Sem senha, um registro existente com usuário é preservado (sem uninstall/install). A conta recebe controle dos serviços via `sc sdset` (agente não-admin controla WildFly/self-update)
- ACLs: além de SYSTEM/Administradores, as contas em `agent.acl.principals` (usuário do serviço + usuário que instalou; `init --acl-principal`, mesclado pelo `install`) recebem Controle Total na pasta, `.env` e `.ui-token`; `restrictDirectoryPermissions`/`restrictSecretFilePermissions` em runtime leem essa lista via `agent.home`. O instalador pergunta pasta (validada: vazia ou instalação existente) e conta (validada via `LogonUser`)
- Comando `init` (interativo e `--non-interactive`) via `AgentConfigInitializer` + instalador Windows Inno Setup (`packaging/windows/`)
- Painel Web local embutido (`LocalWebUiServer` usando `jdk.httpserver`, estritamente em `127.0.0.1:9898`, sem dependências extras) — ativo em modo serviço e via `wonderagent ui`; o card de logs mostra `agent.log`, `server.log` do WildFly e stdout/stderr do wrapper WinSW do WildFly (`/api/logs?source=`, lista fechada)
- Auto-update do agente (`AgentSelfUpdater`) com validação SHA-256 e rollback automático via PowerShell (`DesiredState.agentVersion`/`agentUrl`/`agentSha256` e comando `self-update`)
- Detecção de PID no Windows via PowerShell CIM (`Get-CimInstance Win32_Process`), com fallback `wmic` para Windows legado
- Comando `config show` implementado via `ConfigProvider`
- `Main.main()` detecta `./application.yaml` no diretório de trabalho atual e, caso ausente no CWD, faz fallback automático para `application.yaml` e `.env` no diretório do próprio `wonderagent.exe` (via `ExecutableDirDotEnvConfigSourceProvider` e `wonder.default.home`). O YAML externo é registrado por `ExternalYamlConfigSourceProvider` (sysprop `wonder.config.location`, ordinal 260) e **não** via `quarkus.config.locations` — com esta o YAML ganhava do `.env`/env vars e os valores literais gravados pelo `init` não podiam ser sobrescritos. Isso permite tanto o boot do serviço WinSW quanto execução manual por caminho completo fora de `C:\ProgramData\WonderAgent`
- `reflect-config.json`, `resource-config.json`, `proxy-config.json` e `native-image.properties` em `src/main/resources/META-INF/native-image/br.com.wonder/wonderagent/`
- Índice Jandex gerado via `jandex-maven-plugin` 3.1.7
- `@TopCommand` + `@Dependent` + `@Unremovable` em todos os subcomandos Picocli (`@Dependent` evita client proxy do CDI que faz o Picocli gravar `@Option`/`@Parameters` no proxy em vez da instância real; `@Unremovable` evita remoção em build-time)
- `@RestClient` no injection point `AgentOrchestrator#centralClient`
- `@Typed(WildflyDriver.class)` em `WildflyDriver` evita ambiguidade CDI; por isso `DriverProducer` injeta `Instance<WildflyDriver>` (tipo concreto) em vez de `Instance<RuntimeDriver>`
- `.env` do agente é lido pelo Quarkus no formato `java.util.Properties`: `AgentConfigInitializer.writeEnvFile` escapa `\` → `\\` nos valores gerenciados (o `.env` do WildFly não usa escape — é lido por cmd/bash)
- `install --with-wildfly` registra o serviço WildFly antes do `WonderAgent` (o primeiro poll roda imediatamente após o start)
- Propriedades opcionais que podem ser string vazia usam `Optional<String>` — SmallRye Config rejeita `String` com valor `""` (ex: `download.repository.password`)
- `agent.poll-interval` como ISO 8601 duration (ex: `PT300S`) — `@Scheduled` não aceita concatenação de placeholder
- Build Native Image validado no Linux: `mvn clean package -Pnative` → binário Linux funcional em ~45s

- **Cadastro automático** (`core/identity/`): `EnrollmentService` faz `POST /api/v1/enroll` (header `X-Enroll-Key`) quando `client-id` está vazio/`CONFIGURE-ME` e há `AGENT_ENROLL_KEY`; grava `agent.client-id` no YAML e `AGENT_JWT_TOKEN` no `.env` e remove a chave. Chamado pelo `init` (falha sem rede = aviso), por `wonderagent enroll` e no início de cada poll enquanto pendente. `AgentIdentity` guarda clientId/token mutáveis (sem reiniciar o serviço) e é a fonte para `HttpCentralClient` e `AgentSelfUpdater`. `ServerInfoCollector` (hostname, IPs, SO, `MachineGuid`/`/etc/machine-id`, versões, `dbHost` sem credenciais) vai em todo status. `AgentConfigLocation.configDir` acha a pasta do YAML/.env em uso
- `fetchDesiredState` retorna `Optional` — `204` do central = instalação sem versão definida (ciclo com sucesso, só reporta status)
- **Instalador com acesso embutido**: `build-installer.ps1` lê `installer-secrets.ps1` (gitignored) ou `WONDER_INSTALLER_*` e passa `/DCentralUrl /DEnrollKey /DRepoUrl /DRepoUser /DRepoPassword` ao ISCC; páginas de nome da instalação, conectividade (offline / avançado) e pacote offline. Segredos só por variável de ambiente (`INIT_ENROLL_KEY`, `INIT_REPO_PASSWORD`)
- **Instalação parcial** (`core/db/`): `DatabaseVersionReader.probe()` → `DbProbe` (`NOT_CONFIGURED`/`UNREACHABLE`/`NO_VERSION`/`OK`, timeout 10s). Com `agent.deploy.require-db=true` (padrão) o poll provisiona e baixa, mas retém o deploy com `pendingReason=AGUARDANDO_BANCO` (sucesso, sem deploy-result). `DatabaseConfigService` grava/testa credenciais (painel `/api/db*`, CLI `db-config`/`db-check`) e propaga ao WildFly
- **Modo offline** (`agent.mode=offline`, `core/offline/`): pacote `wonder-bundle-*.zip` (`model/bundle/BundleManifest`, SHA-256 por arquivo, manifesto validado antes de tocar no cache). `BundleImporter` copia para `download.temp-dir` com os nomes do modo online e grava `{agent.home}/offline/desired-state.json`; o poll usa `applyFromCache` e o mesmo pipeline/gate do banco; `OfflineStore` guarda status e últimos 200 deploys para `report export`. `BundleCreator` (`bundle create`) monta pacotes a partir do Reposilite. Painel: upload `/api/bundle/import`, `/api/offline/report`. Formato compartilhado com o dashboard do wonder-central — documentado em `docs/api/central-api.md` e `docs/operations/offline.md`

- **Aplicações adicionais** (probuswebr2, WMobileServer): `DesiredState.additionalArtifacts` → `checkExtras` no `AgentOrchestrator` → `DeployPipeline.executeAll` (um único stop/start com o WAR principal, resultados separados). `artifactId` = nome do WAR = contexto, validado em `AdditionalArtifact` (vem da rede e vira nome de arquivo). Marcador `.wonder-extra-<id>.json`; cache em `{temp-dir}/extras/` (na raiz o CLI `deploy` instalaria a adicional como `wnfe.war`). Falha de adicional **nunca** afeta o wnfe nem gera `PARTIAL`; desligar no central não remove o WAR. Pacote offline: tipo `extra-war`, `formatVersion` 2 só quando há adicionais. O WAR atual do R2 ainda não roda no WildFly 36 — ver `docs/operations/additional-apps.md`

### Pendente / TODOs principais
- `QuarkusDriver`: placeholder documentado em `docs/drivers/quarkus-driver.md`
- `ProxyDriver`: placeholder documentado em `docs/drivers/proxy-driver.md`

## Convenções do projeto

- `detectState()` nunca lança exceção e nunca tem efeitos colaterais
- Nenhuma ação de deploy ocorre sem `StateMachine.detectAndRecover()` prévio
- Versão instalada é persistida em `.wonder-version` no diretório de deploy
- Toda comunicação com o servidor central usa `Authorization: Bearer <jwt-token>` (exceto `/api/v1/enroll`, por `X-Enroll-Key`)
- Mudanças de contrato (DTOs de status/cadastro, pacote offline, relatório) são feitas junto no wonder-central, que espelha os records
- Logs em `C:\ProgramData\WonderAgent\logs\agent.log`
- Configuração em `C:\ProgramData\WonderAgent\application.yaml`

## Documentação

Leia `docs/INDEX.md` primeiro — contém mapa de todos os documentos com descrição
de quando consultar cada um. Documentação estruturada em:
- `docs/architecture/` — visão geral, state machine, driver interface, ADRs
- `docs/api/` — contrato da API central, referência CLI
- `docs/drivers/` — um arquivo por driver
- `docs/operations/` — instalação, configuração, troubleshooting
- `docs/development/` — build, testes, como adicionar driver

## Contexto do projeto principal (wnfe)

O `wonderagent` faz deploy do app `wnfe`, que é:
- Java multi-módulos (WildFly 36 + Oracle), WAR deploy em `/probusweb`
- Branch `richfaces_less` removendo RichFaces em favor de JSF nativo + OmniFaces
- Repo em `~/JavaApp/wnfe_wildfly`

O wonderagent não depende do wnfe — são projetos separados.

## Build

```bash
# JVM (desenvolvimento — Linux ou Windows)
mvn clean package -Dmaven.test.skip=true

# Native Image no Linux (validação — gera binário Linux)
mvn clean package -Pnative -Dmaven.test.skip=true

# Native Image no Windows (produção — gera .exe)
# Dentro do x64 Native Tools Command Prompt for VS 2022:
mvn clean package -Pnative -Dmaven.test.skip=true
```

Ver `docs/development/building.md` para pré-requisitos e troubleshooting.
