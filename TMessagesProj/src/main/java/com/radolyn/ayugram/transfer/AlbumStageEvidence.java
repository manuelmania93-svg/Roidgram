package com.radolyn.ayugram.transfer;

/** Local observations only. Never used to decide if an item may be sent or retried. */
public final class AlbumStageEvidence {
    private final long owner, dialog;
    private final int account, topic;
    private boolean staged, uploaded, requested, confirmed, ended;
    private String waitStage;
    private int confirmedServerId;

    public AlbumStageEvidence(int account, long owner, long dialog, int topic) {
        this.account = account; this.owner = owner; this.dialog = dialog; this.topic = topic;
    }

    private boolean sameAccount(int slot, long user) {
        return owner > 0 && account == slot && owner == user;
    }

    public synchronized boolean staged(int slot, long user, long peer, int thread) {
        if (!sameAccount(slot, user) || dialog != peer || !sameTopic(thread)) return false;
        staged = true;
        return true;
    }

    public synchronized void uploaded(int slot, long user) {
        if (staged && sameAccount(slot, user)) uploaded = true;
    }

    public synchronized void requested(int slot, long user) {
        if (staged && sameAccount(slot, user)) requested = true;
    }

    public synchronized void confirmed(int slot, long user, long peer, int thread, int serverId) {
        if (requested && sameAccount(slot, user) && dialog == peer && sameTopic(thread) && serverId > 0) {
            confirmed = true;
            confirmedServerId = serverId;
        }
    }

    public synchronized int confirmedServerId() { return confirmedServerId; }

    private boolean sameTopic(int observed) { return topic == observed || (topic == 0 && observed == 1); }

    public synchronized void ended(boolean uploadWaitExpired, boolean deliveryWaitExpired) {
        ended = true;
        if (uploadWaitExpired) waitStage = "file wait ended without completion";
        else if (deliveryWaitExpired) waitStage = "confirmation wait ended without completion";
    }

    public synchronized String summary() {
        return "Album diagnostic" + (ended ? " (wait ended)" : "")
                + (waitStage == null ? "" : " [" + waitStage + "]")
                + ": staged " + observed(staged) + " | file upload complete " + observed(uploaded)
                + " | final send requested " + observed(requested) + " | delivery confirmed " + observed(confirmed);
    }

    private static String observed(boolean value) { return value ? "observed" : "not observed"; }
}
