# Safety rules for CVTE Android TVs (MT5862 board, Android 9)

Learned on a real TV: breaking rule 1 left it stuck on the boot logo until it was rescued over adb.

1. **Never disable `com.cvte.tv.launcher.fall`** (CVTE launcher "LauncherFall4"). Doing so made the TV **hang on the
   "Smart Cloud TV" boot logo forever**. Leave it enabled; FLauncher is set as HOME instead.
2. **Never disable `com.stark.store`.** It is the CVTE launcher's "Apps" screen, not a third-party store.
3. **Do not restrict `com.cvte.tv.weather`.** The CVTE launcher polls it every 3 s; restricting it causes an endless
   error loop (CPU waste). It is ~50 MB; leave it.
4. **Do not disable/touch other `com.cvte.*`, `com.mediatek.*` (except androidbox), `com.mstar.*` system services**
   (`tvservice`, `api.impl`, `globalui`, `tv.setting`, `factory.*`, `burn`, `systemupgrade`, `provision`, `bootvideo`, …).
   A CVTE guard re-enables many of them anyway, and some are boot-critical.
5. **Don't send an injected `KEYCODE_HOME` via adb** to "go home" — it goes to the CVTE side and can switch the TV to
   the ATV input ("No programs, scan?"). Use `am start -a android.intent.action.MAIN -c android.intent.category.HOME`.
6. **Don't flash firmware** from the internet. No public firmware exists for this model; wrong CVTE firmware can brick
   the panel. Factory reset / reflash = Vertex service centre.
7. **Don't `pm uninstall`/disable anything in bulk.** Change a few packages at a time, then **reboot-test**
   (`adb reboot`, press Power, confirm `getprop sys.boot_completed` = 1 and that the home screen works).
8. Remember adb `-s` must be given; PowerShell 5.1 mangles `$` and `|` in `adb shell` args — single-quote the remote
   command, escape `$` in activity names (`'tv.keeper/.Keeper\$Arm'`).
