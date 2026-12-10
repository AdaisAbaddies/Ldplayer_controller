@echo off
title LDTouch PC Bridge — LDPlayer Zero-Delay Controller
cd /d "%~dp0"

REM One-time: open Windows Firewall for Wi-Fi / Hybrid mode (TCP 27183,27185 + UDP 27184,27186)
netsh advfirewall firewall show rule name="LDTouch Bridge UDP" >nul 2>&1
if errorlevel 1 (
  echo [Firewall] Adding LDTouch rules for Wi-Fi mode ^(UAC prompt - press Yes^)...
  powershell -NoProfile -Command "Start-Process powershell -Verb RunAs -Wait -ArgumentList '-NoProfile -Command \"New-NetFirewallRule -DisplayName ''LDTouch Bridge TCP'' -Direction Inbound -Action Allow -Protocol TCP -LocalPort 27183,27185 -Profile Any; New-NetFirewallRule -DisplayName ''LDTouch Bridge UDP'' -Direction Inbound -Action Allow -Protocol UDP -LocalPort 27184,27186 -Profile Any\"'"
)

echo Starting LDTouch Bridge Server...
node server.js
pause
