# Builds TapeDeck without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
# Usage:  .\build.ps1                    Android 4.1 build (minSdk 16)   -> TapeDeck.apk
#         .\build.ps1 -Modern            Android 10+ build (minSdk 29, targetSdk 35) -> TapeDeck-modern.apk
#         add -Install [-Device <serial>] to adb install the result
param([switch]$Install, [switch]$Modern, [string]$Device)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$sdk = "$env:LOCALAPPDATA\Android\Sdk"
$bt = (Get-ChildItem "$sdk\build-tools" | Sort-Object Name -Descending | Select-Object -First 1).FullName
$androidJar = (Get-ChildItem "$sdk\platforms" | Sort-Object Name -Descending | Select-Object -First 1).FullName + "\android.jar"
$jdk = Split-Path (Split-Path (Get-Command javac).Source)
if (-not (Test-Path "$jdk\bin\keytool.exe")) { $jdk = "C:\Program Files\Java\jdk-26" }
if ($Modern) {
    $minSdk = 29; $targetSdk = 35; $manifest = "$root\AndroidManifest-modern.xml"
    $compatDir = "$root\src-modern"; $apkName = "TapeDeck-modern.apk"; $out = "$root\build-modern"
} else {
    $minSdk = 16; $targetSdk = 16; $manifest = "$root\AndroidManifest.xml"
    $compatDir = "$root\src-legacy"; $apkName = "TapeDeck.apk"; $out = "$root\build"
}

Remove-Item -Recurse -Force $out -ErrorAction SilentlyContinue
New-Item -ItemType Directory "$out\res", "$out\gen", "$out\classes", "$out\dex" | Out-Null

Write-Host "[1/6] resources"
& "$bt\aapt2.exe" compile --dir "$root\res" -o "$out\res\res.zip"
if ($LASTEXITCODE) { throw "aapt2 compile failed" }
& "$bt\aapt2.exe" link -o "$out\base.apk" -I $androidJar --manifest $manifest `
    -A "$root\assets" --java "$out\gen" --min-sdk-version $minSdk --target-sdk-version $targetSdk "$out\res\res.zip"
if ($LASTEXITCODE) { throw "aapt2 link failed" }

Write-Host "[2/6] javac"
$srcs = @(Get-ChildItem "$root\src", $compatDir, "$out\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
& javac --release 8 -encoding UTF-8 -Xlint:-options -nowarn -classpath $androidJar -d "$out\classes" @srcs
if ($LASTEXITCODE) { throw "javac failed" }

Write-Host "[3/6] API level check (minSdk $minSdk)"
$apiXml = "$sdk\platforms\$((Get-ChildItem "$sdk\platforms" | Sort-Object Name -Descending | Select-Object -First 1).Name)\data\api-versions.xml"
# the modern Compat class guards its newer calls with SDK_INT checks itself
if ($Modern) { & py -3 "$root\tools\apicheck.py" "$out\classes" $apiXml $minSdk "jp/tapedeck/Compat" }
else { & py -3 "$root\tools\apicheck.py" "$out\classes" $apiXml $minSdk }
if ($LASTEXITCODE) { throw "API check failed" }

Write-Host "[4/6] d8"
# d8.bat goes through cmd.exe, whose command line is too short for a list of class files: pass one jar
& "$jdk\bin\jar.exe" cf "$out\classes.jar" -C "$out\classes" .
& "$bt\d8.bat" --release --min-api $minSdk --lib $androidJar --output "$out\dex" "$out\classes.jar"
if ($LASTEXITCODE) { throw "d8 failed" }

Write-Host "[5/6] package"
Copy-Item "$out\base.apk" "$out\unaligned.apk"
Push-Location "$out\dex"
& "$jdk\bin\jar.exe" uf "$out\unaligned.apk" classes.dex
Pop-Location
& "$bt\zipalign.exe" -f -p 4 "$out\unaligned.apk" "$out\aligned.apk"
if ($LASTEXITCODE) { throw "zipalign failed" }

Write-Host "[6/6] sign"
$ks = "$root\debug.keystore"
if (-not (Test-Path $ks)) {
    & "$jdk\bin\keytool.exe" -genkeypair -keystore $ks -storepass android -keypass android -alias tapedeck `
        -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=TapeDeck Debug"
}
& "$bt\apksigner.bat" sign --ks $ks --ks-pass pass:android --key-pass pass:android --min-sdk-version $minSdk `
    --out "$root\$apkName" "$out\aligned.apk"
if ($LASTEXITCODE) { throw "apksigner failed" }
Write-Host ("OK  " + (Get-Item "$root\$apkName").Length + " bytes  -> $apkName")

if ($Install) {
    $adb = (Get-Command adb -ErrorAction SilentlyContinue).Source
    if (-not $adb) { $adb = "D:\Program Files\Scrcpy\adb.exe" }
    $dev = @(); if ($Device) { $dev = @("-s", $Device) }
    & $adb @dev install -r "$root\$apkName"
}
