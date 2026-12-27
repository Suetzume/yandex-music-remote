$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $scriptDir

Write-Host ""
Write-Host "============================================================" -ForegroundColor Cyan
Write-Host "  Yandex Music Remote - SIM Internet (Cloudflare Tunnel)" -ForegroundColor Cyan
Write-Host "============================================================" -ForegroundColor Cyan
Write-Host ""

$cf = Get-Command cloudflared -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source
if (-not $cf) {
    $localCf = Join-Path $scriptDir "cloudflared.exe"
    if (-not (Test-Path $localCf)) {
        Write-Host "[1/2] Downloading official cloudflared.exe..." -ForegroundColor Yellow
        [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
        $url = "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-windows-amd64.exe"
        Invoke-WebRequest -Uri $url -OutFile $localCf -UseBasicParsing
        if (-not (Test-Path $localCf)) {
            Write-Host "[ERROR] Failed to download cloudflared.exe" -ForegroundColor Red
            exit 1
        }
        Write-Host "      Download complete." -ForegroundColor Green
    }
    $cf = $localCf
}

# Start pc-agent in a separate window if port 3847 is not already listening
$listening = Get-NetTCPConnection -LocalPort 3847 -State Listen -ErrorAction SilentlyContinue
if (-not $listening) {
    Write-Host "[1/2] Starting pc-agent (server.js) in a new window..." -ForegroundColor Yellow
    $serverPath = Join-Path $scriptDir "server.js"
    Start-Process -FilePath "node" -ArgumentList "`"$serverPath`"" -WorkingDirectory $scriptDir
    Start-Sleep -Seconds 2
} else {
    Write-Host "[1/2] pc-agent is already running on port 3847." -ForegroundColor Green
}

Write-Host "[2/2] Starting Cloudflare HTTPS tunnel..." -ForegroundColor Yellow
Write-Host "      Copy the https://xxxxx.trycloudflare.com link below" -ForegroundColor Green
Write-Host "      and paste it in the Android app: Gear -> SIM-internet URL" -ForegroundColor Green
Write-Host ""

& $cf tunnel --url http://127.0.0.1:3847
