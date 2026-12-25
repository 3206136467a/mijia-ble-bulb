#Requires -Version 7.0
<#
.SYNOPSIS
  零 Gradle 构建脚本：aapt2 -> javac --release 8 -> d8 -> zipalign -> apksigner
.EXAMPLE
  pwsh -File build.ps1
  pwsh -File build.ps1 -VersionName 1.0.1 -VersionCode 2
#>
param(
    [string]$VersionName = '',
    [string]$VersionCode = '',
    [string]$OutDir = '',
    [string]$KeystorePath = '',
    [string]$KeystorePass = '',
    [string]$KeyAlias = '',
    [string]$SdkPath = ''
)

$ErrorActionPreference = 'Stop'

$proj = $PSScriptRoot
$parentDir = Split-Path $proj -Parent

# 1) 读取 build.cfg
$cfg = @{}
$cfgFile = Join-Path $proj 'build.cfg'
if (Test-Path $cfgFile) {
    Get-Content $cfgFile -Encoding UTF8 | ForEach-Object {
        $line = $_.Trim()
        if ($line -and -not $line.StartsWith('#') -and $line.Contains('=')) {
            $kv = $line.Split('=', 2)
            $cfg[$kv[0].Trim()] = $kv[1].Trim()
        }
    }
}

$pkgName   = if ($cfg['package_name']) { $cfg['package_name'] } else { 'com.blebulb.app' }
$appLabel  = if ($cfg['app_label'])    { $cfg['app_label'] }    else { 'ble-bulb' }
$verName   = if ($VersionName)         { $VersionName }         elseif ($cfg['version_name']) { $cfg['version_name'] } else { '1.0.0' }
$verCode   = if ($VersionCode)         { $VersionCode }         elseif ($cfg['version_code']) { $cfg['version_code'] } else { '1' }
$minSdk    = if ($cfg['min_sdk'])      { $cfg['min_sdk'] }      else { '24' }
$targetSdk = if ($cfg['target_sdk'])   { $cfg['target_sdk'] }   else { '35' }

# 2) 读取本地未入库的签名配置（keystore.local.env）
$localEnv = @{}
$localEnvFile = Join-Path $proj 'keystore.local.env'
if (Test-Path $localEnvFile) {
    Get-Content $localEnvFile -Encoding UTF8 | ForEach-Object {
        $line = $_.Trim()
        if ($line -and -not $line.StartsWith('#') -and $line.Contains('=')) {
            $kv = $line.Split('=', 2)
            $localEnv[$kv[0].Trim()] = $kv[1].Trim()
        }
    }
}

# 3) 自动定位 Android SDK / build-tools / android.jar
$sdkCandidates = @(@(
    $SdkPath,
    $env:ANDROID_HOME,
    $env:ANDROID_SDK_ROOT,
    'D:\Android\sdk',
    (Join-Path $env:LOCALAPPDATA 'Android\Sdk')
) | Where-Object { $_ -and (Test-Path $_) })
if ($sdkCandidates.Count -eq 0) {
    throw '未找到 Android SDK，请设置 ANDROID_HOME 或传入 -SdkPath'
}
$sdk = $sdkCandidates[0]

$btRoot = Join-Path $sdk 'build-tools'
$bt = Join-Path $btRoot '35.0.0'
if (-not (Test-Path $bt)) {
    $btItem = Get-ChildItem $btRoot -Directory | Sort-Object Name -Descending | Select-Object -First 1
    if (-not $btItem) { throw "在 $btRoot 下未找到 build-tools" }
    $bt = $btItem.FullName
}

$plat = Join-Path $sdk 'platforms\android-34\android.jar'
if (-not (Test-Path $plat)) {
    $platItem = Get-ChildItem (Join-Path $sdk 'platforms') -Directory | Sort-Object Name -Descending | Select-Object -First 1
    if (-not $platItem) { throw "在 $sdk\platforms 下未找到 android.jar" }
    $plat = Join-Path $platItem.FullName 'android.jar'
}

# 4) 输出目录与签名密钥路径（兼容本地双层工作区与独立克隆仓库）
$parentKs = Join-Path $parentDir 'blebulb.keystore'
if (-not $OutDir) {
    if (Test-Path $parentKs) {
        $OutDir = Join-Path $parentDir 'out'
    } else {
        $OutDir = Join-Path $proj 'out'
    }
}

