$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

$javaHome = 'C:\Program Files\Android\Android Studio\jbr'
$sdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk'
if (-not (Test-Path (Join-Path $javaHome 'bin\java.exe'))) {
    throw "Android Studio JDK was not found at $javaHome"
}
if (-not (Test-Path $sdk)) {
    throw "Android SDK was not found at $sdk"
}

$env:JAVA_HOME = $javaHome
$env:ANDROID_HOME = $sdk
$env:ANDROID_SDK_ROOT = $sdk

$platform = Join-Path $sdk 'platforms\android-37'
$previewPlatform = Join-Path $sdk 'platforms\android-37.0'
if (-not (Test-Path $platform) -and (Test-Path $previewPlatform)) {
    cmd /c mklink /J "$platform" "$previewPlatform" | Out-Null
}

$sdkPath = (($sdk -replace '\\', '/') -replace ':', '\:')
Set-Content -Path (Join-Path $PSScriptRoot 'local.properties') -Value "sdk.dir=$sdkPath" -Encoding ascii

$keyRoot = Join-Path $env:USERPROFILE '.localwifibrowser'
New-Item -ItemType Directory -Force -Path $keyRoot | Out-Null
$store = Join-Path $keyRoot 'release.keystore'
$signing = Join-Path $keyRoot 'signing.properties'
$alias = 'localwifibrowser'
if (-not (Test-Path $store)) {
    $bytes = New-Object byte[] 24
    [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
    $password = [Convert]::ToBase64String($bytes).TrimEnd('=')
    & (Join-Path $javaHome 'bin\keytool.exe') -genkeypair -v -keystore $store -alias $alias -keyalg RSA -keysize 2048 -validity 10000 -storepass $password -keypass $password -dname 'CN=Local Wi-Fi Browser, O=Local Wi-Fi Browser, C=US'
    if ($LASTEXITCODE -ne 0) { throw 'keytool failed' }
    @"
storePassword=$password
keyPassword=$password
keyAlias=$alias
storeFile=$($store -replace '\\', '/')
"@ | Set-Content -Path $signing -Encoding ascii
}
if (-not (Test-Path $signing)) {
    throw "The release key exists at $store but $signing is missing. Refusing to create a replacement signing identity."
}
Copy-Item $signing (Join-Path $PSScriptRoot 'keystore.properties') -Force

& .\gradlew.bat --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleRelease
if ($LASTEXITCODE -ne 0) { throw 'Gradle build failed' }

$apk = Get-ChildItem -Path 'app\build\outputs\apk\release' -Filter '*.apk' | Select-Object -First 1
if (-not $apk) { throw 'Release APK was not produced' }
New-Item -ItemType Directory -Force -Path 'dist' | Out-Null
Copy-Item $apk.FullName 'dist\LocalWiFiBrowser.apk' -Force
$apksigner = Join-Path $sdk 'build-tools\36.0.0\apksigner.bat'
& $apksigner verify --verbose --print-certs 'dist\LocalWiFiBrowser.apk'
if ($LASTEXITCODE -ne 0) { throw 'apksigner verification failed' }
Write-Host "Verified dist\LocalWiFiBrowser.apk"
Write-Host "Release signing identity retained at $store"
