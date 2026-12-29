# Fetches the newest Hermes, builds it and puts the JAR where the webserver runs it: one step instead of three.
#
#   tools\update.ps1 -Target C:\AresStack\services\hermes     first time: the folder is remembered
#   tools\update.ps1                                           every time after that
#
# -Target   the folder (application.jar is written into it) or the JAR file itself. Remembered in
#           %USERPROFILE%\.hermes\update-target.txt; HERMES_TARGET in the environment also works.
# -Branch   the branch to fetch, default main.
# -NoFetch  build what is in this folder as it is, without fetching.
#
# Needs git and a Java 21 (JAVA_HOME or java on the PATH). A running Hermes holds its JAR open: stop the
# application in the webserver first when the copy is refused, then run this again and start it.
param(
    [string]$Target,
    [string]$Branch = 'main',
    [switch]$NoFetch
)
$ErrorActionPreference = 'Stop'
$project = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$remembered = Join-Path $env:USERPROFILE '.hermes\update-target.txt'

if (-not $Target) { $Target = $env:HERMES_TARGET }
if (-not $Target -and (Test-Path $remembered)) { $Target = (Get-Content $remembered -Raw).Trim() }
if (-not $Target) {
    throw 'Wohin soll die JAR? Einmal mit Ziel aufrufen: tools\update.ps1 -Target <Ordner von services\hermes>'
}
$jarTarget = $(if ($Target -match '\.jar$') { $Target } else { Join-Path $Target 'application.jar' })
$folder = Split-Path -Parent $jarTarget
if (-not (Test-Path $folder)) { throw "Den Zielordner gibt es nicht: $folder" }

function Run([string]$what, [scriptblock]$step) {
    Write-Host "== $what"
    & $step
    if ($LASTEXITCODE -ne 0) { throw "$what ist fehlgeschlagen (Code $LASTEXITCODE)." }
}

Push-Location $project
try {
    if (-not $NoFetch) {
        if (git status --porcelain --untracked-files=no) {
            throw 'In diesem Ordner liegen eigene Änderungen. Erst sichern oder verwerfen, oder mit -NoFetch bauen.'
        }
        Run "Holen ($Branch)" { git fetch origin $Branch }
        Run "Wechseln auf $Branch" { git checkout $Branch }
        Run 'Auf den neuesten Stand' { git merge --ff-only "origin/$Branch" }
    }
    Run 'Bauen' { & (Join-Path $project 'gradlew.bat') bootJar --console=plain }
} finally {
    Pop-Location
}

$built = Join-Path $project 'hermes-server\build\libs\hermes.jar'
if (-not (Test-Path $built)) { throw 'Der Bau hat keine hermes-server\build\libs\hermes.jar hinterlassen.' }
Write-Host "== Kopieren nach $jarTarget"
try {
    Copy-Item $built $jarTarget -Force
} catch {
    throw "Kopieren ging nicht ($($_.Exception.Message)). Läuft Hermes noch? Im Webserver stoppen, dann noch einmal."
}

New-Item -ItemType Directory -Force (Split-Path -Parent $remembered) | Out-Null
Set-Content -Path $remembered -Value $Target -Encoding UTF8
$commit = (git -C $project rev-parse --short HEAD)
Write-Host "Fertig: Stand $commit liegt in $jarTarget. Hermes im Webserver neu starten."
