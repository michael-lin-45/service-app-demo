@echo off
setlocal
pushd "%~dp0demo\mobile-bank-spring-ai" || exit /b 1
call mvnw.cmd %*
set "rc=%errorlevel%"
popd
exit /b %rc%
