# Builds an APK from a project folder (AndroidManifest.xml, src\, res\). Works on any Windows PC.
#   build.ps1                                   -> builds this folder (TV Keeper)        -> TVKeeper.apk
#   build.ps1 -Project saver-watch -Out PhotoFrameWatcher.apk
#   build.ps1 -Project refresh-tile -Out RefreshLauncher.apk
# Needs:
#   - a JDK 17+ (any; e.g. Microsoft OpenJDK / Adoptium). Found via -Jdk, JAVA_HOME, PATH, or tools\jdk*.
#   - Android SDK build-tools 34.0.0 + platform android-28. Found via -Sdk, ANDROID_HOME, or tools\android-sdk.
#     (Install with the SDK command-line tools: sdkmanager "build-tools;34.0.0" "platforms;android-28")
#   - keeper.jks next to this script, and its password in keeper.pass.txt next to it (or env KEEPER_PASS).
#     KEEP BOTH: updates to apps already on a TV must be signed with this same key. New key (once, for a new kit):
#     keytool -genkeypair -keystore keeper.jks -alias keeper -keyalg RSA -keysize 2048 -validity 36500 -dname "CN=Family Frame"
param([string]$Project = $PSScriptRoot, [string]$Out = "TVKeeper.apk", [string]$Jdk = "", [string]$Sdk = "")
$ErrorActionPreference = "Continue"
$root = $PSScriptRoot
if (-not [IO.Path]::IsPathRooted($Project)) { $Project = Join-Path $root $Project }

function Find-First($candidates) { foreach ($c in $candidates) { if ($c -and (Test-Path $c)) { return (Resolve-Path $c).Path } }; $null }

# --- JDK ---
$javacOnPath = (Get-Command javac -ErrorAction SilentlyContinue).Source
$jh = @($Jdk, $env:JAVA_HOME,
  (Get-ChildItem "$root\tools" -Directory -Filter "jdk*" -ErrorAction SilentlyContinue | Select-Object -First 1).FullName,
  $(if ($javacOnPath) { Split-Path (Split-Path $javacOnPath) })) |
  Where-Object { $_ -and (Test-Path "$_\bin\javac.exe") } | Select-Object -First 1
if (-not $jh -or -not (Test-Path "$jh\bin\javac.exe")) { throw "No JDK found. Install one (e.g. Microsoft OpenJDK 17) or pass -Jdk <folder>." }

# --- Android SDK ---
$sdkDir = Find-First @($Sdk, $env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, "$root\tools\android-sdk", "$env:USERPROFILE\tvsdk", "$env:LOCALAPPDATA\Android\Sdk")
if (-not $sdkDir) { throw "No Android SDK found. Pass -Sdk <folder> or set ANDROID_HOME (needs build-tools 34.0.0 and platforms android-28)." }
$bt = "$sdkDir\build-tools\34.0.0"; $aj = "$sdkDir\platforms\android-28\android.jar"
if (-not (Test-Path "$bt\aapt2.exe") -or -not (Test-Path $aj)) { throw "SDK at $sdkDir is missing build-tools 34.0.0 or platforms android-28." }

$env:JAVA_HOME = $jh; $env:Path = "$jh\bin;$env:Path"
$ks = "$root\keeper.jks"
if (-not (Test-Path $ks)) { throw "keeper.jks not found next to build.ps1 (the signing key)." }
$pass = if ($env:KEEPER_PASS) { $env:KEEPER_PASS } elseif (Test-Path "$root\keeper.pass.txt") { (Get-Content "$root\keeper.pass.txt" -Raw).Trim() } else { "" }
if (-not $pass) { throw "Put the signing key's password in keeper.pass.txt next to build.ps1 (or set KEEPER_PASS)." }
$p = $Project; Set-Location $p

Remove-Item -Recurse -Force "$p\build" -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force "$p\build\classes", "$p\build\dex", "$p\build\res" | Out-Null

& "$bt\aapt2.exe" compile --dir res -o build\res\res.zip
& "$bt\aapt2.exe" link -o build\unsigned.apk --manifest AndroidManifest.xml -I $aj build\res\res.zip
if ($LASTEXITCODE) { throw "aapt2 link failed" }

$srcs = Get-ChildItem src -Recurse -Filter *.java | ForEach-Object FullName
& "$jh\bin\javac.exe" -nowarn -encoding UTF-8 -source 8 -target 8 -bootclasspath $aj -classpath $aj -d build\classes $srcs
if ($LASTEXITCODE) { throw "javac failed" }
$classes = (Get-ChildItem build\classes -Recurse -Filter *.class | ForEach-Object { "`"$($_.FullName)`"" }) -join ' '
cmd /c "`"$bt\d8.bat`" --release --min-api 26 --lib `"$aj`" --output build\dex $classes"

Push-Location build\dex; & "$jh\bin\jar.exe" uf ..\unsigned.apk classes.dex; Pop-Location
& "$bt\zipalign.exe" -f 4 build\unsigned.apk build\aligned.apk
$env:KEEPER_PASS = $pass
cmd /c "`"$bt\apksigner.bat`" sign --ks `"$ks`" --ks-pass env:KEEPER_PASS --out `"$p\$Out`" build\aligned.apk"
cmd /c "`"$bt\apksigner.bat`" verify `"$p\$Out`""
if ($LASTEXITCODE) { throw "signing failed" }
"Built {0} ({1:N1} KB)" -f "$p\$Out", ((Get-Item "$p\$Out").Length / 1KB)
