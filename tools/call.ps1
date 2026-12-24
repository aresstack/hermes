# Calls one tool of a locally running Hermes and prints the result. For trying Hermes without a connector:
# start it with tools\run-local.ps1, then
#
#   tools\call.ps1                                   lists the tools
#   tools\call.ps1 windows
#   tools\call.ps1 screenshot window=AiTrader        writes build\call\screenshot.png and prints its path
#   tools\call.ps1 speak "text=Hallo Angelo."
#
# Arguments are key=value pairs; numbers and true/false are passed as such, everything else as text.
param(
    [Parameter(Position = 0)] [string] $Tool = '',
    [Parameter(Position = 1, ValueFromRemainingArguments = $true)] [string[]] $Pairs = @()
)
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [Text.Encoding]::UTF8
$port = $(if ($env:HERMES_LOCAL_PORT) { $env:HERMES_LOCAL_PORT } else { '18099' })
$url = "http://127.0.0.1:$port/"
$headers = @{ Accept = 'application/json, text/event-stream' }

function Send([string] $body) {
    try {
        $response = Invoke-WebRequest -UseBasicParsing -Uri $url -Method Post -ContentType 'application/json' -Headers $headers -Body ([Text.Encoding]::UTF8.GetBytes($body)) -TimeoutSec 180
    } catch {
        Write-Output "Hermes does not answer on ${url}: $($_.Exception.Message)"
        exit 1
    }
    $stream = $response.RawContentStream
    $stream.Position = 0
    $text = (New-Object IO.StreamReader($stream, [Text.Encoding]::UTF8)).ReadToEnd()
    if ($text -match '(?m)^data:\s*(\{.*\})\s*$') { $text = $Matches[1] }
    return @{ Headers = $response.Headers; Json = $(if ($text.Trim()) { $text | ConvertFrom-Json } else { $null }) }
}

$init = Send '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"call.ps1","version":"1"}}}'
if ($init.Headers['Mcp-Session-Id']) { $headers['Mcp-Session-Id'] = $init.Headers['Mcp-Session-Id'] }
Send '{"jsonrpc":"2.0","method":"notifications/initialized"}' | Out-Null

if (-not $Tool) {
    foreach ($entry in (Send '{"jsonrpc":"2.0","id":2,"method":"tools/list"}').Json.result.tools) {
        $names = @($entry.inputSchema.properties.PSObject.Properties.Name) -join ', '
        Write-Output ("{0}({1})" -f $entry.name, $names)
    }
    exit 0
}

$arguments = [ordered]@{}
foreach ($pair in $Pairs) {
    $split = $pair.IndexOf('=')
    if ($split -lt 1) { Write-Output "Argument without '=': $pair"; exit 1 }
    $value = $pair.Substring($split + 1)
    $number = 0.0
    if ($value -eq 'true') { $typed = $true }
    elseif ($value -eq 'false') { $typed = $false }
    elseif ([double]::TryParse($value, [Globalization.NumberStyles]::Float, [Globalization.CultureInfo]::InvariantCulture, [ref] $number)) { $typed = $number }
    else { $typed = $value }
    $arguments[$pair.Substring(0, $split)] = $typed
}
$call = @{ jsonrpc = '2.0'; id = 3; method = 'tools/call'; params = @{ name = $Tool; arguments = $arguments } } | ConvertTo-Json -Depth 6 -Compress
$answer = (Send $call).Json
if ($answer.error) { Write-Output "Error: $($answer.error.message)"; exit 1 }

$outDir = Join-Path (Split-Path $PSScriptRoot -Parent) 'build\call'
foreach ($block in $answer.result.content) {
    if ($block.type -eq 'image') {
        New-Item -ItemType Directory -Force -Path $outDir | Out-Null
        $file = Join-Path $outDir "$Tool.png"
        [IO.File]::WriteAllBytes($file, [Convert]::FromBase64String($block.data))
        Write-Output "image: $file"
    } else {
        Write-Output $block.text
    }
}
if ($answer.result.isError) { exit 1 }
