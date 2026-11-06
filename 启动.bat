@echo off
chcp 65001 >nul
cd /d "%~dp0"

if not exist "target\ltci-face-demo-1.0.0.jar" (
  echo [ERROR] jar not found. Please run:  mvn package -DskipTests
  pause
  exit /b 1
)

rem --- detect LAN IP for phone access ---
set "LANIP="
for /f "usebackq delims=" %%i in (`powershell -NoProfile -Command "(Get-NetIPConfiguration ^| Where-Object {$_.IPv4DefaultGateway -ne $null} ^| Select-Object -First 1).IPv4Address.IPAddress"`) do set "LANIP=%%i"

echo ============================================================
echo   LTCI Face Demo  -  starting on port 8090
echo ------------------------------------------------------------
echo   PC    : http://127.0.0.1:8090
if defined LANIP (
  echo   Phone : http://%LANIP%:8090
  echo           ^(phone must be on the SAME Wi-Fi / hotspot^)
) else (
  echo   Phone : LAN IP not detected, check network connection
)
echo ------------------------------------------------------------
echo   Close this window to stop the service.
echo ============================================================
echo.

start "" cmd /c "timeout /t 7 >nul & start http://127.0.0.1:8090"
java -jar target\ltci-face-demo-1.0.0.jar --server.port=8090

pause
