# Troubleshooting

## Diagnóstico rápido

```
> wonderagent.exe status
> wonderagent.exe detect
```

Verifique também `C:\ProgramData\WonderAgent\logs\agent.log`.

---

## Estados problemáticos

### HUNG

**Sintoma**: `detect` retorna `HUNG`

**Causas comuns**:
- Processo Java em deadlock
- WildFly iniciando (transitório — aguardar)
- Deployment travado

**Ação**:
```
> wonderagent.exe detect   # confirmar HUNG
> taskkill /F /IM java.exe /FI "WINDOWTITLE eq WildFly*"
> wonderagent.exe detect   # deve retornar STOPPED
> wonderagent.exe verif_atualizacao # inicia ciclo — sobe o WildFly e deploya se necessário
```

### HUNG persistente — boot do WildFly nunca termina dentro do timeout

**Sintoma**: `start()` sempre estoura `driver.wildfly.start-timeout-seconds`;
no `standalone/log/server.log` do WildFly o boot fica parado minutos (sem
nenhuma linha de log) e só retoma exatamente quando o `wonderagent.exe`
termina — visível comparando o timestamp de `wonderagent stopped` no log do
agente com a linha seguinte que aparece no `server.log` (diferença de
milissegundos).

**Causa raiz**: bug de `ProcessBuilder` no branch Windows de
`WildflyDriver.start()` — o processo `standalone.bat` era criado sem
redirecionar stdout/stderr, e nada no código drena esses streams. O WildFly
tem um CONSOLE handler de logging ativo além do FILE handler; assim que o
volume de log do boot (WAR grande, muitas classes) enche o buffer do pipe
anônimo do Windows, a escrita no console handler bloqueia — e como o logging
é síncrono entre handlers, isso trava também a escrita em `server.log`. O
bloqueio só é liberado quando o processo pai (wonderagent) termina e o
Windows fecha o handle de leitura do pipe. O branch Linux nunca teve esse
problema porque já redirecionava para `/dev/null` (`nohup ... > /dev/null
2>&1 &`).

**Ação**: corrigido em `WildflyDriver.start()` — `pb.redirectOutput/
redirectError(ProcessBuilder.Redirect.DISCARD)` no branch Windows, espelhando
o que o branch Linux já fazia. `driver.wildfly.start-timeout-seconds` também
foi ajustado para 300s (ver [configuration.md](../operations/configuration.md))
como margem para o tempo real de boot de WARs grandes, mas isso sozinho não
resolvia o travamento — a causa era o pipe, não o tempo de boot.

### PARTIAL

**Sintoma**: `detect` retorna `PARTIAL`

**Causa**: deployment corrompido ou falhou no meio.

**Ação**:
```
> wonderagent.exe detect
# O agente fará forceKill automaticamente no próximo ciclo de poll
# Para forçar imediatamente:
> wonderagent.exe verif_atualizacao
```

### PARTIAL logo após o start — WAR antigo de instalação manual no deployments

**Sintoma**: `start()` falha poucos segundos após o WildFly terminar o boot, com
`waitForState: estado terminal PARTIAL detectado enquanto aguardava RUNNING`. O
`server.log` mostra o servidor `started (with errors)` normalmente e o WildFly
continua rodando depois que o agente sai — ou seja, não é travamento nem timeout
real (o log do agente mostra o elapsed real, bem menor que
`driver.wildfly.start-timeout-seconds`).

**Causa raiz**: o diretório `standalone/deployments` contém, além do `wnfe.war`
gerenciado pelo agente, um WAR de uma instalação manual anterior (ex:
`wnfe-war-2.999.war` com seu marcador `.deployed`). O deployment scanner sobe os
dois. A segunda cópia da mesma aplicação não consegue registrar a persistence
unit e falha:

```
WFLYCTL0013: Operation ("deploy") failed - address: ([("deployment" => "wnfe.war")])
  WFLYJPA0038: Failed to add persistence unit service for com.wonder.wnfe
  Caused by: DuplicateServiceException: Service jboss.naming.context.java.wnfe-EntityManagerFactory is already registered
```

O scanner grava `wnfe.war.failed`, `status` da deployment fica `FAILED`, e
`detectState()` retorna `PARTIAL` corretamente.

