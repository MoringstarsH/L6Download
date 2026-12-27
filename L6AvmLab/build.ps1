param([string]$OutputDirectory = (Join-Path $PSScriptRoot '..\..\L6AvmLab\staging-builds'), [switch]$TestsOnly)
$ErrorActionPreference='Stop'
$PSNativeCommandUseErrorActionPreference=$true
$sdk=if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { 'D:\Android\Sdk' }
$b="$sdk\build-tools\34.0.0"
$j="$sdk\platforms\android-34\android.jar"
$out=(New-Item -ItemType Directory -Force $OutputDirectory).FullName
$obj=(New-Item -ItemType Directory -Path (Join-Path $out ([guid]::NewGuid().ToString()))).FullName
Push-Location $PSScriptRoot
try {
    $math=(Get-ChildItem src/tuning,src/core,src/guidance,src/vehicle,tests -Filter *.java -Recurse).FullName
    javac -encoding UTF-8 --release 11 -d "$obj/tests" $math
    java -ea -cp "$obj/tests" cn.l6.avm.MathTest
    java -ea -cp "$obj/tests" cn.l6.avm.SystemTest
    if ($TestsOnly) { return }
    $sources=(Get-ChildItem src -Filter *.java -Recurse).FullName
    $version=([xml](Get-Content AndroidManifest.xml -Raw)).manifest.versionName
    $apk=Join-Path $out "L6-AVM-v$version.apk"
    & "$b\aapt2.exe" link -A assets -I $j --manifest AndroidManifest.xml -o "$obj/base.apk"
    javac -encoding UTF-8 --release 11 -cp $j -d $obj $sources
    jar cf "$obj/src.jar" -C $obj cn
    & "$b\d8.bat" --min-api 30 --lib $j --output $obj "$obj/src.jar"
    jar uf "$obj/base.apk" -C $obj classes.dex
    & "$b\zipalign.exe" -f 4 "$obj/base.apk" "$obj/aligned.apk"
    & "$b\apksigner.bat" sign --ks "$HOME\.android\debug.keystore" --ks-pass pass:android --out $apk "$obj/aligned.apk"
    & "$b\apksigner.bat" verify --verbose $apk
    Write-Output $apk
} finally {
    Pop-Location
    if ((Split-Path $obj -Parent) -eq $out -and (Split-Path $obj -Leaf) -match '^[a-f0-9-]{36}$') {
        Remove-Item -LiteralPath $obj -Recurse -Force
    }
}
