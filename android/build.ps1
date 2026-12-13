# Build the QuietNext APK without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
# The app itself is the wasm32 build of quiet_md served from assets, so one
# universal APK runs on every ABI.
$ErrorActionPreference = 'Continue'
$ProgressPreference = 'SilentlyContinue'

$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$app  = $here
$tools = Join-Path (Split-Path -Parent $here) 'tools'
$jdk   = Join-Path $tools 'jdk\jdk-21.0.13.1+2'
$sdk   = Join-Path $tools 'sdk'
$bt    = Join-Path $sdk 'build-tools\35.0.0'
$jar   = Join-Path $sdk 'platforms\android-35\android.jar'
$build = Join-Path $app 'build'

$env:JAVA_HOME = $jdk
$env:Path = "$jdk\bin;$env:Path"

$aapt2     = Join-Path $bt 'aapt2.exe'
$zipalign  = Join-Path $bt 'zipalign.exe'
$apksigner = Join-Path $bt 'apksigner.bat'
$d8        = Join-Path $bt 'd8.bat'
$keytool   = Join-Path $jdk 'bin\keytool.exe'
$javac     = Join-Path $jdk 'bin\javac.exe'

$versionCode = '73'
$versionName = '0.3.22'

if (Test-Path $build) { Remove-Item $build -Recurse -Force }
New-Item -ItemType Directory -Force -Path $build, "$build\gen", "$build\classes", "$build\dex" | Out-Null

Write-Host '== aapt2 compile =='
& $aapt2 compile --dir (Join-Path $app 'res') -o "$build\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed ($LASTEXITCODE)" }

Write-Host '== aapt2 link =='
# Assets are added below with forward-slash entry names: aapt2 on Windows
# stores nested asset paths with backslashes, which AssetManager cannot open.
& $aapt2 link -o "$build\unsigned.apk" -I $jar --manifest (Join-Path $app 'AndroidManifest.xml') `
    -R "$build\res.zip" --java "$build\gen" `
    --min-sdk-version 26 --target-sdk-version 35 --version-code $versionCode --version-name $versionName `
    --auto-add-overlay
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed ($LASTEXITCODE)" }

Write-Host '== javac =='
$sources = @()
$sources += Get-ChildItem -Recurse (Join-Path $app 'java') -Filter *.java | ForEach-Object { $_.FullName }
$sources += Get-ChildItem -Recurse "$build\gen" -Filter *.java | ForEach-Object { $_.FullName }
& $javac -source 8 -target 8 -nowarn -classpath $jar -d "$build\classes" $sources 2>&1 | Out-Null
if ($LASTEXITCODE -ne 0) { throw "javac failed ($LASTEXITCODE)" }

Write-Host '== d8 =='
$classes = Get-ChildItem -Recurse "$build\classes" -Filter *.class | ForEach-Object { $_.FullName }
& $d8 --lib $jar --min-api 26 --output "$build\dex" $classes
if ($LASTEXITCODE -ne 0) { throw "d8 failed ($LASTEXITCODE)" }

Write-Host '== add classes.dex and assets =='
Add-Type -AssemblyName System.IO.Compression.FileSystem
$assetsRoot = (Join-Path $app 'assets')
$zip = [System.IO.Compression.ZipFile]::Open("$build\unsigned.apk", 'Update')
try {
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$build\dex\classes.dex", 'classes.dex', 'Optimal') | Out-Null
    Get-ChildItem -Recurse -File $assetsRoot | ForEach-Object {
        $rel = $_.FullName.Substring($assetsRoot.Length + 1).Replace('\', '/')
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $_.FullName, "assets/$rel", 'Optimal') | Out-Null
    }
} finally { $zip.Dispose() }

Write-Host '== zipalign =='
& $zipalign -f 4 "$build\unsigned.apk" "$build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed ($LASTEXITCODE)" }

$ks = Join-Path $app 'release.keystore'
if (-not (Test-Path $ks)) {
    Write-Host '== keytool: generate signing key =='
    & $keytool -genkeypair -keystore $ks -alias quietnext -keyalg RSA -keysize 2048 -validity 10000 `
        -storepass quietnext -keypass quietnext -dname "CN=QuietNext, O=QuietNext, C=CN" 2>&1 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "keytool failed ($LASTEXITCODE)" }
}

Write-Host '== apksigner =='
$final = Join-Path $build "QuietNext-$versionName.apk"
& $apksigner sign --ks $ks --ks-key-alias quietnext --ks-pass pass:quietnext --key-pass pass:quietnext --out $final "$build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed ($LASTEXITCODE)" }

& $apksigner verify --print-certs $final | Out-Host
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed ($LASTEXITCODE)" }

$dist = Join-Path (Split-Path -Parent $here) 'dist'
New-Item -ItemType Directory -Force -Path $dist | Out-Null
Copy-Item $final $dist -Force
Write-Host "APK: $final"
Write-Host ("Size MB: " + [math]::Round((Get-Item $final).Length / 1MB, 1))
