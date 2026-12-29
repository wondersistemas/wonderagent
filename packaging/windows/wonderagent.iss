; WonderAgent — Instalador Windows (Inno Setup 6)
; Compilar com: iscc /DAppVersion=1.0.0 packaging\windows\wonderagent.iss

#ifndef AppVersion
  #define AppVersion "1.0.0-SNAPSHOT"
#endif

; Acesso embutido (opcional): definidos pelo build-installer.ps1 a partir de installer-secrets.ps1.
; Com EnrollKey definido, o tecnico nao digita Client ID, token nem credenciais do Reposilite:
; o agente se cadastra sozinho no servidor central. Valores ja escapados para string Pascal ('' para ').
#ifndef CentralUrl
  #define CentralUrl ""
#endif
#ifndef EnrollKey
  #define EnrollKey ""
#endif
#ifndef RepoUrl
  #define RepoUrl ""
#endif
#ifndef RepoUser
  #define RepoUser ""
#endif
#ifndef RepoPassword
  #define RepoPassword ""
#endif

#define AppName "WonderAgent"
#define AppPublisher "Wonder Sistemas"
#define AppExeName "wonderagent.exe"

[Setup]
AppId={{8D6E4A7F-2E92-4D5A-9F0E-1D3C4E8A9B21}
AppName={#AppName}
AppVersion={#AppVersion}
AppPublisher={#AppPublisher}
DefaultDirName={commonappdata}\{#AppName}
; Sempre pergunta a pasta (inclusive em upgrades, pre-preenchida com a pasta anterior)
DisableDirPage=no
UsePreviousAppDir=yes
DirExistsWarning=no
DefaultGroupName={#AppName}
DisableProgramGroupPage=yes
OutputDir=output
OutputBaseFilename=WonderAgent-Setup-{#AppVersion}
Compression=lzma2/ultra64
SolidCompression=yes
WizardStyle=modern
PrivilegesRequired=admin
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
CloseApplications=no
UninstallDisplayName={#AppName}

[Languages]
Name: "ptbr"; MessagesFile: "compiler:Languages\BrazilianPortuguese.isl"
Name: "en"; MessagesFile: "compiler:Default.isl"

[Files]
Source: "dist\wonderagent.exe"; DestDir: "{app}"; Flags: ignoreversion
Source: "dist\winsw.exe"; DestDir: "{app}"; Flags: ignoreversion

[Dirs]
Name: "{app}\logs"
Name: "{app}\downloads"

[Icons]
Name: "{group}\WonderAgent — Painel Local"; Filename: "http://127.0.0.1:9898"
Name: "{group}\WonderAgent — Pasta de Logs"; Filename: "{app}\logs"
Name: "{group}\Desinstalar WonderAgent"; Filename: "{uninstallexe}"

[Run]
Filename: "http://127.0.0.1:9898"; Description: "Abrir Painel Local do WonderAgent no navegador"; Flags: shellexec postinstall skipifsilent unchecked; Check: IsUiEnabled

[UninstallRun]
; Remove o servico WildFly apenas se esta instalacao registrou o WildFly via WinSW; preserva dados, application.yaml e .env
Filename: "{app}\wonderagent.exe"; Parameters: "uninstall --work-dir ""{app}"" --with-wildfly"; Flags: runhidden waituntilterminated; RunOnceId: "UninstallWonderAgentAndWildfly"; Check: ShouldUninstallWildflyService
Filename: "{app}\wonderagent.exe"; Parameters: "uninstall --work-dir ""{app}"""; Flags: runhidden waituntilterminated; RunOnceId: "UninstallWonderAgentOnly"; Check: not ShouldUninstallWildflyService

[Code]
var
  NamePage: TInputQueryWizardPage;
  ModePage: TInputOptionWizardPage;
  BundlePage: TInputFileWizardPage;
  CentralPage: TInputQueryWizardPage;
  RepoPage: TInputQueryWizardPage;
  DbPage: TInputQueryWizardPage;
  OptionsPage: TInputOptionWizardPage;
  AccountPage: TInputOptionWizardPage;
  AccountCredPage: TInputQueryWizardPage;
  DefaultsLoadedFor: string;

function LogonUser(lpszUsername, lpszDomain, lpszPassword: string; dwLogonType, dwLogonProvider: Integer;
  var phToken: Integer): Integer;
  external 'LogonUserW@advapi32.dll stdcall';

function CloseHandle(hObject: Integer): Integer;
  external 'CloseHandle@kernel32.dll stdcall';

function SetEnvironmentVariableW(lpName: string; lpValue: string): Boolean;
  external 'SetEnvironmentVariableW@kernel32.dll stdcall';

function BoolToStrLower(B: Boolean): string;
begin
  if B then Result := 'true' else Result := 'false';
end;

function StrToBoolDef(S: string; Def: Boolean): Boolean;
begin
  if CompareText(Trim(S), 'true') = 0 then
    Result := True
  else if CompareText(Trim(S), 'false') = 0 then
    Result := False
  else
    Result := Def;
end;

function QuoteArg(S: string): string;
begin
  Result := '"' + S + '"';
end;

{ Client ID ainda nao definido = cadastro automatico }
function IsBlankClientId(const S: string): Boolean;
begin
  Result := (Trim(S) = '') or (CompareText(Trim(S), 'CONFIGURE-ME') = 0);
end;

{ Instalador gerado com acesso embutido (chave de cadastro + Reposilite) }
function HasEmbeddedAccess: Boolean;
begin
  Result := '{#EnrollKey}' <> '';
end;

function IsOfflineMode: Boolean;
begin
  Result := ModePage.Values[0];
end;

{ Paginas manuais de Servidor Central / Reposilite: sempre sem acesso embutido; com ele, so no modo avancado }
function IsManualConfig: Boolean;
begin
  Result := (not HasEmbeddedAccess) or ModePage.Values[1];
end;

function IsUiEnabled: Boolean;
begin
  Result := OptionsPage.Values[2];
end;

function IsEffectiveWildflyService: Boolean;
begin
  Result := OptionsPage.Values[0] and OptionsPage.Values[1];
end;

function ShouldUninstallWildflyService: Boolean;
begin
  Result := IsEffectiveWildflyService;
end;

procedure OnOptionsClickCheck(Sender: TObject);
begin
  OptionsPage.CheckListBox.ItemEnabled[1] := OptionsPage.Values[0];
  if not OptionsPage.Values[0] then
    OptionsPage.Values[1] := False;
end;

{ Le um valor escalar pelo caminho hierarquico "secao.subsecao.chave" (ex: "download.repository.url")
  de um application.yaml existente, evitando colisao com chaves homonimas em outras secoes (ex: db.url) }
function ReadExistingYamlPath(const FilePath, DottedKey, Fallback: string): string;
var
  Lines: TArrayOfString;
  PathKeys: array[0..9] of string;
  PathIndents: array[0..9] of Integer;
  Depth, I, J, Indent, ColonPos: Integer;
  RawLine, Trimmed, Key, RawVal, FullKey: string;
begin
  Result := Fallback;
  if not FileExists(FilePath) then Exit;
  if not LoadStringsFromFile(FilePath, Lines) then Exit;
  Depth := 0;

  for I := 0 to GetArrayLength(Lines) - 1 do
  begin
    RawLine := Lines[I];
    Trimmed := Trim(RawLine);
    if (Trimmed = '') or (Trimmed[1] = '#') or (Trimmed[1] = '-') then
      Continue;

    Indent := 0;
    while (Indent < Length(RawLine)) and (RawLine[Indent + 1] = ' ') do
      Indent := Indent + 1;

    ColonPos := Pos(':', Trimmed);
    if ColonPos <= 1 then
      Continue;

    Key := Trim(Copy(Trimmed, 1, ColonPos - 1));
    if (Length(Key) >= 2) and (Key[1] = '"') and (Key[Length(Key)] = '"') then
      Key := Copy(Key, 2, Length(Key) - 2);

    while (Depth > 0) and (PathIndents[Depth - 1] >= Indent) do
      Depth := Depth - 1;

    if Depth <= 9 then
    begin
      PathKeys[Depth] := Key;
      PathIndents[Depth] := Indent;
      Depth := Depth + 1;
    end;

    FullKey := '';
    for J := 0 to Depth - 1 do
    begin
      if J > 0 then FullKey := FullKey + '.';
      FullKey := FullKey + PathKeys[J];
    end;

    if CompareText(FullKey, DottedKey) = 0 then
    begin
      RawVal := Trim(Copy(Trimmed, ColonPos + 1, Length(Trimmed)));
      if (Length(RawVal) >= 2) and (RawVal[1] = '"') and (RawVal[Length(RawVal)] = '"') then
        RawVal := Copy(RawVal, 2, Length(RawVal) - 2);
      if RawVal <> '' then
      begin
        Result := RawVal;
        Exit;
      end;
    end;
  end;
end;

{ JDBC thin no formato de service name, montado a partir de servidor/porta/servico da pagina do Oracle }
function BuildOracleJdbcUrl: string;
begin
  Result := 'jdbc:oracle:thin:@//' + Trim(DbPage.Values[0]) + ':' + Trim(DbPage.Values[1]) +
    '/' + Trim(DbPage.Values[2]);
end;

{ Separa jdbc:oracle:thin:@[//]host[:porta]/servico (formato antigo gravado como DbUrl).
  Retorna False para formatos nao reconhecidos (ex: descritor TNS). }
function ParseOracleJdbcUrl(Url: string; var Host, Port, Service: string): Boolean;
var
  P: Integer;
begin
  Result := False;
  Url := Trim(Url);
  if Pos('jdbc:oracle:thin:@', Lowercase(Url)) <> 1 then Exit;
  Delete(Url, 1, Length('jdbc:oracle:thin:@'));
  if Copy(Url, 1, 2) = '//' then Delete(Url, 1, 2);
  if (Url = '') or (Url[1] = '(') then Exit;
  P := Pos('/', Url);
  if P = 0 then Exit;
  Service := Copy(Url, P + 1, Length(Url));
  Url := Copy(Url, 1, P - 1);
  P := Pos(':', Url);
  if P > 0 then
  begin
    Host := Copy(Url, 1, P - 1);
    Port := Copy(Url, P + 1, Length(Url));
  end
  else
  begin
    Host := Url;
    Port := '1521';
  end;
  Result := (Host <> '') and (Service <> '');
end;

{ Valores iniciais da pagina do Oracle: dados da instalacao anterior (inclusive o antigo DbUrl)
  ou sugestoes padrao (porta 1521, servico ORCL) }
procedure LoadDbDefaults;
var
  Host, Port, Service: string;
begin
  Host := GetPreviousData('DbHost', '');
  Port := GetPreviousData('DbPort', '');
  Service := GetPreviousData('DbService', '');
  if (Host = '') and not ParseOracleJdbcUrl(GetPreviousData('DbUrl', ''), Host, Port, Service) then
  begin
    Host := '';
    Port := '';
    Service := '';
  end;
  if Port = '' then Port := '1521';
  if Service = '' then Service := 'ORCL';
  DbPage.Values[0] := Host;
  DbPage.Values[1] := Port;
  DbPage.Values[2] := Service;
  DbPage.Values[3] := GetPreviousData('DbUser', '');
  DbPage.Values[4] := '';
end;

{ Carrega os valores padrao das paginas a partir do application.yaml da pasta escolhida
  (GetPreviousData tem prioridade). Chamado na inicializacao e sempre que a pasta muda. }
procedure LoadDefaultsFromDir(const AppDir: string);
var
  DefaultYaml: string;
begin
  DefaultYaml := AddBackslash(AppDir) + 'application.yaml';
  DefaultsLoadedFor := AppDir;

  CentralPage.Values[0] := GetPreviousData('ClientId',
    ReadExistingYamlPath(DefaultYaml, 'agent.client-id', ''));
  if IsBlankClientId(CentralPage.Values[0]) then
    CentralPage.Values[0] := '';
  CentralPage.Values[1] := GetPreviousData('CentralUrl',
    ReadExistingYamlPath(DefaultYaml, 'agent.central-url', 'https://deploy.wonder.com.br'));
  CentralPage.Values[3] := GetPreviousData('PollInterval',
    ReadExistingYamlPath(DefaultYaml, 'agent.poll-interval', 'PT300S'));

  RepoPage.Values[0] := GetPreviousData('RepoUrl',
    ReadExistingYamlPath(DefaultYaml, 'download.repository.url', 'http://192.168.0.86:8082'));
  RepoPage.Values[1] := GetPreviousData('RepoUser',
    ReadExistingYamlPath(DefaultYaml, 'download.repository.username', 'wnfe-deploy'));
  RepoPage.Values[3] := GetPreviousData('ArtifactName',
    ReadExistingYamlPath(DefaultYaml, 'driver.wildfly.artifact-name', 'wnfe.war'));

  OptionsPage.Values[1] := StrToBoolDef(GetPreviousData('WithWildflyService',
    ReadExistingYamlPath(DefaultYaml, 'driver.wildfly.service-mode', 'true')), True);
  OptionsPage.Values[2] := StrToBoolDef(GetPreviousData('UiEnabled',
    ReadExistingYamlPath(DefaultYaml, 'agent.ui.enabled', 'true')), True);
  OptionsPage.Values[3] := StrToBoolDef(GetPreviousData('SelfUpdateEnabled',
    ReadExistingYamlPath(DefaultYaml, 'agent.self-update.enabled', 'true')), True);
  OnOptionsClickCheck(nil);
end;

{ Usuario que esta executando o instalador (DOMINIO\usuario) }
function InstallingUserAccount: string;
var
  Domain: string;
begin
  Domain := GetEnv('USERDOMAIN');
  if Domain = '' then Domain := '.';
  Result := Domain + '\' + GetUserNameString;
end;

function IsUserAccountSelected: Boolean;
begin
  Result := OptionsPage.Values[0] and AccountPage.Values[1];
end;

function PreviousAccountMode: string;
begin
  Result := GetPreviousData('ServiceAccountMode', '');
end;

function CentralPageDescription: string;
begin
  Result := 'Deixe o Client ID vazio para o agente se cadastrar sozinho no servidor central';
  if HasEmbeddedAccess then
    Result := Result + ' (chave de cadastro embutida neste instalador).'
  else
    Result := Result + ' usando a chave de cadastro (ultimo campo).';
  Result := Result + ' Cadastro manual: informe Client ID e Token JWT do dashboard. ' +
    'Em atualizacoes, deixe o Token JWT em branco para manter o valor atual do .env.';
end;

procedure InitializeWizard;
var
  InitialDir: string;
begin
  // Pagina 0a: Identificacao (nome no servidor central)
  NamePage := CreateInputQueryPage(wpSelectDir,
    'Identificacao da Instalacao',
    'Como esta instalacao aparecera no painel da Wonder.',
    'Use o nome do cliente e o ambiente (ex: Cliente X - Producao). Pode ser alterado depois no servidor central. ' +
    'Vazio usa o nome do computador.');
  NamePage.Add('Nome desta instalacao:', False);
  NamePage.Values[0] := ExpandConstant('{param:DisplayName|}');
  if NamePage.Values[0] = '' then
    NamePage.Values[0] := GetPreviousData('DisplayName', '');

  // Pagina 0b: Conectividade
  ModePage := CreateInputOptionPage(NamePage.ID,
    'Conectividade',
    'Como este servidor acessa a Wonder.',
    'No modo offline o agente nao acessa o servidor central nem o Reposilite: as atualizacoes chegam por pacote ' +
    '(gerado no servidor central) copiado manualmente e importado pelo painel local ou por "wonderagent bundle import".',
    False, False);
  ModePage.Add('Servidor sem acesso a rede da Wonder (modo offline - atualizacoes por pacote)');
  if HasEmbeddedAccess then
    ModePage.Add('Configurar manualmente servidor central e Reposilite (avancado)');
  ModePage.Values[0] := StrToBoolDef(GetPreviousData('OfflineMode', 'false'), False);
  if HasEmbeddedAccess then
    ModePage.Values[1] := StrToBoolDef(GetPreviousData('AdvancedConfig', 'false'), False);

  // Pagina 0c: Pacote offline (so no modo offline; opcional)
  BundlePage := CreateInputFilePage(ModePage.ID,
    'Pacote Offline (Opcional)',
    'Pacote wonder-bundle-*.zip gerado no servidor central ("Baixar pacote offline").',
    'Se ja tiver o pacote neste servidor, selecione-o: ele e importado ao final da instalacao e aplicado ' +
    '(JDK, WildFly e WAR) no primeiro ciclo do servico. Deixe em branco para importar depois pelo painel local ' +
    'ou por "wonderagent bundle import <arquivo> --apply".');
  BundlePage.Add('Arquivo do pacote:', 'Pacotes WonderAgent (*.zip)|*.zip|Todos os arquivos|*.*', '.zip');
  BundlePage.Values[0] := ExpandConstant('{param:Bundle|}');

  // Pagina 1: Servidor Central
  CentralPage := CreateInputQueryPage(BundlePage.ID,
    'Servidor Central Wonder',
    'Informe os dados de identificacao desta instalacao.',
    CentralPageDescription);
  CentralPage.Add('Client ID (vazio = cadastro automatico):', False);
  CentralPage.Add('URL do Servidor Central:', False);
  CentralPage.Add('Token JWT do Agente (so com Client ID informado):', True);
  CentralPage.Add('Intervalo de Poll (ISO-8601):', False);
  if not HasEmbeddedAccess then
    CentralPage.Add('Chave de cadastro automatico (WONDER_ENROLLMENT_KEYS do central):', True);
  CentralPage.Values[2] := '';

  // Pagina 2: Repositorio e WildFly
  RepoPage := CreateInputQueryPage(CentralPage.ID,
    'Repositorio de Artefatos e Aplicacao',
    'Configuracao do Reposilite e nome do artefato WAR.',
    'Em atualizacoes, deixe a senha em branco para preservar a senha atual do .env (caminhos e chaves customizados do application.yaml tambem sao preservados).');
  RepoPage.Add('URL do Reposilite:', False);
  RepoPage.Add('Usuario do Reposilite:', False);
  RepoPage.Add('Senha do Reposilite:', True);
  RepoPage.Add('Nome do WAR:', False);
  RepoPage.Values[2] := '';

  // Pagina 3: Banco Oracle (opcional)
  DbPage := CreateInputQueryPage(RepoPage.ID,
    'Banco de Dados Oracle (Opcional)',
    'Conexao usada para ler gerenciador.id_versaodb e propagar para o WildFly.',
    'Deixe o servidor em branco para configurar posteriormente em .env (ou manter a configuracao atual em atualizacoes). ' +
    'Em atualizacoes, senha em branco mantem a senha atual.');
  DbPage.Add('Servidor Oracle (host ou IP; vazio = nao configurar agora):', False);
  DbPage.Add('Porta:', False);
  DbPage.Add('Servico (service name):', False);
  DbPage.Add('Usuario Oracle:', False);
  DbPage.Add('Senha Oracle:', True);
  LoadDbDefaults;

  // Pagina 4: Opcoes de Servico e Painel
  OptionsPage := CreateInputOptionPage(DbPage.ID,
    'Servicos Windows e Recursos',
    'Selecione como o WonderAgent deve operar neste servidor.',
    'Os servicos sao registrados via WinSW (sem dependencia de NSSM). Em upgrades, um WildFly ja em execucao permanece ativo sem interrupcao.',
    False, False);
  OptionsPage.Add('Instalar e iniciar servico Windows "WonderAgent" automaticamente');
  OptionsPage.Add('Registrar tambem o WildFly como servico Windows (WinSW)');
  OptionsPage.Add('Habilitar painel web local em http://127.0.0.1:9898');
  OptionsPage.Add('Habilitar auto-update automatico do agente');
  OptionsPage.Values[0] := StrToBoolDef(GetPreviousData('InstallAgentService', 'true'), True);
  OptionsPage.CheckListBox.OnClickCheck := @OnOptionsClickCheck;

  // Pagina 5: Conta de logon do servico
  AccountPage := CreateInputOptionPage(OptionsPage.ID,
    'Conta do Servico Windows',
    'Escolha com qual usuario do Windows o servico deve ser executado.',
    'Certificados A3 (token/cartao PKCS#11) costumam estar acessiveis apenas para o usuario que os usa no desktop. ' +
    'Nesse caso, escolha um usuario especifico: os servicos WonderAgent e WildFly rodarao com ele, e ele recebe ' +
    'Controle Total na pasta de instalacao (assim como o usuario que esta instalando) e permissao para iniciar/parar os servicos.',
    True, False);
  AccountPage.Add('Conta padrao de servicos do Windows (LocalSystem)');
  AccountPage.Add('Usuario especifico (ex: usuario do desktop com o certificado A3)');
  if PreviousAccountMode = 'user' then
    AccountPage.SelectedValueIndex := 1
  else
    AccountPage.SelectedValueIndex := 0;

  // Pagina 6: Credenciais do usuario especifico
  AccountCredPage := CreateInputQueryPage(AccountPage.ID,
    'Usuario do Servico',
    'Informe a conta Windows que executara o servico.',
    'Use DOMINIO\usuario ou .\usuario (conta local). Os dois servicos (WonderAgent e WildFly) usam esta conta; ' +
    'o direito "Fazer logon como servico" e concedido automaticamente. ' +
    'A senha nao e gravada em disco. Em atualizacoes com o mesmo usuario, deixe a senha em branco para manter a credencial atual ' +
    '(informar a senha reaplica a conta e reinicia o servico).');
  AccountCredPage.Add('Usuario:', False);
  AccountCredPage.Add('Senha:', True);
  AccountCredPage.Add('Confirmar senha:', True);
  AccountCredPage.Values[0] := GetPreviousData('ServiceAccount', InstallingUserAccount);
  AccountCredPage.Values[1] := '';
  AccountCredPage.Values[2] := '';

  InitialDir := WizardDirValue;
  if InitialDir = '' then
    InitialDir := ExpandConstant('{commonappdata}\{#AppName}');
  LoadDefaultsFromDir(InitialDir);
end;

function ShouldSkipPage(PageID: Integer): Boolean;
begin
  Result := False;
  if PageID = BundlePage.ID then
    Result := not IsOfflineMode
  else if (PageID = CentralPage.ID) or (PageID = RepoPage.ID) then
    Result := IsOfflineMode or not IsManualConfig
  else if PageID = AccountPage.ID then
    Result := not OptionsPage.Values[0]
  else if PageID = AccountCredPage.ID then
    Result := not IsUserAccountSelected;
end;

procedure RegisterPreviousData(PreviousDataKey: Integer);
begin
  SetPreviousData(PreviousDataKey, 'DisplayName', Trim(NamePage.Values[0]));
  SetPreviousData(PreviousDataKey, 'OfflineMode', BoolToStrLower(IsOfflineMode));
  if HasEmbeddedAccess then
    SetPreviousData(PreviousDataKey, 'AdvancedConfig', BoolToStrLower(ModePage.Values[1]));
  SetPreviousData(PreviousDataKey, 'ClientId', Trim(CentralPage.Values[0]));
  SetPreviousData(PreviousDataKey, 'CentralUrl', Trim(CentralPage.Values[1]));
  SetPreviousData(PreviousDataKey, 'PollInterval', Trim(CentralPage.Values[3]));
  SetPreviousData(PreviousDataKey, 'RepoUrl', Trim(RepoPage.Values[0]));
  SetPreviousData(PreviousDataKey, 'RepoUser', Trim(RepoPage.Values[1]));
  SetPreviousData(PreviousDataKey, 'ArtifactName', Trim(RepoPage.Values[3]));
  SetPreviousData(PreviousDataKey, 'DbHost', Trim(DbPage.Values[0]));
  SetPreviousData(PreviousDataKey, 'DbPort', Trim(DbPage.Values[1]));
  SetPreviousData(PreviousDataKey, 'DbService', Trim(DbPage.Values[2]));
  SetPreviousData(PreviousDataKey, 'DbUser', Trim(DbPage.Values[3]));
  SetPreviousData(PreviousDataKey, 'InstallAgentService', BoolToStrLower(OptionsPage.Values[0]));
  SetPreviousData(PreviousDataKey, 'WithWildflyService', BoolToStrLower(IsEffectiveWildflyService));
  SetPreviousData(PreviousDataKey, 'UiEnabled', BoolToStrLower(OptionsPage.Values[2]));
  SetPreviousData(PreviousDataKey, 'SelfUpdateEnabled', BoolToStrLower(OptionsPage.Values[3]));
  if OptionsPage.Values[0] then
  begin
    if IsUserAccountSelected then
    begin
      SetPreviousData(PreviousDataKey, 'ServiceAccountMode', 'user');
      SetPreviousData(PreviousDataKey, 'ServiceAccount', Trim(AccountCredPage.Values[0]));
    end
    else
      SetPreviousData(PreviousDataKey, 'ServiceAccountMode', 'system');
  end;
end;

{ Raiz de unidade (C:\) nunca e aceita: o instalador remove a heranca de ACL da pasta escolhida }
function IsDriveRoot(const Dir: string): Boolean;
begin
  Result := Length(RemoveBackslashUnlessRoot(Dir)) <= 3;
end;

{ Aceita pasta inexistente, vazia ou que ja seja uma instalacao do WonderAgent }
function IsDirSafeForInstall(const Dir: string): Boolean;
var
  FindRec: TFindRec;
begin
  Result := True;
  if not DirExists(Dir) then Exit;
  if FileExists(AddBackslash(Dir) + '{#AppExeName}') or FileExists(AddBackslash(Dir) + 'application.yaml') then Exit;
  if FindFirst(AddBackslash(Dir) + '*', FindRec) then
  begin
    try
      repeat
        if (FindRec.Name <> '.') and (FindRec.Name <> '..') then
        begin
          Result := False;
          Exit;
        end;
      until not FindNext(FindRec);
    finally
      FindClose(FindRec);
    end;
  end;
end;

function SplitAccount(const Account: string; var Domain, User: string): Boolean;
var
  P: Integer;
begin
  Result := False;
  P := Pos('\', Account);
  if Pos('@', Account) > 0 then Exit;
  if P > 0 then
  begin
    Domain := Trim(Copy(Account, 1, P - 1));
    User := Trim(Copy(Account, P + 1, Length(Account)));
  end
  else
  begin
    Domain := '.';
    User := Trim(Account);
  end;
  if Domain = '' then Domain := '.';
  Result := (User <> '') and (Pos('\', User) = 0);
end;

{ Valida usuario/senha via LogonUser (logon de rede, sem criar sessao).
  1385 = ERROR_LOGON_TYPE_NOT_GRANTED: credencial valida, apenas o tipo de logon e negado por politica. }
function ValidateAccountCredentials(const Account, Password: string): Boolean;
var
  Domain, User: string;
  Token, Err: Integer;
begin
  Result := False;
  if not SplitAccount(Account, Domain, User) then
  begin
    MsgBox('Conta invalida. Use DOMINIO\usuario ou .\usuario.', mbError, MB_OK);
    Exit;
  end;
  Token := 0;
  if LogonUser(User, Domain, Password, 3 { LOGON32_LOGON_NETWORK }, 0, Token) <> 0 then
  begin
    CloseHandle(Token);
    Result := True;
    Exit;
  end;
  Err := DLLGetLastError;
  if Err = 1385 then
  begin
    Result := True;
    Exit;
  end;
  if Err = 1326 then
    MsgBox('Usuario ou senha invalidos para ' + Account + '.', mbError, MB_OK)
  else
    Result := MsgBox('Nao foi possivel validar a conta ' + Account + ' (erro ' + IntToStr(Err) + '). ' +
      'Continuar mesmo assim?', mbConfirmation, MB_YESNO) = IDYES;
end;

function EnvFileHasKey(const EnvPath, Key: string): Boolean;
var
  Lines: TArrayOfString;
  I: Integer;
begin
  Result := False;
  if not LoadStringsFromFile(EnvPath, Lines) then Exit;
  for I := 0 to GetArrayLength(Lines) - 1 do
    if Pos(Key + '=', Trim(Lines[I])) = 1 then
    begin
      Result := True;
      Exit;
    end;
end;

{ Chave de cadastro efetiva: embutida no build ou digitada na pagina do Servidor Central }
function EffectiveEnrollKey: string;
begin
  if HasEmbeddedAccess then
    Result := '{#EnrollKey}'
  else
    Result := Trim(CentralPage.Values[4]);
end;

function NextButtonClick(CurPageID: Integer): Boolean;
var
  Dir, Account: string;
begin
  Result := True;
  if (CurPageID = BundlePage.ID) and (Trim(BundlePage.Values[0]) <> '') and not FileExists(Trim(BundlePage.Values[0])) then
  begin
    MsgBox('Arquivo do pacote nao encontrado: ' + Trim(BundlePage.Values[0]), mbError, MB_OK);
    Result := False;
    Exit;
  end;
  if CurPageID = wpSelectDir then
  begin
    Dir := RemoveBackslashUnlessRoot(WizardDirValue);
    if IsDriveRoot(Dir) then
    begin
      MsgBox('Escolha uma pasta dedicada (ex: C:\WonderAgent), nao a raiz da unidade.', mbError, MB_OK);
      Result := False;
      Exit;
    end;
    if not IsDirSafeForInstall(Dir) then
    begin
      MsgBox('A pasta ' + Dir + ' ja contem outros arquivos. Escolha uma pasta vazia ou uma instalacao existente do WonderAgent ' +
        '(as permissoes da pasta sao restritas a SYSTEM e Administradores).', mbError, MB_OK);
      Result := False;
      Exit;
    end;
    if (WizardForm.PrevAppDir <> '') and (CompareText(RemoveBackslashUnlessRoot(WizardForm.PrevAppDir), Dir) <> 0) then
    begin
      if MsgBox('Ja existe uma instalacao em ' + WizardForm.PrevAppDir + '. Instalar em outra pasta nao move a configuracao ' +
        'nem o WildFly existentes, e os servicos passarao a apontar para a nova pasta. Continuar?',
        mbConfirmation, MB_YESNO) <> IDYES then
      begin
        Result := False;
        Exit;
      end;
    end;
    if CompareText(DefaultsLoadedFor, Dir) <> 0 then
      LoadDefaultsFromDir(Dir);
  end
  else if CurPageID = AccountCredPage.ID then
  begin
    Account := Trim(AccountCredPage.Values[0]);
    if Account = '' then
    begin
      MsgBox('Informe o usuario do servico.', mbError, MB_OK);
      Result := False;
    end
    else if AccountCredPage.Values[1] <> AccountCredPage.Values[2] then
    begin
      MsgBox('A senha e a confirmacao nao conferem.', mbError, MB_OK);
      Result := False;
    end
    else if AccountCredPage.Values[1] = '' then
    begin
      // Sem senha so e possivel manter a mesma conta ja registrada em uma instalacao anterior
      if not ((PreviousAccountMode = 'user') and
              (CompareText(GetPreviousData('ServiceAccount', ''), Account) = 0)) then
      begin
        MsgBox('Informe a senha da conta ' + Account + '.', mbError, MB_OK);
        Result := False;
      end;
    end
    else
      Result := ValidateAccountCredentials(Account, AccountCredPage.Values[1]);
  end
  else if (CurPageID = DbPage.ID) and (Trim(DbPage.Values[0]) <> '') then
  begin
    if StrToIntDef(Trim(DbPage.Values[1]), 0) <= 0 then
    begin
      MsgBox('Informe uma porta valida para o Oracle (padrao: 1521).', mbError, MB_OK);
      Result := False;
    end
    else if Trim(DbPage.Values[2]) = '' then
    begin
      MsgBox('Informe o servico (service name) do Oracle (ex: ORCL).', mbError, MB_OK);
      Result := False;
    end
    else if Trim(DbPage.Values[3]) = '' then
    begin
      MsgBox('Informe o usuario Oracle.', mbError, MB_OK);
      Result := False;
    end;
  end
  else if CurPageID = CentralPage.ID then
  begin
    if Trim(CentralPage.Values[1]) = '' then
    begin
      MsgBox('Informe a URL do Servidor Central.', mbError, MB_OK);
      Result := False;
    end
    else if IsBlankClientId(CentralPage.Values[0]) then
    begin
      // Cadastro automatico: precisa da chave (embutida ou digitada)
      if EffectiveEnrollKey = '' then
      begin
        MsgBox('Informe a chave de cadastro automatico, ou o Client ID e o Token JWT da instalacao (cadastro manual).',
          mbError, MB_OK);
        Result := False;
      end;
    end
    else if (CentralPage.Values[2] = '') and
            not EnvFileHasKey(AddBackslash(WizardDirValue) + '.env', 'AGENT_JWT_TOKEN') then
    begin
      MsgBox('Informe o Token JWT da instalacao ' + Trim(CentralPage.Values[0]) +
        ' (ou deixe o Client ID vazio para cadastro automatico).', mbError, MB_OK);
      Result := False;
    end;
  end;
end;

function IsUserAccountSelectedSafe: Boolean;
begin
  Result := (AccountPage <> nil) and IsUserAccountSelected;
end;

{ Contas com Controle Total alem de SYSTEM e Administradores: usuario que esta instalando e,
  se escolhido, o usuario dos servicos. Retornadas separadas por quebra de linha. }
function AclPrincipals: TArrayOfString;
var
  Installer, Svc: string;
begin
  Installer := InstallingUserAccount;
  SetArrayLength(Result, 1);
  Result[0] := Installer;
  if IsUserAccountSelectedSafe then
  begin
    Svc := Trim(AccountCredPage.Values[0]);
    if CompareText(Svc, Installer) <> 0 then
    begin
      SetArrayLength(Result, 2);
      Result[1] := Svc;
    end;
  end;
end;

function RestrictDirAcl(const DirPath: string): Boolean;
var
  IcaclsExe, Params: string;
  Principals: TArrayOfString;
  ResultCode, I: Integer;
begin
  IcaclsExe := ExpandConstant('{sys}\icacls.exe');
  Params := QuoteArg(DirPath) + ' /inheritance:r /grant:r "*S-1-5-18:(OI)(CI)F" "*S-1-5-32-544:(OI)(CI)F"';
  Principals := AclPrincipals;
  for I := 0 to GetArrayLength(Principals) - 1 do
    Params := Params + ' ' + QuoteArg(Principals[I] + ':(OI)(CI)F');
  Result := Exec(IcaclsExe, Params, '', SW_HIDE, ewWaitUntilTerminated, ResultCode) and (ResultCode = 0);
end;

{ Testa abertura real para escrita exclusiva (detecta lock de imagem de executavel em execucao no Windows) }
function IsFileUnlockedForWrite(const FilePath: string): Boolean;
var
  FS: TFileStream;
begin
  if not FileExists(FilePath) then
  begin
    Result := True;
    Exit;
  end;
  Result := False;
  try
    FS := TFileStream.Create(FilePath, fmOpenReadWrite or fmShareExclusive);
    FS.Free;
    Result := True;
  except
    Result := False;
  end;
end;

// Encerra apenas processos wonderagent.exe cujo ExecutablePath corresponde a esta instalacao (diretorio app),
// preservando outras instalacoes na mesma maquina
procedure ForceKillExecutableAtPath(const TargetPath: string);
var
  PsExe, EscapedPath, PsCmd: string;
  ResultCode: Integer;
begin
  PsExe := ExpandConstant('{sys}\WindowsPowerShell\v1.0\powershell.exe');
  if not FileExists(PsExe) then PsExe := 'powershell.exe';
  EscapedPath := TargetPath;
  StringChangeEx(EscapedPath, '''', '''''', True);
  PsCmd := '-NoProfile -NonInteractive -ExecutionPolicy Bypass -Command "' +
    '$p = ''' + EscapedPath + '''; ' +
    'Get-CimInstance Win32_Process -Filter \"Name = ''wonderagent.exe''\" -ErrorAction SilentlyContinue | ' +
    'Where-Object { $_.ExecutablePath -and ($_.ExecutablePath -ieq $p) } | ' +
    'ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }"';
  Exec(PsExe, PsCmd, '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
var
  AppDir, WrapperExe, ExePath, WinSwPath: string;
  ResultCode, Attempt: Integer;
begin
  Result := '';
  AppDir := ExpandConstant('{app}');
  ForceDirectories(AppDir);
  ForceDirectories(AppDir + '\logs');
  ForceDirectories(AppDir + '\downloads');

  // 1. Remove heranca permissiva de C:\ProgramData antes de extrair binarios ou gravar segredos
  if not RestrictDirAcl(AppDir) or not RestrictDirAcl(AppDir + '\logs') or not RestrictDirAcl(AppDir + '\downloads') then
  begin
    Result := 'Nao foi possivel restringir as permissoes NTFS (ACL) de ' + AppDir +
      ' para SYSTEM e Administradores. Execute o instalador como Administrador.';
    Exit;
  end;

  // 2. Em upgrades, para apenas o servico WonderAgent (sem derrubar o WildFly) e confirma liberacao de escrita
  WrapperExe := AppDir + '\WonderAgentService.exe';
  ExePath := AppDir + '\wonderagent.exe';
  WinSwPath := AppDir + '\winsw.exe';

  if FileExists(WrapperExe) then
    Exec(WrapperExe, 'stop', AppDir, SW_HIDE, ewWaitUntilTerminated, ResultCode);
  Exec(ExpandConstant('{sys}\sc.exe'), 'stop WonderAgent', AppDir, SW_HIDE, ewWaitUntilTerminated, ResultCode);

  for Attempt := 1 to 30 do
  begin
    if IsFileUnlockedForWrite(ExePath) and IsFileUnlockedForWrite(WinSwPath) then Break;
    Sleep(500);
  end;

  if not IsFileUnlockedForWrite(ExePath) then
  begin
    ForceKillExecutableAtPath(ExePath);
    for Attempt := 1 to 10 do
    begin
      if IsFileUnlockedForWrite(ExePath) and IsFileUnlockedForWrite(WinSwPath) then Break;
      Sleep(500);
    end;
  end;
end;

procedure CurStepChanged(CurStep: TSetupStep);
var
  ExePath, AppDir, InitParams, InstallParams, BundleParams: string;
  EffectiveWildflySvc: Boolean;
  Principals: TArrayOfString;
  ResultCode, I: Integer;
begin
  if CurStep = ssPostInstall then
  begin
    AppDir := ExpandConstant('{app}');
    ExePath := AppDir + '\wonderagent.exe';
    EffectiveWildflySvc := IsEffectiveWildflyService;

    // Passa segredos via variaveis de ambiente (nao via linha de comando)
    SetEnvironmentVariableW('INIT_DB_PASSWORD', DbPage.Values[4]);
    SetEnvironmentVariableW('INIT_ENROLL_KEY', EffectiveEnrollKey);

    InitParams := 'init --non-interactive' + ' --dir ' + QuoteArg(AppDir);

    if IsManualConfig and not IsOfflineMode then
    begin
      SetEnvironmentVariableW('INIT_JWT_TOKEN', CentralPage.Values[2]);
      SetEnvironmentVariableW('INIT_REPO_PASSWORD', RepoPage.Values[2]);
      // Client ID vazio/CONFIGURE-ME = cadastro automatico pela chave (embutida ou digitada)
      if not IsBlankClientId(CentralPage.Values[0]) then
        InitParams := InitParams + ' --client-id ' + QuoteArg(Trim(CentralPage.Values[0]));
      InitParams := InitParams +
        ' --central-url ' + QuoteArg(Trim(CentralPage.Values[1])) +
        ' --poll-interval ' + QuoteArg(Trim(CentralPage.Values[3])) +
        ' --repo-url ' + QuoteArg(Trim(RepoPage.Values[0])) +
        ' --repo-user ' + QuoteArg(Trim(RepoPage.Values[1])) +
        ' --artifact-name ' + QuoteArg(Trim(RepoPage.Values[3]));
    end
    else if HasEmbeddedAccess then
    begin
      // Acesso embutido no build: tecnico nao digita credenciais
      SetEnvironmentVariableW('INIT_JWT_TOKEN', '');
      SetEnvironmentVariableW('INIT_REPO_PASSWORD', '{#RepoPassword}');
      if '{#CentralUrl}' <> '' then
        InitParams := InitParams + ' --central-url ' + QuoteArg('{#CentralUrl}');
      if '{#RepoUrl}' <> '' then
        InitParams := InitParams + ' --repo-url ' + QuoteArg('{#RepoUrl}');
      if '{#RepoUser}' <> '' then
        InitParams := InitParams + ' --repo-user ' + QuoteArg('{#RepoUser}');
    end;

    if Trim(NamePage.Values[0]) <> '' then
      InitParams := InitParams + ' --display-name ' + QuoteArg(Trim(NamePage.Values[0]));
    if IsOfflineMode then
      InitParams := InitParams + ' --mode offline'
    else
      InitParams := InitParams + ' --mode online';

    InitParams := InitParams +
      ' --service-mode=' + BoolToStrLower(EffectiveWildflySvc) +
      ' --ui-enabled=' + BoolToStrLower(OptionsPage.Values[2]) +
      ' --self-update=' + BoolToStrLower(OptionsPage.Values[3]);

    Principals := AclPrincipals;
    for I := 0 to GetArrayLength(Principals) - 1 do
      InitParams := InitParams + ' --acl-principal ' + QuoteArg(Principals[I]);

    if Trim(DbPage.Values[0]) <> '' then
    begin
      InitParams := InitParams +
        ' --db-url ' + QuoteArg(BuildOracleJdbcUrl) +
        ' --db-user ' + QuoteArg(Trim(DbPage.Values[3]));
    end;

    if not Exec(ExePath, InitParams, AppDir, SW_HIDE, ewWaitUntilTerminated, ResultCode) or (ResultCode <> 0) then
    begin
      MsgBox('Aviso: wonderagent init retornou codigo ' + IntToStr(ResultCode) +
        '. Verifique application.yaml e .env em ' + AppDir, mbError, MB_OK);
    end;

    // Limpa segredos do ambiente do instalador
    SetEnvironmentVariableW('INIT_JWT_TOKEN', '');
    SetEnvironmentVariableW('INIT_REPO_PASSWORD', '');
    SetEnvironmentVariableW('INIT_DB_PASSWORD', '');
    SetEnvironmentVariableW('INIT_ENROLL_KEY', '');

    // Cadastro sem rede (pre-instalacao) nao e erro: o servico tenta de novo a cada ciclo
    if (EffectiveEnrollKey <> '') and not IsOfflineMode and not WizardSilent and EnvFileHasKey(AppDir + '\.env', 'AGENT_ENROLL_KEY') then
      MsgBox('O cadastro no servidor central ficou pendente (sem acesso ao servidor central agora). ' +
        'O servico WonderAgent tentara novamente a cada ciclo; a instalacao pode seguir normalmente.',
        mbInformation, MB_OK);

    // Pacote offline: importa agora; com o servico, o primeiro ciclo aplica (sem travar o instalador).
    // Sem servico, aplica ja (--apply). Falha de importacao nao aborta a instalacao.
    if IsOfflineMode and (Trim(BundlePage.Values[0]) <> '') then
    begin
      BundleParams := 'bundle import ' + QuoteArg(Trim(BundlePage.Values[0]));
      if not OptionsPage.Values[0] then
        BundleParams := BundleParams + ' --apply';
      WizardForm.StatusLabel.Caption := 'Importando pacote offline...';
      if not Exec(ExePath, BundleParams, AppDir, SW_HIDE, ewWaitUntilTerminated, ResultCode) or (ResultCode <> 0) then
        MsgBox('Aviso: o pacote offline nao foi importado (codigo ' + IntToStr(ResultCode) + '). ' +
          'Importe depois pelo painel local ou por "wonderagent bundle import <arquivo> --apply"; detalhes em ' +
          AppDir + '\logs\agent.log.', mbError, MB_OK);
    end;

    if OptionsPage.Values[0] then
    begin
      InstallParams := 'install ' + QuoteArg(ExePath) +
        ' --work-dir ' + QuoteArg(AppDir) +
        ' --winsw ' + QuoteArg(AppDir + '\winsw.exe') +
        ' --start';

      if EffectiveWildflySvc then
        InstallParams := InstallParams + ' --with-wildfly';

      // Conta de logon: senha so via variavel de ambiente (nunca na linha de comando)
      if IsUserAccountSelected then
      begin
        InstallParams := InstallParams + ' --service-account ' + QuoteArg(Trim(AccountCredPage.Values[0]));
        SetEnvironmentVariableW('INSTALL_SERVICE_PASSWORD', AccountCredPage.Values[1]);
      end
      else
        InstallParams := InstallParams + ' --service-account LocalSystem';

      if not Exec(ExePath, InstallParams, AppDir, SW_HIDE, ewWaitUntilTerminated, ResultCode) or (ResultCode <> 0) then
      begin
        MsgBox('Aviso: falha ao registrar/iniciar servico Windows (codigo ' + IntToStr(ResultCode) +
          '). Verifique ' + AppDir + '\logs\agent.log e execute "wonderagent.exe install --start" em um prompt Administrador.',
          mbError, MB_OK);
      end;
      SetEnvironmentVariableW('INSTALL_SERVICE_PASSWORD', '');
    end;
  end;
end;
