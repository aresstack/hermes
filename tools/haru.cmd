@echo off
rem Opens the window of Haru's test program (hermes-haru-test): one conversation with the model that listens and speaks at the
rem same time. Builds the program first when it has not been built from the sources as they are checked out,
rem which takes about a minute. Needs Java 21: it looks for one in the usual folders, since JAVA_HOME often
rem names an older Java, and takes JAVA_HOME or the PATH only when it finds none there.
setlocal
cd /d "%~dp0.."
for /d %%d in ("%ProgramFiles%\Zulu\zulu-21*" "%ProgramFiles%\Eclipse Adoptium\jdk-21*" "%ProgramFiles%\Java\jdk-21*" "%ProgramFiles%\Microsoft\jdk-21*") do if exist "%%~d\bin\javaw.exe" set "JAVA_HOME=%%~d"
set "JAVA=java.exe"
set "JAVAW=javaw.exe"
if defined JAVA_HOME set "JAVA=%JAVA_HOME%\bin\java.exe"
if defined JAVA_HOME set "JAVAW=%JAVA_HOME%\bin\javaw.exe"
"%JAVA%" -version 2>&1 | findstr /r "version..21" >nul
if not errorlevel 1 goto java
echo Haru braucht Java 21. Gefunden wurde:
"%JAVA%" -version
pause
exit /b 1
:java
set "BUILT=hermes-haru-test\build\install\hermes-haru-test"
rem The commit the program was built from stands beside it; another commit is built anew.
set "HEAD=unknown"
for /f "delims=" %%h in ('git rev-parse HEAD 2^>nul') do set "HEAD=%%h"
set "LAST="
if exist "%BUILT%\stand.txt" set /p LAST=<"%BUILT%\stand.txt"
if exist "%BUILT%\lib" if "%HEAD%"=="%LAST%" goto start
echo Haru wird gebaut ...
call gradlew.bat :hermes-haru-test:installDist --console=plain -q --no-daemon
if not errorlevel 1 goto built
pause
exit /b 1
:built
>"%BUILT%\stand.txt" echo %HEAD%
:start
start "Haru" "%JAVAW%" --enable-preview --add-modules=jdk.incubator.vector --enable-native-access=ALL-UNNAMED -cp "%BUILT%\lib\*" com.aresstack.hermes.haru.HaruProbe
