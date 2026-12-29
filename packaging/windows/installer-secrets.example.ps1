# Copie para installer-secrets.ps1 (fora do git) e preencha para gerar o instalador com acesso embutido.
# O build-installer.ps1 carrega este arquivo e compila os valores no WonderAgent-Setup-<versao>.exe:
# o tecnico nao digita Client ID/token/credenciais, e o agente se cadastra sozinho no wonder-central.
#
# ATENCAO: o setup.exe gerado contem estes segredos (extraiveis com innoextract).
#  - Distribua o instalador apenas internamente.
#  - Use um usuario do Reposilite SOMENTE-LEITURA.
#  - A chave de cadastro deve estar em WONDER_ENROLLMENT_KEYS do wonder-central; para revogar um instalador
#    vazado, remova a chave de la (instalacoes ja cadastradas continuam funcionando com seus tokens).

$WonderCentralUrl   = "https://deploy.wonder.com.br"
$WonderEnrollKey    = ""   # openssl rand -base64 32
$WonderRepoUrl      = "http://192.168.0.86:8082"
$WonderRepoUser     = "wnfe-deploy"
$WonderRepoPassword = ""
