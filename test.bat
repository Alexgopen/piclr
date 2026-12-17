@echo off
setlocal
set "ROOT=%~dp0"
call "%ROOT%build.bat"
if errorlevel 1 exit /b 1
if exist "%ROOT%build\test-classes" rmdir /s /q "%ROOT%build\test-classes"
mkdir "%ROOT%build\test-classes"
javac --release 17 -encoding UTF-8 -cp "%ROOT%dist\PICLR.jar" -d "%ROOT%build\test-classes" "%ROOT%src\test\java\piclr\SmokeTest.java"
if errorlevel 1 exit /b 1
java -ea -cp "%ROOT%dist\PICLR.jar;%ROOT%build\test-classes" piclr.SmokeTest
