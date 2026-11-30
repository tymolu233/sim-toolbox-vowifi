$ErrorActionPreference = "Stop"

$Root = $PSScriptRoot
function SafeTestPath($p) {
    if (-not $p) { return $false }
    try { return (Test-Path -LiteralPath $p -ErrorAction SilentlyContinue) } catch { return $false }
}

# Auto-detect JDK (JAVA_HOME -> sibling ../jdk-17 -> PATH)
$ParentDir = Split-Path $Root -Parent
$SiblingJdk = Join-Path $ParentDir "jdk-17"
if ($env:JAVA_HOME -and (SafeTestPath (Join-Path $env:JAVA_HOME "bin\javac.exe"))) {
    $JdkHome = $env:JAVA_HOME
} elseif (SafeTestPath (Join-Path $SiblingJdk "bin\javac.exe")) {
    $JdkHome = $SiblingJdk
} else {
    $javacCmd = Get-Command javac.exe -ErrorAction SilentlyContinue
    if ($javacCmd) {
        $JdkHome = Split-Path (Split-Path $javacCmd.Source -Parent) -Parent
    } else {
        throw "JDK not found. Set JAVA_HOME to a JDK 11/17+ installation."
    }
}
$JdkBin = Join-Path $JdkHome "bin"

# Auto-detect Android SDK (ANDROID_HOME -> ANDROID_SDK_ROOT -> sibling ../android-sdk -> LOCALAPPDATA)
$SdkList = @()
if ($env:ANDROID_HOME) { $SdkList += $env:ANDROID_HOME }
if ($env:ANDROID_SDK_ROOT) { $SdkList += $env:ANDROID_SDK_ROOT }
$SdkList += (Join-Path $ParentDir "android-sdk")
if ($env:LOCALAPPDATA) { $SdkList += (Join-Path $env:LOCALAPPDATA "Android\Sdk") }
$SdkCandidates = @($SdkList | Where-Object { SafeTestPath $_ })

if ($SdkCandidates.Count -eq 0) {
    throw "Android SDK not found. Set ANDROID_HOME or ANDROID_SDK_ROOT."
}
$SdkDir = $SdkCandidates[0]

# Pick build-tools (prefer 34.0.0, else highest installed)
$BuildToolsRoot = Join-Path $SdkDir "build-tools"
$BuildTools = Join-Path $BuildToolsRoot "34.0.0"
if (-not (Test-Path $BuildTools)) {
    $latestBt = Get-ChildItem -Directory $BuildToolsRoot | Sort-Object Name -Descending | Select-Object -First 1
    if (-not $latestBt) { throw "No Android build-tools found under $BuildToolsRoot" }
    $BuildTools = $latestBt.FullName
}

# Pick platform android.jar (prefer android-34, else highest installed)
$PlatformsRoot = Join-Path $SdkDir "platforms"
$AndroidJar = Join-Path $PlatformsRoot "android-34\android.jar"
if (-not (Test-Path $AndroidJar)) {
    $latestPlat = Get-ChildItem -Directory $PlatformsRoot -Filter "android-*" | Sort-Object Name -Descending | Select-Object -First 1
    if (-not $latestPlat) { throw "No Android platform found under $PlatformsRoot" }
    $AndroidJar = Join-Path $latestPlat.FullName "android.jar"
}

$Javac = Join-Path $JdkBin "javac.exe"
$Keytool = Join-Path $JdkBin "keytool.exe"
$Aapt2 = Join-Path $BuildTools "aapt2.exe"
$D8 = Join-Path $BuildTools "d8.bat"
$ZipAlign = Join-Path $BuildTools "zipalign.exe"
$ApkSigner = Join-Path $BuildTools "apksigner.bat"

foreach ($tool in @($Javac, $Keytool, $Aapt2, $D8, $ZipAlign, $ApkSigner, $AndroidJar)) {
    if (-not (Test-Path $tool)) {
        throw "Missing required build tool or SDK file: $tool"
    }
}

