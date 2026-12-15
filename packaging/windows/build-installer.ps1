<#
.SYNOPSIS
    Compila o WonderAgent Native Image (.exe), baixa o WinSW-x64.exe e gera o instalador Inno Setup.

.DESCRIPTION
    Execute dentro do "x64 Native Tools Command Prompt for VS 2022" (ou PowerShell com ambiente MSVC carregado).
    Requer: GraalVM JDK 21+ (native-image), Maven 3.9+ e Inno Setup 6 (ISCC.exe).

.EXAMPLE
    .\packaging\windows\build-installer.ps1
    .\packaging\windows\build-installer.ps1 -SkipNativeBuild -Version 1.0.0
#>
param(
    [switch]$SkipNativeBuild,
    [string]$Version = "",
    [string]$WinSwVersion = "v2.12.0",
    # SHA-256 do WinSW-x64.exe da versao acima. O WinSW roda como SYSTEM em todos os clientes:
    # ao trocar -WinSwVersion, informe tambem o hash correspondente (o build aborta se nao bater).
    [string]$WinSwSha256 = "05b82d46ad331cc16bdc00de5c6332c1ef818df8ceefcd49c726553209b3a0da"
)

$ErrorActionPreference = "Stop"

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$DistDir  = Join-Path $PSScriptRoot "dist"
$OutDir   = Join-Path $PSScriptRoot "output"

New-Item -ItemType Directory -Force -Path $DistDir | Out-Null
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

# 1. Resolve versao a partir do pom.xml se nao informada
if ([string]::IsNullOrWhiteSpace($Version)) {
    [xml]$pom = Get-Content (Join-Path $RepoRoot "pom.xml")
    $Version = $pom.project.version
}
Write-Host "=== WonderAgent Windows Installer Build (v$Version) ===" -ForegroundColor Cyan

