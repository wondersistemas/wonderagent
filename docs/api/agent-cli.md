# CLI — Referência de Comandos

```
wonderagent.exe [comando] [opções]
```

Sem comando: inicia em modo serviço (bloqueante — gerenciado via WinSW como serviço Windows, iniciando também o painel web local em `http://127.0.0.1:9898` se `agent.ui.enabled=true`).

---

## Comandos

### `status`
Mostra estado atual do runtime, versão instalada e resultado do health check.
```
> wonderagent.exe status
Estado:  RUNNING
Versão:  2.45.1
Saúde:   OK
```
Havendo [aplicações adicionais](../operations/additional-apps.md), lista também a versão e a saúde de cada uma.

### `detect`
Detecta e imprime o estado do runtime sem tomar nenhuma ação. Útil para diagnóstico.
```
> wonderagent.exe detect
HUNG
```

### `verif_atualizacao`
Executa um ciclo de poll único: busca versão desejada no servidor central, compara e aplica se necessário.
Equivalente a um disparo manual do scheduler.
```
> wonderagent.exe verif_atualizacao
```

### `download`
Consulta o servidor central e baixa nova versão do WAR se disponível, sem fazer deploy.
```
> wonderagent.exe download
```

### `deploy`
Faz deploy do artefato WAR já baixado pelo comando `download`. Só o WAR principal: aplicações adicionais
são baixadas e instaladas pelo ciclo (`verif_atualizacao` ou serviço).
```
> wonderagent.exe deploy
```

### `stop-wildfly`
Para o WildFly graciosamente via management API. Se não parar dentro do timeout configurado (`driver.wildfly.stop-timeout-seconds`), tenta `forceKill`.
```
> wonderagent.exe stop-wildfly
Parando WildFly...
WildFly parado com sucesso.
```

### `start-wildfly`
Inicia o WildFly e aguarda confirmar RUNNING dentro do timeout configurado (`driver.wildfly.start-timeout-seconds`).
```
> wonderagent.exe start-wildfly
Iniciando WildFly...
WildFly iniciado com sucesso.
```

### `provisionar`
Baixa e instala o JDK (GraalVM) e, em seguida, o WildFly provisionado (equivale a `download-server` + `apply-server`).
O JDK é pré-requisito: se falhar, o WildFly não é provisionado. Se ambos já estiverem na build correta (SHA-1 confere), não faz nada.
Para SNAPSHOTs do WildFly, detecta nova build comparando o SHA-1 do `.zsync` remoto com `.wildfly-sha1` local.

```
> wonderagent.exe provisionar
> wonderagent.exe provisionar --version 1.0.0-SNAPSHOT --jdk-version 25.0.2
```

| Opção | Descrição |
|---|---|
| `--version` | Versão do WildFly a instalar. Se omitido, resolve a última versão publicada no Reposilite. |
| `--jdk-version` | Versão do JDK. Se omitido, usa `JDK_PROVISIONING_VERSION` ou a última publicada. |
| `--skip-jdk` | Não provisiona o JDK (instalações que ainda usam um JDK instalado manualmente). |

### `provisionar-jdk`
Baixa e instala apenas o JDK (GraalVM Community) em `{agent.home}\jdk\graalvm-community-<versão>` e grava
`JAVA_HOME` no `{wildfly.home}\.env`. O WildFly em execução continua no JDK anterior até o próximo start
(no ciclo automático o agente reinicia o WildFly sozinho).
```
> wonderagent.exe provisionar-jdk
> wonderagent.exe provisionar-jdk --version 25.0.2
```

| Opção | Descrição |
|---|---|
| `--version` | Versão do JDK. Se omitido, usa `JDK_PROVISIONING_VERSION` ou a última publicada no Reposilite. |

### `download-server`
Baixa o pacote do JDK e o ZIP do WildFly para o cache local (`download.temp-dir`) sem instalar. Usa zsync delta no WildFly se já houver versão em cache.
O SHA-1 do JDK é gravado ao lado do pacote (`*.sha1`) para validação no `apply-server` offline.
```
> wonderagent.exe download-server
> wonderagent.exe download-server --version 1.0.0-SNAPSHOT --jdk-version 25.0.2
```

| Opção | Descrição |
|---|---|
| `--version` | Versão do WildFly a baixar. Se omitido, resolve a última versão publicada no Reposilite. |
| `--jdk-version` | Versão do JDK a baixar. Se omitido, usa `JDK_PROVISIONING_VERSION` ou a última publicada. |
| `--skip-jdk` | Não baixa o JDK. |

