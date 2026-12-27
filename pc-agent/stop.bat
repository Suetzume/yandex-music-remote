@echo off
powershell -NoProfile -Command "$conns = Get-NetTCPConnection -LocalPort 3847 -State Listen -ErrorAction SilentlyContinue; if ($conns) { $conns | ForEach-Object { Stop-Process -Id $_.OwningProcess -Force -ErrorAction SilentlyContinue }; Write-Host 'Yandex Music Remote stopped.' -ForegroundColor Yellow } else { Write-Host 'Yandex Music Remote is not running.' -ForegroundColor Gray }"
pause
