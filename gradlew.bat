@rem
@rem Gradle startup script for Windows
@rem
@if "%DEBUG%"=="" @echo off
@setlocal
@set DIRNAME=%~dp0
@if "%DIRNAME%"=="" set DIRNAME=.
@set APP_BASE_NAME=%~n0
@set APP_HOME=%DIRNAME%
@set CLASSPATH=%APP_HOME%\gradle\wrapper\gradle-wrapper.jar
@if defined JAVA_HOME goto findJavaFromJavaHome
@set JAVA_EXE=java.exe
@%JAVA_EXE% -version >NUL 2>&1
@if %ERRORLEVEL% equ 0 goto execute
@echo ERROR: JAVA_HOME is not set and no java command could be found.
@goto fail
:findJavaFromJavaHome
@set JAVA_HOME=%JAVA_HOME:"=%
@set JAVA_EXE=%JAVA_HOME%\bin\java.exe
@if exist "%JAVA_EXE%" goto execute
@echo ERROR: JAVA_HOME points to an invalid directory: %JAVA_HOME%
@goto fail
:execute
@"%JAVA_EXE%" "-Xmx64m" "-Xms64m" "-Dorg.gradle.appname=%APP_BASE_NAME%" -classpath "%CLASSPATH%" org.gradle.wrapper.GradleWrapperMain %*
@goto end
:fail
@exit /b 1
:end
@endlocal