### `apply-server`
Instala o JDK (se houver pacote em cache) e extrai o ZIP do WildFly já presentes no cache local, sem acessar a rede. Execute `download-server` antes.
```
> wonderagent.exe apply-server
> wonderagent.exe apply-server --version 1.0.0-SNAPSHOT
```

| Opção | Descrição |
|---|---|
| `--version` | Versão do WildFly a aplicar. Se omitido, usa o ZIP mais recente no cache. |
| `--jdk-version` | Versão do JDK a aplicar. Se omitido, usa o pacote de JDK mais recente no cache (se não houver nenhum, segue sem alterar o JDK). |
| `--skip-jdk` | Não aplica o JDK. |

Após extrair, sincroniza o `.env` do WildFly com as credenciais de banco do `.env` do
agente e com o `JAVA_HOME` do JDK provisionado, e recria o usuário admin da management API
(a extração zera o `mgmt-users.properties`).

### `db-version`
Lê `gerenciador.id_versaodb` do banco Oracle e imprime na saída padrão.
Requer `DB_URL`, `DB_USERNAME` e `DB_PASSWORD` configurados no `.env`.
```
> wonderagent.exe db-version
42
```

### `init`
Assistente de configuração inicial que gera `application.yaml` e `.env` (sem vazar segredos no YAML). Suporta modo interativo ou `--non-interactive` (usado pelo instalador Inno Setup).
```
> wonderagent.exe init
> wonderagent.exe init --non-interactive --dir C:\ProgramData\WonderAgent --client-id cli-01
```
Segredos podem ser informados via variáveis de ambiente (`INIT_JWT_TOKEN`, `INIT_REPO_PASSWORD`, `INIT_DB_PASSWORD`) para não aparecerem na linha de comando.

`--acl-principal <conta>` (repetível) concede Controle Total na pasta, no `.env` e no `.ui-token` além de
SYSTEM/Administradores e grava a lista em `agent.acl.principals`. Omitido, mantém a lista atual; contas
que saem da lista perdem as ACEs explícitas (ex: volta para LocalSystem).

Cadastro automático e modo de operação:

| Opção | Descrição |
|---|---|
| `--enroll-key <chave>` | Chave de cadastro (ou `INIT_ENROLL_KEY`). Sem `--client-id` (ou com `CONFIGURE-ME`), o `init` cadastra a instalação no central na hora (modo online). Sem rede, grava `AGENT_ENROLL_KEY` no `.env` e o serviço tenta a cada ciclo — **não** é erro (exit 0) |
| `--display-name <nome>` | Nome exibido no central (`AGENT_DISPLAY_NAME`). Vazio = hostname |
| `--mode online\|offline` | `AGENT_MODE`. Offline: sem cadastro, sem central/Reposilite; atualizações por pacote |
| `--no-enroll` | Grava a chave, mas não tenta cadastrar agora |

```
> set INIT_ENROLL_KEY=<chave>
> wonderagent.exe init --non-interactive --central-url https://central.wonder.com.br --display-name "Cliente X"
```

### `enroll`
Cadastra a instalação no servidor central com a chave de cadastro e grava `agent.client-id`
(`application.yaml`) e `AGENT_JWT_TOKEN` (`.env`). Reinstalação na mesma máquina e pasta
mantém o `clientId` e rotaciona o token.

| Opção | Descrição |
|---|---|
| `--key <chave>` | Chave de cadastro; padrão: `AGENT_ENROLL_KEY` do `.env` |
| `--name <nome>` | Nome exibido no central |
| `--force` | Recadastra mesmo já cadastrado (ex: token recusado com 401) |

```
> wonderagent.exe enroll
> wonderagent.exe enroll --force --key <chave>
```

### `db-check`
Testa a conexão com o Oracle configurado (`DB_URL`/`DB_USERNAME`/`DB_PASSWORD`, timeout 10 s) e
mostra o status (`NOT_CONFIGURED`, `UNREACHABLE`, `NO_VERSION`, `OK`) e o `id_versaodb`.
Exit 0 só com `OK`.

### `db-config`
Grava as credenciais do banco no `.env` do agente, propaga para o `.env` do WildFly e reinicia o
WildFly se ele estiver rodando e algo mudou. Usado em instalações parciais (banco definitivo só no
cliente final). O próximo ciclo faz o deploy retido (`AGUARDANDO_BANCO`).

| Opção | Descrição |
|---|---|
| `--url` / `--user` | JDBC URL e usuário |
| `--password` | Senha; padrão: `INIT_DB_PASSWORD` ou prompt no console (sem eco). Vazio mantém a atual |
| `--test-only` | Só testa, não grava |
| `--no-restart` | Não reinicia o WildFly |
| `--clear` | Remove a configuração do banco |

