package tv.keeper.saver;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.InputStreamReader;
import java.io.Reader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

/**
 * Current weather for the photo frame from Open-Meteo (free, no account or key; only the city's coordinates are sent).
 * Location defaults to Dhaka, Bangladesh; change it with:
 *   adb shell am broadcast -n tv.keeper.saver/.SyncReceiver -a tv.keeper.saver.WEATHER --es lat 23.81 --es lon 90.41 --es name Dhaka
 */
public class Weather {
    static final String TAG = "TvKeeper";
    static final double DEFAULT_LAT = 23.8103, DEFAULT_LON = 90.4125; // Dhaka
    static final long MAX_AGE_MS = 3 * 3600_000L; // don't show a reading older than this

    static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("weather", Context.MODE_PRIVATE);
    }

    /** Place name shown before the weather (default "Dhaka"; set with --es name ... on the WEATHER broadcast). */
    static String place(Context ctx) {
        return prefs(ctx).getString("name", "Dhaka");
    }

    /** Last reading if it is recent enough, else null. */
    static String cached(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        if (System.currentTimeMillis() - sp.getLong("at", 0) > MAX_AGE_MS) return null;
        return sp.getString("text", null);
    }

    /** Blocking. Returns e.g. "⛅  24°C  Partly cloudy", or the cached reading when offline. */
    static String fetch(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        double lat = Double.parseDouble(sp.getString("lat", String.valueOf(DEFAULT_LAT)));
        double lon = Double.parseDouble(sp.getString("lon", String.valueOf(DEFAULT_LON)));
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(String.format(Locale.US,
                    "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f"
                            + "&current=temperature_2m,weather_code&timezone=auto", lat, lon)).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(15000);
            StringBuilder sb = new StringBuilder();
            try (Reader r = new InputStreamReader(c.getInputStream(), "UTF-8")) {
                char[] buf = new char[4096];
                int n;
                while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
            }
            org.json.JSONObject cur = new org.json.JSONObject(sb.toString()).getJSONObject("current");
            long temp = Math.round(cur.getDouble("temperature_2m"));
            String text = describe(cur.getInt("weather_code"), temp);
            sp.edit().putString("text", text).putLong("at", System.currentTimeMillis()).apply();
            return text;
        } catch (Exception e) {
            Log.w(TAG, "weather: " + e);
            return cached(ctx);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** WMO weather code -> icon + words. */
    static String describe(int code, long temp) {
        String icon, words;
        if (code == 0) { icon = "☀️"; words = "Clear"; }
        else if (code <= 2) { icon = "⛅"; words = "Some clouds"; }
        else if (code == 3) { icon = "☁️"; words = "Cloudy"; }
        else if (code == 45 || code == 48) { icon = "🌫️"; words = "Fog"; }
        else if (code >= 51 && code <= 57) { icon = "🌦️"; words = "Drizzle"; }
        else if (code >= 61 && code <= 67) { icon = "🌧️"; words = "Rain"; }
        else if (code >= 71 && code <= 77) { icon = "❄️"; words = "Snow"; }
        else if (code >= 80 && code <= 82) { icon = "🌦️"; words = "Showers"; }
        else if (code >= 95) { icon = "⛈️"; words = "Storms"; }
        else { icon = "🌡️"; words = ""; }
        return icon + "  " + temp + "°C" + (words.isEmpty() ? "" : "  " + words);
    }
}
