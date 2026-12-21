$ErrorActionPreference = "Stop"
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $ScriptDir
$BundledJava = Join-Path $ScriptDir "jre\bin\java.exe"
if (Test-Path $BundledJava) {
    $JavaBin = $BundledJava
} elseif ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
    $JavaBin = Join-Path $env:JAVA_HOME "bin\java.exe"
} else {
    $cmd = Get-Command java -ErrorAction SilentlyContinue
    if (-not $cmd) {
        Write-Error "[Voirilean] 未找到 Java 17 运行时。请使用内置 OpenJDK 17 JRE 的完整包，或安装 OpenJDK 17。"
        exit 1
    }
    $JavaBin = $cmd.Source
}
$JarFile = Join-Path $ScriptDir "voirilean.jar"
$NewJarFile = Join-Path $ScriptDir "{{STAGED_JAR_NAME}}"
$BakJarFile = Join-Path $ScriptDir "{{BACKUP_JAR_NAME}}"
$env:{{WORKER_LAUNCHER_ENV}} = "1"
$env:{{WORKER_JAR_ENV}} = $JarFile

function Apply-StagedJar {
    if (Test-Path $JarFile) {
        Copy-Item -Path $JarFile -Destination $BakJarFile -Force -ErrorAction SilentlyContinue
    }
    for ($i = 0; $i -lt 20; $i++) {
        try {
            Move-Item -Path $NewJarFile -Destination $JarFile -Force -ErrorAction Stop
            return
        } catch {
            if ($i -eq 19) { throw }
            Start-Sleep -Milliseconds 300
        }
    }
}

while ($true) {
    if (Test-Path $NewJarFile) {
        Write-Host "[Voirilean] Applying staged worker update ({{STAGED_JAR_NAME}} -> voirilean.jar)..."
        Apply-StagedJar
    }

    $prevNativePref = $PSNativeCommandUseErrorActionPreference
    $PSNativeCommandUseErrorActionPreference = $false
    try {
        & $JavaBin -jar $JarFile worker -config (Join-Path $ScriptDir "worker.yaml") -workDir (Join-Path $ScriptDir ".") @args
        $ExitCode = $LASTEXITCODE
    } finally {
        $PSNativeCommandUseErrorActionPreference = $prevNativePref
    }

    if ($ExitCode -eq {{SELF_UPDATE_EXIT_CODE}}) {
        if (-not (Test-Path $NewJarFile)) {
            Write-Error "[Voirilean] 节点请求自动更新重启 (exit {{SELF_UPDATE_EXIT_CODE}})，但未找到 {{STAGED_JAR_NAME}}，已停止。"
            exit 1
        }
        Write-Host "[Voirilean] 检测到节点自动更新 (exit {{SELF_UPDATE_EXIT_CODE}})，正在替换 voirilean.jar 并重启..."
        Apply-StagedJar
        continue
    }

    exit $ExitCode
}
