param(
    [switch]$Install
)

$ErrorActionPreference = "Continue"
$PSNativeCommandUseErrorActionPreference = $false

function Write-Info($message) {
    Write-Host "[build-gplay-safe] $message"
}

$repoRoot = Split-Path -Parent $PSScriptRoot
Set-Location $repoRoot

if (-not (Test-Path ".\gradlew")) {
    throw "gradlew not found. Run this script from the repository."
}

$tmpDir = Join-Path $repoRoot ".tmp\sqlite"
New-Item -ItemType Directory -Force -Path $tmpDir | Out-Null
New-Item -ItemType Directory -Force -Path (Join-Path $repoRoot "build\logs") | Out-Null

$env:TEMP = $tmpDir
$env:TMP = $tmpDir
$env:ORG_SQLITE_TMPDIR = $tmpDir
$env:SQLITE_TMPDIR = $tmpDir
$forcedJvmArgs = "-Djava.io.tmpdir=$tmpDir -Dorg.sqlite.tmpdir=$tmpDir -Dorg.sqlite.tmpdir=$tmpDir"
$env:GRADLE_OPTS = $forcedJvmArgs
$env:JAVA_TOOL_OPTIONS = $forcedJvmArgs

$timestamp = Get-Date -Format "yyyyMMdd-HHmmss"
$logPath = Join-Path $repoRoot "build\logs\gplay-build-$timestamp.log"

Write-Info "Repo: $repoRoot"
Write-Info "TMP:  $tmpDir"
Write-Info "Log:  $logPath"
Write-Info "JVM:  $forcedJvmArgs"

Write-Info "Stopping Gradle daemons..."
& .\gradlew --stop | Tee-Object -FilePath $logPath -Append

Write-Info "Starting build..."
cmd /c ".\gradlew --no-daemon :app:assembleGplayDebug -Psqldelight.verifyMigrations=false -Dorg.gradle.jvmargs=""$forcedJvmArgs"" 2>&1" | Tee-Object -FilePath $logPath -Append
$exitCode = $LASTEXITCODE

if ($exitCode -ne 0) {
    $logText = Get-Content $logPath -Raw
    if ($logText -match "sqlitejdbc\.dll\.lck") {
        Write-Info "Detected sqlite lock issue in Windows temp path handling."
    }
    if ($logText -match "Could not resolve provider return type for provider: .*PushHistoryModule\.providePushDatabase") {
        Write-Info "Detected Metro compiler crash in push module."
    }
    throw "Build failed. See log: $logPath"
}

Write-Info "Build success."

$apkPath = Join-Path $repoRoot "app\build\outputs\apk\gplay\debug\app-gplay-universal-debug.apk"
if (-not (Test-Path $apkPath)) {
    throw "APK not found at expected path: $apkPath"
}

Write-Info "APK ready: $apkPath"

if ($Install) {
    Write-Info "Checking adb devices..."
    & adb devices | Tee-Object -FilePath $logPath -Append
    Write-Info "Installing APK..."
    & adb install -r $apkPath | Tee-Object -FilePath $logPath -Append
    if ($LASTEXITCODE -ne 0) {
        throw "adb install failed. See log: $logPath"
    }
    Write-Info "Install complete."
}

Write-Info "Done."
