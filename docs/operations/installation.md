# Instalação — Onboarding de Nova Instalação

## Pré-requisitos

- Windows Server 64-bit
- Acesso HTTPS de saída para o servidor central Wonder (porta 443)
- Acesso HTTP ao Reposilite interno (porta 8082) para download de artefatos
- Permissão de Administrador para instalar serviço Windows

> **WildFly**: não precisa ser instalado manualmente. Se o servidor central configurar
> `wildflyVersion` no desired-state, o agente baixa e instala o WildFly provisionado
> automaticamente no primeiro ciclo de poll.
>
> **JDK**: também não precisa ser instalado. Com `jdkVersion` no desired-state (ou
> `JDK_PROVISIONING_VERSION` no `.env`), o agente instala a GraalVM Community em
> `C:\ProgramData\WonderAgent\jdk\` **antes** do WildFly e aponta o `JAVA_HOME` do WildFly para ela.
> A versão precisa estar publicada no Reposilite — ver [publishing-jdk.md](publishing-jdk.md).
> Em servidor sem acesso ao Reposilite: `download-server` numa máquina com acesso, copie a pasta
> `downloads\` e rode `apply-server`.

## Opção recomendada — Instalador Windows (Inno Setup + WinSW)

Execute `WonderAgent-Setup-<versao>.exe` como Administrador. O assistente gráfico:
1. Pergunta a **pasta de instalação** (padrão `C:\ProgramData\WonderAgent`; em upgrades, vem a pasta anterior).
   Só aceita pasta nova, vazia ou que já seja uma instalação do WonderAgent — a herança de ACL da pasta é
   removida (acesso só para SYSTEM, Administradores, o usuário que está instalando e o usuário do serviço),
   então a raiz da unidade ou uma pasta com outros arquivos é recusada.
2. Coleta `clientId`, URL do servidor central, token JWT, credenciais do Reposilite e (opcionalmente) Oracle.
3. Pergunta a **conta do serviço**: conta padrão de serviços (`LocalSystem`) ou um **usuário específico**
   (necessário quando o certificado A3 só está acessível para o usuário do desktop). Usuário e senha são
   validados na hora (`LogonUser`); em upgrades com o mesmo usuário, deixe a senha em branco para manter a
   credencial. A conta é aplicada aos **dois serviços** (WonderAgent e WildFly), recebe permissão para
   iniciar/parar os serviços e Controle Total na pasta (detalhes em [`install`](../api/agent-cli.md#install)).
4. Executa `wonderagent.exe init --non-interactive` gravando `application.yaml` e `.env` sem expor senhas na linha
   de comando; o usuário que está instalando e o usuário do serviço vão em `--acl-principal` (Controle Total
   na pasta, no `.env` e no `.ui-token`, persistidos em `agent.acl.principals`).
5. Registra o serviço Windows `WonderAgent` (e opcionalmente `WildFly`) via **WinSW** (com rotação de logs e restart automático), com a conta escolhida (`install --service-account`, senha via variável de ambiente).
6. Habilita o painel web local em `http://127.0.0.1:9898` e cria atalhos no Menu Iniciar.

Ver [../../packaging/windows/README.md](../../packaging/windows/README.md) para instruções de geração do instalador.

---

## Instalação manual (CLI)

### 1. Obter clientId e JWT do servidor central

Solicitar ao time Wonder a criação da instalação no servidor central.
Você receberá:
- `clientId`: string imutável (ex: `cliente-abc-prod-01`)
- `jwtToken`: token JWT de longa duração

### 2. Copiar executáveis

```
C:\ProgramData\WonderAgent\
├── wonderagent.exe
└── winsw.exe              ← WinSW-x64.exe (https://github.com/winsw/winsw/releases)
```

### 3. Gerar `application.yaml` e `.env` com o assistente

```cmd
> wonderagent.exe init
```

O comando guia interativamente todos os campos e grava `application.yaml` e `.env` corretamente (sem vazar segredos no YAML).

Ver [configuration.md](configuration.md) para referência completa.

### 4. Verificar conectividade

```
> wonderagent.exe detect
RUNNING
```

### 5. Instalar como serviço Windows (WinSW)

```cmd
> wonderagent.exe install --with-wildfly --start
```

O comando gera `WonderAgentService.xml` (e `WildFlyService.xml` + `wildfly-service-launcher.cmd` quando `--with-wildfly` é informado), registra os serviços via WinSW e inicia o `WonderAgent`.

### 6. Verificar serviço e painel local

```cmd
> sc query WonderAgent
STATE: 4 RUNNING
```

Abra `http://127.0.0.1:9898` no navegador local do servidor (autenticando com o token gravado em `C:\ProgramData\WonderAgent\.ui-token`, ou executando `wonderagent.exe ui --open` como Administrador) para acompanhar status, logs e ações rápidas.

### 7. Confirmar no servidor central

O agente deve aparecer no dashboard central com status e versão instalada
dentro de um ciclo de poll (padrão: 5 minutos).
