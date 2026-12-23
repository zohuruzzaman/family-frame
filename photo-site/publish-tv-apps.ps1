# Publishes the built TV apps so every TV of the family updates itself (TV Keeper checks every 6 h).
#
#   powershell -ExecutionPolicy Bypass -File publish-tv-apps.ps1 -Family rahman
#   powershell -ExecutionPolicy Bypass -File publish-tv-apps.ps1 -All          (every family in families\)
#
# Before: change the app code, raise android:versionCode (and versionName) in that app's AndroidManifest.xml,
# build it with ..\build.ps1. A TV only installs an app whose versionCode is higher than its own, whose SHA-256
# matches, and which is signed with keeper.jks (same key as the installed app).
# Uploads apk/<package>-<versionCode>.apk and meta/update.json to the family's R2 bucket, then deletes older APKs
# there so each app keeps at most its newest 3 versions (-Keep N to change; never the ones update.json names).
param([string]$Family = "", [switch]$All, [string]$Node = "", [int]$Keep = 3)
$ErrorActionPreference = "Continue"
Set-Location $PSScriptRoot
if ($Node) { $env:Path = "$Node;$env:Path" }
$env:WRANGLER_SEND_METRICS = "false"; $env:WRANGLER_HIDE_BANNER = "true"
$kit = Split-Path $PSScriptRoot
$apps = @(
  @{ dir = $kit;                      apk = "$kit\TVKeeper.apk" },
  @{ dir = "$kit\saver-watch";        apk = "$kit\saver-watch\PhotoFrameWatcher.apk" },
  @{ dir = "$kit\refresh-tile";       apk = "$kit\refresh-tile\RefreshLauncher.apk" }
)
$families = if ($All) { Get-ChildItem "$PSScriptRoot\families" -Directory | ForEach-Object Name } else { @($Family) }
if (-not $families -or -not $families[0]) { throw "Pass -Family <name> or -All" }

$list = @()
foreach ($a in $apps) {
  if (-not (Test-Path $a.apk)) { throw "Missing $($a.apk) - build it first" }
  [xml]$mf = Get-Content "$($a.dir)\AndroidManifest.xml" -Raw
  $pkg = $mf.manifest.package
  $ver = [int]$mf.manifest.GetAttribute("versionCode", "http://schemas.android.com/apk/res/android")
  $apkTime = (Get-Item $a.apk).LastWriteTime; $mfTime = (Get-Item "$($a.dir)\AndroidManifest.xml").LastWriteTime
  if ($mfTime -gt $apkTime) { Write-Warning "$pkg : AndroidManifest.xml is newer than the APK - rebuild it?" }
  $sha = (Get-FileHash $a.apk -Algorithm SHA256).Hash.ToLower()
  $list += [pscustomobject]@{ pkg = $pkg; version = $ver; sha256 = $sha; file = "$pkg-$ver.apk"; path = $a.apk }
}
$json = @{ apps = @($list | ForEach-Object { [ordered]@{ pkg = $_.pkg; version = $_.version; sha256 = $_.sha256; file = $_.file } }) } | ConvertTo-Json -Depth 4
$tmp = Join-Path $env:TEMP "update.json"; [IO.File]::WriteAllText($tmp, $json, (New-Object Text.UTF8Encoding $false))

foreach ($f in $families) {
  $cfg = Get-Content "$PSScriptRoot\families\$f\family.json" -Raw | ConvertFrom-Json
  Write-Host "Family $f (bucket $($cfg.bucket)):"
  foreach ($x in $list) {
    $o = & npx.cmd wrangler r2 object put "$($cfg.bucket)/apk/$($x.file)" --file $x.path --content-type application/vnd.android.package-archive --remote 2>&1 | Out-String
    if ($LASTEXITCODE) { Write-Host $o; throw "upload of $($x.file) failed" }
    Write-Host "  $($x.pkg) version $($x.version)"
  }
  $o = & npx.cmd wrangler r2 object put "$($cfg.bucket)/meta/update.json" --file $tmp --content-type application/json --remote 2>&1 | Out-String
  if ($LASTEXITCODE) { Write-Host $o; throw "upload of update.json failed" }
}
Remove-Item $tmp -ErrorAction SilentlyContinue

# --- Clean up: keep at most the newest $Keep versions of each app in each bucket ---
# Wrangler can't list a bucket, so this uses the Cloudflare API with Wrangler's own login (CLOUDFLARE_API_TOKEN if set).
# A failure here only warns: the new versions are already published.
function Remove-OldApks($bucket) {
  try {
    $who = & npx.cmd wrangler whoami 2>&1 | Out-String   # also refreshes Wrangler's login token if it has expired
    $acct = if ($env:CLOUDFLARE_ACCOUNT_ID) { $env:CLOUDFLARE_ACCOUNT_ID } else { [regex]::Match($who, '[0-9a-f]{32}').Value }
    $tok = $env:CLOUDFLARE_API_TOKEN
    if (-not $tok) {
      $cf = @("$env:APPDATA\xdg.config\.wrangler\config\default.toml", "$env:USERPROFILE\.wrangler\config\default.toml") | Where-Object { Test-Path $_ } | Select-Object -First 1
      if ($cf) { $tok = [regex]::Match((Get-Content -Raw $cf), 'oauth_token = "([^"]+)"').Groups[1].Value }
    }
    if (-not $acct -or -not $tok) { throw "no Cloudflare account/login found" }
    $objs = (Invoke-RestMethod -Uri "https://api.cloudflare.com/client/v4/accounts/$acct/r2/buckets/$bucket/objects?prefix=apk/&per_page=1000" -Headers @{ Authorization = "Bearer $tok" }).result
    $inUse = $list | ForEach-Object { "apk/" + $_.file }
    $old = $objs | ForEach-Object { $m = [regex]::Match($_.key, '^apk/(.+)-(\d+)\.apk$'); if ($m.Success) { [pscustomobject]@{ key = $_.key; pkg = $m.Groups[1].Value; v = [int]$m.Groups[2].Value } } } |
      Group-Object pkg | ForEach-Object { $_.Group | Sort-Object v -Descending | Select-Object -Skip $Keep } | Where-Object { $inUse -notcontains $_.key }
    foreach ($o in $old) {
      $r = & npx.cmd wrangler r2 object delete "$bucket/$($o.key)" --remote 2>&1 | Out-String
      if ($LASTEXITCODE) { Write-Warning "  couldn't delete $($o.key)" } else { Write-Host "  removed old $($o.key)" }
    }
  } catch { Write-Warning "  old-APK clean-up skipped: $_" }
}
foreach ($f in $families) { Remove-OldApks (Get-Content "$PSScriptRoot\families\$f\family.json" -Raw | ConvertFrom-Json).bucket }
Write-Host "Published. TVs update within 6 h (or now: adb shell am broadcast -n tv.keeper/.Keeper -a tv.keeper.UPDATE_NOW)."
