@echo off
chcp 65001 >nul
cd /d "%~dp0"

set "LANIP="
for /f "usebackq delims=" %%i in (`powershell -NoProfile -Command "(Get-NetIPConfiguration ^| Where-Object {$_.IPv4DefaultGateway -ne $null} ^| Select-Object -First 1).IPv4Address.IPAddress"`) do set "LANIP=%%i"

echo ============================================================
echo   LTCI Face - Sample Collection / HTTP 8090
echo ------------------------------------------------------------
echo   PC    : http://127.0.0.1:8090/collect.html
if defined LANIP (
  echo   Phone : http://%LANIP%:8090/collect.html
  echo   ^(phone and PC must be on the SAME Wi-Fi^)
) else (
  echo   Phone : LAN IP not detected, check network
)
echo ------------------------------------------------------------
echo   Type a name, tap the button, shoot, upload.
echo   5 photos per person: front / side / glasses / dark / far.
echo   Files land in: 校准样本\name\
echo   When done, run 校准阈值.bat
echo   Close this window to stop the service.
echo ============================================================
echo.

java -Dfile.encoding=UTF-8 -jar target\ltci-face-demo-1.0.0.jar --server.port=8090 --logging.file.name=app.log

pause
