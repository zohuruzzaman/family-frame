# Family Frame kit — reuse & modify guide

Photo screensaver for CVTE-based Android TVs (Vertex etc., Android 9) + a private upload site per family.
Safety rules for these TVs: `TV-SAFETY.md`. This file = how to set up another family, and where to change things.

## What's in the folder

| Path | What it is |
|---|---|
| `photo-site\src\worker.js` | The site's server (Cloudflare Worker): API, storage, 10 GB cap, Trash, Google album, TV endpoints |
| `photo-site\src\page.html` | The site's page (upload, manage, install banner, compression). `{{TITLE}}`/`{{SHORT}}` are filled per family |
| `photo-site\src\icon-*.png` | App icon (same for all families) |
| `photo-site\families\<name>\family.json` | **Per-family settings**: title, short name, Google album link, worker/bucket names |
| `photo-site\families\<name>\keys.local.json` | **PRIVATE** keys (QR key + TV key) and site URL. Never share; back up in a password manager |
| `photo-site\families\<name>\qr\` | That family's QR code (PNG + printable page). PRIVATE (contains the key) |
| `photo-site\publish.ps1` | Creates/updates a family's site (+ QR) |
| `setup-tv.ps1` | Sets up a TV over adb for a family |
| `saver-watch\` | TV app "Photo Frame" (`tv.keeper.saver`): screensaver, sync, weather, places |
| `TVKeeper.apk` / `src\` | TV app "TV Keeper" (`tv.keeper`): keeps things running after standby, tiles |
| `refresh-tile\` | Small "Refresh Launcher" tile app |
| `cast-tile\` | Small "Cast to TV" tile app (opens TV Keeper's AirPlay switch; needs AirPlay Server from github.com/jqssun/android-airplay-server) |
| `build.ps1` | Builds any of the TV apps |
| `keeper.jks` | **Signing key — keep it forever.** Updates to installed TV apps must be signed with it (its password goes in `keeper.pass.txt` next to it, which `build.ps1` reads; neither is in git). Make your own once with the `keytool` line at the top of `build.ps1`. The ready-built APKs in a kit are signed with the author's key: before installing apps you built with your own key, uninstall those from the TV |

## Tools for a new PC (Windows)

- **Node.js LTS** (nodejs.org) — for publishing sites. Then in `photo-site\`: `npm install`.
- **adb**: Android "SDK Platform-Tools" zip (developer.android.com/tools/releases/platform-tools). Put it in `tools\platform-tools\` or pass `-Adb`.
- Only to change TV app code: **JDK 17** (Microsoft OpenJDK) + **Android SDK command-line tools**, then
  `sdkmanager "build-tools;34.0.0" "platforms;android-28"`; set `ANDROID_HOME`. The built `.apk` files are already in the folder, so you don't need these just to set up a TV.
- Cloudflare: log in with your own Google account when `publish.ps1` opens the browser.

## New family (about 15 minutes)

1. Site: in `photo-site\`
   `powershell -ExecutionPolicy Bypass -File publish.ps1 -Family rahman -Title "Rahman Family Frame" -ShortName "Rahman Frame" -Album "https://photos.app.goo.gl/..."`
   (`-Album` optional). Prints the site address and makes `families\rahman\qr\family-photos-qr-print.html` — print it / send the PNG privately.
2. TV: enable network debugging on the TV (Settings → About → press Build 7×; Developer options → USB/ADB debugging), find its IP, then in the kit folder:
   `powershell -ExecutionPolicy Bypass -File setup-tv.ps1 -Tv 192.168.0.50 -Family rahman -WeatherName Dhaka -WeatherLat 23.81 -WeatherLon 90.41`
   (coordinates: right-click a place in Google Maps). Approve "Allow debugging?" on the TV.
   It also turns on ad blocking for the whole TV: Android's Private DNS → AdGuard's free ad-blocking DNS (`-NoAdBlock` to skip). App ads fetched from ad servers (e.g. Toffee's video ads) stop; ads inside the video stream itself and channel sponsor logos can't be blocked. If Tailscale is on the TV, also switch off **Use Tailscale DNS** in the Tailscale app (account button → DNS settings), or the ads come back while Tailscale is on — only if Jellyfin reaches the server by its 100.x IP (test Jellyfin after).
3. Optional, by hand (see `TV-SAFETY.md`): debloat, FLauncher, Key Mapper, SmartTube. Follow its safety rules — never disable `com.cvte.tv.launcher.fall`, `com.stark.store`, or touch `com.cvte.tv.pictorial`.

Notes: all families share your Cloudflare account's 10 GB free R2 space; the 10 GB cap is per site, so with several families either lower `CAP_BYTES` in `worker.js` (e.g. 3 GB each) or accept a small bill above 10 GB total (~$0.015/GB-month).

## Common changes — where to edit

| Want to change | Edit | Then |
|---|---|---|
| Family name / short name / album link | `families\<name>\family.json` (or rerun publish with `-Title`/`-ShortName`/`-Album`) | `publish.ps1 -Family <name> -CodeOnly`; album link on TV: rerun `setup-tv.ps1` |
| Storage cap | `CAP_BYTES` at top of `worker.js` | publish `-CodeOnly` for **each** family |
| Trash days | `TRASH_DAYS` in `worker.js` | same |
| Page text, colours, layout | `page.html` (CSS at top) | same |
| Upload size/quality | `page.html`, the `for (const q of [0.72, ...])` loop and `1920,1080` | same |
| Video length / size / quality | `MAX_SECONDS`, `MAX_VIDEO` in `worker.js`; `120.9`, `1280/720`, `videoBitsPerSecond` in `page.html` | same |
| Video note on the page | `page.html`, the `<p class="note">` under the Add button | same |
| How often Google album changes are noticed | `crons` in `publish.ps1` (5 min) | rerun publish for each family |
| App icon | `src\icon-192.png`, `icon-512.png` | same |
| QR leaked / lost | — | `publish.ps1 -Family <name> -NewQrKey` (old link stops; TV unaffected) |
| Idle time before screensaver | — | `setup-tv.ps1 ... -IdleSeconds 300` |
| Weather town | — | rerun `setup-tv.ps1` with `-WeatherName/-WeatherLat/-WeatherLon` |
| Ad blocking off / other blocking DNS | — | `adb shell settings put global private_dns_mode off`, or `setup-tv.ps1 ... -AdBlockDns <hostname>` |
| Clock/date/weather sizes, caption, slide time, crop rule | `saver-watch\src\tv\keeper\saver\PhotoFrame.java` | bump `versionCode`/`versionName` in `saver-watch\AndroidManifest.xml`, `build.ps1 -Project saver-watch -Out PhotoFrameWatcher.apk`, `adb install -r` |
| Video volume (TV set to 15 % while a video plays) | `VIDEO_MAX_VOLUME` in `PhotoFrame.java` | same (or publish-tv-apps.ps1) |
| "Newest first" count (30) | `NEWEST_FIRST` in `PhotoFrame.java` | same |
| How often the TV checks the site | `PhotoFrame.java` (`siteTick`, 2 min), `TV Keeper` alarm (15 min) | same |
| Default weather town (Dhaka) | `Weather.java` `DEFAULT_LAT/LON`, `place()` | same |

**TV app changes reach the TVs by themselves:** after building, run `photo-site\publish-tv-apps.ps1 -Family <name>` (or `-All`); each TV installs the newer versions within 6 h (TV Keeper, silent, same signing key only).

After installing a new Photo Frame on a TV by hand (adb), always re-arm TV Keeper and check the watcher is on:
`adb shell "am start -n 'tv.keeper/.Keeper$Arm'"` and `adb shell settings get secure enabled_accessibility_services` (must include `tv.keeper.saver/tv.keeper.saver.Watch`).

## Without this PC

- Family photo management: the QR link / installed app on any phone.
- Your admin from any browser: dash.cloudflare.com → R2 (`family-photos`, `photos-<family>`) to see/delete files; Workers → the site → Settings → Variables and secrets to change `UPLOAD_KEY` (new QR link = `https://<site>/#k=<new value>`, any QR generator).
- Everything else needs a copy of this folder on any Windows PC + the tools above. **Keep a backup copy** of the whole `tvkeeper` folder (it holds `keeper.jks` and the families' keys) somewhere private — e.g. a password-protected zip in your own cloud drive or a USB stick.