$env:JAVA_HOME = $JdkHome
$env:PATH = "$JdkBin;$BuildTools;$env:PATH"

$BuildDir = Join-Path $Root "app\build"
$ResZip = Join-Path $BuildDir "res.zip"
$GenDir = Join-Path $BuildDir "generated\source\r"
$ClassesDir = Join-Path $BuildDir "classes"
$DexDir = Join-Path $BuildDir "dex"
$UnalignedApk = Join-Path $BuildDir "unaligned.apk"
$AlignedApk = Join-Path $BuildDir "aligned.apk"
$OutDir = Join-Path $BuildDir "outputs\apk\debug"
$FinalApk = Join-Path $OutDir "sim-toolbox-debug.apk"
$Keystore = Join-Path $BuildDir "debug.keystore"

foreach ($dir in @($GenDir, $ClassesDir, $DexDir, $OutDir)) {
    if (Test-Path $dir) { Remove-Item -Recurse -Force $dir }
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
}
foreach ($f in @($ResZip, $UnalignedApk, $AlignedApk, $FinalApk)) {
    if (Test-Path $f) { Remove-Item -Force $f }
}

Write-Host "[1/6] Compiling resources with aapt2..."
& $Aapt2 compile --dir (Join-Path $Root "app\src\main\res") -o $ResZip
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

Write-Host "[2/6] Linking resources and generating R.java..."
& $Aapt2 link `
    -I $AndroidJar `
    --manifest (Join-Path $Root "app\src\main\AndroidManifest.xml") `
    -R $ResZip `
    --java $GenDir `
    -o $UnalignedApk `
    --auto-add-overlay
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "[3/6] Compiling Java sources..."
$JavaFiles = @(
    (Get-ChildItem -Path (Join-Path $Root "app\src\main\java") -Recurse -Filter "*.java" | Select-Object -ExpandProperty FullName),
    (Get-ChildItem -Path $GenDir -Recurse -Filter "*.java" | Select-Object -ExpandProperty FullName)
) | ForEach-Object { $_ }

$LibJars = @()
$LibsDir = Join-Path $Root "libs"
if (Test-Path $LibsDir) {
    $LibJars = @(Get-ChildItem -Path $LibsDir -Filter "*.jar" | Select-Object -ExpandProperty FullName)
}
$ClassPath = (@($AndroidJar) + $LibJars) -join [IO.Path]::PathSeparator

& $Javac -encoding UTF-8 -source 11 -target 11 -classpath $ClassPath -d $ClassesDir @JavaFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "[4/6] Translating bytecode to DEX with d8..."
$ClassFiles = Get-ChildItem -Path $ClassesDir -Recurse -Filter "*.class" | Select-Object -ExpandProperty FullName
& $D8 --min-api 26 --lib $AndroidJar --output $DexDir @ClassFiles @LibJars
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "[5/6] Packaging classes.dex and aligning APK..."
python -c "import zipfile, sys; z=zipfile.ZipFile(sys.argv[1],'a',zipfile.ZIP_DEFLATED); z.write(sys.argv[2],'classes.dex'); z.close()" $UnalignedApk (Join-Path $DexDir "classes.dex")
if ($LASTEXITCODE -ne 0) { throw "Failed to add classes.dex to APK" }

& $ZipAlign -p -f 4 $UnalignedApk $AlignedApk
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

if (-not (Test-Path $Keystore)) {
    Write-Host "Creating debug keystore..."
    & $Keytool -genkey -v -keystore $Keystore -storepass android -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

Write-Host "[6/6] Signing and verifying APK..."
& $ApkSigner sign --ks $Keystore --ks-pass pass:android --key-pass pass:android --ks-key-alias androiddebugkey --out $FinalApk $AlignedApk
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed" }

& $ApkSigner verify --verbose $FinalApk
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

Write-Host "SUCCESS: $FinalApk"
Get-Item $FinalApk | Select-Object Name, Length, FullName