**Ação**: remover o artefato antigo e seus marcadores, depois reiniciar:

```
> del standalone\deployments\wnfe-war-*.war
> del standalone\deployments\wnfe-war-*.war.deployed
> del standalone\deployments\wnfe.war.failed
> wonderagent.exe verif_atualizacao
```

O agente detecta e loga essa situação: `deploy()` e o erro de start listam os
artefatos estranhos encontrados em `deploy-path`, e ao terminar em `PARTIAL` o
conteúdo de `{artifact-name}.failed` é impresso no log do agente.

### DEPLOY_FAILED

**Sintoma**: log mostra `Deploy concluído com falha` ou status no servidor central é FAILURE

**Ação**:
1. Verificar log para `failureReason`
2. Checar se o WildFly subiu: `wonderagent.exe detect`
3. Checar health check manualmente: `curl http://localhost:8080/probusweb/health`
4. Se artefato corrompido: reportar ao time Wonder para republicar a versão

---

## Agente não aparece no servidor central

**Causas comuns**:
- `agent.central-url` incorreto
- `agent.jwt-token` expirado ou inválido
- Firewall bloqueando saída HTTPS (porta 443)

**Diagnóstico**:
```
# Testar conectividade manual
curl https://deploy.wonder.com.br/api/v1/agents/<clientId>/desired-state ^
  -H "Authorization: Bearer <token>"
```

---

## Serviço Windows não inicia

```
> sc query WonderAgent
> eventvwr    # Windows Event Viewer → Application log
```

Verificar se `wonderagent.exe` está na pasta de instalação (padrão `C:\ProgramData\WonderAgent\`) e se
`application.yaml` existe e tem `client-id` e `jwt-token` preenchidos.

Serviço com usuário específico (`--service-account`):

- **Erro 1069** (falha de logon): senha errada ou alterada. Rode o instalador de novo informando a senha
  (ou `install --service-account <conta>` com `INSTALL_SERVICE_PASSWORD`).
- **Erro 1385 / "logon como serviço"**: uma GPO de domínio pode remover o direito concedido pelo WinSW —
  peça ao administrador do domínio para incluir a conta em "Fazer logon como serviço".
- **Acesso negado a arquivos**: a conta precisa de acesso à pasta do agente, do WildFly e do JDK; o `install`
  concede Controle Total na pasta do agente e no `--wildfly-home` (e grava a conta em `agent.acl.principals`).
  Se o `jdk.home` estiver em outra pasta, conceda com `icacls <pasta> /grant "DOMINIO\usuario:(OI)(CI)F"`.
- **Agente não consegue iniciar/parar o WildFly** (acesso negado no `sc`): o `install` dá à conta permissão
  sobre os serviços via `sc sdset`; confira com `sc sdshow WildFly` (deve haver uma ACE com o SID da conta)
  e rode o `install` de novo se faltar.
- **Conta atual do serviço**: `(Get-CimInstance Win32_Service -Filter "Name='WildFly'").StartName`.

---

## WildFly: "Address already in use" (8080/9990) após update

Sintoma: `server.log` com `BindException: Address already in use`, um único `java.exe` vivo usando as portas,
serviço `WildFly` em `Stopped` e no Application log eventos `.NET Runtime 1026` do `WildFlyService.exe` com
`IOException ... WildFlyService.out.log because it is being used by another process`. É uma JVM órfã de
um wrapper WinSW que morreu (ver *stop* em `docs/drivers/wildfly-driver.md`); as instâncias extras subidas pelos
restarts do SCM é que falham por porta em uso.

Agentes atuais encerram o órfão sozinhos no próximo deploy. Manualmente:

```powershell
Get-CimInstance Win32_Process -Filter "Name='java.exe'" | ? CommandLine -like '*\wildfly\jboss-modules.jar*' |
  % { taskkill /F /T /PID $_.ProcessId }
# cmd/powershell órfãos do launcher antigo (pai já morto) também podem ser encerrados
sc.exe start WildFly
```

---

## Logs

Localização: `C:\ProgramData\WonderAgent\logs\agent.log`

Níveis úteis para diagnóstico:
```yaml
quarkus:
  log:
    level: DEBUG   # temporário para diagnóstico
```
