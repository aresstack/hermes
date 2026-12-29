# Starts the built Hermes on a loopback port without OAuth, for trying it on this machine (tools\call.ps1).
# Build first: gradlew bootJar. Production runs under the AresStack webserver with SECURITY_MODE=central-oauth.
$ErrorActionPreference = 'Stop'
$project = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$jar = Join-Path $project 'hermes-server\build\libs\hermes.jar'
if (-not (Test-Path $jar)) { throw 'hermes-server\build\libs\hermes.jar missing. Run gradlew bootJar first.' }
$java = $(if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' } else { 'java' })
$env:SERVER_PORT = $(if ($env:HERMES_LOCAL_PORT) { $env:HERMES_LOCAL_PORT } else { '18099' })
$env:SECURITY_MODE = 'none'
& $java '--enable-preview' '--enable-native-access=ALL-UNNAMED' '--add-modules=jdk.incubator.vector' '-jar' $jar
