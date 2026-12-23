package tv.keeper.saver;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Mirrors one or more public Google Photos shared albums into the app's private storage, downscaled to TV size.
 * No API key and no Google sign-in: it reads the album's public web page like a browser does.
 * Album links are set with:
 *   am broadcast -n tv.keeper/.Keeper -a tv.keeper.ALBUM --es url "https://photos.app.goo.gl/..."
 */
public class AlbumSync {
    static final String TAG = "TvKeeper";
    // No photo limit. Safety: stop downloading when the TV has less than this free (~220 KB per photo).
    static final long MIN_FREE_BYTES = 300L * 1024 * 1024;
    static final int MAX_PAGES = 200; // guard against an endless page loop
    static final String SIZE = "=w1920-h1080";       // Google resizes server-side to fit the TV
    static final String VIDEO = "=m22";              // Google album video: 720p MP4 (H.264 + AAC sound)
    static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/131.0 Safari/537.36";
    // Each photo in the page data looks like: ["AF1Qip…",["https://lh3.googleusercontent.com/pw/…",w,h,…
    static final Pattern ITEM = Pattern.compile(
            "\\[\"(AF1Qip[\\w-]+)\",\\[\"(https://lh3\\.googleusercontent\\.com/[^\"]+)\",(\\d+),(\\d+)");

    static volatile boolean running;

