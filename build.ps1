$ErrorActionPreference = "Stop"

$ProjectDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$JdkBin = "C:\Users\Herise\.antigravity\extensions\redhat.java-1.53.0-win32-x64\jre\21.0.10-win32-x86_64\bin"
$SdkDir = "$env:LOCALAPPDATA\Android\Sdk"
$BuildTools = "$SdkDir\build-tools\36.0.0"
$AndroidJar = "$SdkDir\platforms\android-36.1\android.jar"

$env:JAVA_HOME = Split-Path -Parent $JdkBin
$env:PATH = "$JdkBin;$BuildTools;$env:PATH"

$BuildDir = Join-Path $ProjectDir "build"
$ClassesDir = Join-Path $BuildDir "classes"
$DexDir = Join-Path $BuildDir "dex"
$Keystore = Join-Path $ProjectDir "debug.keystore"

if (Test-Path $BuildDir) { Remove-Item -Recurse -Force $BuildDir }
New-Item -ItemType Directory -Force -Path $ClassesDir, $DexDir | Out-Null

# 1. Generate debug keystore if missing
if (-not (Test-Path $Keystore)) {
    Write-Host "[1/5] Generating debug keystore..."
    & "$JdkBin\keytool.exe" -genkeypair -v `
        -keystore $Keystore `
        -storepass android -keypass android `
        -alias androiddebugkey `
        -keyalg RSA -keysize 2048 -validity 10000 `
        -dname "CN=R1BtReconnect,OU=Dev,O=Local,L=CN,ST=CN,C=CN"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

# 2. Link manifest with aapt2 to create base APK
Write-Host "[2/5] Linking manifest with aapt2..."
$BaseApk = Join-Path $BuildDir "base.apk"
& "$BuildTools\aapt2.exe" link `
    -I $AndroidJar `
    --manifest (Join-Path $ProjectDir "AndroidManifest.xml") `
    --min-sdk-version 22 `
    --target-sdk-version 22 `
    --version-code 1 `
    --version-name "1.0" `
    -o $BaseApk
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

# 3. Compile Java sources targeting Java 8
Write-Host "[3/5] Compiling Java sources..."
$JavaFiles = Get-ChildItem (Join-Path $ProjectDir "src") -Filter "*.java" -Recurse | Select-Object -ExpandProperty FullName
& "$JdkBin\javac.exe" `
    -source 8 -target 8 -Xlint:-options `
    -encoding UTF-8 `
    -classpath $AndroidJar `
    -d $ClassesDir `
    $JavaFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

# 4. Convert .class files to Dalvik classes.dex (min-api 22)
Write-Host "[4/5] Running d8..."
$ClassFiles = Get-ChildItem $ClassesDir -Filter "*.class" -Recurse | Select-Object -ExpandProperty FullName
& "$BuildTools\d8.bat" `
    --min-api 22 `
    --lib $AndroidJar `
    --output $DexDir `
    $ClassFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

# 5. Merge classes.dex into APK, zipalign, and sign with v1 (required for Android 5.1.1)
Write-Host "[5/5] Packaging, zipaligning, and signing APK..."
$UnsignedApk = Join-Path $BuildDir "unsigned.apk"
$AlignedApk = Join-Path $BuildDir "aligned.apk"
$FinalApk = Join-Path $ProjectDir "r1-bt-reconnect.apk"
Copy-Item $BaseApk $UnsignedApk -Force

python -c @"
import zipfile, sys
with zipfile.ZipFile(r'$UnsignedApk', 'a', compression=zipfile.ZIP_DEFLATED) as zf:
    zf.write(r'$DexDir\classes.dex', 'classes.dex')
"@
if ($LASTEXITCODE -ne 0) { throw "zip merge failed" }

& "$BuildTools\zipalign.exe" -f 4 $UnsignedApk $AlignedApk
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

& "$BuildTools\apksigner.bat" sign `
    --ks $Keystore `
    --ks-pass pass:android `
    --key-pass pass:android `
    --ks-key-alias androiddebugkey `
    --min-sdk-version 22 `
    --v1-signing-enabled true `
    --v2-signing-enabled true `
    --out $FinalApk `
    $AlignedApk
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

Write-Host "SUCCESS: Built $FinalApk ($( (Get-Item $FinalApk).Length ) bytes)"
