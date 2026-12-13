package com.radolyn.ayugram.transfer;

/** Local diagnostic formatting. Never changes request handling or the wait itself. */
public final class BulkForwardWaitEvidence {
    public static final String NONE = "No explicit Telegram rate-limit response recorded on the covered native sends. This does not rule out throttling.";
    private BulkForwardWaitEvidence() {}

    public static String event(boolean auditedNative, boolean knownPermitted, String error, int batchStart, int batchSize, long at) {
        if (!auditedNative || !knownPermitted || error == null || batchStart < 1 || batchSize < 1 || at <= 0) return null;
        String kind;
        if (error.startsWith("FLOOD_WAIT_")) kind = "FLOOD_WAIT";
        else if (error.startsWith("SLOWMODE_WAIT_")) kind = "SLOWMODE_WAIT";
        else return null;
        String seconds = error.substring(kind.length() + 1);
        if (!seconds.matches("[0-9]{1,10}")) return null;
        long value = Long.parseLong(seconds);
        if (value <= 0 || value > Integer.MAX_VALUE) return null;
        String stamp = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", java.util.Locale.US).format(new java.util.Date(at));
        return stamp + " | " + kind + " | " + value + " s | batch starts at selection item " + batchStart + " (" + batchSize + " requested)";
    }
}
