package tv.keeper;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

/**
 * Re-enables Key Mapper's accessibility service whenever the TV firmware wipes it.
 * Runs only for a few milliseconds at boot and on periodic alarms; nothing stays resident.
 */
public class Keeper extends BroadcastReceiver {
    static final String TAG = "TvKeeper";
    static final String SERVICE =
            "io.github.sds100.keymapper/io.github.sds100.keymapper.system.accessibility.MyAccessibilityService";
    static final String ACTION_CHECK = "tv.keeper.CHECK";

    // Owner's choice 2026-12-23: Tailscale only while Jellyfin is used.
    static final String JELLYFIN = "org.jellyfin.androidtv", TAILSCALE = "com.tailscale.ipn";
    // "Cast to TV" switch = AirPlay Server (open source, github.com/jqssun/android-airplay-server), shown as "SMART TV".
    // On only via the tile (or adb broadcast tv.keeper.CAST_ON); off 15 min after last use (or CAST_OFF).
    static final String AIRPLAY = "io.github.jqssun.airplay";
    static final long TS_GRACE_MS = 10 * 60_000L;   // Tailscale stays on this long after Jellyfin was last on screen
    static final long CAST_IDLE_MS = 15 * 60_000L;  // AirPlay off after this long without use

    static android.content.SharedPreferences sp(Context ctx) { return ctx.getSharedPreferences("k", Context.MODE_PRIVATE); }

    // Checks shortly after boot (the wipe happens a little while after boot completes).
    static final long[] BOOT_DELAYS_MS = {15_000, 45_000, 90_000, 180_000, 300_000, 600_000};
    static final long PERIODIC_MS = 15 * 60_000;

    /** CVTE TV (the parents' TV): the firmware's own TV API app is there. Other TVs (e.g. Mi TV) skip the CVTE fixes. */
    static boolean cvte(Context ctx) { return installed(ctx, "com.cvte.tv.api.impl"); }

    /**
     * Apps to keep disabled. CVTE: the list below (the firmware keeps re-enabling them). Other TVs: none unless set with
     * adb shell am broadcast -n tv.keeper/.Keeper -a tv.keeper.KEEP_DISABLED --es list pkg1,pkg2  (empty list = none).
     * Never Google Play services / Chromecast on a certified TV (Mi TV): its casting and Play need them.
     */
    static java.util.List<String> keepDisabled(Context ctx) {
        if (cvte(ctx)) return new java.util.ArrayList<>(java.util.Arrays.asList(KEEP_DISABLED));
        java.util.List<String> l = new java.util.ArrayList<>();
        for (String p : sp(ctx).getString("keepDisabled", "").split(",")) if (!p.trim().isEmpty()) l.add(p.trim());
        return l;
    }
    /**
     * Tailscale only while Jellyfin is used (owner's choice for the CVTE TV), or left alone (default on other TVs, where
     * it may be the way in for remote help): adb shell am broadcast -n tv.keeper/.Keeper -a tv.keeper.TS_MODE --es mode jellyfin|always
     */
    static boolean tsFollowsJellyfin(Context ctx) {
        String m = sp(ctx).getString("tsMode", "");
        return m.isEmpty() ? cvte(ctx) : "jellyfin".equals(m);
    }

    /** CVTE: apps the firmware keeps re-enabling; TV Keeper disables them again after boot. */
    static final String[] KEEP_DISABLED = {
            "com.maxhub.screenshare.server.tv", // MHshare (tried as the Cast switch 2026-12-23: Miracast needs its own phone app -> owner: off)
            "com.mediatek.androidbox",          // Kindlink
            "com.screenshare.platform",         // Wisdom Share helper
            "com.cvte.dssshare.dlna",           // Wisdom Share DLNA receiver
            "com.android.vending",              // Google Play Store (firmware re-enables it)
            // Owner 2026-12-23: Chromecast is useless here (Google refuses this uncertified TV a device certificate, so
            // Chrome / screen casting fail) -> Chromecast and Play services (only it needed them) stay off for good.
            "com.google.android.apps.mediashell",
            "com.google.android.gms",
    };

