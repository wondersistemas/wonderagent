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
Filename: "{app}\wonderagent.exe"; Parameters: "uninstall --work-dir ""{app}"" --with-wildfly"; Flags: runhidden waituntilterminated; RunOnceId: "UninstallWonderAgentService"

[Code]
var
  CentralPage: TInputQueryWizardPage;
  RepoPage: TInputQueryWizardPage;
  DbPage: TInputQueryWizardPage;
  OptionsPage: TInputOptionWizardPage;

function SetEnvironmentVariableW(lpName: string; lpValue: string): Boolean;
  external 'SetEnvironmentVariableW@kernel32.dll stdcall';

function IsUiEnabled: Boolean;
begin
  Result := OptionsPage.Values[2];
end;

procedure InitializeWizard;
begin
  // Pagina 1: Servidor Central
  CentralPage := CreateInputQueryPage(wpSelectDir,
    'Servidor Central Wonder',
    'Informe os dados de identificacao desta instalacao.',
    'O Client ID e o Token JWT sao fornecidos pela Wonder no onboarding do cliente.');
  CentralPage.Add('Client ID (ex: cliente-abc-prod-01):', False);
  CentralPage.Add('URL do Servidor Central:', False);
  CentralPage.Add('Token JWT do Agente:', True);
  CentralPage.Add('Intervalo de Poll (ISO-8601):', False);
  CentralPage.Values[0] := 'CONFIGURE-ME';
  CentralPage.Values[1] := 'https://deploy.wonder.com.br';
  CentralPage.Values[2] := '';
  CentralPage.Values[3] := 'PT300S';

  // Pagina 2: Repositorio e WildFly
  RepoPage := CreateInputQueryPage(CentralPage.ID,
    'Repositorio de Artefatos e Aplicacao',
    'Configuracao do Reposilite e nome do artefato WAR.',
    'Deixe os valores padrao caso utilize a infraestrutura padrao da Wonder.');
  RepoPage.Add('URL do Reposilite:', False);
  RepoPage.Add('Usuario do Reposilite:', False);
  RepoPage.Add('Senha do Reposilite:', True);
  RepoPage.Add('Nome do WAR:', False);
  RepoPage.Values[0] := 'http://192.168.0.86:8082';
  RepoPage.Values[1] := 'wnfe-deploy';
  RepoPage.Values[2] := '';
  RepoPage.Values[3] := 'wnfe.war';

  // Pagina 3: Banco Oracle (opcional)
  DbPage := CreateInputQueryPage(RepoPage.ID,
    'Banco de Dados Oracle (Opcional)',
    'Conexao usada para ler gerenciador.id_versaodb e propagar para o WildFly.',
    'Deixe em branco para configurar posteriormente em .env.');
  DbPage.Add('JDBC URL (ex: jdbc:oracle:thin:@//localhost:1521/ORCL):', False);
  DbPage.Add('Usuario Oracle:', False);
  DbPage.Add('Senha Oracle:', True);
  DbPage.Values[0] := '';
  DbPage.Values[1] := '';
  DbPage.Values[2] := '';

  // Pagina 4: Opcoes de Servico e Painel
  OptionsPage := CreateInputOptionPage(DbPage.ID,
    'Servicos Windows e Recursos',
    'Selecione como o WonderAgent deve operar neste servidor.',
    'Os servicos sao registrados via WinSW (sem dependencia de NSSM).',
    False, False);
  OptionsPage.Add('Instalar e iniciar servico Windows "WonderAgent" automaticamente');
  OptionsPage.Add('Registrar tambem o WildFly como servico Windows (WinSW)');
  OptionsPage.Add('Habilitar painel web local em http://127.0.0.1:9898');
  OptionsPage.Add('Habilitar auto-update automatico do agente');
  OptionsPage.Values[0] := True;
  OptionsPage.Values[1] := True;
  OptionsPage.Values[2] := True;
  OptionsPage.Values[3] := True;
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

function BoolToStrLower(B: Boolean): string;
begin
  if B then Result := 'true' else Result := 'false';
end;

function QuoteArg(S: string): string;
begin
  Result := '"' + S + '"';
end;

procedure CurStepChanged(CurStep: TSetupStep);
var
  ExePath, AppDir, InitParams, InstallParams: string;
  ResultCode: Integer;
begin
  if CurStep = ssPostInstall then
  begin
    AppDir := ExpandConstant('{app}');
    ExePath := AppDir + '\wonderagent.exe';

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
      ' --service-mode=' + BoolToStrLower(OptionsPage.Values[1]) +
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
        '. Verifique application.yaml e .env em ' + AppDir, mbInformation, MB_OK);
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

      if OptionsPage.Values[1] then
        InstallParams := InstallParams + ' --with-wildfly';

      if not Exec(ExePath, InstallParams, AppDir, SW_HIDE, ewWaitUntilTerminated, ResultCode) or (ResultCode <> 0) then
      begin
        MsgBox('Aviso: falha ao registrar/iniciar servico Windows (codigo ' + IntToStr(ResultCode) +
          '). Execute "wonderagent.exe install --start" em um prompt Administrador.', mbError, MB_OK);
      end;
    end;
  end;
end;
