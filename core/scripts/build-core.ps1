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
$jar   = Join-Path $JdkBin "jar.exe"

$coreDir = Split-Path -Parent $PSScriptRoot
$repoDir = Split-Path -Parent $coreDir
$mainClasses = Join-Path $coreDir "build\classes\java\main"
$testClasses = Join-Path $coreDir "build\classes\java\test"
$libsDir     = Join-Path $coreDir "build\libs"
$coreJar     = Join-Path $libsDir "teleport-netopt-core-2.0.0-core-prototype-v2.2.4.jar"

Write-Host "=== Teleport NetOpt Core Standalone Java 17 Build ==="
Write-Host "Core Dir : $coreDir"
& $java -version

# Step 1: Zero forbidden dependencies check
Write-Host "`n[1/5] Checking zero forbidden dependencies in core/src/ ..."
$forbidden = @(
    "net.minecraft",
    "net.minecraftforge",
    "io.netty",
    "it.unimi.dsi.fastutil",
    "org.spongepowered",
    "java.lang.reflect"
)
$javaFiles = Get-ChildItem (Join-Path $coreDir "src") -Recurse -Filter "*.java"
$violations = @()
foreach ($f in $javaFiles) {
    $lines = Get-Content -Path $f.FullName -Encoding UTF8
    for ($i = 0; $i -lt $lines.Count; $i++) {
        $trim = $lines[$i].Trim()
        if ($trim.StartsWith("//") -or $trim.StartsWith("*") -or $trim.StartsWith("/*")) { continue }
        foreach ($tok in $forbidden) {
            if ($trim.Contains($tok)) {
                $violations += "$($f.Name):$($i + 1): forbidden '$tok' -> $trim"
            }
        }
    }
}
if ($violations.Count -gt 0) {
    Write-Error ("Core isolation violated:`n" + ($violations -join "`n"))
    exit 1
}
Write-Host "[PASS] verifyZeroForbiddenDependencies: 0 violations across $($javaFiles.Count) Java files."

# Step 2: Clean & compile main sources (--release 17 -Xlint:all -Werror)
Write-Host "`n[2/5] Compiling core/src/main/java with --release 17 -Xlint:all -Werror ..."
if (Test-Path (Join-Path $coreDir "build")) { Remove-Item -Recurse -Force (Join-Path $coreDir "build") }
New-Item -ItemType Directory -Path $mainClasses, $testClasses, $libsDir | Out-Null
$mainSrc = Get-ChildItem (Join-Path $coreDir "src\main\java") -Recurse -Filter "*.java" | Select-Object -ExpandProperty FullName
& $javac --release 17 -encoding UTF-8 -Xlint:all -Werror -d $mainClasses $mainSrc
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Write-Host "[PASS] Compiled $($mainSrc.Count) main source files (0 warnings, Java 17 bytecode)."

# Step 3: Package standalone Core JAR
Write-Host "`n[3/5] Packaging $coreJar ..."
& $jar --create --file $coreJar -C $mainClasses .
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Write-Host "[PASS] Built standalone JAR: $(Split-Path -Leaf $coreJar) ($((Get-Item $coreJar).Length) bytes)."

# Step 4: Compile & run pure Java 17 CoreSelfTest
Write-Host "`n[4/5] Compiling & running CoreSelfTest ..."
$testSrc = Get-ChildItem (Join-Path $coreDir "src\test\java") -Recurse -Filter "*.java" | Select-Object -ExpandProperty FullName
& $javac --release 17 -encoding UTF-8 -Xlint:all -Werror -cp $coreJar -d $testClasses $testSrc
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& $java -cp "$coreJar;$testClasses" com.teleportnetopt.core.CoreSelfTest
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# Step 5: Compile & run Core vs Reference tick-by-tick differential test
Write-Host "`n[5/5] Compiling & running CoreReferenceDifferentialTest (Core vs DRR Reference) ..."
$drrDir = Join-Path $repoDir "tnp-bench\drr-model"
$drrOut = Join-Path $drrDir "out"
if (-not (Test-Path $drrOut)) { New-Item -ItemType Directory -Path $drrOut | Out-Null }
$drrSrc = Get-ChildItem $drrDir -Filter "*.java" | Select-Object -ExpandProperty FullName
& $javac --release 17 -encoding UTF-8 -Xlint:all -Werror -cp $coreJar -d $drrOut $drrSrc
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& $java -cp "$drrOut;$coreJar" drrmodel.CoreReferenceDifferentialTest
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "`n=== CORE STANDALONE BUILD + DIFFERENTIAL VERIFICATION: SUCCESS ==="
