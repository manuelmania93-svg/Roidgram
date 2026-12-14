package com.radolyn.ayugram.transfer;

/** Display-only counters for a completed selection walk, not a delivery verdict. */
public final class NativeBulkSummary {
    private NativeBulkSummary() {}

    public static String describe(int selected, int reported, int filtered, int queued) {
        String detail = "Selection processed: " + selected + ". Queued: " + queued + ". Filtered: " + filtered + ".";
        if (reported > 0) detail += " Reported forwarded: " + reported + ".";
        int unaccounted = Math.max(0, selected - reported - filtered - queued);
        if (unaccounted > 0) detail += " No outcome recorded in this summary: " + unaccounted + ".";
        return detail + " These counts do not verify delivery. Reconcile run separates verified present, filtered and unverified.";
    }
}
