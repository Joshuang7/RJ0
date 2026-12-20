# Build minimal WebView APK (no Gradle). Works around non-ASCII paths by staging in C:\Temp.
$ErrorActionPreference = "Stop"
$src = $PSScriptRoot
$work = "C:\Temp\thsapk"
$sdk = "G:\Android\Sdk"
$bt  = Join-Path $sdk "build-tools\34.0.0"
$plat = Join-Path $sdk "platforms\android-34\android.jar"
# d8 用新版（34 的 R8 对 javac21 的 nest 属性会 NPE）
$d8bt = Join-Path $sdk "build-tools\35.0.0"
if (-not (Test-Path (Join-Path $d8bt "d8.bat"))) { $d8bt = $bt }

Write-Host "stage -> $work"
if (Test-Path $work) { Remove-Item $work -Recurse -Force }
New-Item -ItemType Directory -Force $work | Out-Null
Copy-Item (Join-Path $src "AndroidManifest.xml") $work
Copy-Item (Join-Path $src "res") $work -Recurse
Copy-Item (Join-Path $src "src") $work -Recurse
if (Test-Path (Join-Path $src "assets")) { Copy-Item (Join-Path $src "assets") $work -Recurse }

$out = Join-Path $work "build"
New-Item -ItemType Directory -Force $out | Out-Null

function Run($exe, $argsList) {
  Write-Host "> $exe $($argsList -join ' ')"
  $p = Start-Process -FilePath $exe -ArgumentList $argsList -NoNewWindow -Wait -PassThru
  if ($p.ExitCode -ne 0) { throw "$exe failed ($($p.ExitCode))" }
}

Write-Host "[1/6] aapt2 compile"
Run (Join-Path $bt "aapt2.exe") @("compile", "--dir", (Join-Path $work "res"), "-o", (Join-Path $out "res.zip"))

Write-Host "[2/6] aapt2 link"
Run (Join-Path $bt "aapt2.exe") @("link", "-o", (Join-Path $out "base.apk"), "-I", $plat,
  "--manifest", (Join-Path $work "AndroidManifest.xml"), "-A", (Join-Path $work "assets"), (Join-Path $out "res.zip"))

Write-Host "[3/6] javac"
New-Item -ItemType Directory -Force (Join-Path $out "classes") | Out-Null
$srcs = Get-ChildItem (Join-Path $work "src") -Recurse -Filter *.java | ForEach-Object { $_.FullName }
Write-Host "  ($($srcs.Count) 个 java 文件)"
Run "javac" (@("-source", "17", "-target", "17", "-encoding", "UTF-8", "-classpath", $plat,
  "-d", (Join-Path $out "classes")) + $srcs)
Write-Host "[4/6] jar + d8"
$jar = Join-Path $out "classes.jar"
if (Test-Path $jar) { Remove-Item $jar -Force }
Push-Location (Join-Path $out "classes")
try { Run "jar" @("--create", "--file", $jar, ".") } finally { Pop-Location }
Run (Join-Path $d8bt "d8.bat") @("--lib", $plat, "--min-api", "24", "--output", $out, $jar)

Write-Host "[5/6] zip classes.dex + zipalign"
Add-Type -AssemblyName System.IO.Compression.FileSystem
$apk = Join-Path $out "base.apk"
$zip = [System.IO.Compression.ZipFile]::Open($apk, 'Update')
$dex = Join-Path $out "classes.dex"
[System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $dex, "classes.dex") | Out-Null
$zip.Dispose()

Run (Join-Path $bt "zipalign.exe") @("-f", "4", $apk, (Join-Path $out "aligned.apk"))

Write-Host "[6/6] sign"
$ks = Join-Path $src "debug.keystore"
if (-not (Test-Path $ks)) {
  Run "keytool" @("-genkeypair", "-keystore", $ks, "-storepass", "android", "-keypass", "android",
    "-alias", "androiddebugkey", "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000",
    "-dname", '"CN=Android Debug,O=Android,C=US"')
}
$final = Join-Path $src "ths-reader.apk"
Run (Join-Path $bt "apksigner.bat") @("sign", "--ks", $ks, "--ks-pass", "pass:android",
  "--key-pass", "pass:android", "--out", $final, (Join-Path $out "aligned.apk"))

# 供 OTA 用：把 apk 放进 web/download，写版本信息
$dl = Join-Path (Split-Path -Parent $src) "web\download"
New-Item -ItemType Directory -Force $dl | Out-Null
Copy-Item $final (Join-Path $dl "RJ0.apk") -Force
$mf = Get-Content (Join-Path $src "AndroidManifest.xml") -Raw
$vc = [regex]::Match($mf, 'versionCode="(\d+)"').Groups[1].Value
$vn = [regex]::Match($mf, 'versionName="([^"]+)"').Groups[1].Value
$json = @{ versionCode = [int]$vc; versionName = $vn; url = "/app/download/RJ0.apk"; notes = "" } | ConvertTo-Json
Set-Content (Join-Path (Split-Path -Parent $src) "data\app_version.json") $json -Encoding UTF8

Write-Host ""
Write-Host "OK -> $final" -ForegroundColor Green
Get-Item $final | Select-Object FullName, @{n='KB';e={[math]::Round($_.Length/1KB,1)}}
