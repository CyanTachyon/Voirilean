@echo off
setlocal
chcp 65001 >nul
set "SCRIPT_DIR=%~dp0"
cd /d "%SCRIPT_DIR%"
if exist "%SCRIPT_DIR%jre\bin\java.exe" (
    set "JAVA_BIN=%SCRIPT_DIR%jre\bin\java.exe"
) else if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" (
    set "JAVA_BIN=%JAVA_HOME%\bin\java.exe"
) else (
    where java >nul 2>&1
    if errorlevel 1 (
        echo [Voirilean] 未找到 Java 17 运行时。请使用内置 OpenJDK 17 JRE 的完整包，或安装 OpenJDK 17。
        exit /b 1
    )
    set "JAVA_BIN=java"
)
set "JAR_FILE=%SCRIPT_DIR%voirilean.jar"
set "NEW_JAR_FILE=%SCRIPT_DIR%{{STAGED_JAR_NAME}}"
set "BAK_JAR_FILE=%SCRIPT_DIR%{{BACKUP_JAR_NAME}}"
set "{{WORKER_LAUNCHER_ENV}}=1"
set "{{WORKER_JAR_ENV}}=%JAR_FILE%"

:run_loop
if exist "%NEW_JAR_FILE%" (
    echo [Voirilean] Applying staged worker update ^({{STAGED_JAR_NAME}} -^> voirilean.jar^)...
    call :apply_update
    if errorlevel 1 exit /b 1
)

"%JAVA_BIN%" -jar "%JAR_FILE%" worker -config "%SCRIPT_DIR%worker.yaml" -workDir "%SCRIPT_DIR%." %*
set "EXIT_CODE=%ERRORLEVEL%"

if "%EXIT_CODE%"=="{{SELF_UPDATE_EXIT_CODE}}" (
    if not exist "%NEW_JAR_FILE%" (
        echo [Voirilean] 节点请求自动更新重启 ^(exit {{SELF_UPDATE_EXIT_CODE}}^)，但未找到 {{STAGED_JAR_NAME}}，已停止。
        exit /b 1
    )
    echo [Voirilean] 检测到节点自动更新 ^(exit {{SELF_UPDATE_EXIT_CODE}}^)，正在替换 voirilean.jar 并重启...
    call :apply_update
    if errorlevel 1 exit /b 1
    goto :run_loop
)

exit /b %EXIT_CODE%

:apply_update
if exist "%JAR_FILE%" copy /Y "%JAR_FILE%" "%BAK_JAR_FILE%" >nul 2>&1
for /L %%I in (1,1,10) do (
    move /Y "%NEW_JAR_FILE%" "%JAR_FILE%" >nul 2>&1
    if not exist "%NEW_JAR_FILE%" exit /b 0
    ping -n 2 127.0.0.1 >nul 2>&1
)
echo [Voirilean] 无法覆盖 voirilean.jar（文件可能仍被占用），自动更新失败。
exit /b 1
