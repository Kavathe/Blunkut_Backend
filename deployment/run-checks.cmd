@echo off
setlocal EnableExtensions DisableDelayedExpansion
pushd "%~dp0.." || exit /b 1
set "LAB=docker compose -p blinkut-check -f deployment\compose.check.yaml"
set "LAB_CALLBACKS=true"
set "LAB_TIMEOUT=2m"
set "RESULT=%TEMP%\blinkut-k6-%RANDOM%-%RANDOM%.json"

echo [1/5] Building five services one at a time for a low-memory laptop...
docker compose --parallel 1 -p blinkut-check -f deployment\compose.check.yaml build
if errorlevel 1 goto failed
echo [2/5] Starting the isolated lab on 127.0.0.1 port 8080...
%LAB% up -d gateway
if errorlevel 1 goto failed
echo [3/5] Running cross-service tests...
%LAB% run --rm --no-deps -T check
if errorlevel 1 goto failed

echo [4/5] Running local k6 and checking inventory...
%LAB% run --rm --no-deps -T load > "%RESULT%"
set "K6RC=%ERRORLEVEL%"
type "%RESULT%"
echo Local k6 output in "%RESULT%"
if not "%K6RC%"=="0" goto failed
%LAB% exec -T db psql -v ON_ERROR_STOP=1 -U inventory -d inventory -c "SELECT store_id, total, available, reserved, sold FROM inventory WHERE left(store_id, 3) = 'k6-' ORDER BY store_id DESC LIMIT 3"
if errorlevel 1 goto failed

echo [5/5] Testing a missed callback and a late payment. The gateway will restart.
set "LAB_CALLBACKS=false"
set "LAB_TIMEOUT=5s"
set "TIMED_OUT_TEST=1"
%LAB% up -d --no-deps --force-recreate checkout gateway
if errorlevel 1 goto restore
%LAB% run --rm --no-deps -T check python -Bu check_flow.py --timeout
set "TIMED_OUT_TEST=%ERRORLEVEL%"

:restore
echo Restoring the normal mock payment settings...
set "LAB_CALLBACKS=true"
set "LAB_TIMEOUT=2m"
%LAB% up -d --no-deps --force-recreate checkout gateway
if errorlevel 1 goto failed
if not "%TIMED_OUT_TEST%"=="0" goto failed
%LAB% run --rm --no-deps -T check python -Bu check_flow.py --ready
if errorlevel 1 goto failed
echo ALL LOCAL CHECKS PASSED
echo API Gateway is running at http://127.0.0.1:8080
echo Stop this lab from the project root with %LAB% down
popd
exit /b 0

:failed
echo LOCAL CHECKS FAILED. Read the first error above.
%LAB% ps -a
echo To inspect startup failures, run %LAB% logs --tail 25
popd
exit /b 1