    /** Ends this app's process shortly after a UI action so it doesn't linger in RAM. */
    static void exitSoon() {
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                // Exiting fast matters: the firmware force-stops any app that is running when the TV enters standby.
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        }, 4000);
    }

    /** Heavy user apps closed after waking from standby (skipped if on screen). Never list Tailscale/Key Mapper. */
    static final String[] FORCE_STOP_ON_WAKE = {
            "org.jellyfin.androidtv", "org.smarttube.stable", "com.brouken.player",
            "com.lonelycatgames.Xplore", "com.esaba.downloader", "com.yablio.sendfilestotv",
    };

    static final String USB_ATTACHED = "android.hardware.usb.action.USB_DEVICE_ATTACHED";
    static final long WAKE_WINDOW_MS = 120_000;   // treat USB-attach as "woke from standby" within 2 min of wake
    static final long WAKE_DEBOUNCE_MS = 60_000;  // wake fires several USB events; act once

    @Override
    public void onReceive(final Context ctx, Intent intent) {
        String action = intent.getAction();
        fix(ctx); // always restore Key Mapper first (firmware force-stops it on standby)
        if ("tv.keeper.KEEP_DISABLED".equals(action) || "tv.keeper.TS_MODE".equals(action)) { // settings for non-CVTE TVs
            if ("tv.keeper.TS_MODE".equals(action)) sp(ctx).edit().putString("tsMode", intent.getStringExtra("mode") == null ? "" : intent.getStringExtra("mode")).apply();
            else sp(ctx).edit().putString("keepDisabled", (intent.getStringExtra("list") == null ? "" : intent.getStringExtra("list"))).apply();
            Log.i(TAG, "settings: keepDisabled=" + keepDisabled(ctx) + " tailscaleFollowsJellyfin=" + tsFollowsJellyfin(ctx));
            maintain(ctx, goAsync(), false, false);
            return;
        }
        if (ACTION_SAVER_CHECK.equals(action)) { saverOnly(ctx, goAsync()); return; }
        if ("tv.keeper.SAVER_TEST".equals(action)) { // test hook: --ei secs N (stuck-mode interval, 0 = normal) --ez stuck true|false
            sp(ctx).edit().putLong("saverTestMs", intent.getIntExtra("secs", 0) * 1000L)
                    .putBoolean("saverStuck", intent.getBooleanExtra("stuck", false)).putLong("saverKick", 0).apply();
            Log.i(TAG, "screensaver test: stuck=" + intent.getBooleanExtra("stuck", false) + " interval=" + intent.getIntExtra("secs", 0) + " s");
            saverOnly(ctx, goAsync());
            return;
        }
        if ("tv.keeper.SAVER_SEEN".equals(action)) { // the watcher saw the CVTE slideshow
            android.content.SharedPreferences s = sp(ctx);
            if (s.getBoolean("saverStuck", false) && System.currentTimeMillis() - s.getLong("saverKick", 0) > 30_000L) {
                s.edit().putBoolean("saverStuck", false).apply();
                Log.i(TAG, "CVTE screensaver timer works again by itself: stuck mode off");
            }
            exitSoon();
            return;
        }
        if ("tv.keeper.JELLYFIN".equals(action)) { // Jellyfin is on screen (from the photo frame's watcher)
            sp(ctx).edit().putLong("jfLast", System.currentTimeMillis()).putBoolean("tsOff", false).apply();
            if (tsFollowsJellyfin(ctx)) ensureTailscale(ctx);
            Log.i(TAG, "Jellyfin on screen: Tailscale on");
            exitSoon();
            return;
        }
        if ("tv.keeper.CAST_ON".equals(action) || "tv.keeper.CAST_OFF".equals(action)) { // from adb, for testing
            final boolean on = "tv.keeper.CAST_ON".equals(action);
            sp(ctx).edit().putBoolean("castOn", on).putLong("castLast", System.currentTimeMillis()).apply();
            final PendingResult pr = goAsync();
            new Thread(new Runnable() {
                public void run() {
                    try { Log.i(TAG, "cast " + (on ? "on" : "off") + " (adb): " + new LocalAdb(ctx).shell(on ? castOnCmd() : castOffCmd(), 30000).trim().replace('\n', ' ')); }
                    catch (Exception e) { Log.e(TAG, "cast switch failed", e); }
                    finally { pr.finish(); exitSoon(); }
                }
            }).start();
            return;
        }
        if ("tv.keeper.CAST_USED".equals(action)) { // AirPlay is on screen (from the photo frame's watcher)
            sp(ctx).edit().putLong("castLast", System.currentTimeMillis()).apply();
            exitSoon();
            return;
        }
        if (USB_ATTACHED.equals(action)) {
            onPossibleWake(ctx, goAsync());
            return;
        }
        if (ACTION_CHECK.equals(action)) {
            // Periodic alarm: ask the photo-frame app to refresh the album if due (it syncs in its own process).
            try {
                ctx.sendBroadcast(new Intent("tv.keeper.saver.SYNC_IF_DUE")
                        .setClassName("tv.keeper.saver", "tv.keeper.saver.SyncReceiver")
                        .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES));
            } catch (Exception e) {
                Log.w(TAG, "album sync request failed", e);
            }
            Updater.maybeRun(ctx, false); // TV apps self-update (every 6 h)
        }
        if ("tv.keeper.UPDATES".equals(action)) { // set where updates come from, then check now
            String url = intent.getStringExtra("url");
            Updater.prefs(ctx).edit().putString("url", url == null ? "" : url.trim()).apply();
            Log.i(TAG, "update source " + (url == null || url.trim().isEmpty() ? "removed" : "set"));
            Updater.maybeRun(ctx, true);
        }
        if ("tv.keeper.UPDATE_NOW".equals(action)) Updater.maybeRun(ctx, true);
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)) sp(ctx).edit().putBoolean("saverStuck", false).apply(); // reboot re-arms the CVTE timer
        boolean start = Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                || "tv.keeper.ARM".equals(action);
        maintain(ctx, goAsync(), ACTION_CHECK.equals(action), start);
        if (start) schedule(ctx);
    }

    /** Screensaver watcher (separate tiny app, so a firmware force-stop of it can never touch TV Keeper). */
    static final String WATCH_SERVICE = "tv.keeper.saver/tv.keeper.saver.Watch";

    static void fix(Context ctx) {
        try {
            ContentResolver cr = ctx.getContentResolver();
            String cur = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (cur == null || "null".equals(cur)) cur = "";
            String next = cur;
            for (String svc : new String[]{SERVICE, WATCH_SERVICE}) {
                if (svc == WATCH_SERVICE && !installed(ctx, "tv.keeper.saver")) continue;
                if (svc == SERVICE && !installed(ctx, "io.github.sds100.keymapper")) continue;
                if (!next.contains(svc)) next = next.isEmpty() ? svc : next + ":" + svc;
            }
            if (!next.equals(cur)) {
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next);
                Log.i(TAG, "restored accessibility services");
            }
            if (Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) {
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            }
            // Tailscale now follows Jellyfin, so it must not be Android's always-on VPN any more.
            if (tsFollowsJellyfin(ctx) && TAILSCALE.equals(Settings.Secure.getString(cr, "always_on_vpn_app"))) {
                Settings.Secure.putString(cr, "always_on_vpn_app", null);
                Log.i(TAG, "always-on VPN cleared (Tailscale follows Jellyfin)");
            }
        } catch (Exception e) {
            Log.e(TAG, "fix failed", e);
        }
    }

    /** Asks Tailscale to connect (its own automation intent; a no-op when already connected). Used when Jellyfin opens. */
    static void ensureTailscale(Context ctx) {
        try {
            ctx.sendBroadcast(new Intent("com.tailscale.ipn.CONNECT_VPN")
                    .setClassName("com.tailscale.ipn", "com.tailscale.ipn.IPNReceiver")
                    .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES | Intent.FLAG_RECEIVER_FOREGROUND));
        } catch (Exception e) {
            Log.w(TAG, "tailscale connect failed", e);
        }
    }

    static boolean installed(Context ctx, String pkg) {
        try {
            ctx.getPackageManager().getApplicationInfo(pkg, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * USB devices re-attach when the TV wakes from standby (suspend-to-RAM). If the screen woke within the last
     * WAKE_WINDOW_MS, clear background apps and re-apply disables. A USB stick plugged in mid-use won't match.
     */
    static void onPossibleWake(final Context ctx, final PendingResult pending) {
        final android.content.SharedPreferences sp = ctx.getSharedPreferences("k", Context.MODE_PRIVATE);
        long now = SystemClock.elapsedRealtime();
        if (now - sp.getLong("lastWakeClear", -WAKE_DEBOUNCE_MS * 10) < WAKE_DEBOUNCE_MS) {
            pending.finish();
            exitSoon();
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String out = new LocalAdb(ctx).shell("dumpsys power | grep -m1 mLastWakeTime", 8000);
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("mLastWakeTime=(\\d+)").matcher(out);
                    long sinceWake = m.find() ? SystemClock.uptimeMillis() - Long.parseLong(m.group(1)) : Long.MAX_VALUE;
                    if (sinceWake <= WAKE_WINDOW_MS) {
                        sp.edit().putLong("lastWakeClear", SystemClock.elapsedRealtime()).apply();
                        int n = clearBackground(ctx);
                        // Media apps keep a media service alive, so killBackgroundProcesses can't close them.
                        // Force-stop them unless one of them is the app currently on screen.
                        StringBuilder fs = new StringBuilder(
                                "top=\"$(dumpsys activity activities | grep -m1 mResumedActivity)"
                                        + "$(dumpsys window windows | grep -m1 mCurrentFocus)\"; "
                                        + "[ -n \"$top\" ] || exit 0; for p in");
                        for (String p : FORCE_STOP_ON_WAKE) fs.append(' ').append(p);
                        fs.append("; do case \"$top\" in *$p*) ;; *) am force-stop $p;; esac; done");
                        new LocalAdb(ctx).shell(fs.toString(), 8000);
                        Log.i(TAG, "woke from standby " + sinceWake / 1000 + "s ago: cleared " + n
                                + " packages + force-stopped media apps");
                        schedule(ctx); // alarms may have been dropped while suspended
                    } else {
                        Log.i(TAG, "USB attach not a wake (" + sinceWake / 1000 + "s since wake); no clear");
                    }
                } catch (Exception e) {
                    Log.e(TAG, "wake handling failed", e);
                }
                enforceDisabled(ctx, pending); // finishes pending + exits
            }
        }).start();
    }

    /** Kills background processes of everything except the essentials. Returns packages touched. */
    static int clearBackground(Context ctx) {
        android.app.ActivityManager am = (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        int n = 0;
        for (android.content.pm.ApplicationInfo ai : ctx.getPackageManager().getInstalledApplications(0)) {
            if (Clear.KEEP.contains(ai.packageName)) continue;
            if ((ai.flags & android.content.pm.ApplicationInfo.FLAG_PERSISTENT) != 0) continue;
            am.killBackgroundProcesses(ai.packageName);
            n++;
        }
        return n;
    }

    /** Disables KEEP_DISABLED apps that are enabled again. Uses the TV's own adb only when needed. */
    static void enforceDisabled(final Context ctx, final PendingResult pending) { maintain(ctx, pending, false, false); }

    static String castOnCmd() {
        // AirPlay Server's boot receiver also takes QUICKBOOT_POWERON (not a protected broadcast) and starts the receiver
        // service silently. Its own setting boot_auto_start must stay true for that.
        return "pm enable " + AIRPLAY + "; sleep 1; am broadcast -a android.intent.action.QUICKBOOT_POWERON -n " + AIRPLAY + "/.BootReceiver; ";
    }
    static String castOffCmd() {
        return "am force-stop " + AIRPLAY + "; pm disable-user --user 0 " + AIRPLAY + "; ";
    }
    /**
     * CVTE idle timer repair (owner 2026-12-23). The firmware's timer (system_server) starts the ad-slideshow service
     * every screen_saver_time seconds while idle; the watcher swaps the slideshow for the family frame. If the slideshow
     * app (com.cvte.tv.pictorial) is killed at the wrong moment - seen 20:52 on 2026-12-23: Android dropped it from memory
     * in the very second the TV woke from standby, so it missed SCREEN_ON - the timer never fires again until reboot.
     *
     * Found stuck (any check, incl. 3/5/10 min after a wake): TV awake, home screen on top, nothing playing, no key for
     * screen_saver_time + 90 s -> "stuck mode": start the slideshow service the way the firmware does (the watcher then
     * swaps in the frame). In stuck mode TV Keeper keeps the timer itself, as the owner wants: whenever the TV has been
     * idle on the home screen for screen_saver_time (2 min) with nothing playing, the slideshow is started again; an
     * alarm is set for the moment that will be due (no polling). Stuck mode ends when the firmware's own slideshow shows
     * up again (the watcher reports SAVER_SEEN not caused by us) or at boot. Returns the shell command, or null.
     */
    static String saverCheck(Context ctx, LocalAdb adb, String top, String sessions) {
        android.content.SharedPreferences sp = sp(ctx);
        boolean stuck = sp.getBoolean("saverStuck", false);
        long saverMs = 120_000L;
        try {
            String p = adb.shell("dumpsys power | grep -E 'mWakefulness=|mLastUserActivityTime='; settings get system screen_saver_time", 8000);
            java.util.regex.Matcher t = java.util.regex.Pattern.compile("(?m)^\\s*(\\d+)\\s*$").matcher(p);
            if (t.find()) saverMs = Long.parseLong(t.group(1)) * 1000L;
            if (saverMs <= 0) return null; // screensaver switched off in the TV's settings
            if (sp.getLong("saverTestMs", 0) > 0) saverMs = sp.getLong("saverTestMs", 0); // test hook (SAVER_TEST)
            boolean home = top.contains("me.efesser.flauncher") || top.contains("com.cvte.tv.launcher.fall");
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("mLastUserActivityTime=\\d+ \\((\\d+) ms ago\\)").matcher(p);
            if (!p.contains("mWakefulness=Awake") || !m.find()) { if (stuck) scheduleSaverCheck(ctx, saverMs); return null; }
            long idle = Long.parseLong(m.group(1));
            if (!home || sessions.contains("{state=3")) { if (stuck) scheduleSaverCheck(ctx, saverMs); return null; }
            long now = System.currentTimeMillis(), last = sp.getLong("saverKick", 0);
            if (!stuck) {
                if (idle < saverMs + 90_000L) return null;
                sp.edit().putBoolean("saverStuck", true).apply();
                Log.i(TAG, "idle " + idle / 1000 + " s on the home screen and no slideshow: CVTE screensaver timer stuck, TV Keeper keeps it now");
            } else if (idle < saverMs || now - last < saverMs) {
                // not due yet: check again when 2 min of idle will be reached
                scheduleSaverCheck(ctx, Math.max(15_000L, Math.max(saverMs - idle, saverMs - (now - last)) + 3_000L));
                return null;
            }
            sp.edit().putLong("saverKick", now).putInt("saverKicks", sp.getInt("saverKicks", 0) + 1).apply();
            scheduleSaverCheck(ctx, saverMs + 3_000L);
            Log.i(TAG, "screensaver due (idle " + idle / 1000 + " s): starting the CVTE slideshow");
            return "cmd deviceidle tempwhitelist -d 60000 com.cvte.tv.pictorial; "
                    + "am startservice -n com.cvte.tv.pictorial/com.cvte.screensaver.service.ScreenSaverService; ";
        } catch (Exception e) {
            Log.w(TAG, "screensaver check failed", e);
            if (stuck) scheduleSaverCheck(ctx, saverMs);
            return null;
        }
    }

    static final String ACTION_SAVER_CHECK = "tv.keeper.SAVER_CHECK";
    static void scheduleSaverCheck(Context ctx, long delayMs) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        PendingIntent p = PendingIntent.getBroadcast(ctx, 60,
                new Intent(ctx, Keeper.class).setAction(ACTION_SAVER_CHECK), PendingIntent.FLAG_UPDATE_CURRENT);
        am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + delayMs, p);
    }

    /** Stuck-mode alarm: only the screensaver check (no album sync / update / re-disable work). */
    static void saverOnly(final Context ctx, final PendingResult pending) {
        new Thread(new Runnable() {
            public void run() {
                try {
                    LocalAdb adb = new LocalAdb(ctx);
                    String st = adb.shell("dumpsys window windows | grep -m1 mCurrentFocus; "
                            + "dumpsys media_session | grep -E 'package=|state=PlaybackState'", 8000);
                    String top = st.contains("\n") ? st.substring(0, st.indexOf('\n')) : st;
                    String cmd = saverCheck(ctx, adb, top, st);
                    if (cmd != null) adb.shell(cmd, 20000);
                } catch (Exception e) {
                    Log.w(TAG, "screensaver check failed", e);
                    if (sp(ctx).getBoolean("saverStuck", false)) scheduleSaverCheck(ctx, 120_000L);
                } finally {
                    pending.finish();
                    exitSoon();
                }
            }
        }).start();
    }
    /** True if dumpsys media_session (package= / state= lines) shows pkg playing (state 3). */
    static boolean playing(String sessions, String pkg) {
        String cur = "";
        for (String line : sessions.split("\n")) {
            if (line.contains("package=")) cur = line.substring(line.indexOf("package=") + 8).trim();
            else if (line.contains("{state=3") && cur.startsWith(pkg)) return true;
        }
        return false;
    }

    /**
     * Disables what must stay off (KEEP_DISABLED, + AirPlay unless the Cast tile turned it on).
     * check (15-min alarm): Tailscale off + out of memory 10 min after Jellyfin was last on screen; AirPlay off 15 min after it was last used. start (boot/install/re-arm): small log buffers (1 MB, saves ~40 MB RAM;
     * Android won't keep that setting across a restart).
     */
    static void maintain(final Context ctx, final PendingResult pending, final boolean check, final boolean start) {
        final android.content.SharedPreferences sp = sp(ctx);
        final StringBuilder cmd = new StringBuilder();
        android.content.pm.PackageManager pm = ctx.getPackageManager();
        java.util.List<String> off = keepDisabled(ctx);
        if (!sp.getBoolean("castOn", false)) off.add(AIRPLAY);
        for (String p : off) {
            try {
                int st = pm.getApplicationEnabledSetting(p);
                boolean disabled = st == android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                        || st == android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
                if (!disabled) cmd.append("pm disable-user --user 0 ").append(p).append("; ");
            } catch (IllegalArgumentException notInstalled) {
                // skip
            }
        }
        if (start) cmd.append("logcat -b all -G 1M; ");
        if (cmd.length() == 0 && !check) {
            if (pending != null) { pending.finish(); exitSoon(); }
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    LocalAdb adb = new LocalAdb(ctx);
                    if (check) {
                        String st = adb.shell("dumpsys window windows | grep -m1 mCurrentFocus; "
                                + "dumpsys media_session | grep -E 'package=|state=PlaybackState'", 8000);
                        String top = st.contains("\n") ? st.substring(0, st.indexOf('\n')) : st;
                        long now = System.currentTimeMillis();
                        // Turning a VPN off makes Android cut the connections of the apps using it, AirPlay's link to
                        // the iPhone/Mac included: so Tailscale waits until casting is over.
                        boolean casting = top.contains(AIRPLAY) || playing(st, AIRPLAY);
                        if (top.contains(JELLYFIN) || playing(st, JELLYFIN)) {
                            sp.edit().putLong("jfLast", now).putBoolean("tsOff", false).apply();
                        } else if (!tsFollowsJellyfin(ctx)) {
                            // other TVs: Tailscale is left as it is
                        } else if (casting && !sp.getBoolean("tsOff", false) && now - sp.getLong("jfLast", 0) > TS_GRACE_MS) {
                            Log.i(TAG, "AirPlay in use: Tailscale stays on until casting is over");
                        } else if (!sp.getBoolean("tsOff", false) && now - sp.getLong("jfLast", 0) > TS_GRACE_MS) {
                            cmd.append("am broadcast -a com.tailscale.ipn.DISCONNECT_VPN -n com.tailscale.ipn/.IPNReceiver; "
                                    + "sleep 3; am force-stop " + TAILSCALE + "; ");
                            sp.edit().putBoolean("tsOff", true).apply();
                            Log.i(TAG, "Jellyfin not used for 10 min: Tailscale off");
                        }
                        if (sp.getBoolean("castOn", false)) {
                            if (casting)
                                sp.edit().putLong("castLast", now).apply();
                            else if (now - sp.getLong("castLast", 0) > CAST_IDLE_MS) {
                                cmd.append(castOffCmd());
                                sp.edit().putBoolean("castOn", false).apply();
                                Log.i(TAG, "no casting for 15 min: AirPlay off");
                            }
                        }
                        if (cvte(ctx)) {
                            String saver = saverCheck(ctx, adb, top, st);
                            if (saver != null) cmd.append(saver);
                        }
                    }
                    if (cmd.length() == 0) return;
                    String out = adb.shell(cmd.toString(), 20000); // Tailscale off includes a 3 s wait
                    Log.i(TAG, "maintain: " + out.trim().replace('\n', ' '));
                } catch (Exception e) {
                    Log.e(TAG, "re-disable failed", e);
                } finally {
                    if (pending != null) { pending.finish(); exitSoon(); }
                }
            }
        }).start();
    }

    static void schedule(Context ctx) {
        // Photos used to be stored by TV Keeper (before v3.0); they now live in tv.keeper.saver. Free the space.
        java.io.File old = new java.io.File(ctx.getFilesDir(), "album");
        java.io.File[] files = old.listFiles();
        if (files != null) { for (java.io.File f : files) f.delete(); old.delete(); }

        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        long now = SystemClock.elapsedRealtime();
        for (int i = 0; i < BOOT_DELAYS_MS.length; i++) {
            am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME, now + BOOT_DELAYS_MS[i], pi(ctx, 100 + i));
        }
        am.setInexactRepeating(AlarmManager.ELAPSED_REALTIME, now + PERIODIC_MS, PERIODIC_MS, pi(ctx, 1));
    }

    static PendingIntent pi(Context ctx, int code) {
        Intent i = new Intent(ctx, Keeper.class).setAction(ACTION_CHECK);
        return PendingIntent.getBroadcast(ctx, code, i, PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** "Clear apps" tile: kills background app processes, shows free memory, closes itself. */
    public static class Clear extends Activity {
        static final java.util.Set<String> KEEP = new java.util.HashSet<>(java.util.Arrays.asList(
                "tv.keeper", "tv.keeper.saver", "io.github.sds100.keymapper", "com.tailscale.ipn",
                "me.efesser.flauncher", "com.cvte.tv.launcher.fall", "android"));

        @Override
        protected void onCreate(Bundle b) {
            super.onCreate(b);
            // Also the manual fallback: opening this tile re-arms everything, even if the firmware force-stopped
            // TV Keeper (Key Mapper + photo-frame watcher back on, alarms re-scheduled).
            fix(this);
            schedule(this);
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            int n = clearBackground(this);
            System.gc();
            android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            android.widget.Toast.makeText(this, "Apps cleared - " + (mi.availMem >> 20) + " MB free",
                    android.widget.Toast.LENGTH_SHORT).show();
            Log.i(TAG, "cleared " + n + " packages, free=" + (mi.availMem >> 20) + "MB");
            try {
                startActivity(new Intent(Intent.ACTION_MAIN)
                        .setClassName("me.efesser.flauncher", "me.efesser.flauncher.MainActivity")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
            } catch (Exception e) {
                Log.w(TAG, "FLauncher not available", e);
            }
            finish();
            exitSoon();
        }
    }

    /**
     * "Refresh Launcher": resets FLauncher's app list (pm clear over the TV's own adb) and reopens it,
     * so newly installed apps appear and removed ones disappear.
     */
    public static class Refresh extends Activity {
        static final String FL = "me.efesser.flauncher";

        @Override
        protected void onCreate(Bundle b) {
            super.onCreate(b);
            toast("Refreshing launcher...");
            new Thread(new Runnable() {
                @Override
                public void run() {
                    String msg;
                    try {
                        String out = new LocalAdb(Refresh.this).shell(
                                "pm clear " + FL + " && am start -n " + FL + "/.MainActivity", 60000);
                        msg = out.contains("Success") ? "Launcher refreshed" : "Refresh failed: " + out.trim();
                    } catch (Exception e) {
                        Log.e(TAG, "refresh failed", e);
                        msg = "Refresh failed: allow USB debugging for TV Keeper and try again";
                    }
                    Log.i(TAG, msg);
                    final String m = msg;
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            toast(m);
                            finish();
                            exitSoon();
                        }
                    });
                }
            }).start();
        }

        void toast(String s) {
            android.widget.Toast.makeText(getApplicationContext(), s, android.widget.Toast.LENGTH_LONG).show();
        }
    }

    /** Invisible activity, launched once over adb so Android lets the app receive boot broadcasts. */
    public static class Arm extends Activity {
        @Override
        protected void onCreate(Bundle b) {
            super.onCreate(b);
            fix(this);
            maintain(this, null, false, true);
            schedule(this);
            finish();
        }
    }

    /**
     * "Cast to TV" tile: turns AirPlay on.
     * When already on, offers to turn it off now. It also turns itself off 15 min after casting stops (see maintain).
     */
    public static class Cast extends Activity {
        @Override
        protected void onCreate(Bundle b) {
            super.onCreate(b);
            if (!sp(this).getBoolean("castOn", false)) { setCast(this, true); return; }
            new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("AirPlay is on")
                    .setMessage("iPhones, iPads and Macs can share to this TV (\"SMART TV\") now. It turns off by itself 15 minutes after sharing stops.")
                    .setPositiveButton("Turn off now", new android.content.DialogInterface.OnClickListener() {
                        public void onClick(android.content.DialogInterface d, int w) { setCast(Cast.this, false); }
                    })
                    .setNegativeButton("Keep on", new android.content.DialogInterface.OnClickListener() {
                        public void onClick(android.content.DialogInterface d, int w) { home(Cast.this); }
                    })
                    .setOnCancelListener(new android.content.DialogInterface.OnCancelListener() {
                        public void onCancel(android.content.DialogInterface d) { home(Cast.this); }
                    })
                    .show();
        }
    }

    /** Back to FLauncher (otherwise Android shows the CVTE launcher behind the closed dialog), then quit. */
    static void home(Activity a) {
        try {
            a.startActivity(new Intent(Intent.ACTION_MAIN).setClassName("me.efesser.flauncher", "me.efesser.flauncher.MainActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
        } catch (Exception e) {
            Log.w(TAG, "FLauncher not available", e);
        }
        a.finish();
        exitSoon();
    }

    static void setCast(final Activity a, final boolean on) {
        long now = System.currentTimeMillis();
        sp(a).edit().putBoolean("castOn", on).putLong("castLast", now).apply();
        android.widget.Toast.makeText(a.getApplicationContext(), on ? "Turning on AirPlay..." : "Turning off AirPlay...",
                android.widget.Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                String msg;
                try {
                    String out = new LocalAdb(a).shell(on ? castOnCmd() : castOffCmd(), 30000);
                    Log.i(TAG, "cast " + (on ? "on" : "off") + ": " + out.trim().replace('\n', ' '));
                    msg = on ? "AirPlay is on: share to \"SMART TV\" from your iPhone. It turns off by itself when not used."
                             : "AirPlay is off.";
                } catch (Exception e) {
                    Log.e(TAG, "cast switch failed", e);
                    msg = "Couldn't switch casting. Please try again.";
                }
                final String m = msg;
                a.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        android.widget.Toast.makeText(a.getApplicationContext(), m, android.widget.Toast.LENGTH_LONG).show();
                        home(a);
                    }
                });
            }
        }).start();
    }
}