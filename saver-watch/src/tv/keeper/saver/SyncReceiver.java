package tv.keeper.saver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Album sync triggers (runs in the ":frame" process, which exits afterwards).
 *   tv.keeper.saver.SYNC_IF_DUE  - sent by TV Keeper on its 15-min checks; syncs if the last sync is > 3 h old
 *   tv.keeper.saver.SYNC         - sync now
 *   tv.keeper.saver.ALBUM --es url "<link> [<link>...]" - set the shared album link(s) and sync now
 *   tv.keeper.saver.SITE --es url "https://<host>/tv/list?k=<TV key>"  - add the family photo site ("" removes it)
 * e.g. adb shell "am broadcast -n tv.keeper.saver/.SyncReceiver -a tv.keeper.saver.ALBUM --es url 'https://photos.app.goo.gl/...'"
 */
public class SyncReceiver extends BroadcastReceiver {
    static final long EVERY_MS = 3600_000L;

    @Override
    public void onReceive(final Context ctx, final Intent intent) {
        final String action = intent.getAction();
        if ("tv.keeper.saver.TEST_PLACE".equals(action)) { // diagnostic: --es lat <lat> --es lon <lon>
            final double lat = Double.parseDouble(intent.getStringExtra("lat")), lon = Double.parseDouble(intent.getStringExtra("lon"));
            new Thread(new Runnable() {
                public void run() {
                    Log.i(AlbumSync.TAG, "place test: geocoder present=" + android.location.Geocoder.isPresent()
                            + " osm=" + PhotoFrame.osmPlace(lat, lon) + " final=" + PhotoFrame.place(ctx, lat, lon));
                    PhotoFrame.exitFrameProcessSoon();
                }
            }).start();
            return;
        }
        if ("tv.keeper.saver.WEATHER".equals(action)) {
            Weather.prefs(ctx).edit().putString("lat", intent.getStringExtra("lat"))
                    .putString("lon", intent.getStringExtra("lon")).putLong("at", 0).apply();
            if (intent.getStringExtra("name") != null)
                Weather.prefs(ctx).edit().putString("name", intent.getStringExtra("name")).apply();
            new Thread(new Runnable() {
                public void run() {
                    Log.i(AlbumSync.TAG, "weather now: " + Weather.fetch(ctx));
                    PhotoFrame.exitFrameProcessSoon();
                }
            }).start();
            return;
        }
        if ("tv.keeper.saver.ALBUM".equals(action)) {
            String url = intent.getStringExtra("url");
            AlbumSync.prefs(ctx).edit().putString("albums", url == null ? "" : url.trim())
                    .putLong("lastSync", 0).apply();
            Log.i(AlbumSync.TAG, "album links set: " + url);
        }
        if ("tv.keeper.saver.SITE".equals(action)) { // family photo site: --es url https://<host>/tv/list?k=<TV key>
            String url = intent.getStringExtra("url");
            AlbumSync.prefs(ctx).edit().putString("site", url == null ? "" : url.trim()).putLong("lastSync", 0).apply();
            Log.i(AlbumSync.TAG, "family photo site " + (url == null || url.trim().isEmpty() ? "removed" : "set"));
        }
        // Don't hold the broadcast: Android kills a background receiver after ~60 s, and a first sync of a big album
        // takes longer. The thread keeps running; the process exits by itself when the sync is done.
        new Thread(new Runnable() {
            public void run() {
                try {
                    if ("tv.keeper.saver.TEST_PAGING".equals(action)) AlbumSync.testPaging(ctx);
                    else if ("tv.keeper.saver.AUDIT".equals(action)) AlbumSync.audit(ctx); // diagnostic, see AlbumSync
                    else if ("tv.keeper.saver.SYNC_IF_DUE".equals(action)) AlbumSync.syncIfChanged(ctx, EVERY_MS); // every 15 min
                    else AlbumSync.sync(ctx);
                } catch (Exception e) {
                    Log.e(AlbumSync.TAG, "sync failed", e);
                }
                PhotoFrame.exitFrameProcessSoon();
            }
        }).start();
    }
}
