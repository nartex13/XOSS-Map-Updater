@echo off
REM Membuat shortcut "XOSS Map Updater" di Desktop dengan ikon aplikasi
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "$d=[Environment]::GetFolderPath('Desktop');" ^
  "$s=(New-Object -ComObject WScript.Shell).CreateShortcut((Join-Path $d 'XOSS Map Updater.lnk'));" ^
  "$s.TargetPath='%~dp0XOSS-Map-Updater.bat';" ^
  "$s.WorkingDirectory='%~dp0';" ^
  "$s.IconLocation='%~dp0xoss-map-updater.ico';" ^
  "$s.WindowStyle=7;" ^
  "$s.Save()"
if errorlevel 1 (echo Gagal membuat shortcut. & pause & exit /b 1)
echo Shortcut "XOSS Map Updater" sudah dibuat di Desktop.
pause
