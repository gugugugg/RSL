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
set "_RSL_VM="
if exist "%RSL_HOME%\tools\lib" if not "%RSL_DIRECT_ENGINE%"=="0" if not "%RSL_ENGINE_TIER1%"=="0" (
    if defined JAVA_HOME if not defined JAVA_TOOL_OPTIONS if not defined JDK_JAVA_OPTIONS if not defined _JAVA_OPTIONS (
        findstr /i /b /r "JVM_VARIANT=.Hotspot" "%JAVA_HOME%\release" >nul && set "_RSL_VM=-XX:TieredStopAtLevel=1 -XX:+UseParallelGC -XX:CompileThresholdScaling=0.16 -XX:CICompilerCount=3"
    )
)
"%_JAVA%" %_RSL_VM% -Dfile.encoding=UTF-8 -cp "%_LIB%\*" dev.rsl.tools.Main %*
exit /b %errorlevel%
