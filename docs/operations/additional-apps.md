# Aplicações Adicionais (probuswebr2 e WMobileServer)

O WildFly provisionado pelo agente pode receber, além do wnfe, outras aplicações do mesmo servidor.
Cada uma é opcional por instalação e vem **desabilitada**.

| Aplicação | `artifactId` = WAR = contexto | Health check | Versão |
|---|---|---|---|
| ProbusWeb R2 | `probuswebr2` | `/probuswebr2/sessions/login` | `2.<banco>.<commits>` |
| Probus Mobile Server | `WMobileServer` | `/WMobileServer/status` | `2.<banco>.<major>.<minor>` |

## Pendências antes de habilitar o probuswebr2

> **O WAR atual do R2 é entregue, mas não funciona no WildFly 36.** O deploy termina como `FALHA` e o
> wnfe continua no ar. Falta, fora do escopo do agente:

- **Flag da JVM**: o JRuby 1.7.27 precisa de `--add-opens=java.base/java.util.zip=ALL-UNNAMED` para
  carregar `zlib` em Java 17+. O WildFly provisionado ainda não a define.
- **Banco**: sem o `wnfe-ds.xml` do JBoss 5, o `config/database.yml` da master **conecta no banco DESENV**
  (`192.168.0.74`) em vez do datasource do cliente. Precisa usar `java:/WonderDesenvNoTx`.
- **Endereço do wnfe**: `lib/services/configs.rb` descobre IP e porta por uma classe do JBoss 5
  (`org.jboss.mx.util.MBeanServerLocator`). A variável `W_HOST_APP_SERVER` evita essa consulta. A branch
  `wildfly` do probusweb (2020) tem versões iniciais desse ajuste e do JNDI; as rotas `.xhtml` dela não servem
  mais, porque o wnfe do WildFly não registra o Faces Servlet.
- **Páginas em iframe**: a conversão troca os links, mas falta testar no wnfe real o reaproveitamento da sessão
  e a aparência do layout React dentro do iframe.

A conversão `javax.servlet` → `jakarta.servlet` e a troca dos links `.seam` pelas rotas React são feitas pelo
`wonder-reposilite/scripts/jakartafy.sh`. O WAR convertido do R2 ainda não foi iniciado num WildFly.

O WMobileServer (WAR convertido pelo `jakartafy`) carrega no WildFly 36 com GraalVM 25 e usa
`java:/WonderDesenvNoTx`. Falta validá-lo com um banco real.

## Publicar

Um WAR por versão de banco, com `wonder-reposilite/scripts/publish-war.sh`. Os projetos têm atalhos:

```bash
export WONDER_REPOSILITE_HOME=~/Projetos/wonder-reposilite   # se não estiver em ../wonder-reposilite

# probusweb — build = total de commits
$WONDER_REPOSILITE_HOME/scripts/jakartafy.sh probuswebr2.war
script/publica_reposilite.sh 822,823

# probus-mobile-server — build = major.minor de config/versions.yml
bin/jakartafy
bin/publish-reposilite 827,828
```

`--dry-run` gera tudo sem publicar. Cada versão de banco ocupa um WAR inteiro (R2 ~53 MB, mobile ~87 MB):
confira a cota do repositório (ver `AGENTS.md` do wonder-reposilite).

## Habilitar

No wonder-central, detalhe da instalação → **Aplicações adicionais** → marcar *Habilitada*. Sem versão
fixada, o central entrega o último build publicado para o mesmo banco do WAR principal. Se não houver
nenhum, a aplicação fica fora do desired-state, com aviso no card, e o wnfe segue normalmente.

Desabilitar **não remove** o WAR do servidor. Para remover, com o WildFly parado, apague de
`standalone\deployments`: `<artifactId>.war`, `<artifactId>.war.backup`, `<artifactId>.war.deployed`/`.failed`
e `.wonder-extra-<artifactId>.json`.

## O que o agente faz

1. Compara versão e SHA-1 com o marcador `.wonder-extra-<artifactId>.json` e baixa por zsync para
   `{download.temp-dir}/extras/`.
2. Copia o WAR para uma área de preparação com o WildFly ainda no ar: nome inválido, disco cheio ou falta
   de permissão aparecem aqui, sem restart.
3. Faz **um único stop/start** para o wnfe e todas as adicionais que mudaram. **Atualizar só uma adicional
   também reinicia o WildFly**, e portanto o wnfe.
4. Verifica o wnfe primeiro e depois cada adicional: deployment `OK` e HTTP 2xx, 3xx, 401 ou 403.

A falha de uma adicional não altera o resultado do wnfe nem coloca o runtime em `PARTIAL`. Uma versão que
subiu com falha não é reaplicada a cada ciclo: publique outro build ou fixe outra versão. O ciclo em que a
falha acontece termina como falho (`verif_atualizacao` sai com código diferente de zero).

A retenção por banco (`AGUARDANDO_BANCO`) vale para todas.

O painel local mostra um card por adicional instalada (`Versão <artifactId>`), ao lado do card "Versão WAR"
do wnfe: versão do marcador e resultado do health check (`Health check OK`, detalhe em cinza quando aguarda
o WildFly, ou em vermelho quando falha).

No painel e no `status`, uma adicional cujo deployment não existe é checada contra o `server-state` do
WildFly: com o servidor parado ou em boot ela aparece em cinza como `aguardando WildFly (...)`, sem
indicar falha (o relatório ao central continua com `healthy=false` e o mesmo detalhe). `não encontrado no WildFly`
só aparece com o servidor `running` e sem o deployment (WAR removido ou marcador `.undeployed`).

## Limites do isolamento

As aplicações dividem a mesma JVM. O agente não protege o wnfe de:

- **Memória**: o heap padrão é `-Xmx1024m`. Meça numa instalação piloto antes de habilitar em clientes.
- **Tempo de boot**: o WildFly só fica `RUNNING` depois de iniciar todos os WARs, e uma aplicação Rails
  soma vários segundos. Se passar de `driver.wildfly.start-timeout-seconds` (300), o deploy do wnfe é
  reportado como falha.

## Offline

O pacote do central inclui as adicionais habilitadas. Pela CLI:

```
> wonderagent.exe bundle create --db-version 823 --extra probuswebr2 --extra WMobileServer:2.823.16.592
```

Pacotes com adicionais usam `formatVersion` 2: agentes antigos os recusam e pedem atualização.

## Incluir outra aplicação

1. `AdditionalApp`, no wonder-central (catálogo, rótulo e health check).
2. `KNOWN_HEALTH_PATHS` em `BundleCreator`, no wonderagent (só para `bundle create`).
3. Publicar com `publish-war.sh`. O agente em si não tem lista de aplicações.
