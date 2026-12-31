# Build — WonderAgent

## Pré-requisitos

1. **GraalVM JDK 21+** com suporte a Native Image
   - Download: https://github.com/graalvm/graalvm-ce-builds/releases
   - GraalVM 23+ já inclui `native-image` — não é mais necessário `gu install`
   - Verificar: `native-image --version`

2. **Maven 3.9+**

3. Para build do `.exe` no Windows: **Visual Studio Build Tools 2022** com "Desktop development with C++"
   - Build deve rodar dentro do `x64 Native Tools Command Prompt for VS 2022`

## Build JVM (desenvolvimento — Linux ou Windows)

```bash
mvn clean package -Dmaven.test.skip=true
java -jar target/quarkus-app/quarkus-run.jar --help
```

## Rodar o jar localmente (painel e comandos)

O jar JVM aceita os mesmos subcomandos do `.exe`. Para acompanhar mudanças no painel web, rode `ui`
apontando `agent.home` para uma pasta descartável. Sem isso, o agente usa `./wonderagent-data`
(`${user.dir}/wonderagent-data`). Em nenhum dos casos o `ui` mexe em `C:\ProgramData\WonderAgent`:

```bash
mvn package -Dmaven.test.skip=true
java -Dagent.home=/tmp/wa-dev -jar target/quarkus-app/quarkus-run.jar ui --port 9898
```

- O token do painel fica em `{agent.home}/.ui-token`. Abra `http://127.0.0.1:9898/#token=<token>`
  (ou use `ui --open`, que abre o navegador já autenticado).
- A configuração vem do `application.yaml` embutido. Se houver um `application.yaml` no diretório
  de trabalho, ele é usado (ver `Main.configureExternalConfig`). Por isso rode da raiz do repositório
  ou de uma pasta sem YAML, para não pegar a configuração de outra instalação. Sobrescreva valores com
  `-D<propriedade>=...` ou com variáveis de ambiente (`DB_URL`, `CENTRAL_URL`, `AGENT_UI_PORT`...).
- `-Dquarkus.profile=dev` ativa o profile `%dev` do YAML (`client-id: dev-local`, poll de 30 s,
  `agent.home` em `~/.wonderagent-dev`).
- O HTML do painel é um text block em `LocalWebUiServer.java`: cada mudança exige `mvn package` e
  reiniciar o `ui` (não há live reload — o painel usa `jdk.httpserver`, não o HTTP do Quarkus).
- Com o serviço já ouvindo na 9898 (máquina com o agente instalado), use outra porta (`--port 9899`).

Sem WildFly real, o driver procura o WildFly em `{agent.home}/wildfly`. Para ver os cards de versão e
health check (wnfe e aplicações adicionais) com dados, simule a pasta de deployments:

```bash
D=/tmp/wa-dev/wildfly/standalone/deployments
mkdir -p "$D" && cd "$D"
touch wnfe.war probuswebr2.war WMobileServer.war
echo 1.91.3 > .wonder-version
echo '{"artifactId":"probuswebr2","version":"2.4.0","sha1":"x","healthPath":"/probuswebr2/"}' > .wonder-extra-probuswebr2.json
echo '{"artifactId":"WMobileServer","version":"1.7.2","sha1":"x","healthPath":"/WMobileServer/"}' > .wonder-extra-WMobileServer.json
```

Com o WildFly parado, os cards mostram as versões e o health check `aguardando WildFly`. Para ver
`Health check OK`, aponte `driver.wildfly.home` para um WildFly real em execução.

## Build Native Image no Linux (validação)

O binário gerado é para Linux (`wonderagent-1.0.0-SNAPSHOT-runner`) — não é o `.exe` final,
mas valida toda a configuração de reflection, CDI e Native Image antes de rodar no Windows.

```bash
# Requer GraalVM no PATH
mvn clean package -Pnative -Dmaven.test.skip=true

# Testar
./target/wonderagent-1.0.0-SNAPSHOT-runner --help
```

## Build Native Image no Windows (`.exe` de produção)

```cmd
# No x64 Native Tools Command Prompt for VS 2022
mvn clean package -Pnative -Dmaven.test.skip=true
```

Resultado: `target\wonderagent-1.0.0-SNAPSHOT-runner.exe`

## Tempo de build

| Etapa | JVM | Native Image |
|---|---|---|
| Linux | ~4s | ~45s |
| Windows | ~30s | ~5–10min |

## Configuração de Native Image

Os arquivos de configuração ficam em:
`src/main/resources/META-INF/native-image/br.com.wonder/wonderagent/`

| Arquivo | Propósito |
|---|---|
| `reflect-config.json` | Classes que precisam de reflection (records, enums, commands, drivers) |
| `resource-config.json` | Recursos incluídos no binário (application.yaml, services/) |
| `proxy-config.json` | Interface `CentralClient` para proxy dinâmico do REST Client |
| `native-image.properties` | Flags: `--initialize-at-run-time` (zsync) |

O Quarkus gerencia a maioria das configurações automaticamente via extensões.
Estes arquivos cobrem o que as extensões não detectam estaticamente.

### Compatibilidade de CPU

O perfil `native` em `pom.xml` passa `-march=compatibility` ao GraalVM.
Sem essa flag, o padrão é `x86-64-v3` (requer AVX2, Haswell 2013+), que **não roda**
em servidores Windows mais antigos de clientes.

| Flag | Nível | Requisito mínimo |
|---|---|---|
| `-march=compatibility` | x86-64-v2 | SSE4.2 — Sandy Bridge (2011+) |
| _(padrão GraalVM)_ | x86-64-v3 | AVX2 — Haswell (2013+) |
| `-march=native` | CPU local | Só para dev/benchmark |

## Troubleshooting de build

### Warning: "Unable to properly register hierarchy ... not in Jandex index"
Classes do zsync/okhttp (dependências transitivas) não têm índice Jandex.
É benigno — não causa falha em runtime. O `quarkus.index-dependency` em
`application.yaml` cobre o `zsync-core`.

### Erro: "MSVCRT not found" (Windows)
Rodar dentro do `x64 Native Tools Command Prompt`, não no CMD/PowerShell comum.

### Adicionar classe ao reflect-config
Editar `src/main/resources/META-INF/native-image/br.com.wonder/wonderagent/reflect-config.json`:
```json
{ "name": "com.exemplo.SuaClasse", "allDeclaredConstructors": true, "allDeclaredMethods": true }
```

### Verificar executável

```bash
# Linux
./target/wonderagent-1.0.0-SNAPSHOT-runner --help
./target/wonderagent-1.0.0-SNAPSHOT-runner config show
```

```cmd
rem Windows
target\wonderagent-1.0.0-SNAPSHOT-runner.exe --help
target\wonderagent-1.0.0-SNAPSHOT-runner.exe config show
```
