@echo off
setlocal
set "RSL_HOME=%~dp0."
set "_LIB=%RSL_HOME%\rsl-tools\build\install\rsl\lib"
if exist "%RSL_HOME%\tools\lib" set "_LIB=%RSL_HOME%\tools\lib"
if not defined RSL_LIBRARY set "RSL_LIBRARY=%RSL_HOME%\library"
if not exist "%JAVA_HOME%\release" set "JAVA_HOME="
if defined JAVA_HOME findstr /b /r "JAVA_VERSION=.25[.]" "%JAVA_HOME%\release" >nul || set "JAVA_HOME="
if not defined JAVA_HOME for /d %%D in ("%ProgramFiles%\Eclipse Adoptium\jdk-25*") do set "JAVA_HOME=%%D"
set "_JAVA=java"
if defined JAVA_HOME set "_JAVA=%JAVA_HOME%\bin\java.exe"
if not exist "%_LIB%\rsl-tools-*.jar" (
    pushd "%RSL_HOME%"
    call gradlew.bat --offline --console=plain :rsl-tools:installDist 1>&2
    if errorlevel 1 exit /b 2
    popd
)
"%_JAVA%" -Dfile.encoding=UTF-8 -cp "%_LIB%\*" dev.rsl.tools.Main %*
exit /b %errorlevel%
