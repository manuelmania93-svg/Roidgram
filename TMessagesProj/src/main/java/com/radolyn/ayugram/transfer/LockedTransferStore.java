package com.radolyn.ayugram.transfer;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Iterator;

/** Persists locked-transfer jobs. Whatever was in flight at load time becomes uncertain. */
public class LockedTransferStore {
    private static final ArrayList<LockedTransferJob> jobs = new ArrayList<>();
    private static boolean loaded;

    private static File file() {
        return new File(ApplicationLoader.getFilesDirFixed(), "locked_transfer_jobs.json");
    }

    public static synchronized ArrayList<LockedTransferJob> all() {
        ensureLoaded();
        return new ArrayList<>(jobs);
    }

    public static synchronized boolean hasUnfinished() {
        ensureLoaded();
        for (LockedTransferJob j : jobs) {
            if (j.isUnfinished()) {
                return true;
            }
        }
        return false;
    }

    public static synchronized void add(LockedTransferJob job) {
        ensureLoaded();
        jobs.add(job);
        save();
    }

    public static synchronized void remove(LockedTransferJob job) {
        ensureLoaded();
        jobs.remove(job);
        save();
    }

    public static synchronized void changed() {
        ensureLoaded();
        save();
    }

    private static void ensureLoaded() {
        if (loaded) {
            return;
        }
        loaded = true;
        try {
            File f = file();
            if (!f.exists()) {
                return;
            }
            byte[] data = new byte[(int) f.length()];
            try (FileInputStream in = new FileInputStream(f)) {
                int off = 0;
                while (off < data.length) {
                    int r = in.read(data, off, data.length - off);
                    if (r < 0) break;
                    off += r;
                }
            }
            JSONArray arr = new JSONArray(new String(data, "UTF-8"));
            boolean settled = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                LockedTransferJob j = new LockedTransferJob();
                j.id = o.getString("id");
                j.account = o.getInt("account");
                j.accountOwnerId = o.optLong("accountOwnerId", 0);
                j.sourcePeerKind = o.optInt("sourcePeerKind", 0);
                j.targetPeerKind = o.optInt("targetPeerKind", 0);
                j.bulkAuditKey = o.optString("bulkAuditKey", null);
                j.sourceDialogId = o.getLong("source");
                j.targetDialogId = o.getLong("target");
                j.threadId = o.optInt("thread", 0);
                j.sourceHash = o.optLong("sourceHash");
                j.targetHash = o.optLong("targetHash");
                j.hideCaption = o.optBoolean("hideCaption");
                j.notify = o.optBoolean("notify", true);
                // v4.53: absent on pre-v4.53 jobs - those are all locked (re-upload) jobs.
                j.reupload = o.optBoolean("reupload", true);
                j.project = o.optBoolean("project");
                j.title = o.optString("title", "");
                j.createdAt = o.optLong("created");
                j.lastError = o.optString("error", null);
                j.deliveryHold = o.optBoolean("deliveryHold", false);
                j.lastAlbumDiagnostic = o.optString("albumDiagnostic", null);
                JSONArray ids = o.getJSONArray("ids");
                String st = o.getString("states");
                // v4.55: per-item display labels; absent on pre-v4.55 jobs.
                JSONObject rc = o.optJSONObject("receipts");
                if (rc != null) {
                    for (Iterator<String> it = rc.keys(); it.hasNext();) {
                        String k = it.next();
                        try {
                            j.sentReceipts.put(Integer.parseInt(k), rc.optString(k, ""));
                        } catch (NumberFormatException ignore) {
                        }
                    }
                }
                JSONObject lbs = o.optJSONObject("labels");
                if (lbs != null) {
                    for (Iterator<String> it = lbs.keys(); it.hasNext();) {
                        String k = it.next();
                        try {
                            j.labels.put(Integer.parseInt(k), lbs.optString(k, ""));
                        } catch (NumberFormatException ignore) {
                        }
                    }
                }
                ArrayList<Integer> list = new ArrayList<>();
                for (int k = 0; k < ids.length(); k++) {
                    list.add(ids.getInt(k));
                }
                j.setIds(list);
                for (int k = 0; k < st.length() && k < j.states.length; k++) {
                    j.states[k] = st.charAt(k);
                }
                j.splitMsgId = o.optInt("splitMsg", 0);
                j.splitParts = o.optInt("splitParts", 0);
                j.splitStates = o.optString("splitStates", "");
                // v4.67: duplicate protection + missing honesty; absent on older jobs.
                j.missingMarked = o.optInt("missingMarked", 0);
                j.missingGuardHold = o.optBoolean("missingHold", false);
                j.verifyHold = o.optBoolean("verifyHold", false);
                JSONArray mi = o.optJSONArray("missingIds");
                if (mi != null) {
                    for (int k = 0; k < mi.length(); k++) {
                        j.missingIds.add(mi.getInt(k));
                    }
                }
                JSONArray vi = o.optJSONArray("verifyIds");
                if (vi != null) {
                    for (int k = 0; k < vi.length(); k++) {
                        j.verifyIds.add(vi.getInt(k));
                    }
                }
                JSONObject at = o.optJSONObject("attempts");
                if (at != null) {
                    for (Iterator<String> it = at.keys(); it.hasNext();) {
                        String k = it.next();
                        try {
                            j.firstAttemptAt.put(Integer.parseInt(k), at.optLong(k, 0));
                        } catch (NumberFormatException ignore) {
                        }
                    }
                }
                if (j.holdLegacyUnverifiedDeliveries()) settled = true;
                if (j.settleInflight() > 0) {
                    j.holdUnconfirmedDelivery();
                    settled = true;
                }
                jobs.add(j);
            }
            if (settled) {
                save();
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void save() {
        try {
            JSONArray arr = new JSONArray();
            for (LockedTransferJob j : jobs) {
                JSONObject o = new JSONObject();
                o.put("id", j.id);
                o.put("account", j.account);
                o.put("accountOwnerId", j.accountOwnerId);
                o.put("sourcePeerKind", j.sourcePeerKind);
                o.put("targetPeerKind", j.targetPeerKind);
                if (j.bulkAuditKey != null) o.put("bulkAuditKey", j.bulkAuditKey);
                o.put("source", j.sourceDialogId);
                o.put("target", j.targetDialogId);
                o.put("thread", j.threadId);
                o.put("sourceHash", j.sourceHash);
                o.put("targetHash", j.targetHash);
                o.put("hideCaption", j.hideCaption);
                o.put("notify", j.notify);
                o.put("reupload", j.reupload);
                o.put("project", j.project);
                o.put("title", j.title);
                o.put("created", j.createdAt);
                if (j.lastAlbumDiagnostic != null) o.put("albumDiagnostic", j.lastAlbumDiagnostic);
                if (j.deliveryHold) o.put("deliveryHold", true);
                if (j.lastError != null) {
                    o.put("error", j.lastError);
                }
                if (!j.sentReceipts.isEmpty()) {
                    JSONObject rc = new JSONObject();
                    for (java.util.Map.Entry<Integer, String> e : j.sentReceipts.entrySet()) {
                        rc.put(String.valueOf(e.getKey()), e.getValue());
                    }
                    o.put("receipts", rc);
                }
                if (!j.labels.isEmpty()) {
                    JSONObject lbs = new JSONObject();
                    for (java.util.Map.Entry<Integer, String> e : j.labels.entrySet()) {
                        lbs.put(String.valueOf(e.getKey()), e.getValue());
                    }
                    o.put("labels", lbs);
                }
                o.put("ids", new JSONArray(j.ids));
                o.put("states", new String(j.states));
                if (j.missingMarked != 0) {
                    o.put("missingMarked", j.missingMarked);
                }
                if (j.missingGuardHold) {
                    o.put("missingHold", true);
                }
                if (j.verifyHold) {
                    o.put("verifyHold", true);
                }
                if (!j.missingIds.isEmpty()) {
                    o.put("missingIds", new JSONArray(j.missingIds));
                }
                if (!j.verifyIds.isEmpty()) {
                    o.put("verifyIds", new JSONArray(new ArrayList<>(j.verifyIds)));
                }
                if (!j.firstAttemptAt.isEmpty()) {
                    JSONObject at = new JSONObject();
                    for (java.util.Map.Entry<Integer, Long> e : j.firstAttemptAt.entrySet()) {
                        at.put(String.valueOf(e.getKey()), e.getValue());
                    }
                    o.put("attempts", at);
                }
                if (j.splitMsgId != 0) {
                    o.put("splitMsg", j.splitMsgId);
                    o.put("splitParts", j.splitParts);
                    o.put("splitStates", j.splitStates);
                }
                arr.put(o);
            }
            File tmp = new File(file().getPath() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(arr.toString().getBytes("UTF-8"));
                out.getFD().sync();
            }
            if (!tmp.renameTo(file())) {
                file().delete();
                tmp.renameTo(file());
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }
}
