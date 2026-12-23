package tv.keeper.refresh;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Second guardian. The firmware force-stops every app that is *running* when the TV enters standby, and a
 * force-stopped app gets no alarms or broadcasts (not even BOOT_COMPLETED). TV Keeper runs only seconds at a time,
 * but if it is ever caught, this receiver (which runs for milliseconds, only at wake/boot, so it is never caught)
 * re-arms it with an explicit broadcast that reaches stopped apps. TV Keeper then restores Key Mapper and the
 * photo-frame watcher as usual.
 */
public class Guard extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        ctx.sendBroadcast(new Intent("tv.keeper.ARM").setClassName("tv.keeper", "tv.keeper.Keeper")
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES | Intent.FLAG_RECEIVER_FOREGROUND));
        // Exit right away: a process still alive (even cached) at standby would be force-stopped by the firmware.
        final PendingResult p = goAsync();
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            public void run() {
                p.finish();
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        }, 500);
    }
}
