@echo off
title XOSS Map Updater
cd /d "%~dp0"

REM Java portabel disimpan di tools\jre (tidak mengubah sistem Windows)
set "JAVA=tools\jre\bin\java.exe"
if exist "%JAVA%" goto run

echo Menyiapkan Java portabel (sekali saja, sekitar 45 MB)...
if not exist tools mkdir tools
curl.exe -L --fail -o tools\jre.zip "https://api.adoptium.net/v3/binary/latest/21/ga/windows/x64/jre/hotspot/normal/eclipse"
if errorlevel 1 (echo Gagal mengunduh Java. Cek internet lalu coba lagi. & pause & exit /b 1)
mkdir tools\jre_tmp
tar.exe -xf tools\jre.zip -C tools\jre_tmp
if errorlevel 1 (echo Gagal extract Java. & pause & exit /b 1)
for /d %%D in (tools\jre_tmp\*) do move "%%D" tools\jre >nul
rmdir /s /q tools\jre_tmp
del tools\jre.zip
if not exist "%JAVA%" (echo Java tidak ditemukan setelah extract. & pause & exit /b 1)

:run
REM Tanpa opsi: buka jendela aplikasi (ada konfirmasi saat ditutup).
REM Dengan opsi (misal --cli, --ram 4g --cli, --dry-run): jalan di jendela CMD ini.
if "%~1"=="" (
  start "" "tools\jre\bin\javaw.exe" -jar XossMapUpdater.jar
  exit /b 0
)
"%JAVA%" -jar XossMapUpdater.jar %*
echo.
pause
