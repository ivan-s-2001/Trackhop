param(
    [string]$RepoDir = (Join-Path $env:USERPROFILE 'Trackhop-Yandex'),
    [switch]$Install,
    [switch]$SkipTests
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
function Run([string]$Exe, [string[]]$Arguments) {
    & $Exe @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Exe failed (exit $LASTEXITCODE)" }
}
$wrapper = Join-Path $RepoDir 'android\gradlew.bat'
if (-not (Test-Path $wrapper)) { throw 'Clone the feature/yandex-music branch first.' }
$sdk = $env:ANDROID_HOME
if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
if (-not $sdk) { $sdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
if (-not (Test-Path (Join-Path $sdk 'platforms\android-36\android.jar'))) {
    throw 'Android SDK Platform 36 is required. Install it in Android Studio SDK Manager.'
}
$env:ANDROID_HOME = $sdk
$env:ANDROID_SDK_ROOT = $sdk
$jdk = $env:JAVA_HOME
if (-not $jdk -or -not (Test-Path (Join-Path $jdk 'bin\javac.exe'))) {
    $candidate = Get-ChildItem "$env:ProgramFiles\Eclipse Adoptium" -Directory -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -like 'jdk-21*' } | Select-Object -First 1
    if (-not $candidate) { throw 'Set JAVA_HOME to a JDK 21 installation.' }
    $jdk = $candidate.FullName
}
$env:JAVA_HOME = $jdk
$env:Path = "$(Join-Path $jdk 'bin');$env:Path"
Push-Location (Join-Path $RepoDir 'android')
try {
    $tasks = @()
    if (-not $SkipTests) { $tasks += @(':core:test', ':ytm:test') }
    $tasks += @(':app:assembleFullDebug', '--stacktrace')
    Run $wrapper $tasks
    $apk = Join-Path $RepoDir 'android\app\build\outputs\apk\full\debug\app-full-debug.apk'
    if (-not (Test-Path $apk)) { throw 'APK not found in expected output directory.' }
    Write-Host "APK: $apk" -ForegroundColor Green
    if ($Install) {
        $adb = Join-Path $sdk 'platform-tools\adb.exe'
        if (-not (Test-Path $adb)) { throw 'Install Android SDK Platform Tools.' }
        Run $adb @('devices')
        Run $adb @('install','-r',$apk)
    }
} finally { Pop-Location }
