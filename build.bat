@echo off
setlocal EnableDelayedExpansion
set "ROOT=%~dp0"
if exist "%ROOT%build\classes" rmdir /s /q "%ROOT%build\classes"
if not exist "%ROOT%build\classes" mkdir "%ROOT%build\classes"
if not exist "%ROOT%dist" mkdir "%ROOT%dist"
set "SOURCES="
for /R "%ROOT%src\main\java" %%F in (*.java) do set "SOURCES=!SOURCES! "%%F""
javac --release 17 -encoding UTF-8 -d "%ROOT%build\classes" %SOURCES%
if errorlevel 1 exit /b 1
xcopy /E /I /Y "%ROOT%icons" "%ROOT%build\classes\icons" >nul
if errorlevel 1 exit /b 1
jar --create --file "%ROOT%dist\PICLR.jar" --main-class piclr.Main -C "%ROOT%build\classes" .
if errorlevel 1 exit /b 1
echo Built %ROOT%dist\PICLR.jar
