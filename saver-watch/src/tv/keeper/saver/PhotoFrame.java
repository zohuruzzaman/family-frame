package tv.keeper.saver;

import android.app.Activity;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;

/**
 * The photo frame as a full-screen activity: opened by the watcher when the CVTE ad slideshow appears, or by the
 * "Photo Frame" tile. The slideshow itself is in Frame (shared with Dream, Android's own screensaver).
 */
public class PhotoFrame extends Activity implements Frame.Host {
    private Frame frame;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        frame = new Frame(this, this);
        frame.onCreate();
    }
    @Override protected void onResume() { super.onResume(); frame.onResume(); }
    @Override protected void onPause() { super.onPause(); frame.onPause(); }
    @Override protected void onDestroy() { frame.onDestroy(); super.onDestroy(); }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        finish(); // any key wakes up
        return true;
    }

    // Frame.Host
    @Override public void setContentView(View v) { super.setContentView(v); }
    @Override public Window window() { return getWindow(); }
    @Override public String takeFirst() {
        String first = getIntent() == null ? null : getIntent().getStringExtra("first");
        if (first != null) getIntent().removeExtra("first");
        return first;
    }
}