if (-not $KeystorePath) {
    if ($env:ANDROID_KEYSTORE_PATH) { $KeystorePath = $env:ANDROID_KEYSTORE_PATH }
    elseif ($localEnv['KEYSTORE_PATH']) { $KeystorePath = $localEnv['KEYSTORE_PATH'] }
    elseif (Test-Path $parentKs) { $KeystorePath = $parentKs }
    else { $KeystorePath = Join-Path $proj 'debug.keystore' }
}
if (-not $KeyAlias) {
    if ($env:ANDROID_KEY_ALIAS) { $KeyAlias = $env:ANDROID_KEY_ALIAS }
    elseif ($localEnv['KEY_ALIAS']) { $KeyAlias = $localEnv['KEY_ALIAS'] }
    else { $KeyAlias = 'blebulb' }
}
if (-not $KeystorePass) {
    if ($env:ANDROID_KEYSTORE_PASS) { $KeystorePass = $env:ANDROID_KEYSTORE_PASS }
    elseif ($localEnv['KEYSTORE_PASS']) { $KeystorePass = $localEnv['KEYSTORE_PASS'] }
    else { $KeystorePass = 'android' }
}

$gen    = Join-Path $proj 'build\gen'
$cls    = Join-Path $proj 'build\classes'
$dexDir = Join-Path $proj 'build\dex'
$flatDir = Join-Path $proj 'build\flat'
foreach ($d in @($OutDir, $gen, $cls, $dexDir, $flatDir)) { New-Item -ItemType Directory -Path $d -Force | Out-Null }
Remove-Item (Join-Path $cls '*') -Recurse -Force -ErrorAction SilentlyContinue
Remove-Item (Join-Path $dexDir '*') -Recurse -Force -ErrorAction SilentlyContinue
Remove-Item (Join-Path $flatDir '*') -Recurse -Force -ErrorAction SilentlyContinue

$srcDir   = Join-Path $proj 'src'
$resDir   = Join-Path $proj 'res'
$manifest = Join-Path $proj 'AndroidManifest.xml'

Write-Host "== Building $pkgName v$verName (code=$verCode) =="
Write-Host "SDK=$sdk | build-tools=$(Split-Path $bt -Leaf)"

# 1) aapt2 compile -> link
Write-Host '== aapt2 compile =='
$resSource = Join-Path $proj 'build\res-source'
Remove-Item $resSource -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Path $resSource -Force | Out-Null
Get-ChildItem $resDir -File -Recurse | Where-Object { $_.Extension -ne '.md' } | ForEach-Object {
    $relative = [System.IO.Path]::GetRelativePath($resDir, $_.FullName)
    $target = Join-Path $resSource $relative
    $targetParent = Split-Path $target -Parent
    New-Item -ItemType Directory -Path $targetParent -Force | Out-Null
    Copy-Item $_.FullName $target -Force
}
# aapt2 (Win32, ANSI path API) 打不开含中文/空格的 --dir 路径；先镜像到纯 ASCII 临时路径再编译。
$aaptDir = Join-Path ([System.IO.Path]::GetTempPath()) 'bulb-aapt2-res'
if (Test-Path $aaptDir) { Remove-Item $aaptDir -Recurse -Force }
Copy-Item $resSource $aaptDir -Recurse -Force
& (Join-Path $bt 'aapt2.exe') compile --dir $aaptDir -o (Join-Path $flatDir 'res.zip')
if ($LASTEXITCODE -ne 0) { throw 'aapt2 compile 失败' }

Write-Host '== aapt2 link =='
$unsignedApk = Join-Path $OutDir 'base_unsigned.apk'
& (Join-Path $bt 'aapt2.exe') link -o $unsignedApk `
    -I $plat --manifest $manifest --java $gen --auto-add-overlay `
    --min-sdk-version $minSdk --target-sdk-version $targetSdk `
    --version-code $verCode --version-name $verName `
    (Join-Path $flatDir 'res.zip')
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link 失败' }

