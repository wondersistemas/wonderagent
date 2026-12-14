# Atualizando o Próprio Agente

O WonderAgent suporta **auto-update automático no Windows** (controlado por `agent.self-update.enabled: true`) com backup e rollback automático, além de atualização manual via CLI ou PowerShell.

## Auto-update automático (recomendado)

Quando o servidor central retorna `agentVersion` (diferente de `agent.version`), `agentUrl` e `agentSha256` (obrigatório no fluxo automático) no endpoint `GET /api/v1/agents/{clientId}/desired-state`:

1. O agente baixa o novo `.exe` para `downloads\wonderagent-<versao>.exe` (sem propagar credenciais em redirecionamentos entre domínios).
2. Valida o SHA-256 e confere via `--version` se o binário empacota a versão esperada (com backoff automático para evitar loops de reinício).
3. Gera e dispara `downloads\apply-agent-update.ps1` fora da árvore/Job Object do serviço Windows (via WMI `Win32_Process.Create`):
   - Para o serviço `WonderAgent` (via WinSW ou `sc stop`).
   - Cria backup `wonderagent.exe.bak`.
   - Substitui `wonderagent.exe` (com até 10 tentativas caso o Windows retenha lock temporário).
   - Inicia o serviço `WonderAgent`, aguarda a gravação do marcador `.boot-healthy` pelo novo processo e confirma estabilidade do PID por 12s (em **downgrades** para versões anteriores à introdução de `.boot-healthy`, valida automaticamente pela permanência contínua do serviço `Running` + mesmo PID vivo por 25s).
   - Em caso de falha na cópia, no start ou na validação de boot estável, **para o serviço, restaura automaticamente `wonderagent.exe.bak`** e reinicia a versão anterior.
4. Todo o processo é registrado em `C:\ProgramData\WonderAgent\logs\self-update.log`.

## Disparo manual via CLI

```cmd
wonderagent.exe self-update --url https://.../wonderagent-1.1.0.exe --version 1.1.0 --sha256 <hex>
```

## Processo manual (fallback)

```powershell
# 1. Parar o serviço
sc stop WonderAgent

# 2. Fazer backup do executável atual
Copy-Item C:\ProgramData\WonderAgent\wonderagent.exe `
          C:\ProgramData\WonderAgent\wonderagent.exe.bak

# 3. Copiar novo executável
Copy-Item <caminho-do-novo-exe> C:\ProgramData\WonderAgent\wonderagent.exe

# 4. Iniciar o serviço
sc start WonderAgent

# 5. Verificar
wonderagent.exe --version
sc query WonderAgent
```

## Rollback

```powershell
sc stop WonderAgent
Copy-Item C:\ProgramData\WonderAgent\wonderagent.exe.bak `
          C:\ProgramData\WonderAgent\wonderagent.exe
sc start WonderAgent
```

## Notas

- O `application.yaml` não é alterado na atualização do agente
- O `.wonder-version` no diretório de deploy não é afetado
- O agente retoma o poll loop normalmente após restart do serviço
