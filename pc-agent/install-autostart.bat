@echo off
cd /d "%~dp0"
powershell -NoProfile -Command "$startup = [Environment]::GetFolderPath('Startup'); $lnk = Join-Path $startup 'YandexMusicRemote.lnk'; $ws = New-Object -ComObject WScript.Shell; $s = $ws.CreateShortcut($lnk); $s.TargetPath = 'wscript.exe'; $s.Arguments = '\"%~dp0start-hidden.vbs\"'; $s.WorkingDirectory = '%~dp0'; $s.Save(); Write-Host 'Autostart installed:' $lnk -ForegroundColor Green"
pause
