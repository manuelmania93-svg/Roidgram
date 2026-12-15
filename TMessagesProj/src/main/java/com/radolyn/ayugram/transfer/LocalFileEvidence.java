package com.radolyn.ayugram.transfer;

import java.util.List;

/**
 * Read-only local availability evidence for a saved Forward selection. A local file
 * proves only that a copy exists on this device. It never proves the destination
 * received anything, and it never decides whether an item may be skipped, sent,
 * marked sent or retried.
 */
public final class LocalFileEvidence {
    public enum State { LOCAL_COPY_FOUND, POSSIBLE_LOCAL_MATCH, NO_MATCH_IN_SELECTED, NOT_CHECKED }

    /** One file the user explicitly picked in the system file picker. */
    public static final class SelectedFile {
        public final String name;
        public final long size;

        public SelectedFile(String name, long size) {
            this.name = name;
            this.size = size;
        }
    }

    private LocalFileEvidence() {}

    /**
     * @param trustedExact content-level evidence binds a local file to this exact item.
     *        Telegram document metadata carries no content hash, so callers pass false today.
     * @param comparable the source message exposes a file name to compare.
     * @param nameMatches a selected file has exactly this file name. A name match, with
     *        or without a size match, stays "possible": names and sizes are not identity.
     */
    public static State classify(boolean trustedExact, boolean comparable, boolean nameMatches) {
        if (!comparable) return State.NOT_CHECKED;
        if (trustedExact) return State.LOCAL_COPY_FOUND;
        return nameMatches ? State.POSSIBLE_LOCAL_MATCH : State.NO_MATCH_IN_SELECTED;
    }

    public static boolean hasName(SelectedFile file, String expectedName) {
        return file != null && file.name != null && !file.name.isEmpty()
                && expectedName != null && file.name.equals(expectedName);
    }

    public static boolean hasSize(SelectedFile file, long expectedSize) {
        return file != null && file.size > 0 && expectedSize > 0 && file.size == expectedSize;
    }

    /**
     * Best candidate for one item: an exact file name, preferring a candidate whose
     * size also matches. Never an exclusive assignment; the same file may back several
     * items and several files may share one name.
     */
    public static SelectedFile bestCandidate(String expectedName, long expectedSize, List<SelectedFile> selected) {
        if (expectedName == null || expectedName.isEmpty() || selected == null) return null;
        SelectedFile named = null;
        for (SelectedFile f : selected) {
            if (!hasName(f, expectedName)) continue;
            if (hasSize(f, expectedSize)) return f;
            if (named == null) named = f;
        }
        return named;
    }
}
