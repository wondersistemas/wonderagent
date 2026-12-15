# Empacotamento Windows — WonderAgent (Inno Setup + WinSW)

Este diretório contém o script do instalador gráfico Windows (`wonderagent.iss`) e a automação de build (`build-installer.ps1`).

## O que o instalador entrega

- Um único executável `WonderAgent-Setup-<versao>.exe` (64-bit, requer Administrador).
- Assistente gráfico (em português) coletando:
  1. **Servidor Central**: `Client ID`, `URL`, `Token JWT`, intervalo de poll.
  2. **Repositório & Aplicação**: URL/usuário/senha do Reposilite e nome do WAR.
  3. **Oracle (opcional)**: `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`.
  4. **Serviços & Recursos**: registro automático do `WonderAgent` e opcionalmente do `WildFly` via **WinSW**, painel web local (`http://127.0.0.1:9898`) e auto-update.
- Segredos (JWT, senha Reposilite, senha Oracle) são passados via variáveis de ambiente temporárias ao comando `wonderagent.exe init --non-interactive` e gravados em `C:\ProgramData\WonderAgent\.env` (nunca expostos na linha de comando).
- Atalhos no Menu Iniciar para o **Painel Local** e **Pasta de Logs**.
- Desinstalador limpa automaticamente os serviços Windows registrados via WinSW.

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