    static File dir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "album");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("k", Context.MODE_PRIVATE);
    }

    /** Syncs only if the last successful sync is older than maxAgeMs. Blocking; call off the main thread. */
    static void maybeSync(Context ctx, long maxAgeMs) {
        SharedPreferences sp = prefs(ctx);
        if (sp.getString("albums", "").trim().isEmpty() && sp.getString("site", "").isEmpty()) return;
        if (System.currentTimeMillis() - sp.getLong("lastSync", 0) < maxAgeMs) return;
        sync(ctx);
    }

    /** Blocking. Downloads new photos, deletes photos removed from the album(s). */
    static synchronized void sync(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        String albumList = sp.getString("albums", "").trim();
        String[] albums = albumList.isEmpty() ? new String[0] : albumList.split("\\s+");
        String site = sp.getString("site", "");
        if (albums.length == 0 && site.isEmpty()) return;
        running = true;
        try {
            Map<String, String> want = new LinkedHashMap<>(); // file name -> image url
            videoMeta.clear(); // filled by the Google album and the site readers below
            boolean allOk = true;
            for (String a : albums) {
                try {
                    int found = fetchAlbum(a, want);
                    Log.i(TAG, "album sync: " + found + " photos in " + a);
                    if (found == 0) allOk = false; // empty or page format changed: don't delete anything
                } catch (Exception e) {
                    allOk = false;
                    Log.w(TAG, "album sync: can't read " + a + ": " + e);
                }
            }
            boolean siteOk = false;
            if (!site.isEmpty()) {
                try {
                    int found = fetchSite(site, want);
                    siteOk = true;
                    Log.i(TAG, "album sync: " + found + " photos/videos on the family photo site (" + videoMeta.size() + " videos)");
                } catch (Exception e) {
                    allOk = false; // site unreachable: keep everything
                    Log.w(TAG, "album sync: can't read the family photo site: " + e);
                }
            }
            if (siteOk) {
                sp.edit().putLong("siteSynced", lastSiteChange).apply(); // seen this site version
                SharedPreferences.Editor ve = ctx.getSharedPreferences("vedit", Context.MODE_PRIVATE).edit().clear();
                for (Map.Entry<String, String> e : veditMeta.entrySet()) ve.putString(e.getKey(), e.getValue());
                ve.commit(); // sound on/off + trim per video (PhotoFrame reads it when a video starts)
            }
            SharedPreferences.Editor vm = ctx.getSharedPreferences("vmeta", Context.MODE_PRIVATE).edit();
            for (Map.Entry<String, String> e : videoMeta.entrySet()) vm.putString(e.getKey(), e.getValue()); // video dates/places
            vm.apply();
            File d = dir(ctx);
            int added = 0, removed = 0, failed = 0, refitted = 0;
            boolean lowSpace = false;
            // Crops: the TV keeps ONE file per photo, already cropped (originals stay on the site / in Google Photos).
            // "cropdone" remembers which crop each file has; a changed or undone crop means fetching the original again.
            SharedPreferences cd = ctx.getSharedPreferences("cropdone", Context.MODE_PRIVATE);
            SharedPreferences.Editor cde = cd.edit();
            if (siteOk) for (String name : want.keySet()) {
                if (!name.endsWith(".jpg")) continue;
                String applied = cd.getString(name, null), wanted = cropMeta.get(name);
                boolean googleNeedsBig = wanted != null && applied == null && !name.startsWith("s_"); // small copy on the TV
                if ((applied != null && !applied.equals(wanted)) || googleNeedsBig) {
                    new File(d, name).delete();
                    cde.remove(name);
                }
            }
            cde.commit();
            for (Map.Entry<String, String> e : want.entrySet()) {
                File f = new File(d, e.getKey());
                if (f.exists() && f.length() > 0) continue;
                if (d.getUsableSpace() < MIN_FREE_BYTES) { lowSpace = true; break; } // never fill up the TV
                try {
                    String u = e.getValue();
                    boolean big = cropMeta.containsKey(e.getKey());
                    download(u.startsWith("https://lh3.googleusercontent.com/") && !u.endsWith(VIDEO) ? u + (big ? CROP_SIZE : SIZE) : u, f);
                    cd.edit().remove(e.getKey()).commit();
                    // Site photos are kept up to 2560 px for sharp crops: shrink uncropped ones to TV size right away.
                    if (!big && e.getKey().startsWith("s_") && e.getKey().endsWith(".jpg")) Refit.refit(f, null);
                    added++;
                } catch (Exception ex) {
                    failed++;
                    Log.w(TAG, "album sync: download failed: " + ex);
                }
            }
            if (allOk) {
                File[] have = d.listFiles();
                if (have != null) for (File f : have) {
                    if (!want.containsKey(f.getName())) { f.delete(); cd.edit().remove(f.getName()).commit(); removed++; }
                }
            }
            for (Map.Entry<String, String> e : cropMeta.entrySet()) { // crop the files that need it (in place)
                File f = new File(d, e.getKey());
                if (!f.exists() || e.getValue().equals(cd.getString(e.getKey(), null))) continue;
                if (Refit.refit(f, e.getValue())) { cd.edit().putString(e.getKey(), e.getValue()).commit(); refitted++; }
                else failed++;
            }
            String status = "photos=" + want.size() + " added=" + added + " removed=" + removed + " cropped=" + refitted + " failed=" + failed
                    + (allOk ? "" : " (some album unreadable, kept old photos)")
                    + (lowSpace ? " (stopped: TV storage below 300 MB free)" : "");
            Log.i(TAG, "album sync done: " + status);
            if (siteOk) { // tell the site we are done (the "Sync now" progress bar on the phones shows it)
                File[] now = d.listFiles();
                try {
                    HttpURLConnection r = open(site.replace("/tv/list?", "/tv/synced?") + "&added=" + added + "&removed=" + removed
                            + "&failed=" + failed + "&files=" + (now == null ? 0 : now.length));
                    r.getResponseCode();
                    r.disconnect();
                } catch (Exception e) {
                    Log.w(TAG, "could not report sync to the site: " + e);
                }
            }
            SharedPreferences.Editor ed = sp.edit().putString("syncStatus", status);
            if (allOk && failed == 0) ed.putLong("lastSync", System.currentTimeMillis());
            ed.apply();
        } finally {
            running = false;
        }
    }

    /**
     * Reads every photo of one shared album into want (file name -> image url); returns how many it found.
     * The album page embeds the first batch (AF_initDataCallback 'ds:1': data[1] = items, data[2] = next-page token);
     * further batches come from the same "snAcKc" request the web page makes while scrolling.
     * Falls back to a plain regex over the page (first batch only) if Google changes the data layout.
     */
    static int fetchAlbum(String link, Map<String, String> want) throws Exception {
        HttpURLConnection c = open(link);
        String finalUrl = c.getURL().toString();
        String html = read(c);
        int before = want.size();
        try {
            Matcher ds = Pattern.compile("AF_initDataCallback\\(\\{key: 'ds:1'.*?data:(\\[.*?\\]), sideChannel",
                    Pattern.DOTALL).matcher(html);
            if (!ds.find()) throw new Exception("no ds:1 block");
            org.json.JSONArray data = new org.json.JSONArray(ds.group(1));
            addItems(data.optJSONArray(1), want);
            String token = data.isNull(2) ? null : data.optString(2, null);
            Matcher id = Pattern.compile("/share/([\\w-]+)").matcher(finalUrl);
            Matcher key = Pattern.compile("[?&]key=([\\w-]+)").matcher(finalUrl);
            if (token != null && id.find() && key.find()) {
                for (int page = 0; token != null && !token.isEmpty() && page < MAX_PAGES; page++) {
                    org.json.JSONArray next = rpcPage(id.group(1), key.group(1), token);
                    int had = want.size();
                    addItems(next.optJSONArray(1), want);
                    if (want.size() == had) break; // Google returns a token even after the last page
                    token = next.isNull(2) ? null : next.optString(2, null);
                }
            }
        } catch (Exception jsonFailed) {
            Log.w(TAG, "album sync: page data layout changed, using first batch only: " + jsonFailed);
            Matcher m = ITEM.matcher(html);
            while (m.find()) want.put(sha1(m.group(1)) + ".jpg", m.group(2));
        }
        return want.size() - before;
    }

    /** Diagnostic: runs the page request (from the start, no token) for each album and logs what it returns. */
    static void testPaging(Context ctx) {
        for (String a : prefs(ctx).getString("albums", "").trim().split("\\s+")) {
            try {
                HttpURLConnection c = open(a);
                String u = c.getURL().toString();
                c.disconnect();
                Matcher id = Pattern.compile("/share/([\\w-]+)").matcher(u);
                Matcher key = Pattern.compile("[?&]key=([\\w-]+)").matcher(u);
                if (!id.find() || !key.find()) { Log.w(TAG, "paging test: no album id/key in " + u); continue; }
                org.json.JSONArray page = rpcPage(id.group(1), key.group(1), null);
                Map<String, String> m = new LinkedHashMap<>();
                addItems(page.optJSONArray(1), m);
                Log.i(TAG, "paging test OK: " + m.size() + " photos, next token=" + (page.isNull(2) ? "none" : "yes"));
            } catch (Exception e) {
                Log.w(TAG, "paging test FAILED: " + e);
            }
        }
    }

    /**
     * The family photo site (Cloudflare Worker): "site" pref = https://<host>/tv/list?k=<TV key>. Its photos are already
     * TV-sized JPEGs with the date taken (and place) in EXIF. An empty list is valid (nothing uploaded yet).
     */
    static int fetchSite(String listUrl, Map<String, String> want) throws Exception {
        HttpURLConnection c = open(listUrl);
        if (c.getResponseCode() != 200) { c.disconnect(); throw new Exception("HTTP " + c.getResponseCode()); }
        org.json.JSONObject root = new org.json.JSONObject(read(c));
        org.json.JSONArray photos = root.getJSONArray("photos");
        Uri u = Uri.parse(listUrl);
        String base = u.getScheme() + "://" + u.getAuthority() + "/tv/img/", key = u.getQueryParameter("k");
        int n = 0;
        Map<String, String> siteNames = new java.util.HashMap<>(); // site id -> file name (for video edits)
        for (int i = 0; i < photos.length(); i++) {
            org.json.JSONObject p = photos.getJSONObject(i);
            String id = p.optString("id", "");
            if (!id.matches("[0-9a-f]{32}")) continue;
            // Videos (up to 2 min, shown muted): their date/place come from the site, not from the file.
            String name = "s_" + id + (p.optBoolean("video") ? (p.optString("type").contains("webm") ? ".webm" : ".mp4") : ".jpg");
            if (p.optBoolean("video"))
                videoMeta.put(name, p.optString("taken", "") + "|" + p.optString("lat", "") + "|" + p.optString("lon", ""));
            want.put(name, base + id + "?k=" + Uri.encode(key));
            siteNames.put(id, name);
            n++;
        }
        // Google album photos hidden from the TV on the site: drop them, so their local copies get deleted.
        org.json.JSONArray hidden = root.optJSONArray("hiddenGoogle");
        if (hidden != null) for (int i = 0; i < hidden.length(); i++) {
            String h = sha1(hidden.optString(i));
            want.remove(h + ".jpg");
            want.remove(h + ".mp4"); // hidden Google videos too
        }
        veditMeta.clear();
        org.json.JSONObject vedits = root.optJSONObject("vedits");
        if (vedits != null) for (java.util.Iterator<String> it = vedits.keys(); it.hasNext(); ) {
            String k = it.next();
            org.json.JSONObject e = vedits.optJSONObject(k);
            if (e == null) continue;
            String name = k.startsWith("g:") ? sha1(k.substring(2)) + ".mp4" : siteNames.get(k);
            if (name == null) continue;
            org.json.JSONArray t = e.optJSONArray("trim");
            long s = t == null ? 0 : Math.round(t.optDouble(0, 0) * 1000), en = t == null ? 0 : Math.round(t.optDouble(1, 0) * 1000);
            veditMeta.put(name, (e.optBoolean("mute") ? "1" : "0") + "|" + s + "|" + en);
        }
        cropMeta.clear();
        org.json.JSONObject crops = root.optJSONObject("crops");
        if (crops != null) for (java.util.Iterator<String> it = crops.keys(); it.hasNext(); ) {
            String k = it.next();
            org.json.JSONArray r = crops.optJSONArray(k);
            if (r == null || r.length() != 4) continue;
            String name = k.startsWith("g:") ? sha1(k.substring(2)) + ".jpg" : "s_" + k + ".jpg";
            if (want.containsKey(name))
                cropMeta.put(name, r.optDouble(0) + "," + r.optDouble(1) + "," + r.optDouble(2) + "," + r.optDouble(3));
        }
        lastSiteChange = root.optLong("changed", 0);
        return n;
    }

    /**
     * Diagnostic (adb shell am broadcast -n tv.keeper.saver/.SyncReceiver -a tv.keeper.saver.AUDIT): logs how many
     * files the TV holds, and whether any Google photo hidden on the site is still on the TV (should be 0).
     */
    static void audit(Context ctx) {
        try {
            String list = prefs(ctx).getString("site", "");
            HttpURLConnection c = open(list);
            org.json.JSONObject root = new org.json.JSONObject(read(c));
            org.json.JSONArray hidden = root.optJSONArray("hiddenGoogle");
            File d = dir(ctx);
            String[] have = d.list();
            int still = 0, n = hidden == null ? 0 : hidden.length();
            for (int i = 0; i < n; i++) {
                String h = sha1(hidden.optString(i));
                if (new File(d, h + ".jpg").exists() || new File(d, h + ".mp4").exists()) still++;
            }
            int videos = 0;
            if (have != null) for (String f : have) if (f.endsWith(".mp4") || f.endsWith(".webm")) videos++;
            Log.i(TAG, "audit: " + (have == null ? 0 : have.length) + " files on the TV (" + videos + " videos); "
                    + n + " hidden on the site, still on the TV: " + still);
        } catch (Exception e) {
            Log.w(TAG, "audit failed: " + e);
        }
    }

    static volatile long lastSiteChange;
    /** Video file name -> "yyyy-mm-dd|lat|lon" (saved to prefs "vmeta" for the frame's caption). */
    static final Map<String, String> videoMeta = new java.util.HashMap<>();
    /** "Crop to fit TV" from the site: file name -> "x,y,w,h" (fractions of the photo). Filled by fetchSite. */
    static final Map<String, String> cropMeta = new java.util.HashMap<>();
    /** Video edits from the site: file name -> "mute(0/1)|start ms|end ms" (0 = no trim). Filled by fetchSite. */
    static final Map<String, String> veditMeta = new java.util.HashMap<>();
    static final String CROP_SIZE = "=w4000-h4000"; // a cropped Google photo is fetched big, cropped, then shrunk

    /** Cheap check (tiny request): has anything changed on the family photo site since our last sync? */
    static boolean siteChanged(Context ctx) {
        String list = prefs(ctx).getString("site", "");
        if (list.isEmpty()) return false;
        try {
            HttpURLConnection c = open(list.replace("/tv/list?", "/tv/changed?"));
            if (c.getResponseCode() != 200) { c.disconnect(); return false; }
            long changed = new org.json.JSONObject(read(c)).optLong("changed", 0);
            return changed > prefs(ctx).getLong("siteSynced", 0);
        } catch (Exception e) {
            return false;
        }
    }

    /** Syncs now if the site changed (each upload/removal shows up on the TV within minutes), else if the last sync is old. */
    static void syncIfChanged(Context ctx, long maxAgeMs) {
        if (siteChanged(ctx)) { Log.i(TAG, "family photo site changed: syncing now"); sync(ctx); }
        else maybeSync(ctx, maxAgeMs);
    }

    static void addItems(org.json.JSONArray items, Map<String, String> want) throws Exception {
        if (items == null) return;
        for (int i = 0; i < items.length(); i++) {
            org.json.JSONArray it = items.optJSONArray(i);
            if (it == null) continue;
            String id = it.optString(0, "");
            org.json.JSONArray img = it.optJSONArray(1);
            String url = img == null ? "" : img.optString(0, "");
            if (!id.startsWith("AF1Qip") || !url.startsWith("https://lh3.googleusercontent.com/")) continue;
            // Videos carry an extra object with key "76647426": [duration ms, ...]. Up to 2 min: download the video
            // itself (720p MP4 with sound, "=m22"); longer ones stay a still picture like before.
            org.json.JSONObject extra = it.optJSONObject(it.length() - 1);
            org.json.JSONArray vid = extra == null ? null : extra.optJSONArray("76647426");
            if (vid != null && vid.optLong(0, 0) > 0 && vid.optLong(0, 0) <= 125_000) {
                String name = sha1(id) + ".mp4";
                want.put(name, url + VIDEO);
                long taken = it.optLong(2, 0), tz = it.optLong(4, 0); // taken (UTC ms) + its time-zone offset
                if (taken > 0) videoMeta.put(name, new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                        .format(new java.util.Date(taken + tz - java.util.TimeZone.getDefault().getOffset(taken))) + "||");
                continue;
            }
            want.put(sha1(id) + ".jpg", url);
        }
    }

    /** One further page of a shared album via the web app's batchexecute endpoint. */
    static org.json.JSONArray rpcPage(String albumId, String key, String token) throws Exception {
        org.json.JSONArray args = new org.json.JSONArray().put(albumId).put(token).put(org.json.JSONObject.NULL).put(key);
        org.json.JSONArray call = new org.json.JSONArray().put("snAcKc").put(args.toString())
                .put(org.json.JSONObject.NULL).put("generic");
        String freq = new org.json.JSONArray().put(new org.json.JSONArray().put(call)).toString();
        HttpURLConnection c = (HttpURLConnection) new URL(
                "https://photos.google.com/_/PhotosUi/data/batchexecute").openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setDoOutput(true);
        c.setRequestMethod("POST");
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8");
        byte[] body = ("f.req=" + java.net.URLEncoder.encode(freq, "UTF-8")).getBytes("UTF-8");
        try (java.io.OutputStream os = c.getOutputStream()) { os.write(body); }
        if (c.getResponseCode() != 200) { c.disconnect(); throw new Exception("page RPC HTTP " + c.getResponseCode()); }
        String resp = read(c);
        for (String line : resp.split("\n")) {
            if (!line.startsWith("[[\"wrb.fr\"")) continue;
            org.json.JSONArray outer = new org.json.JSONArray(line);
            for (int i = 0; i < outer.length(); i++) {
                org.json.JSONArray e = outer.optJSONArray(i);
                if (e != null && "snAcKc".equals(e.optString(1)) && !e.isNull(2))
                    return new org.json.JSONArray(e.getString(2));
            }
        }
        throw new Exception("page RPC: no data");
    }

    static String read(HttpURLConnection c) throws Exception {
        try (Reader r = new InputStreamReader(c.getInputStream(), "UTF-8")) {
            StringBuilder sb = new StringBuilder(1 << 20);
            char[] buf = new char[16384];
            int n;
            while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }

    static HttpURLConnection open(String url) throws Exception {
        // Follow redirects manually (photos.app.goo.gl -> photos.google.com/share/...).
        for (int i = 0; i < 6; i++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Accept-Language", "en");
            int code = c.getResponseCode();
            if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                url = new URL(new URL(url), c.getHeaderField("Location")).toString();
                c.disconnect();
                continue;
            }
            if (code != 200) { c.disconnect(); throw new Exception("HTTP " + code + " for " + url); }
            return c;
        }
        throw new Exception("too many redirects");
    }

    static String get(String url) throws Exception {
        HttpURLConnection c = open(url);
        try (Reader r = new InputStreamReader(c.getInputStream(), "UTF-8")) {
            StringBuilder sb = new StringBuilder(1 << 20);
            char[] buf = new char[16384];
            int n;
            while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }

    static void download(String url, File out) throws Exception {
        HttpURLConnection c = open(url);
        File tmp = new File(out.getPath() + ".part");
        try (InputStream in = c.getInputStream(); FileOutputStream fo = new FileOutputStream(tmp)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) fo.write(buf, 0, n);
        } finally {
            c.disconnect();
        }
        if (tmp.length() == 0 || !tmp.renameTo(out)) { tmp.delete(); throw new Exception("empty download"); }
    }

    static String sha1(String s) throws Exception {
        byte[] h = MessageDigest.getInstance("SHA-1").digest(s.getBytes("UTF-8"));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10; i++) sb.append(String.format("%02x", h[i]));
        return sb.toString();
    }
}