# 2) javac --release 8
Write-Host '== javac =='
$javaFiles = Get-ChildItem $srcDir -Recurse -Filter '*.java' | ForEach-Object { $_.FullName }
$rJava = Join-Path $gen 'com\blebulb\app\R.java'
$javaFiles += $rJava
& javac --release 8 -encoding UTF-8 -nowarn -classpath $plat -d $cls @javaFiles
if ($LASTEXITCODE -ne 0) { throw 'javac 失败' }

# 3) d8 -> classes.dex（逐个 .class 传入 @argfile）
# d8 / R8 在 Windows 上用 ANSI 解析路径，含中文的工程路径会变成 '?' 直接抛
# InvalidPathException；这里把 classes 与输出镜像到纯 ASCII 的临时目录再 dex。
Write-Host '== d8 =='
$dexOut = Join-Path $OutDir 'classes.dex'
Remove-Item (Join-Path $OutDir '*.dex') -Force -ErrorAction SilentlyContinue
$d8Root = Join-Path ([System.IO.Path]::GetTempPath()) 'bulb-d8'
if (Test-Path $d8Root) { Remove-Item $d8Root -Recurse -Force }
$d8Cls = Join-Path $d8Root 'classes'
$d8Out = Join-Path $d8Root 'out'
New-Item -ItemType Directory -Path $d8Cls -Force | Out-Null
New-Item -ItemType Directory -Path $d8Out -Force | Out-Null
Copy-Item (Join-Path $cls '*') $d8Cls -Recurse -Force
$classFiles = Get-ChildItem $d8Cls -Recurse -Filter '*.class' | ForEach-Object { $_.FullName }
$argFile = Join-Path $d8Root 'd8_args.txt'
Set-Content $argFile -Value (@('--release', '--min-api', $minSdk, '--lib', $plat, '--output', $d8Out) + $classFiles) -Encoding ASCII
& (Join-Path $bt 'd8.bat') "@$argFile"
if ($LASTEXITCODE -ne 0) { throw 'd8 失败' }
if (-not (Test-Path (Join-Path $d8Out 'classes.dex'))) { throw 'd8 未产出 classes.dex' }
Copy-Item (Join-Path $d8Out 'classes.dex') $dexOut -Force

# 4) 打包 classes.dex 进入 APK
Write-Host '== add classes.dex =='
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open($unsignedApk, 'Update')
$entry = $zip.CreateEntry('classes.dex', [System.IO.Compression.CompressionLevel]::Optimal)
$es = $entry.Open()
$fs = [System.IO.File]::OpenRead($dexOut)
$fs.CopyTo($es)
$fs.Close(); $es.Close(); $zip.Dispose()

# 5) zipalign
Write-Host '== zipalign =='
$aligned = Join-Path $OutDir 'base_aligned.apk'
& (Join-Path $bt 'zipalign.exe') -p -f 4 $unsignedApk $aligned
if ($LASTEXITCODE -ne 0) { throw 'zipalign 失败' }

# 6) 签名（若不存在 keystore 则自动生成本地开发密钥）
Write-Host '== keytool / apksigner =='
if (-not (Test-Path $KeystorePath)) {
    & keytool -genkeypair -v -keystore $KeystorePath -alias $KeyAlias -keyalg RSA -keysize 2048 `
        -validity 10000 -storepass $KeystorePass -keypass $KeystorePass `
        -dname 'CN=BLE Bulb, OU=Dev, O=BLE, L=Local, ST=Local, C=CN' 2>&1 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'keytool 生成密钥失败' }
}
$finalApk = Join-Path $OutDir "$appLabel-$verName.apk"
& (Join-Path $bt 'apksigner.bat') sign --ks $KeystorePath --ks-pass "pass:$KeystorePass" --ks-key-alias $KeyAlias `
    --key-pass "pass:$KeystorePass" --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true `
    --out $finalApk $aligned
if ($LASTEXITCODE -ne 0) { throw 'apksigner 失败' }

# 7) 校验并输出 SHA-256
Write-Host '== verify =='
& (Join-Path $bt 'apksigner.bat') verify --print-certs $finalApk | Select-Object -First 6
$hash = (Get-FileHash $finalApk -Algorithm SHA256).Hash.ToLowerInvariant()
Write-Host "OK: $finalApk"
Write-Host "SHA-256: $hash"
Get-Item $finalApk | Select-Object FullName, Length, LastWriteTime | Format-List
