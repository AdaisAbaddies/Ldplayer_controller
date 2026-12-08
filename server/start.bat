@echo off
title LDTouch PC Bridge — LDPlayer Zero-Delay Controller
cd /d "%~dp0"
echo Starting LDTouch Bridge Server...
node server.js
pause
