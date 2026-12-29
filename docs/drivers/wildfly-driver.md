# WildflyDriver

Driver para WildFly 36 (Windows e Linux). Usa a management API HTTP (porta `9990`, com suporte a Digest Auth) para consultar estado e deployments, e isola a instância pelo caminho completo `{driver.wildfly.home}/jboss-modules.jar`.

## Detecção de estado (`detectState()`)

Sequência sem efeitos colaterais e nunca lança exceção:

```
1. Processo vivo para {wildfly.home}/jboss-modules.jar?  → NÃO: STOPPED
2. socket.connect(localhost:9990, 2s)                    → FALHOU: HUNG
3. GET /management?...name=server-state                  → != "running": HUNG
4. GET /management/deployment/{artifactName}?...status   → "FAILED" ou "STOPPED": PARTIAL
5.                                                       → RUNNING
```

### Localização do PID no Windows e Linux
- Primeiro varre `ProcessHandle.allProcesses()` filtrando linhas de comando que contenham o caminho absoluto exato até `{driver.wildfly.home}\jboss-modules.jar` (evitando falso positivo entre pastas com mesmo prefixo, como `wildfly` vs `wildfly-homolog`).
- No Windows (onde `ProcessHandle.info().commandLine()` frequentemente vem vazio em Native Image ou entre sessões), faz fallback via **PowerShell CIM** (`Get-CimInstance Win32_Process`, compatível com Windows Server 2012 até 2025 / Windows 11 24H2) e fallback secundário via `wmic` para ambientes legados.
- As consultas externas de PID no Windows têm **timeout de 8s** (encerrando subprocessos travados via `destroyForcibly()`) e **cache de PID**: enquanto o PID encontrado continuar vivo (`ProcessHandle.of(pid).isAlive()`), nenhuma nova execução do PowerShell é disparada; resultados negativos são cacheados por 10s (ou invalidados imediatamente se a porta `9990` abrir ou em `start()`/`stop()`/`forceKill()`).

## Deploy

1. Cria backup `{artifactName}.backup-{versaoAnterior}` se já existir WAR instalado.
2. `Files.copy(artifact.localFile, deployPath/artifactName, REPLACE_EXISTING)`.
3. Grava `{deployPath}/.wonder-version` e `{deployPath}/.wonder-sha1`.

O WildFly processa o artefato via deployment scanner (`waitForDeploymentReady` valida `status=OK` com `enabled-time >= deployedAt`). Não depende de `jboss-cli.bat`, que não existe no WildFly slim provisionado.

### Aplicações adicionais

- `stageExtra()` (runtime no ar): valida o `artifactId` (sem ponto nem separador, diferente do WAR principal) e
  copia para `.<artifactId>.staging`, que o scanner ignora.
- `deployExtra()` (runtime parado): move o WAR atual para `<artifactId>.war.backup` (um único backup), publica o
  novo e grava `.wonder-extra-<artifactId>.json` (versão, SHA-1, `healthPath`). Se falhar, devolve o anterior.
- `detectState()` considera **só o WAR principal** ao decidir por `PARTIAL`: uma adicional com falha não pode
  provocar `forceKill`.
- `healthCheckExtra()`: deployment `OK` e HTTP 2xx, 3xx, 401 ou 403. Em falha, inclui o início do `.failed`.

Ver [../operations/additional-apps.md](../operations/additional-apps.md).

## Start / Stop / ForceKill

O comportamento respeita `driver.wildfly.service-mode` e `driver.wildfly.service-name` (padrão `WildFly`):

- **Modo Serviço (`service-mode: true`, padrão em produção Windows com WinSW)**:
  - **start**: `sc start <service-name>` no Windows (`systemctl start` no Linux) → aguarda `RUNNING` até `start-timeout-seconds`. O wrapper WinSW executa `wildfly-service-launcher.cmd`, que carrega `{wildfly.home}\.env` (com `disabledelayedexpansion` para preservar caracteres `!` em senhas) antes do `standalone.bat`.
  - **stop** (Windows): com a porta de management aberta, envia `shutdown` pela management API (mesma chamada do modo direto) — a JVM sai com código 0, o launcher termina e o WinSW encerra o serviço como parada limpa. Só se a API falhar ou o processo não sair na metade de `stop-timeout-seconds` usa `sc stop`, e por último `forceKill`. O `sc stop` direto era frágil: o Ctrl+C do WinSW deixa o `cmd` do `standalone.bat` preso no prompt "Deseja finalizar o arquivo em lotes (S/N)?", o WinSW espera o `stoptimeout` (60s), mata só o `cmd` raiz e deixa `powershell`/`cmd` órfãos; o wrapper seguinte cai com `IOException` em `WildFlyService.out.log` em uso, a JVM nova fica órfã e cada restart do SCM sobe outra que falha com "Address already in use".
  - **stop** (Linux): `systemctl stop` → aguarda `STOPPED` até `stop-timeout-seconds`.
  - **start** com WildFly órfão: se o serviço está `STOPPED` mas há JVM desta `{wildfly.home}` viva, ela é encerrada (management API → `forceKill`) antes do `sc start`; se não morrer, o start falha em vez de subir uma segunda instância.
- **Modo Direto (`service-mode: false`, dev/teste)**:
  - **start**: inicia `standalone.bat` (carregando `{wildfly.home}\.env` e descartando stdout/stderr para não bloquear pipes no Windows) ou `nohup standalone.sh` no Linux → aguarda `RUNNING`.
  - **stop**: `POST http://localhost:9990/management` `{"operation":"shutdown"}` (com Digest Auth usando `WILDFLY_MGMT_USER` / `WILDFLY_MGMT_PASSWORD` de `{wildfly.home}\.env`) → aguarda `STOPPED`.
- **JDK**: o driver não escolhe o Java — `standalone.bat`/`standalone.sh` usam o `JAVA_HOME` do ambiente,
  e todos os caminhos de start acima carregam `{wildfly.home}\.env`. Quando o JDK é provisionado pelo agente
  (`JdkProvisioner`), o `.env` recebe `JAVA_HOME={agent.home}\jdk\graalvm-community-<versão>`. O stop usa
  a management API e não depende de Java.
- **forceKill**: localiza o PID específico da instância `{wildfly.home}` (via `ProcessHandle` ou CIM/WMIC), chama `ProcessHandle.destroyForcibly()` + `taskkill /F /PID <pid>` e aguarda `STOPPED` por 15s — nunca afeta outras instâncias Java/WildFly na mesma máquina.

## Health check

- `healthCheck()`: `GET {driver.wildfly.health-check-url}` com timeout `health-check-timeout-seconds` (padrão 10s).
- `healthCheckWithRetry()`: executa até `health-check-retries` tentativas (padrão 6) com pausa de 10s entre tentativas após um deploy.

## Versão e checksum instalados

- Versão: `{deployPath}/.wonder-version`
- Checksum SHA-1: `{deployPath}/.wonder-sha1`

## Configuração

Todas as propriedades em `driver.wildfly.*` — ver
[../operations/configuration.md](../operations/configuration.md).

## Limitações conhecidas

- Não suporta WildFly domain mode — apenas standalone.
