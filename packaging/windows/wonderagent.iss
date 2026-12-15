; WonderAgent — Instalador Windows (Inno Setup 6)
; Compilar com: iscc /DAppVersion=1.0.0 packaging\windows\wonderagent.iss

#ifndef AppVersion
  #define AppVersion "1.0.0-SNAPSHOT"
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
  CentralPage: TInputQueryWizardPage;
  RepoPage: TInputQueryWizardPage;
  DbPage: TInputQueryWizardPage;
  OptionsPage: TInputOptionWizardPage;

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

procedure InitializeWizard;
var
  DefaultYaml: string;
begin
  DefaultYaml := ExpandConstant('{commonappdata}\{#AppName}\application.yaml');

  // Pagina 1: Servidor Central
  CentralPage := CreateInputQueryPage(wpSelectDir,
    'Servidor Central Wonder',
    'Informe os dados de identificacao desta instalacao.',
    'O Client ID e o Token JWT sao fornecidos pela Wonder no onboarding. Em atualizacoes, deixe o Token JWT em branco para manter o valor atual do .env.');
  CentralPage.Add('Client ID (ex: cliente-abc-prod-01):', False);
  CentralPage.Add('URL do Servidor Central:', False);
  CentralPage.Add('Token JWT do Agente:', True);
  CentralPage.Add('Intervalo de Poll (ISO-8601):', False);
  CentralPage.Values[0] := GetPreviousData('ClientId',
    ReadExistingYamlPath(DefaultYaml, 'agent.client-id', 'CONFIGURE-ME'));
  CentralPage.Values[1] := GetPreviousData('CentralUrl',
    ReadExistingYamlPath(DefaultYaml, 'agent.central-url', 'https://deploy.wonder.com.br'));
  CentralPage.Values[2] := '';
  CentralPage.Values[3] := GetPreviousData('PollInterval',
    ReadExistingYamlPath(DefaultYaml, 'agent.poll-interval', 'PT300S'));

  // Pagina 2: Repositorio e WildFly
  RepoPage := CreateInputQueryPage(CentralPage.ID,
    'Repositorio de Artefatos e Aplicacao',
    'Configuracao do Reposilite e nome do artefato WAR.',
    'Em atualizacoes, deixe a senha em branco para preservar a senha atual do .env (caminhos e chaves customizados do application.yaml tambem sao preservados).');
  RepoPage.Add('URL do Reposilite:', False);
  RepoPage.Add('Usuario do Reposilite:', False);
  RepoPage.Add('Senha do Reposilite:', True);
  RepoPage.Add('Nome do WAR:', False);
  RepoPage.Values[0] := GetPreviousData('RepoUrl',
    ReadExistingYamlPath(DefaultYaml, 'download.repository.url', 'http://192.168.0.86:8082'));
  RepoPage.Values[1] := GetPreviousData('RepoUser',
    ReadExistingYamlPath(DefaultYaml, 'download.repository.username', 'wnfe-deploy'));
  RepoPage.Values[2] := '';
  RepoPage.Values[3] := GetPreviousData('ArtifactName',
    ReadExistingYamlPath(DefaultYaml, 'driver.wildfly.artifact-name', 'wnfe.war'));

  // Pagina 3: Banco Oracle (opcional)
  DbPage := CreateInputQueryPage(RepoPage.ID,
    'Banco de Dados Oracle (Opcional)',
    'Conexao usada para ler gerenciador.id_versaodb e propagar para o WildFly.',
    'Deixe em branco para configurar posteriormente em .env (ou manter a senha atual em atualizacoes).');
  DbPage.Add('JDBC URL (ex: jdbc:oracle:thin:@//localhost:1521/ORCL):', False);
  DbPage.Add('Usuario Oracle:', False);
  DbPage.Add('Senha Oracle:', True);
  DbPage.Values[0] := GetPreviousData('DbUrl', '');
  DbPage.Values[1] := GetPreviousData('DbUser', '');
  DbPage.Values[2] := '';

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
  OptionsPage.Values[1] := StrToBoolDef(GetPreviousData('WithWildflyService',
    ReadExistingYamlPath(DefaultYaml, 'driver.wildfly.service-mode', 'true')), True);
  OptionsPage.Values[2] := StrToBoolDef(GetPreviousData('UiEnabled',
    ReadExistingYamlPath(DefaultYaml, 'agent.ui.enabled', 'true')), True);
  OptionsPage.Values[3] := StrToBoolDef(GetPreviousData('SelfUpdateEnabled',
    ReadExistingYamlPath(DefaultYaml, 'agent.self-update.enabled', 'true')), True);
  OptionsPage.CheckListBox.OnClickCheck := @OnOptionsClickCheck;
  OnOptionsClickCheck(nil);
end;

