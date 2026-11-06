@echo off
chcp 65001 >nul
cd /d "%~dp0"

set "LANIP="
for /f "usebackq delims=" %%i in (`powershell -NoProfile -Command "(Get-NetIPConfiguration ^| Where-Object {$_.IPv4DefaultGateway -ne $null} ^| Select-Object -First 1).IPv4Address.IPAddress"`) do set "LANIP=%%i"

echo ============================================================
echo   LTCI Face Demo - HTTP 8090
echo ------------------------------------------------------------
echo   PC    : http://127.0.0.1:8090/enroll.html
if defined LANIP (
  echo   Phone : http://%LANIP%:8090/enroll.html
  echo   Verify: http://%LANIP%:8090/verify.html
  echo   ^(phone and PC must be on the SAME Wi-Fi^)
) else (
  echo   Phone : LAN IP not detected, check network
)
echo ------------------------------------------------------------
echo   Photo uses the system camera via file input, so plain
echo   HTTP is enough - no certificate warning on the phone.
echo   Close this window to stop the service.
echo ============================================================
echo.

java -Dfile.encoding=UTF-8 -jar target\ltci-face-demo-1.0.0.jar --server.port=8090 --logging.file.name=app.log

pause
