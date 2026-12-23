# Family Frame for a budget Android TV

A family photo screensaver for an Android 9 TV (CVTE MT5862 board), set up over adb from a Windows PC.
Family members add photos and videos from their phones through a small web app; the TV shows them as a
slideshow with clock, date and weather.

## Parts

| Folder | What it is |
|---|---|
| `photo-site/` | Cloudflare Worker + R2 web app: upload (photos shrunk on the phone; videos trimmed and shrunk to 10–20 MB), Ready to send → Sync now, crop/rotate, trim, sound on/off, Trash, Google Photos album mirror, filters. |
| `saver-watch/` | **Photo Frame** TV app (`tv.keeper.saver`): slideshow, video playback (TV volume set to 15 % while a video plays), album sync, crop/refit to 1920×1080, weather. |
| `src/` + `AndroidManifest.xml` | **TV Keeper** (`tv.keeper`): keeps things running on the TV, self-update of the TV apps. |
| `refresh-tile/` | **Refresh** launcher tile (`tv.keeper.refresh`). |
| `cast-tile/` | **Cast to TV** tile (`tv.keeper.cast`): turns AirPlay on; off again after 15 min unused. |
| `tools/` | `make-banners.ps1`: draws the named tile pictures. |
| `build.ps1`, `setup-tv.ps1` | Build the APKs (no Gradle) and set up a TV over adb. |

## Docs

- [`TV-SAFETY.md`](TV-SAFETY.md): what never to do on these CVTE TVs.
- [`REUSE-GUIDE.md`](REUSE-GUIDE.md): how to set this up for another family or TV.

## Reusable kit

Each kit is a zip on the [Releases](../../releases) page: this repository plus the ready-built TV apps (`apk/`).

## Not in this repository (kept on the PC only)

- `photo-site/families/<name>/`: each family's settings (Google album link), `keys.local.json` (upload and TV
  keys) and QR codes. A template is in `photo-site/families/example/`.
- `keeper.jks`: the app signing key. **Back it up somewhere safe.** TV app updates must be signed with the same key.
- Built `.apk` files: rebuild with `build.ps1`.