procedure RegisterPreviousData(PreviousDataKey: Integer);
begin
  SetPreviousData(PreviousDataKey, 'ClientId', Trim(CentralPage.Values[0]));
  SetPreviousData(PreviousDataKey, 'CentralUrl', Trim(CentralPage.Values[1]));
  SetPreviousData(PreviousDataKey, 'PollInterval', Trim(CentralPage.Values[3]));
  SetPreviousData(PreviousDataKey, 'RepoUrl', Trim(RepoPage.Values[0]));
  SetPreviousData(PreviousDataKey, 'RepoUser', Trim(RepoPage.Values[1]));
  SetPreviousData(PreviousDataKey, 'ArtifactName', Trim(RepoPage.Values[3]));
  SetPreviousData(PreviousDataKey, 'DbUrl', Trim(DbPage.Values[0]));
  SetPreviousData(PreviousDataKey, 'DbUser', Trim(DbPage.Values[1]));
  SetPreviousData(PreviousDataKey, 'InstallAgentService', BoolToStrLower(OptionsPage.Values[0]));
  SetPreviousData(PreviousDataKey, 'WithWildflyService', BoolToStrLower(IsEffectiveWildflyService));
  SetPreviousData(PreviousDataKey, 'UiEnabled', BoolToStrLower(OptionsPage.Values[2]));
  SetPreviousData(PreviousDataKey, 'SelfUpdateEnabled', BoolToStrLower(OptionsPage.Values[3]));
end;

function NextButtonClick(CurPageID: Integer): Boolean;
begin
  Result := True;
  if CurPageID = CentralPage.ID then
  begin
    if Trim(CentralPage.Values[0]) = '' then
    begin
      MsgBox('Informe o Client ID da instalacao.', mbError, MB_OK);
      Result := False;
    end
    else if Trim(CentralPage.Values[1]) = '' then
    begin
      MsgBox('Informe a URL do Servidor Central.', mbError, MB_OK);
      Result := False;
    end;
  end;
end;

function RestrictDirAcl(const DirPath: string): Boolean;
var
  IcaclsExe, Params: string;
  ResultCode: Integer;
begin
  IcaclsExe := ExpandConstant('{sys}\icacls.exe');
  Params := QuoteArg(DirPath) + ' /inheritance:r /grant:r "*S-1-5-18:(OI)(CI)F" "*S-1-5-32-544:(OI)(CI)F"';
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
  ExePath, AppDir, InitParams, InstallParams: string;
  EffectiveWildflySvc: Boolean;
  ResultCode: Integer;
begin
  if CurStep = ssPostInstall then
  begin
    AppDir := ExpandConstant('{app}');
    ExePath := AppDir + '\wonderagent.exe';
    EffectiveWildflySvc := IsEffectiveWildflyService;

    // Passa segredos via variaveis de ambiente (nao via linha de comando)
    SetEnvironmentVariableW('INIT_JWT_TOKEN', CentralPage.Values[2]);
    SetEnvironmentVariableW('INIT_REPO_PASSWORD', RepoPage.Values[2]);
    SetEnvironmentVariableW('INIT_DB_PASSWORD', DbPage.Values[2]);

    InitParams := 'init --non-interactive' +
      ' --dir ' + QuoteArg(AppDir) +
      ' --client-id ' + QuoteArg(Trim(CentralPage.Values[0])) +
      ' --central-url ' + QuoteArg(Trim(CentralPage.Values[1])) +
      ' --poll-interval ' + QuoteArg(Trim(CentralPage.Values[3])) +
      ' --repo-url ' + QuoteArg(Trim(RepoPage.Values[0])) +
      ' --repo-user ' + QuoteArg(Trim(RepoPage.Values[1])) +
      ' --artifact-name ' + QuoteArg(Trim(RepoPage.Values[3])) +
      ' --service-mode=' + BoolToStrLower(EffectiveWildflySvc) +
      ' --ui-enabled=' + BoolToStrLower(OptionsPage.Values[2]) +
      ' --self-update=' + BoolToStrLower(OptionsPage.Values[3]);

    if Trim(DbPage.Values[0]) <> '' then
    begin
      InitParams := InitParams +
        ' --db-url ' + QuoteArg(Trim(DbPage.Values[0])) +
        ' --db-user ' + QuoteArg(Trim(DbPage.Values[1]));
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

    if OptionsPage.Values[0] then
    begin
      InstallParams := 'install ' + QuoteArg(ExePath) +
        ' --work-dir ' + QuoteArg(AppDir) +
        ' --winsw ' + QuoteArg(AppDir + '\winsw.exe') +
        ' --start';

      if EffectiveWildflySvc then
        InstallParams := InstallParams + ' --with-wildfly';

      if not Exec(ExePath, InstallParams, AppDir, SW_HIDE, ewWaitUntilTerminated, ResultCode) or (ResultCode <> 0) then
      begin
        MsgBox('Aviso: falha ao registrar/iniciar servico Windows (codigo ' + IntToStr(ResultCode) +
          '). Execute "wonderagent.exe install --start" em um prompt Administrador.', mbError, MB_OK);
      end;
    end;
  end;
end;
