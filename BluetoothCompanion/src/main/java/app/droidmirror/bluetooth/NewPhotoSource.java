package app.droidmirror.bluetooth;

import android.Manifest;
import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;

/**
 * Which new photos are sent to the computer clipboard, and the MediaStore reader used when the
 * app holds full photo access. Without it, the Shizuku clipboard helper reads fixed folders.
 */
final class NewPhotoSource {
    static final int SCREENSHOTS = 1, CAMERA = 2, ANY = 4;
    static final String PREFS = "ready";
    static final String KEY_SCREENSHOTS = "sendScreenshots", KEY_CAMERA = "sendCameraPhotos", KEY_ANY = "sendAllPhotos";
    private NewPhotoSource() {}

    static int scopes(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return (prefs.getBoolean(KEY_SCREENSHOTS, true) ? SCREENSHOTS : 0)
            | (prefs.getBoolean(KEY_CAMERA, false) ? CAMERA : 0)
            | (prefs.getBoolean(KEY_ANY, false) ? ANY : 0);
    }
    static String permission() {
        return Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_IMAGES : Manifest.permission.READ_EXTERNAL_STORAGE;
    }
    /** Full photo access only; "selected photos" access would never include new photos. */
    static boolean granted(Context context) {
        return context.checkSelfPermission(permission()) == PackageManager.PERMISSION_GRANTED;
    }

    /** Newest finished image within scopes as JSON, "" when none, null when unreadable. MediaStore hides pending rows. */
    static String latest(Context context, int scopes) {
        String[] projection = { MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.SIZE };
        String selection = null;
        ArrayList<String> args = new ArrayList<>();
        if ((scopes & ANY) == 0) {
            String column = Build.VERSION.SDK_INT >= 29 ? MediaStore.Images.Media.RELATIVE_PATH : MediaStore.Images.Media.DATA;
            ArrayList<String> clauses = new ArrayList<>();
            if ((scopes & SCREENSHOTS) != 0) { clauses.add(column + " LIKE ?"); args.add(Build.VERSION.SDK_INT >= 29 ? "%Screenshots/" : "%/Screenshots/%"); }
            if ((scopes & CAMERA) != 0) { clauses.add(column + " LIKE ?"); args.add(Build.VERSION.SDK_INT >= 29 ? "DCIM/Camera/" : "%/DCIM/Camera/%"); }
            if (clauses.isEmpty()) return "";
            selection = String.join(" OR ", clauses);
        }
        try (Cursor cursor = context.getContentResolver().query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection, selection, args.toArray(new String[0]), MediaStore.Images.Media._ID + " DESC")) {
            if (cursor == null) return null;
            if (!cursor.moveToFirst()) return "";
            long id = cursor.getLong(0);
            String name = cursor.isNull(1) ? "Photo.jpg" : cursor.getString(1);
            long size = cursor.isNull(2) ? -1 : cursor.getLong(2);
            Uri uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
            return new JSONObject().put("source", "media:" + scopes).put("uri", uri.toString()).put("name", name)
                .put("size", size).put("order", id).toString();
        } catch (Exception failure) {
            android.util.Log.w("DroidMirrorClipboard", "MediaStore photo query failed", failure);
            return null;
        }
    }

    static byte[] read(Context context, String uri, long size) {
        if (!ClipboardFilePolicy.allowed(size)) return null;
        try (InputStream input = context.getContentResolver().openInputStream(Uri.parse(uri))) {
            if (input == null) return null;
            ByteArrayOutputStream data = new ByteArrayOutputStream((int) size);
            byte[] buffer = new byte[65_536];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (data.size() + count > size) return null;
                data.write(buffer, 0, count);
            }
            return data.size() == size ? data.toByteArray() : null;
        } catch (Exception failure) {
            android.util.Log.w("DroidMirrorClipboard", "MediaStore photo read failed", failure);
            return null;
        }
    }
}
