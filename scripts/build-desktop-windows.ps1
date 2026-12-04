param(
    [string]$RepoDir = (Join-Path $env:USERPROFILE 'Trackhop-Yandex'),
    [switch]$SkipTests,
    [switch]$NoLaunch
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
function Run([string]$Exe, [string[]]$Arguments) {
    & $Exe @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Exe failed (exit $LASTEXITCODE)" }
}
$repo = 'https://github.com/ivan-s-2001/Trackhop.git'
$branch = 'feature/yandex-music'
$git = (Get-Command git -ErrorAction Stop).Source
if (-not (Test-Path (Join-Path $RepoDir '.git'))) {
    if (Test-Path $RepoDir) { throw "Directory already exists without a Git repository: $RepoDir" }
    Run $git @('clone','--branch',$branch,'--single-branch',$repo,$RepoDir)
} else {
    $origin = (& $git -C $RepoDir remote get-url origin)
    if ($LASTEXITCODE -ne 0 -or $origin.TrimEnd('/') -notin @($repo, $repo.Replace('.git',''))) { throw 'Unexpected Git origin.' }
    $currentBranch = & $git -C $RepoDir branch --show-current
    if ($LASTEXITCODE -ne 0 -or $currentBranch -ne $branch) { throw "Switch to $branch before building." }
    $dirty = & $git -C $RepoDir status --porcelain
    if ($LASTEXITCODE -ne 0) { throw 'Git status failed.' }
    if ($dirty) {
        Write-Warning 'Local changes detected. Building the existing working tree without modifying or deleting files.'
    }
    # Updating and building are separate operations. The caller can use git pull --ff-only.
    # Never switch branches or merge here: generated files and local changes may be present.
}
Set-Location $RepoDir
$jdk = $null
$candidates = @()
if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
$java = Get-Command javac -ErrorAction SilentlyContinue
if ($java) { $candidates += (Split-Path (Split-Path $java.Source -Parent) -Parent) }
$candidates += @(Get-ChildItem "$env:ProgramFiles\Eclipse Adoptium" -Directory -ErrorAction SilentlyContinue | Select-Object -ExpandProperty FullName)
foreach ($candidate in $candidates) {
    $jp = Join-Path $candidate 'bin\jpackage.exe'
    if ((Test-Path $jp) -and ((& $jp --version | Select-Object -First 1) -match '^21(\.|$)')) { $jdk = $candidate; break }
}
if (-not $jdk) {
    throw 'JDK 21 not found. Install with: winget install --id EclipseAdoptium.Temurin.21.JDK -e ; then reopen PowerShell and retry.'
}
$env:JAVA_HOME = $jdk
$env:Path = "$(Join-Path $jdk 'bin');$env:Path"
$cache = Join-Path $env:LOCALAPPDATA 'TrackhopBuild'
New-Item -ItemType Directory -Force -Path $cache | Out-Null
$gradleVersion = '8.14.3'
$gradleHome = Join-Path $cache "gradle-$gradleVersion"
$gradle = Join-Path $gradleHome 'bin\gradle.bat'
if (-not (Test-Path $gradle)) {
    $zip = Join-Path $cache "gradle-$gradleVersion-bin.zip"
    $url = "https://services.gradle.org/distributions/gradle-$gradleVersion-bin.zip"
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    $checksumPath = Join-Path $cache "gradle-$gradleVersion-bin.zip.sha256"
    Invoke-WebRequest -UseBasicParsing "$url.sha256" -OutFile $checksumPath
    $expected = ((Get-Content -LiteralPath $checksumPath -Raw -Encoding ASCII).Trim() -split '\s+')[0]
    if ($expected -notmatch '^[a-fA-F0-9]{64}$') { throw 'Invalid Gradle checksum response.' }
    Invoke-WebRequest -UseBasicParsing $url -OutFile $zip
    if ((Get-FileHash $zip -Algorithm SHA256).Hash -ne $expected) { throw 'Gradle SHA256 mismatch.' }
    Expand-Archive -LiteralPath $zip -DestinationPath $cache -Force
}
$tasks = @('-p','server')
if (-not $SkipTests) { $tasks += @(':core:test', ':ytm:test', ':test') }
$tasks += @('installDist','desktopLibs','--no-daemon','--stacktrace')
Run $gradle $tasks
$version = (Get-Content 'server\VERSION' -Raw).Trim()
$work = Join-Path $RepoDir ('server\build\desktop-windows\' + [Guid]::NewGuid().ToString('N'))
$lib = Join-Path $work 'lib'
$out = Join-Path $work 'out'
New-Item -ItemType Directory -Force -Path $lib,$out | Out-Null
Copy-Item 'server\build\install\songport-server\lib\*.jar' $lib
Copy-Item 'server\build\desktop-libs\windows\*.jar' $lib
$jar = "songport-server-$version.jar"
if (-not (Test-Path (Join-Path $lib $jar))) { throw "Missing $jar" }
Run (Join-Path $jdk 'bin\jpackage.exe') @(
    '--type','app-image','--name','Trackhop','--dest',$out,
    '--input',$lib,'--main-jar',$jar,
    '--main-class','com.xlollx.songport.server.DesktopKt',
    '--app-version',$version,'--vendor','Trackhop',
    '--icon',(Join-Path $RepoDir 'server\desktop\trackhop.ico'),
    '--java-options','-Xmx512m',
    '--add-launcher',('trackhop-cli=' + (Join-Path $RepoDir 'server\desktop\cli.properties')),
    '--add-modules','java.base,java.desktop,java.instrument,java.logging,java.net.http,java.xml,jdk.httpserver,jdk.unsupported,jdk.crypto.ec,jdk.charsets,jdk.localedata',
    '--jlink-options','--strip-debug --no-man-pages --no-header-files --include-locales=en,it,fr,de,es,pt,pl,ru,tr,zh,ja,ko'
)
$exe = Join-Path $out 'Trackhop\Trackhop.exe'
if (-not (Test-Path $exe)) { throw 'Desktop launcher missing.' }
Write-Host "Built: $exe" -ForegroundColor Green
if (-not $NoLaunch) {
    Start-Process -FilePath $exe -WorkingDirectory (Split-Path $exe -Parent)
}
