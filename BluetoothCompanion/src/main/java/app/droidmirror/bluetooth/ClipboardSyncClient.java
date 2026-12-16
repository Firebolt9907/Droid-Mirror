package app.droidmirror.bluetooth;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import org.json.JSONObject;
import rikka.shizuku.Shizuku;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Serialized clipboard state machine owned by BlePeripheral session. */
public final class ClipboardSyncClient implements AutoCloseable {
    private static final String TAG = "DroidMirrorClipboard";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ScheduledExecutorService work = Executors.newSingleThreadScheduledExecutor();
    private final Consumer<JSONObject> events;
    private final Shizuku.UserServiceArgs args;
    private final ClipboardFileTransfer files;
    private final boolean filesEnabled;
    private volatile IClipboardBridge remote;
    private volatile boolean closed;
    private boolean binding;
    private final java.util.Set<String> cancelledFiles = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.ArrayDeque<String> cancelledOrder = new java.util.ArrayDeque<>();
    private final ClipboardChangeTracker changes = new ClipboardChangeTracker();
    private final ScreenshotWatcher screenshots = new ScreenshotWatcher();
    private String screenshotKey;
    private byte[] screenshotData;
    private final Context context;
    /** Set by the MediaStore observer; the worker checks screenshots only after a change. */
    private volatile boolean screenshotChanged;
    private final android.database.ContentObserver screenshotObserver = new android.database.ContentObserver(main) {
        @Override public void onChange(boolean selfChange) { screenshotChanged = true; }
    };
    private String lastStatus = "";

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            binding = false;
            if (closed) { unbind(); return; }
            Log.i(TAG, "Shizuku service connected: " + binder);
            remote = IClipboardBridge.Stub.asInterface(binder);
            try {
                binder.linkToDeath(() -> main.post(() -> {
                    Log.w(TAG, "Shizuku service died");
                    remote = null; status("unavailable");
                }), 0);
            } catch (android.os.RemoteException ignored) {}
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            Log.w(TAG, "Shizuku service disconnected");
            remote = null; binding = false; status("unavailable");
        }
    };

    public ClipboardSyncClient(Context context, boolean filesEnabled, boolean bulkEnabled, Consumer<JSONObject> events) {
        this.events = events;
        this.filesEnabled = filesEnabled;
        this.context = context.getApplicationContext();
        if (filesEnabled) {
            // Registering needs no permission; it only signals that a media row changed.
            try { this.context.getContentResolver().registerContentObserver(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, screenshotObserver); }
            catch (RuntimeException failure) { Log.w(TAG, "Screenshot observer unavailable", failure); }
        }
        this.files = new ClipboardFileTransfer(context, event -> main.post(() -> { if (!closed && !cancelledFiles.contains(event.optString("id"))) events.accept(event); }), android.os.SystemClock::elapsedRealtime, bulkEnabled ? 32 : ClipboardFilePolicy.WINDOW, value -> Log.i(TAG, value));
        this.args = new Shizuku.UserServiceArgs(new ComponentName(context.getPackageName(), ClipboardBridgeService.class.getName()))
            .daemon(false)
            .processNameSuffix("clipboard_bridge")
            .debuggable(false)
            .version(44);
        Log.i(TAG, "ClipboardSyncClient started, filesEnabled=" + filesEnabled);
        main.post(this::connect);
        work.scheduleWithFixedDelay(this::poll, 0, 750, TimeUnit.MILLISECONDS);
    }
    private void connect() {
        if (closed) return;
        if (!binding && remote == null && ShizukuDisplayClient.authorized()) {
            binding = true;
            try { Shizuku.bindUserService(args, connection); }
            catch (RuntimeException failure) {
                Log.w(TAG, "Shizuku.bindUserService failed", failure);
                binding = false;
            }
            main.postDelayed(() -> {
                if (!closed && remote == null) { unbind(); binding = false; }
            }, 10000);
        }
        main.postDelayed(this::connect, 5000);
    }
    private void emit(String type, String key, Object value) {
        try {
            JSONObject event = new JSONObject().put("type", type).put(key, value);
            main.post(() -> { if (!closed) events.accept(event); });
        } catch (org.json.JSONException ignored) {}
    }
    private void status(String status) {
        if (!status.equals(lastStatus)) { lastStatus = status; emit("clipboardStatus", "status", status); }
    }
    private void poll() {
        if (closed) return;
        try {
            IClipboardBridge service = remote;
            if (service == null || !ShizukuDisplayClient.authorized()) {
                files.reset(); changes.reset(); resetScreenshots(); status("unavailable"); return;
            }
            String text = service.readText();
            // Rebaseline after lock or sensitive content.
            // Reconnecting never sends the phone's pre-existing clipboard.
            String availability = service.getStatus();
            if ("ready".equals(availability)) {
                if (filesEnabled) {
                    try { files.poll(service); } catch (Throwable failure) {
                        Log.w(TAG, "files.poll error", failure);
                        files.reset();
                    }
                    try { pollScreenshot(service); } catch (Throwable failure) {
                        Log.w(TAG, "screenshot poll error", failure);
                        resetScreenshots();
                    }
                }
                if (changes.sample(text)) emit("clipboard", "text", text);
            } else { files.reset(); changes.reset(); resetScreenshots(); }
            status(availability);
        } catch (android.os.RemoteException | RuntimeException failure) {
            Log.w(TAG, "remote error during poll", failure);
            remote = null; files.reset(); changes.reset(); resetScreenshots(); status("unavailable");
            main.post(() -> { unbind(); binding = false; });
        } catch (Throwable failure) {
            Log.e(TAG, "unexpected error during poll", failure);
        }
    }
    private void resetScreenshots() { screenshots.reset(); screenshotKey = null; screenshotData = null; }
    /**
     * New screenshots/photos (per NewPhotoSource scopes) go straight to the Mac clipboard; the phone clipboard is left alone.
     * Runs only to take a baseline, after a MediaStore change, or while a send is waiting.
     */
    private void pollScreenshot(IClipboardBridge service) throws Exception {
        if (screenshots.sampled() && !screenshotChanged && screenshotKey == null) return;
        screenshotChanged = false;
        int scopes = NewPhotoSource.scopes(context);
        if (scopes == 0) { resetScreenshots(); return; }
        // "Any photo" needs photo access; the Shizuku helper only reads the screenshot and camera folders.
        boolean media = NewPhotoSource.granted(context);
        JSONObject shot = screenshots.sample(media ? NewPhotoSource.latest(context, scopes) : service.latestImage(scopes & ~NewPhotoSource.ANY));
        if (shot == null) { screenshotKey = null; screenshotData = null; return; }
        String name = shot.getString("name");
        long size = shot.getLong("size");
        String key = shot.optString("source") + "|" + shot.optLong("order");
        if (!key.equals(screenshotKey)) {
            screenshotKey = key;
            screenshotData = shot.has("uri")
                ? NewPhotoSource.read(context, shot.getString("uri"), size)
                : readScreenshot(service, shot.getString("path"), shot.getLong("modified"), size);
        }
        if (screenshotData == null) {
            Log.w(TAG, "New photo unreadable or too large: " + name);
            screenshots.done(shot); screenshotKey = null; return;
        }
        if (files.offer(name, screenshotData, service)) {
            Log.i(TAG, "New photo sent to computer clipboard via " + shot.optString("source") + ": " + name + " bytes=" + screenshotData.length);
            screenshots.done(shot); screenshotKey = null; screenshotData = null;
        } else {
            screenshots.retry(shot); // screenshotKey stays set, so the next poll retries with the cached bytes.
        }
    }
    private static byte[] readScreenshot(IClipboardBridge service, String path, long modified, long size) throws android.os.RemoteException {
        if (!ClipboardFilePolicy.allowed(size)) return null;
        java.io.ByteArrayOutputStream data = new java.io.ByteArrayOutputStream((int) size);
        while (true) {
            byte[] part = service.readImageChunk(path, modified, data.size());
            if (part == null || data.size() + part.length > size) return null;
            if (part.length == 0) break;
            data.write(part, 0, part.length);
        }
        return data.size() == size ? data.toByteArray() : null;
    }
    public void bulkFailed() {
        if (closed || !filesEnabled) return;
        try { work.execute(() -> { if (!closed) files.bulkFailed(); }); }
        catch (java.util.concurrent.RejectedExecutionException ignored) {}
    }
    public void canReplayFile(String id, Consumer<Boolean> done) {
        try { work.execute(() -> {
            boolean allowed = false;
            try { allowed = !closed && !cancelledFiles.contains(id) && remote != null && files.canReplay(id, remote); }
            catch (Exception ignored) {}
            final boolean result = allowed;
            main.post(() -> done.accept(result));
        }); } catch (java.util.concurrent.RejectedExecutionException ignored) { main.post(() -> done.accept(false)); }
    }
    public void cancelFile(String id) {
        if (closed) return;
        files.requestCancel(id);
        // Stop queued receive/apply work and already-posted send callbacks immediately.
        synchronized (cancelledOrder) {
            if (cancelledFiles.add(id)) cancelledOrder.addLast(id);
            if (cancelledOrder.size() > 128) cancelledFiles.remove(cancelledOrder.removeFirst());
        }
        try { work.execute(() -> { if (!closed) files.cancel(id); }); }
        catch (java.util.concurrent.RejectedExecutionException ignored) {}
    }
    public void fileEvent(JSONObject event) {
        if (closed || !filesEnabled) return;
        try { work.execute(() -> {
            if (closed || cancelledFiles.contains(event.optString("id"))) return;
            try {
                if (remote != null && ShizukuDisplayClient.authorized()) files.receive(event, remote);
            } catch (Exception failure) {
                Log.w(TAG, "files.receive error", failure);
                files.reset();
            }
        }); } catch (java.util.concurrent.RejectedExecutionException ignored) {}
    }
    public void setText(String text) {
        if (closed || !ClipboardTextPolicy.allowed(text)) return;
        try { work.execute(() -> {
            if (closed) return;
            boolean success = false;
            try {
                IClipboardBridge service = remote;
                success = service != null && ShizukuDisplayClient.authorized() && service.writeText(text);
                if (success) {
                    changes.applied(text);
                    if (filesEnabled) files.textApplied(service);
                } else {
                    files.reset();
                }
            } catch (android.os.RemoteException | RuntimeException ignored) {
                files.reset();
            }
            emit("clipboardResult", "success", success);
        }); } catch (java.util.concurrent.RejectedExecutionException ignored) {}
    }
    private void unbind() {
        try { Shizuku.unbindUserService(args, connection, false); } catch (RuntimeException ignored) {}
    }
    @Override public void close() {
        if (closed) return;
        closed = true; remote = null;
        try { context.getContentResolver().unregisterContentObserver(screenshotObserver); } catch (RuntimeException ignored) {}
        main.removeCallbacksAndMessages(null);
        files.requestCancel("*");
        work.execute(files::reset);
        work.shutdown();
        main.post(this::unbind);
    }
}
