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
    public long accountOwnerId;
    public int sourcePeerKind;
    public int targetPeerKind;
    public String bulkAuditKey;
    public long sourceDialogId;
    public long targetDialogId;
    public int threadId;
    public long sourceHash;
    public long targetHash;
    public boolean hideCaption;
    public boolean notify;
    /** v4.53: true = locked source, items are re-uploaded (AyuForward). false = monitored
     * native forward (unlocked source, TL_messages_forwardMessages per batch): keeps
     * "Forwarded from", no re-upload, real server ack per batch. */
    public boolean reupload = true;
    /** v4.27: created through the transfer-project wizard; shown in the Projects section. */
    public boolean project;
    public String title = "";
    public long createdAt;
    public static final String DELIVERY_UNCONFIRMED = "Delivery unconfirmed. Queue paused; no automatic resend.";
    public boolean deliveryHold;
    public String lastError;
    public volatile String lastAlbumDiagnostic;
    // Part-level resume for one split item: which message, how many parts, per-part state
    // (P pending, S sent, F failed). Survives app restarts; the split files stay in the cache.
    public int splitMsgId;
    public int splitParts;
    public String splitStates = "";
    public final ArrayList<Integer> ids = new ArrayList<>();
    public char[] states = new char[0];
    /** v4.55: short per-item display labels (file name or media description), captured at enqueue. */
    public final java.util.HashMap<Integer, String> labels = new java.util.HashMap<>();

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

    /** v4.62: per-item delivery receipt - target-chat message id + confirm time, persisted. */
    public final java.util.LinkedHashMap<Integer, String> sentReceipts = new java.util.LinkedHashMap<>();

    public void noteSent(int messageId, int serverMsgId, long confirmedAt) {
        String ts = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(new java.util.Date(confirmedAt > 0 ? confirmedAt : System.currentTimeMillis()));
        if (serverMsgId > 0) sentReceipts.put(messageId, "#" + serverMsgId + " " + ts);
    }

    /** Apply delivery evidence only; a missing ID must never advance or clean up the job. */
    public boolean applyDeliveryEvidence(int messageId, int serverMsgId, long confirmedAt) {
        int i = indexOf(messageId);
        if (i < 0 || states[i] != INFLIGHT) return false;
        if (serverMsgId <= 0) {
            markUncertain(messageId);
            holdUnconfirmedDelivery();
            return false;
        }
        noteSent(messageId, serverMsgId, confirmedAt);
        markDone(messageId, true);
        return true;
    }

    public static int resolveDeliveryServerId(boolean splitItem, int observedServerId,
            int receiptServerId, boolean receiptMatchesDestination) {
        if (splitItem) return 0;
        if (observedServerId > 0) return observedServerId;
        return receiptMatchesDestination && receiptServerId > 0 ? receiptServerId : 0;
    }

    public void holdUnconfirmedDelivery() {
        deliveryHold = true;
        lastError = DELIVERY_UNCONFIRMED;
    }

    public boolean isVerifiedReceipt(int messageId) {
        int i = indexOf(messageId);
        return i >= 0 && states[i] == SENT && hasDestinationId(sentReceipts.get(messageId));
    }

    public int verifiedDeliveryCount() {
        int count = 0;
        for (int id : ids) if (isVerifiedReceipt(id)) count++;
        return count;
    }

    /** Old versions sometimes wrote Sent with only an ack, or with no receipt. */
    public boolean holdLegacyUnverifiedDeliveries() {
        boolean changed = false;
        for (int i = 0; i < states.length; i++) {
            if (states[i] == SENT && !hasDestinationId(sentReceipts.get(ids.get(i)))) {
                states[i] = UNCERTAIN;
                changed = true;
            }
        }
        if (changed) holdUnconfirmedDelivery();
        return changed;
    }

    private static boolean hasDestinationId(String receipt) {
        if (receipt == null || !receipt.startsWith("#")) return false;
        int separator = receipt.indexOf(' ');
        if (separator < 2) return false;
        try {
            return Integer.parseInt(receipt.substring(1, separator)) > 0;
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    public void markDone(int messageId, boolean sent) {
        int i = indexOf(messageId);
        if (i >= 0 && states[i] == INFLIGHT) {
            states[i] = sent ? SENT : FAILED;
        }
    }

    /** Slow upload that could not be confirmed: not failed, not sent - the message may still land. */
    public void markUncertain(int messageId) {
        int i = indexOf(messageId);
        if (i >= 0 && states[i] == INFLIGHT) {
            states[i] = UNCERTAIN;
        }
    }

    public void noteSplitReady(int messageId, int parts) {
        splitMsgId = messageId;
        splitParts = parts;
        char[] c = new char[parts];
        java.util.Arrays.fill(c, PENDING);
        splitStates = new String(c);
    }

    public void notePartState(int messageId, int index, boolean sent) {
        if (splitMsgId != messageId || index < 0 || index >= splitParts || splitStates.length() != splitParts) {
            return;
        }
        char[] c = splitStates.toCharArray();
        c[index] = sent ? SENT : FAILED;
        splitStates = new String(c);
    }

    public boolean isPartSent(int messageId, int index) {
        return splitMsgId == messageId && index >= 0 && index < splitParts
                && splitStates.length() == splitParts && splitStates.charAt(index) == SENT;
    }

    public int firstUnsentPart(int messageId) {
        if (splitMsgId != messageId || splitStates.length() != splitParts) {
            return 0;
        }
        for (int i = 0; i < splitParts; i++) {
            if (splitStates.charAt(i) != SENT) {
                return i;
            }
        }
        return splitParts;
    }

    public void clearSplit() {
        splitMsgId = 0;
        splitParts = 0;
        splitStates = "";
    }

    /** Definitive rejection before anything was sent (e.g. FLOOD_WAIT): in-flight items go back to pending. */
    // v4.67: duplicate protection + missing honesty.
    /** Items requeued from UNCERTAIN: must be verified against the target chat before any resend. */
    public final java.util.HashSet<Integer> verifyIds = new java.util.HashSet<>();
    /** First dispatch time per item (attempt ledger); bounds the verify scan window. */
    public final java.util.HashMap<Integer, Long> firstAttemptAt = new java.util.HashMap<>();
    /** How many items Telegram reported as not existing in the source (card honesty line). */
    public int missingMarked;
    /** Mass-missing pause is active: the card shows the Skip-missing decision. */
    public boolean missingGuardHold;
    /** Ids awaiting the user's Skip-missing decision (persisted). */
    public final ArrayList<Integer> missingIds = new ArrayList<>();
    /** Verification could not decide (photo/text, no reliable fingerprint): item is held. */
    public boolean verifyHold;

    /** User-authorized recovery: clears the delivery hold only while flagging uncertain items for verification. */
    public int requeueForVerify() {
        int n = 0;
        for (int i = 0; i < states.length; i++) {
            if (states[i] == UNCERTAIN) {
                states[i] = PENDING;
                verifyIds.add(ids.get(i));
                n++;
            }
        }
        if (n > 0) {
            deliveryHold = false;
            if (DELIVERY_UNCONFIRMED.equals(lastError)) {
                lastError = null;
            }
        }
        return n;
    }

    /** First dispatch of an item is remembered; later attempts never overwrite it. */
    public void noteAttempt(int messageId) {
        if (!firstAttemptAt.containsKey(messageId)) {
            firstAttemptAt.put(messageId, System.currentTimeMillis());
        }
    }

    /** A copy was found in the target chat: adopt it as the delivery proof, never resend. */
    public void adoptVerified(int messageId, int serverMsgId, String note) {
        int i = indexOf(messageId);
        if (i >= 0 && states[i] == PENDING) {
            states[i] = SENT;
            String ts = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                    .format(new java.util.Date());
            sentReceipts.put(messageId, (serverMsgId > 0 ? "#" + serverMsgId : "found") + " " + ts + (note != null ? " " + note : ""));
        }
        verifyIds.remove(messageId);
    }

    /** v4.66: flood-rejected items were never sent - straight back to pending, order kept. */
    public void requeueFlood(int messageId) {
        int i = indexOf(messageId);
        if (i >= 0 && states[i] == INFLIGHT) {
            states[i] = PENDING;
        }
    }

    public int requeueInflight() {
        int n = 0;
        for (int i = 0; i < states.length; i++) {
            if (states[i] == INFLIGHT) {
                states[i] = PENDING;
                n++;
            }
        }
        return n;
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
        if (deliveryHold) return 0;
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
