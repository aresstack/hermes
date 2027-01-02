@echo off
rem Opens the trial window for Haru (hermes-haru): one conversation with the model that listens and speaks at the
rem same time. Brings the built program up to the sources first, which takes a few seconds. Needs Java 21.
setlocal
cd /d "%~dp0.."
if not defined JAVA_HOME if exist "%ProgramFiles%\Zulu\zulu-21\bin\java.exe" set "JAVA_HOME=%ProgramFiles%\Zulu\zulu-21"
set "JAVAW=javaw.exe"
if defined JAVA_HOME set "JAVAW=%JAVA_HOME%\bin\javaw.exe"
call gradlew.bat :hermes-haru:installDist --console=plain -q
if errorlevel 1 (
    pause
    exit /b 1
)
start "Haru" "%JAVAW%" --enable-preview --add-modules=jdk.incubator.vector --enable-native-access=ALL-UNNAMED -cp "hermes-haru\build\install\hermes-haru\lib\*" com.aresstack.hermes.haru.HaruProbe
