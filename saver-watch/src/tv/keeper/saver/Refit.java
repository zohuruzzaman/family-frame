package tv.keeper.saver;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Rect;
import android.media.ExifInterface;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;

/**
 * Replaces a photo file on the TV with a version cropped to "x,y,w,h" (fractions of the photo, from the site's
 * "Crop to fit TV"; null = the whole photo) and shrunk to fit 1920x1080. Keeps the date/place EXIF (captions).
 * Only one file per photo stays on the TV.
 */
final class Refit {
    static final String TAG = "TvKeeper";
    static final String[] KEEP = {
            ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF,
            ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF,
            ExifInterface.TAG_ARTIST, ExifInterface.TAG_IMAGE_DESCRIPTION, ExifInterface.TAG_USER_COMMENT,
            ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL };

    private Refit() { }

    static boolean refit(File f, String spec) {
        Bitmap out = null;
        File tmp = new File(f.getPath() + ".tmp");
        try {
            BitmapFactory.Options b = new BitmapFactory.Options();
            b.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getPath(), b);
            int W = b.outWidth, H = b.outHeight;
            if (W <= 0 || H <= 0) return false;
            float[] c = {0f, 0f, 1f, 1f};
            if (spec != null) {
                String[] v = spec.split(",");
                for (int i = 0; i < 4; i++) c[i] = Math.max(0f, Math.min(1f, Float.parseFloat(v[i])));
            }
            ExifInterface ex = new ExifInterface(f.getPath());
            int orient = ex.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            boolean upright = orient == ExifInterface.ORIENTATION_NORMAL || orient == ExifInterface.ORIENTATION_UNDEFINED;
            if (spec == null && upright && W <= PhotoFrame.MAX_W && H <= PhotoFrame.MAX_H) return true; // already fine
            if (upright) { // decode just the region, sampled down as far as it can go while staying >= TV size
                Rect r = new Rect(Math.round(c[0] * W), Math.round(c[1] * H),
                        Math.min(W, Math.round((c[0] + c[2]) * W)), Math.min(H, Math.round((c[1] + c[3]) * H)));
                if (r.width() < 8 || r.height() < 8) return false;
                float fit = Math.min(PhotoFrame.MAX_W / (float) r.width(), PhotoFrame.MAX_H / (float) r.height());
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inSampleSize = 1;
                while (fit * o.inSampleSize * 2 <= 1f) o.inSampleSize *= 2;
                BitmapRegionDecoder dec = BitmapRegionDecoder.newInstance(f.getPath(), false);
                try { out = dec.decodeRegion(r, o); } finally { dec.recycle(); }
            } else { // rotated by EXIF: decode upright (screen-sized), then cut
                Bitmap full = PhotoFrame.decode(f);
                if (full == null) return false;
                int x = Math.round(c[0] * full.getWidth()), y = Math.round(c[1] * full.getHeight());
                int w = Math.max(8, Math.min(full.getWidth() - x, Math.round(c[2] * full.getWidth())));
                int h = Math.max(8, Math.min(full.getHeight() - y, Math.round(c[3] * full.getHeight())));
                out = Bitmap.createBitmap(full, x, y, w, h);
                if (out != full) full.recycle();
            }
            if (out == null) return false;
            float s = Math.min(1f, Math.min(PhotoFrame.MAX_W / (float) out.getWidth(), PhotoFrame.MAX_H / (float) out.getHeight()));
            if (s < 1f) {
                Bitmap sc = Bitmap.createScaledBitmap(out, Math.max(1, Math.round(out.getWidth() * s)),
                        Math.max(1, Math.round(out.getHeight() * s)), true);
                if (sc != out) out.recycle();
                out = sc;
            }
            FileOutputStream os = new FileOutputStream(tmp);
            try { out.compress(Bitmap.CompressFormat.JPEG, 90, os); } finally { os.close(); }
            ExifInterface ne = new ExifInterface(tmp.getPath());
            for (String t : KEEP) { String v = ex.getAttribute(t); if (v != null) ne.setAttribute(t, v); }
            ne.saveAttributes();
            if (!tmp.renameTo(f)) return false;
            Log.i(TAG, "refit " + f.getName() + (spec == null ? " (shrunk)" : " cropped " + spec) + " -> "
                    + out.getWidth() + "x" + out.getHeight() + ", " + f.length() / 1024 + " KB");
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "refit " + f.getName() + " failed: " + e);
            return false;
        } finally {
            if (out != null) out.recycle();
            tmp.delete();
        }
    }
}
