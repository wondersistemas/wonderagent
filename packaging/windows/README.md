# Empacotamento Windows — WonderAgent (Inno Setup + WinSW)

Este diretório contém o script do instalador gráfico Windows (`wonderagent.iss`) e a automação de build (`build-installer.ps1`).

## O que o instalador entrega

- Um único executável `WonderAgent-Setup-<versao>.exe` (64-bit, requer Administrador).
- Assistente gráfico (em português) coletando:
  0. **Pasta de instalação** (padrão `C:\ProgramData\WonderAgent`; recusa raiz de unidade e pastas com outros arquivos, pois a ACL é restringida).
  0a. **Nome da instalação** no central (padrão: hostname; `/DisplayName=` na linha de comando).
  0b. **Conectividade**: modo offline e, com acesso embutido, "configuração manual (avançado)".
  0c. **Pacote offline** (só no modo offline, opcional; `/Bundle=` na linha de comando): importado após o `init` (`bundle import`; com `--apply` se o serviço não for instalado).
  1. **Servidor Central**: `Client ID`, `URL`, `Token JWT`, intervalo de poll e, no instalador genérico, `Chave de cadastro automático` — omitida com acesso embutido (exceto no avançado) e no modo offline. Client ID vazio = cadastro automático (exige a chave, embutida ou digitada; o token é ignorado). Com Client ID, o token é obrigatório, exceto em upgrade com `AGENT_JWT_TOKEN` já no `.env`.
  2. **Repositório & Aplicação**: URL/usuário/senha do Reposilite e nome do WAR — idem.
  3. **Oracle (opcional)**: servidor, porta (sugestão `1521`) e serviço (sugestão `ORCL`) — o instalador monta `DB_URL` como `jdbc:oracle:thin:@//<servidor>:<porta>/<serviço>` —, usuário e senha (`DB_USERNAME`, `DB_PASSWORD`). Servidor em branco = não configura agora (em upgrade, mantém o `.env`). Formatos especiais (TNS, SID) só editando o `.env` ou via `db-config`.
  4. **Serviços & Recursos**: registro automático do `WonderAgent` e opcionalmente do `WildFly` via **WinSW**, painel web local (`http://127.0.0.1:9898`) e auto-update.
  5. **Conta do serviço**: `LocalSystem` ou usuário específico (certificado A3 no perfil do usuário do desktop) para os dois serviços, validado via `LogonUser`; a senha vai para `install` só por variável de ambiente (`INSTALL_SERVICE_PASSWORD`).
- ACL da pasta: SYSTEM, Administradores, o usuário que está instalando e (se escolhido) o usuário do serviço, todos com Controle Total.
- Segredos (JWT, senha Reposilite, senha Oracle) são passados via variáveis de ambiente temporárias ao comando `wonderagent.exe init --non-interactive` e gravados no `.env` da pasta de instalação (nunca expostos na linha de comando).
- Atalhos no Menu Iniciar para o **Painel Local** e **Pasta de Logs**.
- Desinstalador limpa automaticamente os serviços Windows registrados via WinSW.

## Acesso embutido (cadastro automático)

O build pode embutir no instalador a URL do central, a **chave de cadastro** e o acesso ao
Reposilite, para o técnico não digitar credenciais. Crie
`packaging\windows\installer-secrets.ps1` a partir de `installer-secrets.example.ps1`
(o arquivo real está no `.gitignore`) ou defina as variáveis `WONDER_INSTALLER_*`:

| Variável do arquivo | Define no `.iss` | Uso |
|---|---|---|
| `$WonderCentralUrl` (`WONDER_INSTALLER_CENTRAL_URL`) | `CentralUrl` | `--central-url` do `init` |
| `$WonderEnrollKey` (`WONDER_INSTALLER_ENROLL_KEY`) | `EnrollKey` | `INIT_ENROLL_KEY` → cadastro automático (`POST /api/v1/enroll`) |
| `$WonderRepoUrl` / `$WonderRepoUser` / `$WonderRepoPassword` (`WONDER_INSTALLER_REPO_*`) | `RepoUrl` / `RepoUser` / `RepoPassword` | acesso ao Reposilite |

```powershell
.\packaging\windows\build-installer.ps1                     # usa installer-secrets.ps1 se existir
.\packaging\windows\build-installer.ps1 -SecretsFile C:\seguro\secrets.ps1
.\packaging\windows\build-installer.ps1 -NoEmbeddedAccess   # instalador genérico (campos manuais)
```

**Segurança:** os valores ficam dentro do `setup.exe` e podem ser extraídos (ex: `innoextract`).
Distribua esse instalador **só internamente**; o usuário do Reposilite deve ser **somente leitura**;
a chave de cadastro só cria/recadastra instalações e pode ser revogada removendo-a de
`WONDER_ENROLLMENT_KEYS` no central. O script nunca imprime os valores no log do build, e o
instalador os repassa ao `init` por variável de ambiente (não por linha de comando).

## Pré-requisitos na máquina de build Windows

1. **Visual Studio Build Tools 2022** ("Desktop development with C++")
2. **GraalVM JDK 21+** com `native-image` no `PATH`
3. **Maven 3.9+**
4. **Inno Setup 6** (recomendado 6.4.x para uso comercial gratuito; Inno Setup 7+ requer licença para uso comercial)

## Como gerar o instalador

Abra o **x64 Native Tools Command Prompt for VS 2022** (ou PowerShell após rodar `vcvars64.bat`) e execute:

```powershell
powershell -ExecutionPolicy Bypass -File .\packaging\windows\build-installer.ps1
```

Se já compilou o `.exe` nativo e quer apenas regerar o instalador:

```powershell
powershell -ExecutionPolicy Bypass -File .\packaging\windows\build-installer.ps1 -SkipNativeBuild
```

O instalador final é gerado em `packaging\windows\output\WonderAgent-Setup-<versao>.exe`.

### Integridade do WinSW

O `WinSW-x64.exe` roda como **SYSTEM** nos clientes, por isso o script valida o SHA-256 do arquivo
(baixado ou já em cache em `dist\winsw.exe`) antes de empacotar, e aborta se não bater. Ao atualizar o
WinSW, informe a versão e o hash juntos:

```powershell
.\packaging\windows\build-installer.ps1 -WinSwVersion v2.x.y -WinSwSha256 <sha256-do-WinSW-x64.exe>
```
