package tv.keeper.saver;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;

/** Replaces the CVTE ad slideshow with the family photo frame. */
public class Watch extends AccessibilityService {
    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        poll.removeCallbacks(pollTick);
        poll.postDelayed(pollTick, 60_000L);
        // Mutual revival: if the firmware force-stopped TV Keeper (it does that to any app running at standby),
        // it gets no alarms or broadcasts any more. This explicit broadcast reaches it anyway and re-arms it.
        try {
            sendBroadcast(new Intent("tv.keeper.ARM").setClassName("tv.keeper", "tv.keeper.Keeper")
                    .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES));
        } catch (Exception e) {
            Log.w("TvKeeper", "could not re-arm TV Keeper", e);
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        // Jellyfin on screen -> TV Keeper connects Tailscale (only Jellyfin needs it); Chromecast screen on top ->
        // AirPlay is in use (TV Keeper keeps it on). Both at most once a minute.
        CharSequence pkg = e.getPackageName();
        if (pkg != null && "org.jellyfin.androidtv".contentEquals(pkg)) { tellKeeper("tv.keeper.JELLYFIN"); return; }
        if (pkg != null && "io.github.jqssun.airplay".contentEquals(pkg)) {
            tellKeeper("tv.keeper.CAST_USED");
            return;
        }
        CharSequence cls = e.getClassName();
        if (cls == null || !cls.toString().contains("ScreenSaverActivity")) return;
        // Tell TV Keeper the firmware's slideshow appeared: if TV Keeper had been keeping the idle timer itself because
        // the firmware's got stuck, this shows the firmware's timer works again (TV Keeper ignores the ones it started).
        tellKeeper("tv.keeper.SAVER_SEEN");
        // Close the CVTE slideshow the normal way (Back): that is the only path that re-arms the firmware's idle
        // timer (covering it, or force-stopping it, leaves the timer stuck). Then show / bring back our frame.
        // The firmware re-opens its slideshow once per interval; the frame survives that brief cover.
        performGlobalAction(GLOBAL_ACTION_BACK);
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    startActivity(new Intent(Watch.this, PhotoFrame.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    Log.i("TvKeeper", "CVTE slideshow opened -> showing family photo frame");
                } catch (Exception ex) {
                    Log.e("TvKeeper", "can't open photo frame", ex);
                }
            }
        }, 300);
    }

    @Override
    public void onInterrupt() { }

    private String lastTold = "";
    private long lastToldAt;
    private void tellKeeper(String action) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (action.equals(lastTold) && now - lastToldAt < 60_000L) return;
        lastTold = action; lastToldAt = now;
        try {
            sendBroadcast(new Intent(action).setClassName("tv.keeper", "tv.keeper.Keeper").addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES));
        } catch (Exception ex) {
            Log.w("TvKeeper", "could not tell TV Keeper " + action, ex);
        }
    }

    // ---- "Sync now" on the family site: while the TV is on, ask every 2 min (tiny request) whether the site changed;
    // if it did, wake the sync (in the frame process), which downloads new and deletes removed photos/videos. ----
    private final android.os.Handler poll = new android.os.Handler(android.os.Looper.getMainLooper());
    private volatile long lastChange = -1;
    private final Runnable pollTick = new Runnable() {
        public void run() {
            poll.postDelayed(this, 2 * 60_000L);
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null || !pm.isInteractive()) return;
            new Thread(new Runnable() { public void run() { checkSite(); } }).start();
        }
    };

    @SuppressWarnings("deprecation")
    private void checkSite() {
        java.net.HttpURLConnection c = null;
        try {
            // MODE_MULTI_PROCESS: the site link is written by the frame process; re-read it from disk each time.
            String list = getSharedPreferences("k", MODE_MULTI_PROCESS).getString("site", "");
            if (list.isEmpty()) return;
            c = (java.net.HttpURLConnection) new java.net.URL(list.replace("/tv/list?", "/tv/changed?")).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            if (c.getResponseCode() != 200) return;
            StringBuilder sb = new StringBuilder();
            try (java.io.Reader r = new java.io.InputStreamReader(c.getInputStream(), "UTF-8")) {
                char[] buf = new char[512];
                int n;
                while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
            }
            long changed = new org.json.JSONObject(sb.toString()).optLong("changed", 0);
            if (changed == lastChange) return;
            lastChange = changed; // the frame process compares with what it last synced, so an extra wake is harmless
            sendBroadcast(new Intent("tv.keeper.saver.SYNC_IF_DUE").setClassName(this, "tv.keeper.saver.SyncReceiver"));
        } catch (Exception e) {
            Log.w("TvKeeper", "site check: " + e);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    @Override
    public void onDestroy() {
        poll.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
