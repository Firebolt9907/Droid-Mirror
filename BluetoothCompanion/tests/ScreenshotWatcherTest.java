package app.droidmirror.bluetooth;

import org.json.JSONObject;

public final class ScreenshotWatcherTest {
    private static void check(boolean value) { if (!value) throw new AssertionError(); }
    private static String shot(String source, String name, long order, long size) throws Exception {
        return new JSONObject().put("source", source).put("path", "/storage/emulated/0/Pictures/Screenshots/" + name)
            .put("name", name).put("order", order).put("modified", order).put("size", size).toString();
    }
    private static String shot(String name, long order, long size) throws Exception { return shot("media:1", name, order, size); }
    public static void main(String[] args) throws Exception {
        ScreenshotWatcher watcher = new ScreenshotWatcher();
        // Pre-existing photos are the baseline and never sent.
        check(!watcher.sampled());
        check(watcher.sample(shot("old.png", 100, 10)) == null);
        check(watcher.sampled());
        check(watcher.sample(shot("old.png", 100, 10)) == null);
        // A new finished photo is reported immediately.
        JSONObject ready = watcher.sample(shot("new.png", 101, 9));
        check(ready != null && ready.getString("name").equals("new.png"));
        watcher.done(ready);
        check(watcher.sample(shot("new.png", 101, 9)) == null);
        // Deleting the newest photo never resends an older one.
        check(watcher.sample(shot("old.png", 100, 10)) == null);
        // Oversized and empty photos are skipped for good.
        check(watcher.sample(shot("huge.jpg", 300, ClipboardFilePolicy.LIMIT)) == null);
        check(watcher.sample(shot("huge.jpg", 300, ClipboardFilePolicy.LIMIT)) == null);
        check(watcher.sample(shot("empty.png", 301, 0)) == null);
        // Changing source or scopes rebaselines instead of sending older photos.
        check(watcher.sample(shot("media:3", "camera.jpg", 302, 7)) == null);
        check(watcher.sample(shot("media:3", "camera.jpg", 302, 7)) == null);
        check(watcher.sample(shot("media:3", "next.jpg", 303, 7)) != null);
        // Lock (null) rebaselines: a photo present at unlock is not sent.
        check(watcher.sample(null) == null);
        check(!watcher.sampled());
        check(watcher.sample(shot("locked.png", 400, 7)) == null);
        check(watcher.sample(shot("locked.png", 400, 7)) == null);
        // An empty folder followed by the first photo is sent.
        ScreenshotWatcher fresh = new ScreenshotWatcher();
        check(fresh.sample("") == null);
        JSONObject first = fresh.sample(shot("shell:1", "first.png", 1, 3));
        check(first != null);
        // Retries give up after a bounded number of polls.
        for (int i = 0; i < ScreenshotWatcher.MAX_ATTEMPTS - 1; i++) fresh.retry(first);
        check(fresh.sample(shot("shell:1", "first.png", 1, 3)) != null);
        fresh.retry(first);
        check(fresh.sample(shot("shell:1", "first.png", 1, 3)) == null);
        System.out.println("ScreenshotWatcherTest passed");
    }
}
