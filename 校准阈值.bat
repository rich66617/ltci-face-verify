@echo off
chcp 65001 >nul
cd /d "%~dp0"

if not exist "target\ltci-face-demo-1.0.0.jar" (
  echo [ERROR] jar not found. Please run:  mvn package -DskipTests
  pause
  exit /b 1
)

if not exist "校准样本" (
  echo [ERROR] folder "校准样本" not found.
  echo.
  echo Create it like this:
  echo   校准样本\张三\1.jpg  2.jpg  3.jpg
  echo   校准样本\李四\1.jpg  2.jpg  3.jpg
  echo   校准样本\王五\1.jpg  2.jpg  3.jpg
  echo.
  echo 5-10 photos per person, covering different light / angle is better.
  pause
  exit /b 1
)

echo Calibrating match threshold from "校准样本" ...
echo Target FAR = 1e-3
echo.

java -Dfile.encoding=UTF-8 -jar target\ltci-face-demo-1.0.0.jar --calibrate.enabled=true --calibrate.genuine-dir=校准样本 --spring.main.web-application-type=none

echo.
echo Report written to: 校准报告\
pause