```
> wonderagent.exe db-config --url jdbc:oracle:thin:@//10.0.0.20:1521/ORCL --user PROBUS
```

### `bundle import <arquivo.zip>`
Valida (manifesto, SHA-256 de cada arquivo, plataforma do JDK) e copia o pacote offline para o
cache (`download.temp-dir`), gravando `{agent.home}\offline\desired-state.json`. Pacote inválido
não altera nada. Com `--apply` executa o ciclo em seguida (modo offline: provisiona JDK/WildFly
do cache e deploya o WAR, respeitando o gate do banco). Ver [operations/offline.md](../operations/offline.md).

### `bundle create`
Gera um pacote offline numa máquina com acesso ao Reposilite (usa `download.repository.*`).

| Opção | Descrição |
|---|---|
| `--war-version <v>` ou `--db-version <db>` | WAR explícito ou último patch `2.<db>.x` |
| `--artifact-id` | Padrão `wnfe-war` |
| `--wildfly-version <v>` | Inclui o ZIP do WildFly (SNAPSHOT resolvido) |
| `--jdk-version <v>` / `--jdk-platform` | Inclui o JDK (`windows-x64` padrão, ou `linux-x64`) |
| `--extra <artifactId>[:<versão>]` | Inclui uma aplicação adicional (repetível). Sem versão, usa a última do mesmo banco do WAR |
| `--client-id` / `--name` | Instalação de destino (informativo; aviso se divergir) |
| `-o <arquivo>` | Padrão `wonder-bundle-<nome>-<versão>-<data>.zip` |

```
> wonderagent.exe bundle create --db-version 45 --wildfly-version 1.1.0 --jdk-version 25.0.2 --name "Cliente X"
```

### `report export`
Exporta status, inventário e histórico de deploys (offline) em JSON para importar no dashboard do
central. `-o <arquivo>` (padrão `wonder-report-<data>.json`) ou `-o -` para stdout.

### `install`
Registra `wonderagent.exe` (e opcionalmente o WildFly) como serviço Windows via **WinSW** (gera `WonderAgentService.xml` / `WildFlyService.xml` com rotação de logs e restart automático). Deve ser executado como Administrador.
```
> wonderagent.exe install --start
> wonderagent.exe install C:\ProgramData\WonderAgent\wonderagent.exe --with-wildfly --start
```

| Parâmetro | Padrão | Descrição |
|---|---|---|
| `[exePath]` | `C:\ProgramData\WonderAgent\wonderagent.exe` | Caminho para o executável |
| `--winsw` | auto (`winsw.exe` no work-dir ou PATH) | Caminho para `winsw.exe` |
| `--work-dir` | pasta do `exePath` | Diretório de trabalho do serviço |
| `--with-wildfly` | `false` | Também registra o serviço Windows do WildFly via WinSW |
| `--wildfly-home` | `{work-dir}\wildfly` | Diretório raiz do WildFly |
| `--wildfly-service-name` | `WildFly` | Nome do serviço Windows do WildFly |
| `--start` | `false` | Inicia o serviço após instalar |
| `--service-account` | (mantém a atual) | Conta de logon: `LocalSystem` ou `DOMINIO\usuario` / `.\usuario` |
| `--service-password` | — | Senha da conta (prefira a variável `INSTALL_SERVICE_PASSWORD`) |

