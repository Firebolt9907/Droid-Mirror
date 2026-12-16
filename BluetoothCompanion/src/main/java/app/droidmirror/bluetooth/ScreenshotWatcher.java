package app.droidmirror.bluetooth;

import org.json.JSONObject;

/**
 * Detects screenshots taken during a clipboard session. Screenshots that existed when the
 * session (or an unlock) began are the baseline and are never sent. Both sources only expose
 * finished files: MediaStore hides IS_PENDING rows and the shell listing skips ".pending-" names.
 * Entries carry a source ("media" or "shell") and a monotonically increasing order
 * (MediaStore _ID or file mtime); a source switch rebaselines instead of sending.
 */
final class ScreenshotWatcher {
    private boolean sampled;
    private String source;
    private long baselineOrder = Long.MIN_VALUE;
    private int attempts;
    static final int MAX_ATTEMPTS = 20;

    boolean sampled() { return sampled; }

    /** info: latest screenshot JSON, "" when none exist, null while unavailable. Returns the screenshot to send now, or null. */
    JSONObject sample(String info) throws Exception {
        if (info == null) { reset(); return null; }
        JSONObject entry = info.isEmpty() ? null : new JSONObject(info);
        String entrySource = entry == null ? null : entry.optString("source");
        if (!sampled || (entry != null && source != null && !source.equals(entrySource))) {
            sampled = true; attempts = 0; source = entrySource;
            baselineOrder = entry == null ? Long.MIN_VALUE : entry.optLong("order");
            return null;
        }
        if (entry == null || entry.optLong("order") <= baselineOrder) return null;
        if (source == null) source = entrySource;
        long size = entry.optLong("size", -1);
        if (!ClipboardFilePolicy.allowed(size) || size == 0 || !ClipboardFilePolicy.nameAllowed(entry.optString("name"))) {
            done(entry); return null;
        }
        return entry;
    }
    /** The screenshot was sent, rejected, or unreadable: never offer it again. */
    void done(JSONObject entry) { attempts = 0; baselineOrder = Math.max(baselineOrder, entry.optLong("order")); }
    /** Sending must wait (e.g. an incoming transfer); gives up after MAX_ATTEMPTS polls. */
    void retry(JSONObject entry) { if (++attempts >= MAX_ATTEMPTS) done(entry); }
    void reset() { sampled = false; source = null; attempts = 0; baselineOrder = Long.MIN_VALUE; }
}
