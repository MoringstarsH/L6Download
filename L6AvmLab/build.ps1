$ErrorActionPreference='Stop'
$PSNativeCommandUseErrorActionPreference=$true
Set-Location $PSScriptRoot
$sdk=if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { 'D:\Android\Sdk' }
$b="$sdk\build-tools\34.0.0"
$j="$sdk\platforms\android-34\android.jar"
New-Item -ItemType Directory -Force obj | Out-Null
& "$b\aapt2.exe" link -A assets -I $j --manifest AndroidManifest.xml -o obj/base.apk
javac -encoding UTF-8 --release 11 -cp $j -d obj Main.java Modes.java Surround.java
jar cf obj/src.jar -C obj cn
& "$b\d8.bat" --min-api 30 --lib $j --output obj obj/src.jar
jar uf obj/base.apk -C obj classes.dex
& "$b\zipalign.exe" -f 4 obj/base.apk obj/aligned.apk
& "$b\apksigner.bat" sign --ks "$HOME\.android\debug.keystore" --ks-pass pass:android --out L6-AVM-Lab-v0.4.3.apk obj/aligned.apk
& "$b\apksigner.bat" verify --verbose L6-AVM-Lab-v0.4.3.apk