**Conta do serviço (certificado A3).** Certificados A3 (PKCS#11) costumam só estar acessíveis ao usuário
do desktop; nesse caso use `--service-account`. A conta vale para **os dois serviços** (WonderAgent e, com
`--with-wildfly`, WildFly).

Com um usuário específico, o `install`:

- registra os serviços com `<serviceaccount>` do WinSW, que concede "Fazer logon como serviço"
  (`allowservicelogon`). A senha só existe no `*Service.xml` durante o `install` e é removida em seguida
  (o SCM guarda a credencial);
- autoriza a conta a consultar/iniciar/parar os serviços (`sc sdset`, ACE `CCLCSWRPWPDTLOCRRC`), para que o
  agente controle o WildFly e se auto-atualize sem precisar ser Administrador;
- concede **Controle Total** à conta do serviço **e ao usuário que está executando o `install`**
  (`USERDOMAIN\USERNAME`) na pasta do agente, no `--wildfly-home` (se estiver fora dela), no `.env` e no
  `.ui-token`, e grava as contas em `agent.acl.principals` do `application.yaml`. As ACLs que o agente
  reaplica em tempo de execução (self-update, `.ui-token`) usam essa lista.

Sem `--service-account`, um serviço já registrado com usuário específico é preservado (só o XML é
atualizado). O mesmo usuário sem senha também preserva o registro; senha nova, troca de conta ou
`LocalSystem` explícito re-registram o serviço — o que reinicia o WildFly se estiver rodando.
Trocar para um usuário sem informar a senha falha com "Senha obrigatória".

```
> set INSTALL_SERVICE_PASSWORD=********
> wonderagent.exe install --with-wildfly --start --service-account EMPRESA\joao
```

Com `--with-wildfly`, o serviço do WildFly é registrado/atualizado **antes** do `WonderAgent`: como o agente
executa o primeiro poll assim que inicia, o serviço do WildFly precisa já existir (e não estar sendo
reinstalado) nesse momento. Se o registro do WildFly falhar, o agente não é instalado e o comando retorna código 1.

### `uninstall`
Para e remove o serviço Windows WonderAgent (e opcionalmente WildFly) via WinSW (com fallback `sc.exe`).
```
> wonderagent.exe uninstall
> wonderagent.exe uninstall --with-wildfly
```

| Opção | Padrão | Descrição |
|---|---|---|
| `--work-dir` | `C:\ProgramData\WonderAgent` | Diretório de instalação do agente |
| `--with-wildfly` | `false` | Também remove o serviço do WildFly |
| `--wildfly-service-name` | `WildFly` | Nome do serviço Windows do WildFly |

### `ui`
Inicia o painel web local em `http://127.0.0.1:<porta>` em modo interativo (loopback apenas, protegido pelo token administrativo em `{agent.home}\.ui-token`) para diagnóstico, visualização de logs e ações rápidas. Se o serviço Windows já estiver escutando na porta, `--open` (executado como Administrador) abre o navegador já autenticado.
```
> wonderagent.exe ui --open
> wonderagent.exe ui --port 9898
```

Em desenvolvimento, rode pelo jar JVM: ver [Rodar o jar localmente](../development/building.md#rodar-o-jar-localmente-painel-e-comandos).

O card **Logs** permite escolher a fonte (lista fixa — o painel nunca aceita caminho arbitrário), a quantidade de linhas (200–2000) e atualização automática a cada 5 s. As linhas não são quebradas por padrão (rolagem horizontal, para stack traces e linhas longas do `server.log`); a opção **Quebrar linhas** liga a quebra e fica gravada no navegador:

| Fonte (`/api/logs?source=`) | Arquivo |
|---|---|
| `agent` (padrão) | `{agent.home}\logs\agent.log` |
| `wildfly` | `{driver.wildfly.home}\standalone\log\server.log` |
| `wildfly-service-out` | `{logpath}\WildFlyService.out.log` (stdout do wrapper WinSW) |
| `wildfly-service-err` | `{logpath}\WildFlyService.err.log` (stderr do wrapper WinSW) |

`{logpath}` é lido do `<logpath>` do `WildFlyService.xml` (procurado no diretório de trabalho do serviço — `install --work-dir` —, na pasta do `.exe` e em `agent.home`); sem o XML, usa `{agent.home}\logs`. Os logs do wrapper capturam a saída de console (cmd/`standalone.bat`/java), gravada na codepage nativa do Windows: o painel decodifica como UTF-8 e, se o conteúdo não for UTF-8 válido, usa a codepage nativa (`native.encoding`). Com **Auto** ligado, o painel só rola para o fim se o usuário já estiver no fim do log.

### `self-update`
Baixa uma nova versão do `wonderagent.exe`, valida SHA-256 (opcional) e agenda a troca do binário com backup e rollback automático em caso de falha ao reiniciar o serviço.
```
> wonderagent.exe self-update --url https://repo/wonderagent-1.1.0.exe --version 1.1.0 --sha256 <hex>
```

### `config show`
Exibe a configuração ativa resolvida (application.yaml + variáveis de ambiente).
```
> wonderagent.exe config show
```

---

## Flags globais

| Flag | Descrição |
|---|---|
| `--help` / `-h` | Ajuda |
| `--version` / `-V` | Versão do agente |
| `--trace` | Ativa log no nível TRACE para diagnóstico detalhado (oculta no `--help`) |

---

## Modo serviço vs. modo CLI

O scheduler (`@Scheduled`) só dispara em modo serviço. Em modo CLI (`verif_atualizacao`),
o poll é executado uma única vez e o processo encerra. Toda a lógica de core
é compartilhada — a diferença é apenas o ponto de entrada.
