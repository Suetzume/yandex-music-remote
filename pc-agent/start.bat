@echo off
cd /d "%~dp0"
powershell -NoProfile -Command "$l = Get-NetTCPConnection -LocalPort 3847 -State Listen -ErrorAction SilentlyContinue; if ($l) { Write-Host 'Yandex Music Remote is already running in background (port 3847).' -ForegroundColor Green } else { Start-Process -FilePath 'wscript.exe' -ArgumentList '\"%~dp0start-hidden.vbs\"'; Start-Sleep -Seconds 2; Write-Host 'Started in background! You can safely close this window.' -ForegroundColor Green }; Get-NetIPAddress -AddressFamily IPv4 | Where-Object { $_.InterfaceAlias -notlike '*Loopback*' -and $_.IPAddress -notlike '169.254.*' } | ForEach-Object { Write-Host ('  http://' + $_.IPAddress + ':3847  (' + $_.InterfaceAlias + ')') }"
pause
