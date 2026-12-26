@echo off
REM ============================================================
REM  beep_every_minute.bat  [interval_seconds]
REM  - Beeps once every <interval> seconds (default 60, min 5,
REM    max 86400), aligned to a fixed grid counted from
REM    00:00:00, so there is no cumulative drift
REM    (accuracy ~1 ms per beep).
REM  - Appends the exact timestamp to beep_log.txt (next to this
REM    .bat file).
REM  - Examples:
REM      beep_every_minute.bat          every 60 s (on the minute)
REM      beep_every_minute.bat 30       every 30 s (at :00 and :30)
REM      beep_every_minute.bat 5        every 5 s
REM  - To change the default interval, edit the "set IV=60" line.
REM  - Stop: close this window, or press Ctrl+C and then Y.
REM ============================================================

setlocal EnableDelayedExpansion

set "IV=%~1"
if "%IV%"=="" set "IV=60"

echo(!IV!|findstr /r "^[1-9][0-9]*$" >nul
if errorlevel 1 goto :badarg
if not !IV! geq 5 goto :badarg
if !IV! gtr 86400 goto :badarg

title Beep Timer - every !IV! s

set "INTERVAL=%IV%"
set "LOG=%~dp0beep_log.txt"

>>"%LOG%" echo [%date% %time%] === beep timer started, interval %IV%s ===

:loop
REM Wait until the next interval boundary, capture the timestamp,
REM write it to the log, then beep.
REM If you hear no sound (machine without a PC speaker), replace
REM the [Console]::Beep(...) call with:
REM   [System.Media.SystemSounds]::Exclamation.Play()
powershell -NoProfile -Command "$n=[datetime]::Now; $iv=[int]$env:INTERVAL; $k=[math]::Ceiling($n.TimeOfDay.TotalSeconds/$iv); $next=$n.Date.AddSeconds($k*$iv); $ms=[int](($next-$n).TotalMilliseconds); $sw=[diagnostics.stopwatch]::StartNew(); if($ms -gt 30){[Threading.Thread]::Sleep($ms-30)}; while($sw.ElapsedMilliseconds -lt $ms){}; $t=[datetime]::Now; Add-Content -LiteralPath $env:LOG -Value ('[' + $t.ToString('yyyy-MM-dd HH:mm:ss.fff') + '] beep'); [Console]::Beep(1000,250)"

goto loop

:badarg
echo Usage: %~nx0 [interval_seconds]   (integer, 5 - 86400, default 60)
exit /b 1
