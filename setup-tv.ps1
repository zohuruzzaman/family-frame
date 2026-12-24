# Sets up the photo screensaver on an Android TV over adb. CVTE TVs (tested: Vertex 43DV2075-TG, Android 9): the frame
# replaces the firmware's ad slideshow. Other TVs (e.g. Mi TV): the frame becomes Android's own screensaver.
#
#   powershell -ExecutionPolicy Bypass -File setup-tv.ps1 -Tv 192.168.0.50 -Family rahman -WeatherName Dhaka -WeatherLat 23.81 -WeatherLon 90.41
#
# Before: on the TV, turn on Developer options -> USB/network debugging (Settings > About > press Build 7 times), note
# its IP (Settings > Network), and approve the "Allow debugging?" prompt on the TV when this script connects.
# The family's site must exist first (photo-site\publish.ps1 -Family <name> ...).
# What it does: installs TV Keeper + Photo Frame + Refresh tile, sets the 2-minute screensaver, turns on the watcher,
# points the frame at the family's Google album + photo site + weather town, and runs a first sync.
# Ad blocking (skip with -NoAdBlock): Android's Private DNS is set to AdGuard's free ad-blocking DNS ($AdBlockDns),
# which stops app ads fetched from ad servers (e.g. Toffee's video ads) for the whole TV. No app; undo with
# adb shell settings put global private_dns_mode off. It can't remove ads that are part of the video stream itself.
# Not done here (see TV-SAFETY.md): debloat, FLauncher, Key Mapper, SmartTube - do those by hand, carefully.
param([Parameter(Mandatory = $true)][string]$Tv, [Parameter(Mandatory = $true)][string]$Family,
      [string]$WeatherName = "", [string]$WeatherLat = "", [string]$WeatherLon = "",
      [int]$IdleSeconds = 120, [string]$Adb = "",
      [switch]$NoAdBlock, [string]$AdBlockDns = "dns.adguard-dns.com")
$ErrorActionPreference = "Continue"
$root = $PSScriptRoot
if (-not $Adb) { $Adb = @((Get-Command adb -ErrorAction SilentlyContinue).Source, "$root\tools\platform-tools\adb.exe",
  "$env:USERPROFILE\Downloads\platform-tools-latest-windows\platform-tools\adb.exe") | Where-Object { $_ -and (Test-Path $_) } | Select-Object -First 1 }
if (-not $Adb) { throw "adb not found. Download Android platform-tools and pass -Adb <path to adb.exe>." }
if ($Tv -notmatch ':') { $Tv = "${Tv}:5555" }

$famDir = Join-Path $root "photo-site\families\$Family"
$cfg = Get-Content (Join-Path $famDir "family.json") -Raw | ConvertFrom-Json
$keys = Get-Content (Join-Path $famDir "keys.local.json") -Raw | ConvertFrom-Json
if (-not $keys.url -or -not $keys.tv) { throw "Family '$Family' has no published site yet - run photo-site\publish.ps1 -Family $Family first." }

function Invoke-TvShell([string]$cmd) { & $Adb -s $Tv shell $cmd }
Write-Host "Connecting to $Tv ... (approve 'Allow debugging?' on the TV if asked)"
& $Adb connect $Tv | Write-Host
Start-Sleep 2
if ((& $Adb -s $Tv get-state 2>$null) -ne "device") { throw "TV not reachable/authorised at $Tv" }
$cvte = [bool]((Invoke-TvShell "pm list packages com.cvte.tv.pictorial") -match 'pictorial')
Write-Host $(if ($cvte) { "CVTE TV: the frame will replace the firmware's slideshow." } else { "Not a CVTE TV: the frame will be Android's screensaver." })

Write-Host "Installing apps..."
foreach ($apk in "$root\TVKeeper.apk", "$root\saver-watch\PhotoFrameWatcher.apk", "$root\refresh-tile\RefreshLauncher.apk") {
  if (-not (Test-Path $apk)) { throw "Missing $apk - build it with build.ps1 (see REUSE-GUIDE.md)" }
  & $Adb -s $Tv install -r $apk | Write-Host
}

if ($cvte) {
  Write-Host "Screensaver: $IdleSeconds s idle; keeping the firmware's screensaver service allowed to run..."
  Invoke-TvShell "settings put system screen_saver_time $IdleSeconds"
  Invoke-TvShell "cmd appops set com.cvte.tv.pictorial RUN_ANY_IN_BACKGROUND allow; cmd appops set com.cvte.tv.pictorial RUN_IN_BACKGROUND allow"
} else {
  # Android TV: the screensaver starts after screen_off_timeout; the TV's own sleep timer (sleep_timeout) is left alone.
  Write-Host "Screensaver: Photo Frame after $IdleSeconds s idle (Settings > Device Preferences > Screen saver)..."
  Invoke-TvShell "settings put secure screensaver_components tv.keeper.saver/tv.keeper.saver.Dream; settings put secure screensaver_enabled 1; settings put secure screensaver_activate_on_sleep 0; settings put system screen_off_timeout $($IdleSeconds * 1000)"
  Write-Host "  now: $((Invoke-TvShell 'settings get secure screensaver_components' | Out-String).Trim())"
}

