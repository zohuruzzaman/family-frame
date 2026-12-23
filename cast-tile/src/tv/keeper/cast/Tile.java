package tv.keeper.cast;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

/** "Cast to TV" tile: opens TV Keeper's Chromecast + AirPlay switch. */
public class Tile extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        try {
            startActivity(new Intent().setClassName("tv.keeper", "tv.keeper.Keeper$Cast")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
        } catch (Exception e) {
            Toast.makeText(this, "TV Keeper is missing", Toast.LENGTH_LONG).show();
        }
        finish();
    }
}