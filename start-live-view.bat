@echo off
:: Start the XREAL One bridge and open the live view in the DisplayXR Browser.
:: Pass --sim to run without glasses.
cd /d "%~dp0"
start "XREAL bridge" python bridge\xreal_bridge.py %*
timeout /t 2 /nobreak >nul
start "" "C:\Program Files\DisplayXR\Browser\chrome.exe" --start-maximized http://localhost:8790/
