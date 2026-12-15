# Publicação do JDK (GraalVM) no Reposilite

O WildFly do wnfe roda em **GraalVM Community 25** (Java 25 + Truffle/Polyglot JS). O agente não baixa
direto do GitHub: o JDK é republicado no Reposilite interno, que já é a origem de todos os artefatos
consumidos pelo agente (mesmas credenciais `WONDER_REPO_USERNAME`/`WONDER_REPO_PASSWORD`).

## Coordenadas

| | |
|---|---|
| groupId | `br.com.wonder.jdk` |
| artifactId | `graalvm-community` |
| version | versão do JDK (ex: `25.0.2`) |
| classifiers | `windows-x64` (`.zip`) e `linux-x64` (`.tar.gz`) |
| repositório | `wnfe-releases` |

Os pacotes são os originais da release, sem reempacotar. O `mvn deploy` grava `.sha1` ao lado de cada
arquivo; o agente usa esse SHA-1 para validar o download e detectar republicação.

## Publicar uma versão

Pré-requisitos: `curl`, `jq`, `sha256sum`, `mvn` e o `<server>` `wonder-reposilite` com credenciais de
escrita no `~/.m2/settings.xml` (o mesmo usado pelo `mvn deploy` do wnfe3).

```bash
# Releases "jdk-<versão>" (ex: https://github.com/graalvm/graalvm-ce-builds/releases/tag/jdk-25.0.2)
scripts/publish-graalvm.sh 25.0.2

# Releases "Innovation" usam outra tag — informe-a explicitamente
scripts/publish-graalvm.sh 25.0.5.1 --tag graal-25.6.5.1

# Só mostra o comando de deploy, sem publicar
scripts/publish-graalvm.sh 25.0.2 --dry-run
```

O script:
1. consulta a release no GitHub e localiza os assets `*_linux-x64_bin.tar.gz` e `*_windows-x64_bin.zip`;
2. baixa e confere o SHA-256 publicado pela GraalVM (aborta se divergir);
3. publica um POM mínimo + os dois pacotes como anexos via `maven-deploy-plugin:deploy-file`.

Resultado no Reposilite:
```
wnfe-releases/br/com/wonder/jdk/graalvm-community/25.0.2/
  graalvm-community-25.0.2.pom
  graalvm-community-25.0.2-linux-x64.tar.gz      (+ .sha1/.md5)
  graalvm-community-25.0.2-windows-x64.zip       (+ .sha1/.md5)
```

## Liberar para as instalações

- **Todas as instalações de um cliente**: enviar `jdkVersion: "25.0.2"` no desired-state
  ([central-api.md](../api/central-api.md)).
- **Uma instalação específica**: `JDK_PROVISIONING_VERSION=25.0.2` no `.env` do agente (tem prioridade
  sobre o desired-state).
- **Manual**: `wonderagent.exe provisionar-jdk --version 25.0.2`.

A troca de versão não para o WildFly durante o download/extração; no ciclo automático ele é reiniciado
ao final para carregar o novo `JAVA_HOME`. A versão anterior fica em disco para rollback manual
(ajustar `JAVA_HOME` no `{wildfly.home}\.env` e reiniciar o WildFly, ou fixar a versão anterior com
`JDK_PROVISIONING_VERSION`).

## Licença

GraalVM Community é distribuída sob GPLv2 com Classpath Exception — a redistribuição interna dos
binários originais, sem modificação, é permitida.
