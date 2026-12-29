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

- **`javax.servlet` → `jakarta.servlet`**: o WAR traz jruby-rack 1.1.21 e `web.xml` Servlet 2.3. O
  `bin/jakartafy` do probus-mobile-server faz essa conversão para o WMobileServer e serve de base.
- **Flag da JVM**: o JRuby 1.7.27 precisa de `--add-opens=java.base/java.util.zip=ALL-UNNAMED` para
  carregar `zlib` em Java 17+. O WildFly provisionado ainda não a define.
- **Banco**: sem o `wnfe-ds.xml` do JBoss 5, o `config/database.yml` da master **conecta no banco DESENV**
  (`192.168.0.74`) em vez do datasource do cliente. Precisa usar `java:/WonderDesenvNoTx`.
- **Links para o wnfe**: a master aponta para rotas `.seam`, que o wnfe do WildFly não atende. A branch
  `wildfly` do probusweb (2020) tem versões iniciais do JNDI, das rotas `.xhtml` e do
  `jboss-deployment-structure.xml`.

O WMobileServer (WAR convertido pelo `jakartafy`) carrega no WildFly 36 com GraalVM 25 e usa
`java:/WonderDesenvNoTx`. Falta validá-lo com um banco real.

## Publicar

Um WAR por versão de banco, com `wonder-reposilite/scripts/publish-war.sh`. Os projetos têm atalhos:

```bash
# probusweb — build = total de commits
script/publica_reposilite.sh 822,823

# probus-mobile-server — build = major.minor de config/versions.yml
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
