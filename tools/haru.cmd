@echo off
rem Opens the trial window for Haru (hermes-haru): one conversation with the model that listens and speaks at the
rem same time. Builds the program first when it has not been built from the sources as they are checked out,
rem which takes about a minute. Needs Java 21.
setlocal
cd /d "%~dp0.."
if not defined JAVA_HOME if exist "%ProgramFiles%\Zulu\zulu-21\bin\java.exe" set "JAVA_HOME=%ProgramFiles%\Zulu\zulu-21"
set "JAVAW=javaw.exe"
if defined JAVA_HOME set "JAVAW=%JAVA_HOME%\bin\javaw.exe"
set "BUILT=hermes-haru\build\install\hermes-haru"
rem The commit the program was built from stands beside it; another commit is built anew.
set "HEAD=unknown"
for /f "delims=" %%h in ('git rev-parse HEAD 2^>nul') do set "HEAD=%%h"
set "LAST="
if exist "%BUILT%\stand.txt" set /p LAST=<"%BUILT%\stand.txt"
if exist "%BUILT%\lib" if "%HEAD%"=="%LAST%" goto start
echo Haru wird gebaut ...
call gradlew.bat :hermes-haru:installDist --console=plain -q --no-daemon
if errorlevel 1 (
    pause
    exit /b 1
)
>"%BUILT%\stand.txt" echo %HEAD%
:start
start "Haru" "%JAVAW%" --enable-preview --add-modules=jdk.incubator.vector --enable-native-access=ALL-UNNAMED -cp "%BUILT%\lib\*" com.aresstack.hermes.haru.HaruProbe
