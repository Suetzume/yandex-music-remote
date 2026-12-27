@echo off
chcp 65001 >nul
cd /d "%~dp0"

echo ============================================================
echo   Yandex Music Remote — Запуск с доступом по SIM-интернету
echo ============================================================
echo.

where cloudflared >nul 2>nul
if %errorlevel%==0 (
  set "CF=cloudflared"
) else (
  if not exist "%~dp0cloudflared.exe" (
    echo [1/2] Скачиваю официальный cloudflared.exe для туннеля...
    powershell -NoProfile -Command "[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12; Invoke-WebRequest -Uri 'https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-windows-amd64.exe' -OutFile '%~dp0cloudflared.exe'"
    if not exist "%~dp0cloudflared.exe" (
      echo [ОШИБКА] Не удалось скачать cloudflared.exe. Проверьте интернет.
      pause
      exit /b 1
    )
  )
  set "CF=%~dp0cloudflared.exe"
)

echo [1/2] Запускаю ПК-агент в отдельном окне...
start "Yandex Music Remote PC Agent" cmd /c "chcp 65001 >nul && node ""%~dp0server.js"""

timeout /t 2 /nobreak >nul

echo [2/2] Открываю защищённый HTTPS-туннель (Cloudflare)...
echo Скопируй ссылку вида https://xxxxx.trycloudflare.com
echo и вставь её в приложении в Настройки (шестерёнка) -> "Интернет / SIM URL"
echo.
"%CF%" tunnel --url http://127.0.0.1:3847
pause
