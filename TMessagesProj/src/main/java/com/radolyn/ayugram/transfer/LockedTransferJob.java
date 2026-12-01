package com.radolyn.ayugram.transfer;

import java.util.ArrayList;
import java.util.List;

/**
 * One locked-content download/re-upload job. Pure state machine, no Android types,
 * so it can be unit tested on the JVM.
 * States: P pending, I in flight, S sent, F failed (skipped by the sender), U uncertain
 * (was in flight when the app stopped; the upload may or may not have reached the target).
 * Uncertain items are never re-sent unless the user asks for it.
 */
public class LockedTransferJob {
    public static final char PENDING = 'P', INFLIGHT = 'I', SENT = 'S', FAILED = 'F', UNCERTAIN = 'U';

    public String id;
    public int account;
    public long sourceDialogId;
    public long targetDialogId;
    public int threadId;
    public long sourceHash;
    public long targetHash;
    public boolean hideCaption;
    public boolean notify;
    public String title = "";
    public long createdAt;
    public String lastError;
    public final ArrayList<Integer> ids = new ArrayList<>();
    public char[] states = new char[0];

    public void setIds(List<Integer> list) {
        ids.clear();
        ids.addAll(list);
        states = new char[ids.size()];
        for (int i = 0; i < states.length; i++) {
            states[i] = PENDING;
        }
    }

    public int indexOf(int messageId) {
        return ids.indexOf(messageId);
    }

    public int count(char state) {
        int n = 0;
        for (char c : states) {
            if (c == state) {
                n++;
            }
        }
        return n;
    }

    /** Unfinished = something is still pending, failed, in flight or uncertain. */
    public boolean isUnfinished() {
        return states.length > count(SENT);
    }

    public boolean hasPending() {
        return count(PENDING) > 0;
    }

    public int nextPendingIndex(int from) {
        for (int i = Math.max(from, 0); i < states.length; i++) {
            if (states[i] == PENDING) {
                return i;
            }
        }
        return -1;
    }

    public void markInflight(int messageId) {
        int i = indexOf(messageId);
        if (i >= 0 && states[i] == PENDING) {
            states[i] = INFLIGHT;
        }
    }

    public void markDone(int messageId, boolean sent) {
        int i = indexOf(messageId);
        if (i >= 0 && states[i] == INFLIGHT) {
            states[i] = sent ? SENT : FAILED;
        }
    }

    /** Anything still in flight when a run stops or the app restarts becomes uncertain. */
    public int settleInflight() {
        int n = 0;
        for (int i = 0; i < states.length; i++) {
            if (states[i] == INFLIGHT) {
                states[i] = UNCERTAIN;
                n++;
            }
        }
        return n;
    }

    /** Message no longer exists at the source: nothing to send. */
    public void markMissing(int messageId) {
        int i = indexOf(messageId);
        if (i >= 0 && states[i] == PENDING) {
            states[i] = FAILED;
        }
    }

    public int requeue(char from) {
        int n = 0;
        for (int i = 0; i < states.length; i++) {
            if (states[i] == from) {
                states[i] = PENDING;
                n++;
            }
        }
        return n;
    }

    /**
     * Next batch of pending indexes: one message, or one whole album (same grouped id,
     * contiguous), so a single batch never downloads more than one album.
     */
    public List<Integer> nextBatch(long[] groupedIds, int maxAlbum) {
        ArrayList<Integer> out = new ArrayList<>();
        int first = nextPendingIndex(0);
        if (first < 0) {
            return out;
        }
        out.add(first);
        long g = first < groupedIds.length ? groupedIds[first] : 0;
        if (g == 0) {
            return out;
        }
        for (int i = first + 1; i < states.length && out.size() < maxAlbum; i++) {
            if (states[i] == PENDING && i < groupedIds.length && groupedIds[i] == g) {
                out.add(i);
            } else {
                break;
            }
        }
        return out;
    }
}
