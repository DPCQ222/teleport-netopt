param(
    [string]$JdkBin = ""
)

$ErrorActionPreference = "Stop"

if (-not $JdkBin) {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\javac.exe"))) {
        $JdkBin = Join-Path $env:JAVA_HOME "bin"
    } elseif (Test-Path "C:\Program Files\Java\jdk-21.0.12.1\bin\javac.exe") {
        $JdkBin = "C:\Program Files\Java\jdk-21.0.12.1\bin"
    } else {
        $JdkBin = Split-Path (Get-Command javac).Source
    }
}

$javac = Join-Path $JdkBin "javac.exe"
$java  = Join-Path $JdkBin "java.exe"

$adapterDir = Split-Path -Parent $PSScriptRoot
$repoDir    = Split-Path -Parent $adapterDir
$coreJar    = Join-Path $repoDir "core\build\libs\teleport-netopt-core-2.0.0-core-prototype-v2.2.5.jar"

if (-not (Test-Path $coreJar)) {
    powershell -ExecutionPolicy Bypass -File (Join-Path $repoDir "core\scripts\build-core.ps1") -JdkBin $JdkBin
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

# Locate cached Netty 4.1.82.Final JARs (same Netty version shipped with MC 1.20.1 / Forge)
$gradleCache = Join-Path $env:USERPROFILE ".gradle\caches\modules-2\files-2.1\io.netty"
$artifacts = @("netty-transport", "netty-buffer", "netty-common", "netty-codec", "netty-handler", "netty-resolver")
$nettyJars = @()
foreach ($art in $artifacts) {
    $found = Get-ChildItem (Join-Path $gradleCache "$art\4.1.82.Final") -Recurse -Filter "$art-4.1.82.Final.jar" -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty FullName
    if (-not $found) {
        Write-Error "Missing cached Netty JAR: $art-4.1.82.Final.jar under $gradleCache"
        exit 1
    }
    $nettyJars += $found
}

$mainClasses = Join-Path $adapterDir "build\classes\java\main"
$testClasses = Join-Path $adapterDir "build\classes\java\test"
if (Test-Path (Join-Path $adapterDir "build")) { Remove-Item -Recurse -Force (Join-Path $adapterDir "build") }
New-Item -ItemType Directory -Path $mainClasses, $testClasses | Out-Null

$cpMain = (@($coreJar) + $nettyJars) -join ";"
Write-Host "=== Compiling netty-adapter main (Netty 4.1.82.Final, --release 17 -Xlint:all -Werror) ==="
$mainSrc = Get-ChildItem (Join-Path $adapterDir "src\main\java") -Recurse -Filter "*.java" | Select-Object -ExpandProperty FullName
& $javac --release 17 -encoding UTF-8 -Xlint:all -Werror -cp $cpMain -d $mainClasses $mainSrc
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$cpTest = (@($coreJar, $mainClasses) + $nettyJars) -join ";"
Write-Host "=== Compiling netty-adapter tests (--release 17 -Xlint:all -Werror) ==="
$testSrc = Get-ChildItem (Join-Path $adapterDir "src\test\java") -Recurse -Filter "*.java" | Select-Object -ExpandProperty FullName
& $javac --release 17 -encoding UTF-8 -Xlint:all -Werror -cp $cpTest -d $testClasses $testSrc
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "=== Running NettyEmbeddedChannelIntegrationTest ==="
& $java -cp "$cpTest;$testClasses" com.teleportnetopt.netty.NettyEmbeddedChannelIntegrationTest
exit $LASTEXITCODE
