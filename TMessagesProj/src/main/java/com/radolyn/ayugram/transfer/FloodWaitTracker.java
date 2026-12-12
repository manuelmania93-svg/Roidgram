package com.radolyn.ayugram.transfer;

import org.telegram.messenger.UserConfig;

/**
 * v4.66: one shared view of Telegram rate limits (FLOOD_WAIT / SLOWMODE_WAIT).
 * Upload parts and message sends note the exact seconds Telegram asked for; the
 * transfer runner gates dispatches on it, the send waiters extend their windows
 * through it, and the job card shows the remaining time. Nothing is resent during
 * a flood: items keep their place and continue in order when it expires.
 */
public final class FloodWaitTracker {

    private static final long[] untilMs = new long[UserConfig.MAX_ACCOUNT_COUNT];

    // Per-item flood evidence: which exact local message id / upload path the server
    // refused with a rate limit. An active account-level timer alone never proves an
    // item was flood-rejected (an unrelated op on the account can set the timer).
    private static final java.util.ArrayList<java.util.HashSet<Integer>> rejectedMsgIds = new java.util.ArrayList<>();
    private static final java.util.ArrayList<java.util.HashSet<String>> rejectedPaths = new java.util.ArrayList<>();

    static {
        for (int i = 0; i < UserConfig.MAX_ACCOUNT_COUNT; i++) {
            rejectedMsgIds.add(new java.util.HashSet<>());
            rejectedPaths.add(new java.util.HashSet<>());
        }
    }

    private FloodWaitTracker() {
    }

    /** Test hook: clears timers and all per-item evidence. */
    public static void resetForTests() {
        for (int i = 0; i < untilMs.length; i++) {
            untilMs[i] = 0;
        }
        synchronized (rejectedMsgIds) {
            for (java.util.HashSet<Integer> s : rejectedMsgIds) {
                s.clear();
            }
        }
        synchronized (rejectedPaths) {
            for (java.util.HashSet<String> s : rejectedPaths) {
                s.clear();
            }
        }
    }

    /** Seconds Telegram asked to wait, or -1 when the text is not a rate-limit error. */
    public static int parseSeconds(String errorText) {
        if (errorText == null) {
            return -1;
        }
        int idx;
        if (errorText.startsWith("FLOOD_WAIT_")) {
            idx = "FLOOD_WAIT_".length();
        } else if (errorText.startsWith("SLOWMODE_WAIT_")) {
            idx = "SLOWMODE_WAIT_".length();
        } else {
            return -1;
        }
        StringBuilder digits = new StringBuilder();
        while (idx < errorText.length() && Character.isDigit(errorText.charAt(idx))) {
            digits.append(errorText.charAt(idx));
            idx++;
        }
        if (digits.length() == 0) {
            return -1;
        }
        try {
            return Math.max(1, Integer.parseInt(digits.toString()));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Records a rate limit for the account (expires at now + seconds + 1 s grace).
     * Non-rate-limit text is ignored. Returns the honored seconds, or -1.
     */
    public static int note(int account, String errorText, String source) {
        int sec = parseSeconds(errorText);
        if (sec <= 0 || account < 0 || account >= untilMs.length) {
            return -1;
        }
        long until = System.currentTimeMillis() + (sec + 1L) * 1000L;
        if (until > untilMs[account]) {
            untilMs[account] = until;
        }
        return sec;
    }

    /** The server refused THIS exact outgoing message with a rate limit. */
    public static void noteRejectedMessage(int account, int localMsgId, String errorText) {
        if (note(account, errorText, "message send") <= 0 || localMsgId == 0) {
            return;
        }
        if (account < 0 || account >= rejectedMsgIds.size()) {
            return;
        }
        synchronized (rejectedMsgIds) {
            rejectedMsgIds.get(account).add(localMsgId);
        }
    }

    /** The server refused an upload part of THIS exact file with a rate limit. */
    public static void noteRejectedPath(int account, String path, String errorText) {
        if (note(account, errorText, "upload part") <= 0 || path == null || path.isEmpty()) {
            return;
        }
        if (account < 0 || account >= rejectedPaths.size()) {
            return;
        }
        synchronized (rejectedPaths) {
            rejectedPaths.get(account).add(path);
        }
    }

    /**
     * One-shot check: was THIS exact send (its bound local message id or its upload
     * file) rate-limit-rejected? Consumes the evidence, so a stale rejection can never
     * justify retrying a later, different failure of the same or another item.
     */
    public static boolean consumeRejected(int account, int localMsgId, String uploadPath) {
        if (account < 0 || account >= rejectedMsgIds.size()) {
            return false;
        }
        boolean hit = false;
        synchronized (rejectedMsgIds) {
            if (localMsgId != 0) {
                hit = rejectedMsgIds.get(account).remove(localMsgId);
            }
        }
        if (!hit && uploadPath != null && !uploadPath.isEmpty()) {
            synchronized (rejectedPaths) {
                hit = rejectedPaths.get(account).remove(uploadPath);
            }
        }
        return hit;
    }

    /**
     * The auto-requeue rule, deliberately narrow: only an EXPLICIT send failure backed
     * by per-item flood evidence is retried automatically. An uncertain outcome (lost
     * ack - the message may still land) is NEVER auto-retried: a duplicate is worse
     * than a stall. sendResult mirrors AyuSequentialUtils: 1 confirmed, 0 uncertain,
     * -1 failed.
     */
    public static boolean shouldRequeueAfterFlood(int sendResult, boolean itemFloodRejected) {
        return sendResult == -1 && itemFloodRejected;
    }

    public static boolean isActive(int account) {
        return remainingMs(account) > 0;
    }

    public static long remainingMs(int account) {
        if (account < 0 || account >= untilMs.length) {
            return 0;
        }
        return Math.max(0, untilMs[account] - System.currentTimeMillis());
    }

    public static int remainingSeconds(int account) {
        return (int) ((remainingMs(account) + 999) / 1000);
    }

    private static String fmt(int totalSec) {
        int m = totalSec / 60;
        int s = totalSec % 60;
        return m + ":" + (s < 10 ? "0" : "") + s;
    }

    /** One honest line for the job card: what is happening and for how long. */
    public static String describe(int account) {
        int sec = remainingSeconds(account);
        if (sec <= 0) {
            return "";
        }
        return "Rate limit (Telegram): paused for about " + fmt(sec)
                + " - the transfer continues automatically, order kept, nothing resent.";
    }
}
