package tv.keeper.saver;

import android.content.ContextWrapper;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.view.Surface;
import android.view.TextureView;
import android.media.ExifInterface;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextClock;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Family photo frame. Shown in place of the CVTE ad slideshow (the watcher app launches it when the firmware's
 * idle timer opens its slideshow). Any key closes it. Only two downscaled bitmaps are in memory at a time.
 */
/**
 * The slideshow itself. Shown full screen by PhotoFrame (the activity: opened by the CVTE watcher or the tile) or by
 * Dream (Android's own screensaver, for TVs without the CVTE slideshow, e.g. Mi TV). Context calls go to the host.
 */
class Frame extends ContextWrapper {
    /** What shows the frame. */
    interface Host {
        void setContentView(View v);
        void finish();
        String takeFirst();               // "first" test extra (activity only)
        android.view.Window window();
    }
    final Host host;
    Frame(android.content.Context base, Host host) { super(base); this.host = host; }

    static final String TAG = "TvKeeper";
    static final long SLIDE_MS = 20_000;
    static final long FADE_MS = 1_500;
    static final int NEWEST_FIRST = 30; // newly arrived photos shown first (once), newest first
    static final int MAX_W = 1920, MAX_H = 1080;
    // Slideshows open in this process (the activity and the screensaver can overlap for a moment): the process only
    // ends when none is left. A single shared flag let a closing activity end the process under a starting screensaver.
    static final java.util.concurrent.atomic.AtomicInteger open = new java.util.concurrent.atomic.AtomicInteger();
    private boolean counted;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private ImageView front, back;
    private TextView empty, caption, weather;
    private View scrim;
    private android.widget.LinearLayout right;
    private final List<File> files = new ArrayList<>();
    private int idx;
    private Bitmap frontBmp;
    private volatile boolean running;
    private MediaPlayer player; // the video playing now (videos: up to 2 min, with sound)

    void onCreate() {
        if (host.window() != null) host.window().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        back = newImage();
        front = newImage();
        root.addView(back);
        root.addView(front);

        empty = new TextView(this);
        empty.setText("Family photos and videos will appear here\nonce they are added");
        empty.setTextColor(0xCCFFFFFF);
        empty.setTextSize(22);
        empty.setGravity(Gravity.CENTER);
        empty.setVisibility(View.GONE);
        root.addView(empty, new FrameLayout.LayoutParams(-1, -1));

        // Soft dark gradient along the bottom so the clock and caption stay readable on bright photos.
        int screenH = getResources().getDisplayMetrics().heightPixels, screenW = getResources().getDisplayMetrics().widthPixels;
        // TVs "overscan": they cut off a strip around the edges of the picture, so text keeps well clear of them.
        int sideMargin = (int) (screenW * 0.065f), bottomMargin = (int) (screenH * 0.075f);
        scrim = new View(this);
        scrim.setBackground(new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{0x99000000, 0x44000000, 0x00000000}));
        root.addView(scrim, new FrameLayout.LayoutParams(-1, (int) (screenH * 0.42f), Gravity.BOTTOM));

