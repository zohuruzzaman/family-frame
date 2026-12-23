package tv.keeper.saver;

import android.service.dreams.DreamService;
import android.view.View;
import android.view.Window;

/**
 * The photo frame as Android's own screensaver ("Settings > Device Preferences > Screen saver > Photo Frame"), for TVs
 * without the CVTE ad slideshow (e.g. Mi TV). The system starts it when the TV is idle and puts the TV to sleep after
 * its own sleep timer, as with any screensaver; any key ends it. Runs in the ":frame" process like the activity.
 */
public class Dream extends DreamService implements Frame.Host {
    private Frame frame;

    @Override
    public void onAttachedToWindow() {
        super.onAttachedToWindow();
        setInteractive(false); // any key ends the screensaver
        setFullscreen(true);
        setScreenBright(true);
        frame = new Frame(this, this);
        frame.onCreate();
    }
    @Override public void onDreamingStarted() { super.onDreamingStarted(); if (frame != null) frame.onResume(); }
    @Override public void onDreamingStopped() { if (frame != null) frame.onPause(); super.onDreamingStopped(); }
    @Override
    public void onDetachedFromWindow() {
        if (frame != null) { frame.onDestroy(); frame = null; }
        super.onDetachedFromWindow();
    }

    // Frame.Host (setContentView and finish come from DreamService)
    @Override public Window window() { return null; } // fullscreen is set above
    @Override public String takeFirst() { return null; }
}