Write-Host "Turning on the photo frame watcher (accessibility service)..."
$watch = "tv.keeper.saver/tv.keeper.saver.Watch"
$cur = (Invoke-TvShell "settings get secure enabled_accessibility_services" | Out-String).Trim()
if ($cur -eq "null" -or -not $cur) { $cur = "" }
if ($cur -notmatch [regex]::Escape($watch)) { $new = (@($cur, $watch) | Where-Object { $_ }) -join ':'; Invoke-TvShell "settings put secure enabled_accessibility_services '$new'" }
Invoke-TvShell "settings put secure accessibility_enabled 1"

Write-Host "Pointing the frame at $($cfg.title)..."
if ($cfg.googleAlbum) { Invoke-TvShell "am broadcast -n tv.keeper.saver/.SyncReceiver -a tv.keeper.saver.ALBUM --es url '$($cfg.googleAlbum)'" | Out-Null }
Invoke-TvShell "am broadcast -n tv.keeper.saver/.SyncReceiver -a tv.keeper.saver.SITE --es url '$($keys.url)/tv/list?k=$($keys.tv)'" | Out-Null
if ($WeatherLat -and $WeatherLon) {
  $nm = if ($WeatherName) { $WeatherName } else { "Weather" }
  Invoke-TvShell "am broadcast -n tv.keeper.saver/.SyncReceiver -a tv.keeper.saver.WEATHER --es lat $WeatherLat --es lon $WeatherLon --es name '$nm'" | Out-Null
} else { Write-Warning "No -WeatherLat/-WeatherLon given: weather keeps the app's default town. Rerun with them to change it." }

function Get-TvIp([string]$h) { [regex]::Match(((Invoke-TvShell "ping -c 1 -W 3 $h 2>&1 | head -1") -join ''), '\(([\d.]+)\)').Groups[1].Value }
if (-not $NoAdBlock) {
  Write-Host "Ad blocking: Private DNS -> $AdBlockDns ..."
  $oldMode = (Invoke-TvShell "settings get global private_dns_mode" | Out-String).Trim()
  $oldHost = (Invoke-TvShell "settings get global private_dns_specifier" | Out-String).Trim()
  Invoke-TvShell "settings put global private_dns_specifier $AdBlockDns; settings put global private_dns_mode hostname"
  Start-Sleep 8
  $ad = Get-TvIp "pubads.g.doubleclick.net"; $ok = Get-TvIp "www.google.com"
  if (-not $ok) {
    Write-Warning "  The TV can't look up addresses through $AdBlockDns (network blocks DNS-over-TLS?): ad blocking undone."
    if ($oldMode -and $oldMode -ne "null") { Invoke-TvShell "settings put global private_dns_mode $oldMode" } else { Invoke-TvShell "settings put global private_dns_mode off" }
    if ($oldHost -and $oldHost -ne "null") { Invoke-TvShell "settings put global private_dns_specifier $oldHost" }
  } elseif ($ad -in "0.0.0.0", "127.0.0.1", "") { Write-Host "  works: ad servers blocked, normal sites open." }
  else { Write-Warning "  set, but an ad server still resolved ($ad). If a VPN (Tailscale) is on, check again when it is off." }
  if ((Invoke-TvShell "pm list packages com.tailscale.ipn") -match 'tailscale') {
    Write-Host "  Tailscale is installed: while it is on, it replaces the TV's DNS and the ads come back. To keep them blocked,"
    Write-Host "  in the Tailscale app on the TV: account button (top right) > DNS settings > switch OFF 'Use Tailscale DNS'."
    Write-Host "  Only if Jellyfin etc. reach the server by its 100.x IP, not by a MagicDNS name (test Jellyfin after)."
  }
}

Invoke-TvShell "am start -n 'tv.keeper/.Keeper`$Arm'" | Out-Null
Start-Sleep 2
# Self-updates: TV Keeper checks this family's site every 6 h for newer app versions (publish-tv-apps.ps1)
Invoke-TvShell "am broadcast -n tv.keeper/.Keeper -a tv.keeper.UPDATES --es url '$($keys.url)/tv/update?k=$($keys.tv)'" | Out-Null
Start-Sleep 2
Write-Host "First sync (can take a few minutes for a big album)..."
& $Adb -s $Tv logcat -c
Invoke-TvShell "am broadcast -n tv.keeper.saver/.SyncReceiver -a tv.keeper.saver.SYNC" | Out-Null
for ($i = 0; $i -lt 60; $i++) {
  Start-Sleep 5
  $done = & $Adb -s $Tv logcat -d -s TvKeeper | Select-String 'album sync done'
  if ($done) { Write-Host $done[-1].Line; break }
}
Write-Host ""
Write-Host "Done. On the TV: press Home, open 'Refresh Launcher' once so the new tiles appear (Photo Frame, Clear Apps)."
Write-Host "Test: leave the TV idle for $IdleSeconds s - the family photos should appear. Any remote key closes them."
if (-not $cvte) { Write-Host "(Mi TV etc.: or Settings > Device Preferences > Screen saver > Start now.)" }
Write-Host "Accessibility now: $((Invoke-TvShell 'settings get secure enabled_accessibility_services' | Out-String).Trim())"