# 2. Build Native Image (.exe)
if (-not $SkipNativeBuild) {
    Write-Host "[1/3] Compilando Native Image Windows..." -ForegroundColor Yellow

    # Auto-carrega ambiente MSVC (vcvars64.bat) se cl.exe nao estiver no PATH
    if (-not (Get-Command "cl.exe" -ErrorAction SilentlyContinue)) {
        $VsEditions = @("BuildTools", "Community", "Professional", "Enterprise")
        $VsRoots = @("${env:ProgramFiles}\Microsoft Visual Studio\2022", "${env:ProgramFiles(x86)}\Microsoft Visual Studio\2022")
        $VcVars = $null
        foreach ($r in $VsRoots) {
            foreach ($ed in $VsEditions) {
                $cand = Join-Path $r "$ed\VC\Auxiliary\Build\vcvars64.bat"
                if (Test-Path $cand) { $VcVars = $cand; break }
            }
            if ($VcVars) { break }
        }
        if (-not $VcVars) {
            throw "cl.exe nao encontrado e vcvars64.bat (VS 2022) nao localizado."
        }
        Write-Host "    Carregando ambiente MSVC: $VcVars" -ForegroundColor DarkGray
        $envDump = cmd.exe /c "`"$VcVars`" >nul 2>&1 && set"
        foreach ($line in $envDump) {
            if ($line -match '^([^=]+)=(.*)$') {
                [Environment]::SetEnvironmentVariable($matches[1], $matches[2], "Process")
            }
        }
    }

    # Auto-carrega GraalVM se native-image nao estiver no PATH
    if (-not (Get-Command "native-image" -ErrorAction SilentlyContinue)) {
        $GraalCandidates = @(
            (Join-Path $env:USERPROFILE ".sdkman\candidates\java\current")
        )
        $GraalHome = $GraalCandidates | Where-Object { Test-Path (Join-Path $_ "bin\native-image.cmd") } | Select-Object -First 1
        if ($GraalHome) {
            Write-Host "    Usando GraalVM: $GraalHome" -ForegroundColor DarkGray
            $env:JAVA_HOME = $GraalHome
            $env:PATH = "$(Join-Path $GraalHome 'bin');$env:PATH"
        }
    }

    Push-Location $RepoRoot
    try {
        & mvn clean package -Pnative "-Dmaven.test.skip=true" "-Dagent.build.version=$Version"
        if ($LASTEXITCODE -ne 0) { throw "Build Maven/Native Image falhou (exit $LASTEXITCODE)" }
    } finally {
        Pop-Location
    }
} else {
    Write-Host "[1/3] Pulando build Native Image (-SkipNativeBuild)" -ForegroundColor DarkGray
}

$ExactRunner = Join-Path $RepoRoot "target\wonderagent-$Version-runner.exe"
if (Test-Path $ExactRunner) {
    $RunnerExe = Get-Item -LiteralPath $ExactRunner
} else {
    $RunnerExe = Get-ChildItem -Path (Join-Path $RepoRoot "target") -Filter "wonderagent-*-runner.exe" |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1
}
if (-not $RunnerExe) {
    throw "Executavel target\wonderagent-*-runner.exe nao encontrado. Execute sem -SkipNativeBuild."
}
$DistAgentExe = Join-Path $DistDir "wonderagent.exe"
Copy-Item -Path $RunnerExe.FullName -Destination $DistAgentExe -Force
Write-Host "    Copiado: $($RunnerExe.Name) -> dist\wonderagent.exe"

# Confere a versao embutida no binario (especialmente importante com -SkipNativeBuild -Version X)
$PrevDisableExt = $env:WONDER_DISABLE_EXTERNAL_CONFIG
$PrevConsoleLog = $env:QUARKUS_LOG_CONSOLE_ENABLE
$PrevFileLog    = $env:QUARKUS_LOG_FILE_ENABLE
try {
    $env:WONDER_DISABLE_EXTERNAL_CONFIG = "true"
    $env:QUARKUS_LOG_CONSOLE_ENABLE = "false"
    $env:QUARKUS_LOG_FILE_ENABLE = "false"
    $RawVerLines = & $DistAgentExe --version 2>$null
    if ($LASTEXITCODE -ne 0) {
        throw "Falha ao consultar wonderagent.exe --version (exit $LASTEXITCODE)"
    }
} finally {
    $env:WONDER_DISABLE_EXTERNAL_CONFIG = $PrevDisableExt
    $env:QUARKUS_LOG_CONSOLE_ENABLE = $PrevConsoleLog
    $env:QUARKUS_LOG_FILE_ENABLE = $PrevFileLog
}
$EmbeddedVersion = ($RawVerLines |
    ForEach-Object { "$_".Trim() } |
    Where-Object { $_ -and $_ -notmatch '^\[?io\.quarkus' -and $_ -notmatch '\sINFO\s' -and $_ -notmatch '\sWARN\s' -and $_ -notmatch '^WARNING:' } |
    Select-Object -Last 1)
if ([string]::IsNullOrWhiteSpace($EmbeddedVersion) -or ($EmbeddedVersion -ne $Version -and -not $EmbeddedVersion.EndsWith(" $Version"))) {
    Remove-Item -Path $DistAgentExe -Force -ErrorAction SilentlyContinue
    throw "Versao embutida em dist\wonderagent.exe ('$EmbeddedVersion') difere de -Version '$Version'. Recompile sem -SkipNativeBuild."
}
Write-Host "    Versao embutida confirmada: $EmbeddedVersion" -ForegroundColor DarkGray

# 3. Baixa WinSW-x64.exe se nao estiver em cache
$WinSwDest = Join-Path $DistDir "winsw.exe"
if (-not (Test-Path $WinSwDest)) {
    $WinSwUrl = "https://github.com/winsw/winsw/releases/download/$WinSwVersion/WinSW-x64.exe"
    Write-Host "[2/3] Baixando WinSW ($WinSwVersion) de $WinSwUrl ..." -ForegroundColor Yellow
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    Invoke-WebRequest -Uri $WinSwUrl -OutFile $WinSwDest -UseBasicParsing
} else {
    Write-Host "[2/3] WinSW ja presente em $WinSwDest" -ForegroundColor DarkGray
}

# Valida integridade do WinSW (baixado agora ou em cache) antes de empacotar
$ActualWinSwSha = (Get-FileHash -Path $WinSwDest -Algorithm SHA256).Hash
if ($ActualWinSwSha -ine $WinSwSha256) {
    Remove-Item -Path $WinSwDest -Force -ErrorAction SilentlyContinue
    throw "SHA-256 do WinSW invalido (esperado=$WinSwSha256, obtido=$ActualWinSwSha). Arquivo removido de dist\."
}
Write-Host "    WinSW SHA-256 verificado: $ActualWinSwSha" -ForegroundColor DarkGray

# 4. Localiza ISCC.exe (Inno Setup 6) e compila o instalador
$Iscc = Get-Command "ISCC.exe" -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source
if (-not $Iscc) {
    $Candidates = @(
        "${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe",
        "${env:ProgramFiles}\Inno Setup 6\ISCC.exe",
        "${env:LOCALAPPDATA}\Programs\Inno Setup 6\ISCC.exe"
    )
    $Iscc = $Candidates | Where-Object { Test-Path $_ } | Select-Object -First 1
}
if (-not $Iscc) {
    throw "Inno Setup 6 (ISCC.exe) nao encontrado. Instale com: winget install JRSoftware.InnoSetup"
}

Write-Host "[3/3] Gerando instalador via Inno Setup ($Iscc)..." -ForegroundColor Yellow
$IssFile = Join-Path $PSScriptRoot "wonderagent.iss"
& $Iscc "/DAppVersion=$Version" $IssFile
if ($LASTEXITCODE -ne 0) { throw "ISCC.exe falhou (exit $LASTEXITCODE)" }

$SetupExe = Join-Path $OutDir "WonderAgent-Setup-$Version.exe"
Write-Host "=== Concluido! Instalador gerado em: $SetupExe ===" -ForegroundColor Green