        // Bottom-left caption: date taken, and place (when the photo carries a location).
        caption = new TextView(this);
        caption.setTextColor(0xEEFFFFFF);
        caption.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, screenH * 0.036f);
        caption.setMaxWidth((int) (screenH * 0.42f));
        caption.setLineSpacing(0, 1.15f);
        caption.setShadowLayer(10, 0, 0, Color.BLACK);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
        cp.setMargins(sideMargin, 0, 0, bottomMargin);
        root.addView(caption, cp);

        // Bottom-right block: clock, today's date under it, then the weather. Light font, soft drop shadow.
        right = new android.widget.LinearLayout(this);
        right.setOrientation(android.widget.LinearLayout.VERTICAL);
        right.setGravity(Gravity.END);
        android.graphics.Typeface light =
                android.graphics.Typeface.create("sans-serif-light", android.graphics.Typeface.NORMAL);
        TextClock clock = new TextClock(this);
        clock.setFormat12Hour("h:mm");
        clock.setFormat24Hour("HH:mm");
        style(clock, light, screenH * 0.17f, screenH);
        TextClock today = new TextClock(this);
        today.setFormat12Hour("EEEE, d MMMM");
        today.setFormat24Hour("EEEE, d MMMM");
        style(today, null, screenH * 0.036f, screenH);
        weather = new TextView(this);
        style(weather, null, screenH * 0.030f, screenH);
        // Keep the side text clear of portrait photos (they fill the middle ~45% of the screen).
        today.setMaxWidth((int) (screenH * 0.42f));
        weather.setMaxWidth((int) (screenH * 0.47f));
        weather.setSingleLine(true);
        weather.setEllipsize(android.text.TextUtils.TruncateAt.END);
        weather.setText(Weather.place(this)); // place shows at once; the weather joins it when loaded (stable layout)
        right.addView(clock);
        right.addView(today);
        right.addView(weather);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
        lp.setMargins(0, 0, (int) (screenW * 0.047f), bottomMargin); // ~90 px: clear of overscan (54 px got cut off)
        root.addView(right, lp);
        host.setContentView(root);
        showWeather(Weather.cached(this));

        new Thread(new Runnable() {
            public void run() {
                try { AlbumSync.syncIfChanged(Frame.this, 15 * 60_000L); } catch (Exception ignored) { }
            }
        }).start();
    }

    private static void style(TextView t, android.graphics.Typeface tf, float px, int screenH) {
        t.setTextColor(0xF2FFFFFF);
        if (tf != null) t.setTypeface(tf);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, px);
        t.setIncludeFontPadding(false);
        t.setGravity(Gravity.END);
        t.setShadowLayer(Math.max(6f, px * 0.12f), 0, Math.max(2f, px * 0.025f), 0xC0000000);
    }

    private void showWeather(String w) {
        if (w == null || w.isEmpty()) return;
        weather.setText(Weather.place(this) + "  " + w);
        right.requestLayout();
    }

    /** Weather now, then every 30 min while the frame is showing (one small HTTPS request each time). */
    private final Runnable weatherTick = new Runnable() {
        public void run() {
            new Thread(new Runnable() {
                public void run() {
                    final String w = Weather.fetch(Frame.this);
                    ui.post(new Runnable() { public void run() { showWeather(w); } });
                }
            }).start();
            ui.postDelayed(this, 30 * 60_000L);
        }
    };

    /** While showing: every 2 min ask the family photo site whether anything changed; if so, sync right away. */
    private final Runnable siteTick = new Runnable() {
        public void run() {
            if (!running) return;
            new Thread(new Runnable() {
                public void run() { try { AlbumSync.syncIfChanged(Frame.this, 3600_000L); } catch (Exception ignored) { } }
            }).start();
            ui.postDelayed(this, 2 * 60_000L);
        }
    };

    private ImageView newImage() {
        ImageView v = new ImageView(this);
        v.setLayoutParams(new FrameLayout.LayoutParams(-1, -1));
        v.setAlpha(0f);
        return v;
    }

    // Once per interval the firmware re-opens its slideshow over ours for ~1 s (the watcher closes it again).
    // Survive that brief cover; finish only if something else stays on top (e.g. Home was pressed).
    private final Runnable finishIfCovered = new Runnable() {
        public void run() {
            running = false;
            ui.removeCallbacksAndMessages(null);
            host.finish();
        }
    };

    void onResume() {
        ui.removeCallbacks(finishIfCovered);
        if (!running) {
            running = true;
            if (!counted) { counted = true; open.incrementAndGet(); }
            restoreVolume(); // in case the last run was killed during a video
            ui.post(weatherTick);
            ui.postDelayed(siteTick, 2 * 60_000L);
            // Index photo dates (for "On this day") off the main thread, then start the slideshow.
            new Thread(new Runnable() {
                public void run() {
                    indexDates(Frame.this);
                    ui.post(new Runnable() { public void run() { if (running) { rescan(); next(); } } });
                }
            }).start();
        }
    }

    void onPause() {
        ui.postDelayed(finishIfCovered, 3000);
    }

    void onDestroy() {
        running = false;
        if (counted) { counted = false; open.decrementAndGet(); }
        ui.removeCallbacksAndMessages(null);
        front.setImageDrawable(null);
        back.setImageDrawable(null);
        if (frontBmp != null) { frontBmp.recycle(); frontBmp = null; }
        if (player != null) { try { player.release(); } catch (Exception ignored) { } player = null; }
        restoreVolume();
        exitFrameProcessSoon();
    }

    /**
     * The frame and the album sync run in their own ":frame" process; end it when idle so it never lingers in RAM.
     * (The watcher service lives in the main process and is not affected.)
     */
    static void exitFrameProcessSoon() {
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            public void run() {
                if (open.get() > 0 || AlbumSync.running) return;
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        }, 4000);
    }

    private boolean hasNewFiles() {
        File[] list = AlbumSync.dir(this).listFiles();
        if (list == null) return false;
        java.util.Set<String> have = new java.util.HashSet<>();
        for (File f : files) have.add(f.getName());
        for (File f : list) if ((f.getName().endsWith(".jpg") || isVideo(f)) && !have.contains(f.getName())) return true;
        return false;
    }

    private void rescan() {
        files.clear();
        addImages(AlbumSync.dir(this));                                                // family album (cloud)
        addImages(new File(Environment.getExternalStorageDirectory(), "Screensaver")); // optional local folder
        Collections.shuffle(files);
        // "On this day": photos taken on today's date in earlier years go first (still shuffled among themselves).
        android.content.SharedPreferences dates = getSharedPreferences("dates", MODE_PRIVATE);
        final String mmdd = new java.text.SimpleDateFormat("MMdd", java.util.Locale.US).format(new java.util.Date());
        final int year = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR);
        List<File> first = new ArrayList<>(), rest = new ArrayList<>();
        for (File f : files) {
            String d = dates.getString(f.getName(), "");
            (d.length() == 8 && d.endsWith(mmdd) && Integer.parseInt(d.substring(0, 4)) < year ? first : rest).add(f);
        }
        // Newly arrived photos (never shown yet) go first of all, newest first; each is shown first once.
        android.content.SharedPreferences seen = getSharedPreferences("seen", MODE_PRIVATE);
        if (!seen.getBoolean("__init", false)) { // first run: everything already here counts as seen, except the last day's
            android.content.SharedPreferences.Editor ed = seen.edit().putBoolean("__init", true);
            long dayAgo = System.currentTimeMillis() - 86400_000L;
            for (File f : files) if (f.lastModified() < dayAgo) ed.putBoolean(f.getName(), true);
            ed.apply();
        }
        List<File> fresh = new ArrayList<>();
        for (File f : files) if (!seen.getBoolean(f.getName(), false)) fresh.add(f);
        Collections.sort(fresh, new java.util.Comparator<File>() {
            public int compare(File a, File b) { return Long.compare(b.lastModified(), a.lastModified()); }
        });
        // Only the 30 most recently arrived go first; any older new photos just join the random mix.
        if (fresh.size() > NEWEST_FIRST) fresh = new ArrayList<>(fresh.subList(0, NEWEST_FIRST));
        first.removeAll(fresh);
        rest.removeAll(fresh);
        files.clear();
        files.addAll(fresh);
        files.addAll(first);
        files.addAll(rest);
        idx = 0;
        empty.setVisibility(files.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void addImages(File dir) {
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            String n = f.getName().toLowerCase();
            if (f.isFile() && (n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png")
                    || n.endsWith(".webp") || isVideo(f))) files.add(f);
        }
    }

    private void next() {
        if (!running) return;
        if (files.isEmpty()) {
            ui.postDelayed(new Runnable() { public void run() { rescan(); next(); } }, SLIDE_MS);
            return;
        }
        if (idx >= files.size()) rescan(); // new pass: pick up newly synced photos, reshuffle
        // Every 5 photos, look for photos synced since this pass began; if any, restart the order so they come next.
        if (idx > 0 && idx % 5 == 0 && hasNewFiles()) rescan();
        // Test hook: "adb shell am start -n tv.keeper.saver/.PhotoFrame --es first <file name>" shows that file first.
        String first = host.takeFirst();
        File pick = null;
        if (first != null) {
            File ff = new File(AlbumSync.dir(this), first);
            if (ff.exists()) pick = ff;
        }
        final File f = pick != null ? pick : files.get(idx++ % files.size());
        getSharedPreferences("seen", MODE_PRIVATE).edit().putBoolean(f.getName(), true).apply();
        if (isVideo(f)) {
            new Thread(new Runnable() {
                public void run() {
                    final String text = describeVideo(Frame.this, f);
                    ui.post(new Runnable() { public void run() { if (running) playVideo(f, text); } });
                }
            }).start();
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                final Bitmap bmp = decode(f);
                final String text = bmp != null ? describe(Frame.this, f) : null;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!running) { if (bmp != null) bmp.recycle(); return; }
                        if (bmp != null) {
                            show(bmp, getSharedPreferences("cropdone", MODE_MULTI_PROCESS).contains(f.getName()));
                            caption.animate().cancel();
                            caption.setAlpha(0f);
                            caption.setText(text == null ? "" : text);
                            caption.animate().alpha(1f).setDuration(FADE_MS).start();
                        }
                        ui.postDelayed(new Runnable() { public void run() { next(); } },
                                bmp != null ? SLIDE_MS : 500);
                    }
                });
            }
        }).start();
    }

    static boolean isVideo(File f) {
        String n = f.getName().toLowerCase();
        return n.endsWith(".mp4") || n.endsWith(".webm");
    }

    /**
     * Plays one video, with sound, from start to end, then moves on. It fades in over the current photo on its own
     * TextureView; the next photo then fades in over its last frame. Never longer than 2.5 min (safety).
     */
    private void playVideo(final File f, final String text) {
        final TextureView tv = new TextureView(this);
        // The video sits on its own black backdrop (a TextureView is see-through where the picture doesn't reach,
        // e.g. beside a portrait video), and the backdrop + video fade in together over the last photo.
        final FrameLayout box = new FrameLayout(this);
        box.setBackgroundColor(Color.BLACK);
        box.setAlpha(0f);
        box.addView(tv, new FrameLayout.LayoutParams(-1, -1));
        root.addView(box, new FrameLayout.LayoutParams(-1, -1));
        overlaysToFront();
        final MediaPlayer mp = new MediaPlayer();
        player = mp;
        // Edits from the site (prefs "vedit"): "mute|start ms|end ms" - sound off, and/or play only a part.
        final boolean muted;
        final int startMs, endMs;
        {
            String[] ve = getSharedPreferences("vedit", MODE_MULTI_PROCESS).getString(f.getName(), "0|0|0").split("\\|");
            boolean m = false; int s = 0, e = 0;
            try { m = "1".equals(ve[0]); s = Integer.parseInt(ve[1]); e = Integer.parseInt(ve[2]); } catch (Exception ignored) { }
            muted = m; startMs = Math.max(0, s); endMs = e > s ? e : 0;
        }
        Log.i(TAG, "video " + f.getName() + (muted ? " sound off" : "") + (startMs > 0 || endMs > 0 ? " trim " + startMs + "-" + endMs + " ms" : ""));
        final boolean[] state = {false, false}; // ended, failed
        final Runnable end = new Runnable() {
            public void run() {
                if (state[0]) return;
                state[0] = true;
                ui.removeCallbacks(this);
                try { Log.i(TAG, "video stopped at " + mp.getCurrentPosition() + " ms"); } catch (Exception ignored) { }
                try { mp.release(); } catch (Exception ignored) { }
                if (player == mp) player = null;
                restoreVolume();
                ui.postDelayed(new Runnable() { public void run() { root.removeView(box); } }, FADE_MS + 3000); // once covered
                if (running) ui.postDelayed(new Runnable() { public void run() { next(); } }, state[1] ? 500 : 0);
            }
        };
        tv.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                try {
                    mp.setSurface(new Surface(st));
                    mp.setDataSource(f.getPath());
                    final boolean[] shown = {false};
                    if (muted || startMs > 0) mp.setVolume(0f, 0f); else { mp.setVolume(1f, 1f); forceVideoVolume(); } // TV at 15 %
                    final Runnable reveal = new Runnable() { public void run() { // fade the video in + its caption
                        if (state[0] || shown[0]) return;
                        shown[0] = true;
                        try { Log.i(TAG, "video showing from " + mp.getCurrentPosition() + " ms"); } catch (Exception ignored) { }
                        box.animate().alpha(1f).setDuration(FADE_MS).start();
                        caption.animate().cancel();
                        caption.setAlpha(0f);
                        caption.setText(text == null ? "" : text);
                        caption.animate().alpha(1f).setDuration(FADE_MS).start();
                    } };
                    final Runnable go = new Runnable() { public void run() {
                        if (state[0]) return;
                        mp.start();
                        ui.postDelayed(new Runnable() { // follow volume changes; stop at the trim end
                            public void run() {
                                if (state[0]) return;
                                if (muted || !shown[0]) mp.setVolume(0f, 0f); else { mp.setVolume(1f, 1f); if (forcedVol < 0) forceVideoVolume(); }
                                try { if (endMs > 0 && shown[0] && mp.getCurrentPosition() >= endMs) { end.run(); return; } } catch (Exception ignored) { }
                                ui.postDelayed(this, 250);
                            }
                        }, 250);
                        if (startMs <= 0) { reveal.run(); return; }
                        // Trimmed start: play hidden and silent, jump to the start point as soon as the player knows the length,
                        // then fade in.
                        ui.post(new Runnable() {
                            boolean sought; int tries;
                            public void run() {
                                if (state[0] || shown[0]) return;
                                try {
                                    int d = mp.getDuration();
                                    if (!sought && d > 0) { mp.seekTo(startMs, MediaPlayer.SEEK_CLOSEST); sought = true; }
                                    // Videos recorded in a phone browser carry no length, so the player can't jump in them:
                                    // they play on hidden + silent (the last photo stays up) until the start point.
                                    else if (mp.getCurrentPosition() >= startMs - 300) { reveal.run(); return; }
                                } catch (Exception ignored) { }
                                if (++tries > (startMs + 4000) / 100) { reveal.run(); return; }
                                ui.postDelayed(this, 100);
                            }
                        });
                    } };
                    mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() { public void onPrepared(MediaPlayer p) {
                        if (state[0]) return;
                        fitVideo(tv, mp.getVideoWidth(), mp.getVideoHeight());
                        go.run();
                    } });
                    mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() { public void onCompletion(MediaPlayer p) { end.run(); } });
                    mp.setOnErrorListener(new MediaPlayer.OnErrorListener() { public boolean onError(MediaPlayer p, int what, int extra) {
                        Log.w(TAG, "can't play video " + f.getName() + " (" + what + "/" + extra + ")");
                        state[1] = true;
                        end.run();
                        return true;
                    } });
                    mp.prepareAsync();
                } catch (Exception e) {
                    Log.w(TAG, "can't play video " + f.getName() + ": " + e);
                    state[1] = true;
                    end.run();
                }
            }
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) { }
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) { return true; }
            public void onSurfaceTextureUpdated(SurfaceTexture st) { }
        });
        ui.postDelayed(end, 150_000L);
    }

    static final int VIDEO_VOLUME = 15; // % of the TV's volume scale: videos with sound always play at this level

    // While a video with sound plays, the TV's own volume is set to VIDEO_VOLUME % (whatever it was before, e.g. 50-70 %),
    // and put back afterwards: when the video ends, the slideshow closes, or (if the app was killed) on its next start.
    // If someone changed the volume meanwhile, their setting is kept. Saved in prefs "vol" as "before|forced".
    private int savedVol = -1, forcedVol = -1;

    private void forceVideoVolume() {
        try {
            android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
            int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
            int cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
            int target = Math.max(1, Math.round(max * VIDEO_VOLUME / 100f));
            if (savedVol < 0) savedVol = cur;
            forcedVol = target;
            getSharedPreferences("vol", MODE_PRIVATE).edit().putString("v", savedVol + "|" + forcedVol).commit();
            if (cur != target) am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, target, 0);
            Log.i(TAG, "video volume " + target + "/" + max + " (TV was " + savedVol + ")");
        } catch (Exception e) { Log.w(TAG, "can't set video volume: " + e); }
    }

    private void restoreVolume() {
        android.content.SharedPreferences sp = getSharedPreferences("vol", MODE_PRIVATE);
        int before = savedVol, forced = forcedVol;
        if (before < 0) { // left over from a run that was killed mid-video
            String[] v = sp.getString("v", "").split("\\|");
            try { before = Integer.parseInt(v[0]); forced = Integer.parseInt(v[1]); } catch (Exception e) { return; }
        }
        savedVol = forcedVol = -1;
        sp.edit().remove("v").commit();
        try {
            android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
            int cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
            if (cur == forced && before >= 0 && before != cur) {
                am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, before, 0);
                Log.i(TAG, "volume back to " + before);
            }
        } catch (Exception e) { Log.w(TAG, "can't restore volume: " + e); }
    }
    /** Same rule as photos: landscape videos fill the screen (center crop); portrait/very wide ones are shown whole. */
    private void fitVideo(TextureView tv, int vw, int vh) {
        float W = root.getWidth(), H = root.getHeight();
        if (vw <= 0 || vh <= 0 || W <= 0 || H <= 0) return;
        float ar = vw / (float) vh;
        float s = ar > 1.05f && ar <= 2.4f ? Math.max(W / vw, H / vh) : Math.min(W / vw, H / vh);
        Matrix m = new Matrix();
        m.setScale(vw * s / W, vh * s / H, W / 2f, H / 2f);
        tv.setTransform(m);
    }

    private void overlaysToFront() {
        scrim.bringToFront();
        empty.bringToFront();
        caption.bringToFront();
        right.bringToFront();
    }

    /** Caption for a video: date and place come from the family photo site (prefs "vmeta": "yyyy-mm-dd|lat|lon"). */
    static String describeVideo(android.content.Context ctx, File f) {
        try {
            String[] v = ctx.getSharedPreferences("vmeta", MODE_PRIVATE).getString(f.getName(), "||").split("\\|", -1);
            java.util.Date d = v[0].length() == 10
                    ? new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).parse(v[0]) : null;
            boolean ll = v.length > 2 && !v[1].isEmpty() && !v[2].isEmpty();
            return caption(ctx, d, ll, ll ? Double.parseDouble(v[1]) : 0, ll ? Double.parseDouble(v[2]) : 0);
        } catch (Exception e) {
            return null;
        }
    }

    /** "5 February 2026" (+ "On this day, N years ago") + place name on the next line. */
    static String caption(android.content.Context ctx, java.util.Date d, boolean hasPlace, double lat, double lon) {
        StringBuilder sb = new StringBuilder();
        if (d != null) {
            sb.append(new java.text.SimpleDateFormat("d MMMM yyyy", java.util.Locale.ENGLISH).format(d));
            java.util.Calendar now = java.util.Calendar.getInstance(), then = java.util.Calendar.getInstance();
            then.setTime(d);
            int years = now.get(java.util.Calendar.YEAR) - then.get(java.util.Calendar.YEAR);
            if (years > 0 && now.get(java.util.Calendar.MONTH) == then.get(java.util.Calendar.MONTH)
                    && now.get(java.util.Calendar.DAY_OF_MONTH) == then.get(java.util.Calendar.DAY_OF_MONTH))
                sb.append("\nOn this day, ").append(years).append(years == 1 ? " year ago" : " years ago");
        }
        if (hasPlace) {
            String place = place(ctx, lat, lon);
            if (place != null) sb.append(sb.length() > 0 ? "\n" : "").append(place);
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    private void show(Bitmap bmp, boolean cropped) {
        // Landscape photos (incl. 4:3 and 3:2) fill the whole screen, trimming a little top/bottom; portraits and very
        // wide panoramas are shown whole on black.
        float ar = bmp.getWidth() / (float) bmp.getHeight();
        back.setScaleType(ar > 1.05f && ar <= 2.4f ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER);
        back.setImageBitmap(bmp);
        back.setScaleX(1f);
        back.setScaleY(1f);
        back.setAlpha(0f);
        float z = cropped ? 1f : 1.06f; // a photo cropped on the site is shown exactly as framed (no slow zoom)
        back.animate().alpha(1f).scaleX(z).scaleY(z).setDuration(FADE_MS).start();
        final Bitmap old = frontBmp;
        final ImageView oldView = front;
        oldView.animate().alpha(0f).setDuration(FADE_MS).withEndAction(new Runnable() {
            @Override
            public void run() {
                oldView.setImageDrawable(null);
                if (old != null) old.recycle();
            }
        }).start();
        ImageView t = front; front = back; back = t;
        front.bringToFront();
        frontBmp = bmp;
        overlaysToFront();
    }

    /** Caches each photo's date taken as yyyyMMdd (prefs "dates"), reading EXIF only for photos not seen before. */
    static void indexDates(android.content.Context ctx) {
        android.content.SharedPreferences sp = ctx.getSharedPreferences("dates", MODE_PRIVATE);
        android.content.SharedPreferences.Editor ed = null;
        File[] list = AlbumSync.dir(ctx).listFiles();
        if (list == null) return;
        android.content.SharedPreferences vm = ctx.getSharedPreferences("vmeta", MODE_PRIVATE);
        for (File f : list) {
            if (sp.contains(f.getName())) continue;
            String v = "";
            if (isVideo(f)) { // date from the site (yyyy-mm-dd|...)
                String m = vm.getString(f.getName(), "");
                if (m.length() >= 10 && m.charAt(4) == '-') v = m.substring(0, 4) + m.substring(5, 7) + m.substring(8, 10);
                if (ed == null) ed = sp.edit();
                ed.putString(f.getName(), v);
                continue;
            }
            try {
                String dt = new ExifInterface(f.getPath()).getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL);
                if (dt != null && dt.length() >= 10) v = dt.substring(0, 4) + dt.substring(5, 7) + dt.substring(8, 10);
            } catch (Exception ignored) { }
            if (ed == null) ed = sp.edit();
            ed.putString(f.getName(), v);
        }
        if (ed != null) ed.apply();
    }

    /**
     * "5 February 2026" + place name. Date comes from EXIF (Google keeps it in resized copies); place comes from EXIF
     * GPS, which Google only keeps when the album owner turns off "Hide photo location data". Place names are looked
     * up once (Android Geocoder) and cached.
     */
    static String describe(android.content.Context ctx, File f) {
        try {
            ExifInterface ex = new ExifInterface(f.getPath());
            String dt = ex.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL);
            if (dt == null) dt = ex.getAttribute(ExifInterface.TAG_DATETIME);
            java.util.Date d = dt != null && dt.length() >= 10
                    ? new java.text.SimpleDateFormat("yyyy:MM:dd", java.util.Locale.US).parse(dt.substring(0, 10)) : null;
            float[] ll = new float[2];
            boolean has = ex.getLatLong(ll);
            return caption(ctx, d, has, ll[0], ll[1]);
        } catch (Exception e) {
            return null;
        }
    }

    static String place(android.content.Context ctx, double lat, double lon) {
        android.content.SharedPreferences sp = ctx.getSharedPreferences("places", MODE_PRIVATE);
        String key = String.format(java.util.Locale.US, "%.3f,%.3f", lat, lon);
        String cached = sp.getString(key, null);
        if (cached != null) return cached.isEmpty() ? null : cached;
        String name = null;
        try { // 1) Android's own geocoder (Google services; may not work on this TV's old version)
            if (android.location.Geocoder.isPresent()) {
                List<android.location.Address> r = new android.location.Geocoder(ctx, java.util.Locale.ENGLISH)
                        .getFromLocation(lat, lon, 1);
                if (r != null && !r.isEmpty()) {
                    android.location.Address a = r.get(0);
                    String city = a.getLocality() != null ? a.getLocality()
                            : a.getSubAdminArea() != null ? a.getSubAdminArea() : a.getAdminArea();
                    name = join(city, a.getCountryName());
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "geocoder: " + e);
        }
        if (name == null) name = osmPlace(lat, lon); // 2) OpenStreetMap (free, no key)
        if (name == null) return null;           // offline: try again next time
        sp.edit().putString(key, name).apply();  // each spot is looked up once
        Log.i(TAG, "place for photo: " + name);
        return name;
    }

    static String join(String city, String country) {
        if (city != null && country != null && !city.equals(country)) return city + ", " + country;
        return city != null ? city : country;
    }

    /** Reverse geocoding via OpenStreetMap Nominatim (city level). Only the coordinates are sent. */
    static String osmPlace(double lat, double lon) {
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new java.net.URL(String.format(java.util.Locale.US,
                    "https://nominatim.openstreetmap.org/reverse?format=jsonv2&zoom=10&accept-language=en&lat=%.5f&lon=%.5f",
                    lat, lon)).openConnection();
            c.setRequestProperty("User-Agent", "Family-Frame/1.0 (Android TV photo frame)");
            c.setConnectTimeout(15000);
            c.setReadTimeout(15000);
            StringBuilder sb = new StringBuilder();
            try (java.io.Reader r = new java.io.InputStreamReader(c.getInputStream(), "UTF-8")) {
                char[] buf = new char[4096];
                int n;
                while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
            }
            org.json.JSONObject a = new org.json.JSONObject(sb.toString()).optJSONObject("address");
            if (a == null) return null;
            String city = null;
            for (String k : new String[]{"city", "town", "village", "municipality", "county", "state_district", "state"}) {
                if (a.has(k)) { city = a.optString(k); break; }
            }
            return join(city, a.has("country") ? a.optString("country") : null);
        } catch (Exception e) {
            Log.w(TAG, "osm place: " + e);
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Decodes at (at most) screen resolution and applies EXIF rotation. */
    static Bitmap decode(File f) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getPath(), o);
            if (o.outWidth <= 0) return null;
            int sample = 1;
            while (o.outWidth / (sample * 2) >= MAX_W || o.outHeight / (sample * 2) >= MAX_H) sample *= 2;
            o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            o.inPreferredConfig = Bitmap.Config.RGB_565; // half the memory of ARGB_8888
            Bitmap b = BitmapFactory.decodeFile(f.getPath(), o);
            if (b == null) return null;
            int rot = 0;
            try {
                switch (new ExifInterface(f.getPath()).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    case ExifInterface.ORIENTATION_ROTATE_90: rot = 90; break;
                    case ExifInterface.ORIENTATION_ROTATE_180: rot = 180; break;
                    case ExifInterface.ORIENTATION_ROTATE_270: rot = 270; break;
                }
            } catch (Exception ignored) { }
            if (rot != 0) {
                Matrix m = new Matrix();
                m.postRotate(rot);
                Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
                if (r != b) b.recycle();
                b = r;
            }
            return b;
        } catch (Throwable t) {
            Log.w(TAG, "can't decode " + f, t);
            return null;
        }
    }
}
