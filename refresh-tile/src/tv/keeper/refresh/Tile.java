package tv.keeper.refresh;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/** Launcher tile that hands off to TV Keeper's Refresh action. */
public class Tile extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        try {
            startActivity(new Intent().setClassName("tv.keeper", "tv.keeper.Keeper$Refresh")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            android.widget.Toast.makeText(this, "TV Keeper is not installed", android.widget.Toast.LENGTH_LONG).show();
        }
        finish();
        // Nothing else to do in this process; don't leave it cached in RAM.
        new android.os.Handler().postDelayed(new Runnable() {
            @Override
            public void run() {
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        }, 1500);
    }
}
