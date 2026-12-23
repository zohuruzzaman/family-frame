package tv.keeper;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * Self-update for the TV apps. Every 6 h (from the 15-min alarm) asks the family photo site which versions are
 * published (/tv/update, uploaded with photo-site\publish-tv-apps.ps1) and installs newer ones silently through the
 * TV's own adb (LocalAdb). Safety: only our three packages, only if already installed, only if the download matches
 * the published SHA-256 and is signed with the same key as the installed app (Android also refuses anything else).
 * Photo Frame is not updated while it is on screen (at most 3 h of waiting); TV Keeper updates itself last.
 * Set up: adb shell am broadcast -n tv.keeper/.Keeper -a tv.keeper.UPDATES --es url "https://<site>/tv/update?k=<TV key>"
 */
final class Updater {
    static final String TAG = "TvKeeper";
    static final String[] PACKAGES = {"tv.keeper.saver", "tv.keeper.refresh", "tv.keeper"}; // tv.keeper last
    static final long EVERY_MS = 6 * 3600_000L;
    static final long RETRY_MS = 15 * 60_000L;
    static final long MAX_WAIT_MS = 3 * 3600_000L; // longest an on-screen photo frame may delay its update

    static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("update", Context.MODE_PRIVATE);
    }

    /** Called from the 15-min alarm. Cheap unless a check is due. */
    static void maybeRun(final Context ctx, boolean force) {
        final SharedPreferences sp = prefs(ctx);
        final String url = sp.getString("url", "");
        if (url.isEmpty()) return;
        long now = System.currentTimeMillis();
        if (!force && now - sp.getLong("last", 0) < EVERY_MS) return;
        sp.edit().putLong("last", now).apply();
        new Thread(new Runnable() {
            public void run() { check(ctx.getApplicationContext(), url); }
        }).start();
    }

    static void check(Context ctx, String url) {
        try {
            org.json.JSONArray apps = new org.json.JSONObject(new String(get(url), "UTF-8")).getJSONArray("apps");
            PackageManager pm = ctx.getPackageManager();
            for (String pkg : PACKAGES) {
                for (int i = 0; i < apps.length(); i++) {
                    org.json.JSONObject a = apps.getJSONObject(i);
                    if (!pkg.equals(a.optString("pkg"))) continue;
                    update(ctx, pm, pkg, a);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "update check failed: " + e);
        }
    }

    @SuppressWarnings("deprecation")
    static void update(Context ctx, PackageManager pm, String pkg, org.json.JSONObject a) throws Exception {
        int want = a.getInt("version");
        PackageInfo cur;
        try { cur = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES); } catch (Exception e) { return; } // not installed
        if (cur.versionCode >= want) return;
        if ("tv.keeper.saver".equals(pkg)) { // don't cut off the photo frame while someone looks at it
            String top = new LocalAdb(ctx).shell("dumpsys window windows | grep -m1 mCurrentFocus", 8000);
            long now = System.currentTimeMillis(), since = prefs(ctx).getLong("waitSince", 0);
            if (top.contains("tv.keeper.saver")) {
                // The frame only shows while the TV is idle; if it has blocked the update for 3 h, go ahead anyway
                // (it closes; the screensaver comes back by itself after the 2-min idle time).
                if (since == 0) prefs(ctx).edit().putLong("waitSince", now).apply();
                if (since == 0 || now - since < MAX_WAIT_MS) {
                    Log.i(TAG, "update " + pkg + ": photo frame on screen, trying again later");
                    prefs(ctx).edit().putLong("last", now - EVERY_MS + RETRY_MS).apply();
                    return;
                }
                Log.i(TAG, "update " + pkg + ": frame on screen for 3 h, updating anyway");
            }
            prefs(ctx).edit().remove("waitSince").apply();
        }
        File f = new File(ctx.getCacheDir(), pkg + ".apk");
        try {
            try (FileOutputStream o = new FileOutputStream(f)) { o.write(get(a.getString("url"))); }
            String sha = sha256(f);
            if (!sha.equalsIgnoreCase(a.optString("sha256"))) { Log.w(TAG, "update " + pkg + ": checksum mismatch, skipped"); return; }
            PackageInfo apk = pm.getPackageArchiveInfo(f.getPath(), PackageManager.GET_SIGNATURES);
            if (apk == null || !pkg.equals(apk.packageName) || apk.versionCode != want
                    || !Arrays.equals(apk.signatures, cur.signatures)) {
                Log.w(TAG, "update " + pkg + ": not the expected app/version/signature, skipped");
                return;
            }
            Log.i(TAG, "updating " + pkg + " " + cur.versionCode + " -> " + want);
            String out = new LocalAdb(ctx).install(f, 8000).trim(); // installing tv.keeper ends this process
            Log.i(TAG, "update " + pkg + ": " + out);
        } finally {
            f.delete();
        }
    }

    static byte[] get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(60000);
        try {
            if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) {
                    b.write(buf, 0, n);
                    if (b.size() > 50 * 1024 * 1024) throw new Exception("too big");
                }
            }
            return b.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
