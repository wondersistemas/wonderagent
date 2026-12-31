# Operação Offline e Instalação Parcial

Dois cenários fora do fluxo "servidor com rede e banco prontos":

1. **Instalação parcial** — o servidor é pré-instalado na Wonder e depois enviado ao cliente
   final; o banco (e o IP definitivo) só existem lá.
2. **Servidor offline** — rede restrita: o servidor não alcança o central nem o Reposilite;
   as atualizações chegam por pacote copiado por outro meio (pendrive, compartilhamento, RDP).

---

## Instalação parcial (banco ausente ou inacessível)

Com `agent.deploy.require-db=true` (padrão), a cada ciclo o agente testa o banco
(`DB_URL`/`DB_USERNAME`/`DB_PASSWORD`, timeout de 10 s):

| Status | Significado | Efeito |
|---|---|---|
| `NOT_CONFIGURED` | `DB_URL` vazio | deploy retido |
| `UNREACHABLE` | falha de conexão ou login | deploy retido |
| `NO_VERSION` | conectou, mas sem `gerenciador.id_versaodb` | deploy retido |
| `OK` | banco respondendo | deploy normal |

Com deploy retido o agente **provisiona JDK e WildFly e baixa o WAR** normalmente, mas não
faz o deploy: reporta `pendingReason=AGUARDANDO_BANCO` ao central (aviso amarelo no detalhe
da instalação). **Não é falha**: sem rollback, sem `deploy-results`, ciclo com sucesso.
Quando o banco responder, o próximo ciclo deploya o WAR já em cache.

O WildFly **não é iniciado** automaticamente numa instalação nova sem banco (só é reiniciado
se já estava rodando e o `JAVA_HOME` mudou). Para validar a pré-instalação, inicie-o pelo
painel local.

### Roteiro: pré-instalação na Wonder → cliente final

1. Na Wonder, instale com o instalador de acesso embutido (cadastro automático) e o banco
   em branco. Se houver rede, o servidor já aparece no central; sem rede, o cadastro fica
   pendente e é feito no primeiro ciclo com rede.
2. Defina a versão no central (ou deixe "seguir a versão do banco"). O agente provisiona
   JDK/WildFly e deixa o WAR em cache (`AGUARDANDO_BANCO`).
3. No cliente final, configure o banco pelo **painel local** (`http://127.0.0.1:9898`, card
   "Banco de Dados": *Testar conexão* → *Salvar*) ou pela CLI:
   ```
   > wonderagent.exe db-config --url jdbc:oracle:thin:@//10.0.0.20:1521/ORCL --user PROBUS
   ```
   As credenciais vão para o `.env` do agente e do WildFly (reiniciando o WildFly se estiver
   rodando). O próximo ciclo deploya.
4. Troca de IP/hostname não exige nada: o inventário (`serverInfo`) é reenviado a cada ciclo e
   o `clientId`/token não mudam.

Para deploy sem banco (ex: ambiente de demonstração), use `AGENT_DEPLOY_REQUIRE_DB=false` no `.env`.

---

## Servidor offline

### Instalação

No instalador, marque **"Servidor sem acesso à rede da Wonder (modo offline)"**
(grava `AGENT_MODE=offline`, sem cadastro). Opcionalmente selecione o pacote na página
**"Pacote Offline"**: ele é importado ao final e aplicado no primeiro ciclo do serviço.

Instalação silenciosa: `WonderAgent-Setup.exe /SILENT /Bundle="D:\wonder-bundle-x.zip"`
(o modo offline vem das respostas anteriores ou da página de conectividade).

No central, cadastre a instalação manualmente no dashboard (para ter um `clientId`) e informe-o
no agente, se quiser que pacotes e relatórios fiquem associados a ela.

### Gerar o pacote

- **Dashboard do central** → detalhe da instalação → **"Baixar pacote offline"**: monta o ZIP
  a partir do estado desejado (WAR resolvido pela versão do banco, aplicações adicionais habilitadas,
  WildFly, JDK) direto do
  Reposilite. Escolha a plataforma do JDK (Windows x64 padrão).
- **CLI** numa máquina com acesso ao Reposilite:
  ```
  > wonderagent.exe bundle create --db-version 45 --wildfly-version 1.1.0 --jdk-version 25.0.2 --name "Cliente X"
  ```

Formato do pacote: ver [api/central-api.md](../api/central-api.md#pacote-offline-wonder-bundle-zip).
Aplicações adicionais entram com `--extra <artifactId>[:<versão>]` — ver [additional-apps.md](additional-apps.md).
Qualquer componente é opcional — para só atualizar o WAR, gere com apenas `--war-version`/`--db-version`.
O `wonderagent.exe` não vai no pacote: para atualizar o agente, leve o novo instalador.

### Aplicar o pacote

Copie o ZIP para o servidor e:

- **Painel local** → Ações Rápidas → botão *Pacote Offline* (abre um modal) → selecionar arquivo → *Importar Pacote* (aplica em seguida); ou
- **CLI**:
  ```
  > wonderagent.exe bundle import D:\wonder-bundle-cliente-x-2.45.9-2026-12-28.zip --apply
  ```

A importação valida o manifesto e o SHA-256 de cada arquivo antes de tocar no cache — pacote
corrompido ou de outra plataforma é rejeitado sem alterar nada. Os arquivos vão para
`download.temp-dir` com os mesmos nomes do modo online, e o estado desejado offline fica em
`{agent.home}\offline\desired-state.json`.

O ciclo offline: JDK → WildFly (do cache) → gate do banco → deploy do WAR (mesmo pipeline,
health check e rollback do modo online). Se o WAR do pacote já está instalado (mesma versão e
mesmo SHA-1), nada é feito.

### Relatório para o central

O agente offline guarda o último status e os últimos 200 resultados de deploy em
`{agent.home}\offline\`. Para atualizar o inventário no central:

```
> wonderagent.exe report export -o D:\relatorio.json
```

(ou painel local → Ações Rápidas → *Pacote Offline* → "Exportar Relatório"). No dashboard do central → detalhe da instalação →
**"Importar relatório"**. O central rejeita relatório de outra instalação e não duplica o
histórico ao reimportar.

### Voltar ao modo online

Troque `AGENT_MODE=online` no `.env` (com `AGENT_ENROLL_KEY` ou `AGENT_JWT_TOKEN`/`agent.client-id`
configurados) e reinicie o serviço.
