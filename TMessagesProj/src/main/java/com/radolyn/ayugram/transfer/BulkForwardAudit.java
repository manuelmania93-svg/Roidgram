package com.radolyn.ayugram.transfer;

import android.util.AtomicFile;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;

import java.io.*;
import java.util.*;

/** Private on-device selection and evidence. Never mutates the forwarding queue. */
public final class BulkForwardAudit {
    private static final int VERSION = 1, LIMIT = 100;
    private static final int ATTEMPT = 1, RECEIPT = 2, SKIP = 3, ADMITTED = 4;
    private static final int DEDUP_FILTER = 1;
    private static final Object LOCK = new Object();
    private BulkForwardAudit() {}

    public static final class Run {
        public final String key;
        public final int account, sourceKind, targetKind, topic;
        public final long owner, source, target, started;
        public final int[] selected;
        private final HashMap<Integer, Item> items = new HashMap<>();
        private boolean corrupt;

        Run(String key, int account, long owner, long source, int sourceKind, long target, int targetKind,
            int topic, long started, int[] selected) {
            this.key = key; this.account = account; this.owner = owner; this.source = source;
            this.sourceKind = sourceKind; this.target = target; this.targetKind = targetKind;
            this.topic = topic; this.started = started; this.selected = selected;
            for (int id : selected) items.put(id, new Item());
        }
    }

    private static final class Item {
        boolean attempted, skipped;
        final HashSet<Long> attempts = new HashSet<>();
        final HashSet<Integer> destinationIds = new HashSet<>();
    }

    public static final class Report {
        public final Run run;
        public final ArrayList<String> rows = new ArrayList<>();
        public int present, notSent, unverified;
        public String note = "";
        Report(Run run) { this.run = run; }
    }

    private static File dir() { return new File(ApplicationLoader.getFilesDirFixed(), "bulk_forward_audit"); }
    private static File manifest(String key) { return new File(dir(), key + ".run"); }
    private static File journal(String key) { return new File(dir(), key + ".events"); }
    private static long owner(int account) { return UserConfig.getInstance(account).getClientUserId(); }

    private static int dialogKind(int account, long dialog) {
        if (DialogObject.isUserDialog(dialog)) return TransferPeerBinding.USER;
        if (!DialogObject.isChatDialog(dialog)) return TransferPeerBinding.UNKNOWN;
        TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialog);
        if (ChatObject.isKickedFromChat(chat) || chat.left || chat.min) return TransferPeerBinding.UNKNOWN;
        if (ChatObject.isChannel(chat)) return TransferPeerBinding.CHANNEL;
        return chat instanceof TLRPC.TL_chat ? TransferPeerBinding.GROUP : TransferPeerBinding.UNKNOWN;
    }

    public static String begin(int account, long source, long target, int topic, int[] ids) {
        long owner = owner(account);
        int srcKind = dialogKind(account, source), dstKind = dialogKind(account, target);
        if (owner == 0 || ids.length == 0 || srcKind == TransferPeerBinding.UNKNOWN || dstKind == TransferPeerBinding.UNKNOWN) return null;
        if ((!dir().isDirectory() && !dir().mkdirs()) || ids.length > 1000000) return null;
        String key = UUID.randomUUID().toString();
        AtomicFile file = new AtomicFile(manifest(key));
        synchronized (LOCK) {
            FileOutputStream stream = null;
            try {
                stream = file.startWrite();
                DataOutputStream out = new DataOutputStream(new BufferedOutputStream(stream));
                out.writeInt(VERSION); out.writeInt(account); out.writeLong(owner);
                out.writeLong(source); out.writeInt(srcKind); out.writeLong(target); out.writeInt(dstKind);
                out.writeInt(topic); out.writeLong(System.currentTimeMillis()); out.writeInt(ids.length);
                for (int id : ids) out.writeInt(id);
                out.flush();
                file.finishWrite(stream);
                return key;
            } catch (IOException e) {
                if (stream != null) file.failWrite(stream);
                FileLog.e(e);
                return null;
            }
        }
    }

    private static Run read(String key, boolean events) {
        if (key == null || !key.matches("[0-9a-f-]{36}")) return null;
        synchronized (LOCK) {
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(new AtomicFile(manifest(key)).openRead()))) {
                if (in.readInt() != VERSION) return null;
                int account = in.readInt(); long owner = in.readLong(); long source = in.readLong(); int sourceKind = in.readInt();
                long target = in.readLong(); int targetKind = in.readInt(); int topic = in.readInt(); long started = in.readLong();
                int count = in.readInt();
                if (count < 1 || count > 1000000 || account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) return null;
                int[] ids = new int[count];
                for (int i = 0; i < count; i++) ids[i] = in.readInt();
                Run run = new Run(key, account, owner, source, sourceKind, target, targetKind, topic, started, ids);
                if (!events || !journal(key).exists()) return run;
                try (DataInputStream log = new DataInputStream(new BufferedInputStream(new FileInputStream(journal(key))))) {
                    while (true) {
                        int type = log.read();
                        if (type == -1) break;
                        int id = log.readInt(); long random = log.readLong(); int value = log.readInt();
                        Item item = run.items.get(id);
                        if (item == null) { run.corrupt = true; continue; }
                        if (type == ATTEMPT && random != 0) { item.attempted = true; item.attempts.add(random); }
                        else if (type == RECEIPT && random != 0 && value > 0 && item.attempts.contains(random)) item.destinationIds.add(value);
                        else if (type == SKIP && value == DEDUP_FILTER) item.skipped = true;
                        else if (type == ADMITTED) item.attempted = true;
                        else run.corrupt = true;
                    }
                } catch (IOException e) { run.corrupt = true; }
                return run;
            } catch (IOException e) { return null; }
        }
    }

    private static void append(String key, int type, List<Integer> ids, List<Long> randoms, Map<Long,Integer> mapped) {
        if (key == null || ids.isEmpty() || !key.matches("[0-9a-f-]{36}")) return;
        synchronized (LOCK) {
            try (FileOutputStream stream = new FileOutputStream(journal(key), true);
                 DataOutputStream out = new DataOutputStream(new BufferedOutputStream(stream))) {
                for (int i = 0; i < ids.size(); i++) {
                    long random = randoms == null ? 0 : randoms.get(i);
                    Integer target = mapped == null ? null : mapped.get(random);
                    if (type == RECEIPT && (target == null || target <= 0)) continue;
                    out.writeByte(type); out.writeInt(ids.get(i)); out.writeLong(random);
                    out.writeInt(type == SKIP ? DEDUP_FILTER : target == null ? 0 : target);
                }
                out.flush(); stream.getFD().sync();
            } catch (IOException e) {
                FileLog.e(e);
                // Do not present stale negative evidence after a write failure.
                new AtomicFile(manifest(key)).delete();
            }
        }
    }

    public static void admitted(String key, List<Integer> ids) { append(key, ADMITTED, ids, null, null); }

    public static void filtered(String key, List<Integer> ids) { append(key, SKIP, ids, null, null); }

    private static int inputKind(TLRPC.InputPeer peer) {
        if (peer instanceof TLRPC.TL_inputPeerChannel) return TransferPeerBinding.CHANNEL;
        if (peer instanceof TLRPC.TL_inputPeerChat) return TransferPeerBinding.GROUP;
        if (peer instanceof TLRPC.TL_inputPeerSelf || peer instanceof TLRPC.TL_inputPeerUser) return TransferPeerBinding.USER;
        return TransferPeerBinding.UNKNOWN;
    }

    private static int rawKind(TLRPC.Peer peer) {
        if (peer instanceof TLRPC.TL_peerChannel) return TransferPeerBinding.CHANNEL;
        if (peer instanceof TLRPC.TL_peerChat) return TransferPeerBinding.GROUP;
        if (peer instanceof TLRPC.TL_peerUser) return TransferPeerBinding.USER;
        return TransferPeerBinding.UNKNOWN;
    }

    private static long rawDialog(TLRPC.Message m, long owner) {
        if (m.peer_id instanceof TLRPC.TL_peerUser && !m.out && m.peer_id.user_id == owner) {
            return m.from_id instanceof TLRPC.TL_peerUser ? m.from_id.user_id : 0;
        }
        return DialogObject.getPeerDialogId(m.peer_id);
    }

    public static boolean matchesSelection(String key, int account, long source, List<MessageObject> messages) {
        if (key == null) return false;
        Run run = read(key, false);
        if (run == null || run.account != account || run.owner != owner(account) || run.source != source) return false;
        for (MessageObject m : messages) {
            if (m == null || m.currentAccount != account || m.messageOwner == null || !run.items.containsKey(m.getId())
                    || !TransferPeerBinding.matches(run.sourceKind, source, rawKind(m.messageOwner.peer_id),
                    rawDialog(m.messageOwner, run.owner))) return false;
        }
        return true;
    }

    public static boolean attempted(String key, int account, long source, long target, int topic,
                                    TLRPC.TL_messages_forwardMessages req) {
        Run run = read(key, false);
        if (run == null || run.account != account || run.owner != owner(account) || run.source != source
                || run.target != target || run.topic != topic || req.id.size() != req.random_id.size()) return false;
        long to = req.to_peer instanceof TLRPC.TL_inputPeerSelf ? run.owner : DialogObject.getPeerDialogId(req.to_peer);
        if (!TransferPeerBinding.matches(run.targetKind, target, inputKind(req.to_peer), to)) return false;
        int fromKind = inputKind(req.from_peer);
        if (fromKind != TransferPeerBinding.UNKNOWN && !TransferPeerBinding.matches(run.sourceKind,
                source, fromKind, req.from_peer instanceof TLRPC.TL_inputPeerSelf ? run.owner
                        : DialogObject.getPeerDialogId(req.from_peer))) return false;
        if (run.sourceKind == TransferPeerBinding.CHANNEL && fromKind != TransferPeerBinding.CHANNEL) return false;
        int reqTopic = req.top_msg_id;
        if (reqTopic == 0 && req.reply_to instanceof TLRPC.TL_inputReplyToMessage) {
            reqTopic = ((TLRPC.TL_inputReplyToMessage) req.reply_to).reply_to_msg_id;
        }
        if (reqTopic != run.topic) return false;
        for (int id : req.id) if (!run.items.containsKey(id)) return false;
        // A receipt will never be recognized unless its attempt was written first.
        append(key, ATTEMPT, req.id, req.random_id, null);
        return true;
    }

    public static void received(String key, int account, TLRPC.TL_messages_forwardMessages req, TLObject response) {
        if (key == null || !(response instanceof TLRPC.Updates)) return;
        Run run = read(key, false);
        if (run == null || run.account != account || run.owner != owner(account)) return;
        HashMap<Long,Integer> map = new HashMap<>();
        HashMap<Integer,Long> ownersById = new HashMap<>();
        HashSet<Long> conflicting = new HashSet<>();
        for (TLRPC.Update update : ((TLRPC.Updates) response).updates) {
            if (!(update instanceof TL_update.TL_updateMessageID)) continue;
            TL_update.TL_updateMessageID ack = (TL_update.TL_updateMessageID) update;
            if (!req.random_id.contains(ack.random_id) || ack.id <= 0) continue;
            Integer prev = map.put(ack.random_id, ack.id);
            Long other = ownersById.put(ack.id, ack.random_id);
            if (prev != null && prev != ack.id) conflicting.add(ack.random_id);
            if (other != null && other != ack.random_id) { conflicting.add(other); conflicting.add(ack.random_id); }
        }
        for (Long random : conflicting) map.remove(random);
        append(key, RECEIPT, req.id, req.random_id, map);
    }

    // Scope check for diagnostics only. Never use the fork's presentation settings as permission.
    private static boolean knownPermittedPeer(Run run, long peer, int kind) {
        MessagesController controller = MessagesController.getInstance(run.account);
        if (kind == TransferPeerBinding.USER) {
            if (peer == run.owner) return true;
            TLRPC.UserFull user = controller.getUserFull(peer);
            return user != null && !user.noforwards_peer_enabled && !user.noforwards_my_enabled;
        }
        if (kind != TransferPeerBinding.GROUP && kind != TransferPeerBinding.CHANNEL) return false;
        TLRPC.Chat chat = controller.getChat(-peer);
        return chat != null && dialogKind(run.account, peer) == kind
                && chat.migrated_to == null && !chat.noforwards
                && (chat.banned_rights == null || !chat.banned_rights.view_messages);
    }

    /** Display scope only: unknown or protected peers keep their existing summary. */
    public static boolean knownPermittedNativeSummary(String key, int account, long source, long target, int topic) {
        Run run = read(key, false);
        return run != null && run.account == account && run.source == source && run.target == target
                && run.topic == topic && stillOnOriginalAccount(run)
                && knownPermittedPeer(run, source, run.sourceKind) && knownPermittedPeer(run, target, run.targetKind);
    }

    static boolean canObservePermittedNativeTail(LockedTransferJob job, List<MessageObject> messages) {
        if (job.reupload || job.project || job.sourcePeerKind == TransferPeerBinding.UNKNOWN
                || job.targetPeerKind == TransferPeerBinding.UNKNOWN || messages.size() != job.ids.size()
                || new HashSet<>(job.ids).size() != job.ids.size()) return false;
        for (int i = 0; i < messages.size(); i++) {
            MessageObject message = messages.get(i);
            if (message == null || message.messageOwner == null || message.getId() <= 0
                    || message.getId() != job.ids.get(i) || message.isAyuDeleted() || com.radolyn.ayugram.AyuForward.isUnforwardable(message)) return false;
        }
        return matchesSelection(job.bulkAuditKey, job.account, job.sourceDialogId, messages)
                && knownPermittedNativeSummary(job.bulkAuditKey, job.account, job.sourceDialogId,
                        job.targetDialogId, job.threadId);
    }

    public static void nativeWait(boolean auditedNative, String key, int account, long source,
                                  List<Integer> requestIds, String error, long receivedAt) {
        if (!auditedNative || key == null || error == null || requestIds.isEmpty()
                || !(error.startsWith("FLOOD_WAIT_") || error.startsWith("SLOWMODE_WAIT_"))) return;
        final int firstId = requestIds.get(0), size = requestIds.size();
        Utilities.globalQueue.postRunnable(() -> {
            Run run = read(key, false);
            if (run == null || run.account != account || run.source != source || !stillOnOriginalAccount(run)) return;
            int ordinal = 0;
            for (int i = 0; i < run.selected.length; i++) {
                if (run.selected[i] == firstId) { ordinal = i + 1; break; }
            }
            String event = BulkForwardWaitEvidence.event(true, knownPermittedPeer(run, run.source, run.sourceKind)
                    && knownPermittedPeer(run, run.target, run.targetKind), error, ordinal, size, receivedAt);
            if (event == null) return;
            synchronized (LOCK) {
                File file = new File(dir(), key + ".native-waits");
                if (file.length() >= 32768) return;
                try (Writer writer = new OutputStreamWriter(new FileOutputStream(file, true), java.nio.charset.StandardCharsets.UTF_8)) {
                    writer.write(event + "\n");
                } catch (IOException ignored) {
                    // Do not change or invalidate the existing forwarding audit if logging fails.
                }
            }
        });
    }

    public static void nativeWaitSummary(Run run, Utilities.Callback<String> done) {
        Utilities.globalQueue.postRunnable(() -> {
            StringBuilder text = new StringBuilder();
            if (stillOnOriginalAccount(run)) {
                synchronized (LOCK) {
                    File file = new File(dir(), run.key + ".native-waits");
                    if (file.isFile()) {
                        try (BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(file), java.nio.charset.StandardCharsets.UTF_8))) {
                            String row;
                            while ((row = in.readLine()) != null && text.length() < 32768) text.append(row).append('\n');
                            if (file.length() >= 32768) text.append("Log limit reached; later events may not be shown.");
                        } catch (IOException ignored) {
                            text.append("Local wait history could not be read completely.");
                        }
                    }
                }
            }
            String result = text.length() == 0 ? BulkForwardWaitEvidence.NONE : text.toString();
            AndroidUtilities.runOnUIThread(() -> { if (stillOnOriginalAccount(run)) done.run(result); });
        });
    }

    public static void runs(int account, long source, Utilities.Callback<ArrayList<Run>> done) {
        Utilities.globalQueue.postRunnable(() -> {
            ArrayList<Run> runs = new ArrayList<>();
            long active = owner(account);
            File[] files = dir().listFiles();
            if (files != null) for (File f : files) {
                String s = f.getName();
                if (!s.endsWith(".run")) continue;
                Run run = read(s.substring(0, s.length() - 4), false);
                if (run != null && run.account == account && run.owner == active && run.source == source) runs.add(run);
            }
            runs.sort((a,b) -> Long.compare(b.started,a.started));
            AndroidUtilities.runOnUIThread(() -> done.run(runs));
        });
    }

    public static boolean stillOnOriginalAccount(Run run) { return run.owner == owner(run.account); }

    public static void reconcile(String key, Utilities.Callback<Report> done) {
        Utilities.globalQueue.postRunnable(() -> {
            Run run = read(key, true);
            AndroidUtilities.runOnUIThread(() -> {
                if (run == null || run.owner != owner(run.account)) { done.run(null); return; }
                ArrayList<Integer> ids = new ArrayList<>();
                HashSet<Integer> all = new HashSet<>();
                for (Item item : run.items.values()) all.addAll(item.destinationIds);
                ids.addAll(all);
                Collections.sort(ids);
                lookup(run, ids, 0, new HashSet<>(), done);
            });
        });
    }

    private static void lookup(Run run, ArrayList<Integer> ids, int offset, HashSet<Integer> found,
                               Utilities.Callback<Report> done) {
        if (run.owner != owner(run.account)) { done.run(null); return; }
        if (dialogKind(run.account, run.target) != run.targetKind) {
            done.run(report(run, new HashSet<>(), "Destination identity or access could not be verified.")); return;
        }
        if (offset >= ids.size()) { done.run(report(run, found, "")); return; }
        int end = Math.min(ids.size(), offset + LIMIT);
        List<Integer> batch = ids.subList(offset, end);
        TLObject request;
        if (run.targetKind == TransferPeerBinding.CHANNEL) {
            TLRPC.Chat chat = MessagesController.getInstance(run.account).getChat(-run.target);
            if (chat == null || chat.id != -run.target || chat.access_hash == 0) {
                done.run(report(run, found, "Destination access could not be verified.")); return;
            }
            TLRPC.TL_inputChannel channel = new TLRPC.TL_inputChannel();
            channel.channel_id = chat.id; channel.access_hash = chat.access_hash;
            TLRPC.TL_channels_getMessages req = new TLRPC.TL_channels_getMessages();
            req.channel = channel; req.id.addAll(batch); request = req;
        } else {
            TLRPC.TL_messages_getMessages req = new TLRPC.TL_messages_getMessages();
            req.id.addAll(batch); request = req;
        }
        ConnectionsManager.getInstance(run.account).sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (run.owner != owner(run.account)) { done.run(null); return; }
            if (dialogKind(run.account, run.target) != run.targetKind || error != null || !(response instanceof TLRPC.messages_Messages)
                    || response instanceof TLRPC.TL_messages_messagesNotModified
                    || ((run.targetKind == TransferPeerBinding.CHANNEL) != (response instanceof TLRPC.TL_messages_channelMessages))) {
                done.run(report(run, found, "Destination check stopped; unchecked items remain unverified.")); return;
            }
            boolean forum = ChatObject.isForum(run.account, run.target);
            int expectedTopic = forum && run.topic == 0 ? 1 : run.topic;
            HashSet<Integer> seen = new HashSet<>();
            HashSet<Integer> valid = new HashSet<>();
            for (TLRPC.Message m : ((TLRPC.messages_Messages) response).messages) {
                if (m == null || !batch.contains(m.id) || !seen.add(m.id)) {
                    done.run(report(run, found, "Destination returned an unexpected batch; remaining items are unverified.")); return;
                }
                if (m instanceof TLRPC.TL_messageEmpty) continue;
                int topic = forum ? (int) MessageObject.getTopicId(run.account, m, true) : 0;
                if (BulkReconcileEvidence.matchesTarget(run.owner, owner(run.account), run.targetKind,
                        rawKind(m.peer_id), run.target, rawDialog(m, run.owner), expectedTopic, topic, m.id, m.id)) valid.add(m.id);
            }
            found.addAll(valid);
            AndroidUtilities.runOnUIThread(() -> lookup(run, ids, end, found, done), 400L);
        }));
    }

    private static Report report(Run run, HashSet<Integer> found, String note) {
        Report report = new Report(run);
        report.note = note;
        for (int id : run.selected) {
            Item i = run.items.get(id);
            int verified = 0;
            for (int dst : i.destinationIds) if (found.contains(dst)) { verified = dst; break; }
            switch (BulkReconcileEvidence.classify(verified > 0, i.skipped && !run.corrupt, i.attempted)) {
                case PRESENT: report.present++; report.rows.add("#" + id + "  Present → #" + verified); break;
                case NOT_SENT_BY_RUN: report.notSent++; report.rows.add("#" + id + "  Not sent by this run (filtered)"); break;
                default: report.unverified++; report.rows.add("#" + id + "  Unverified"
                        + (i.destinationIds.isEmpty() ? "" : " (recorded target copy not verified)")); break;
            }
        }
        return report;
    }

    public static final class LocalReport {
        public final Run run;
        public final ArrayList<String> rows = new ArrayList<>();
        public int found, possible, none, notChecked;
        public String note = "";
        LocalReport(Run run) { this.run = run; }
    }

    /** File details a source message exposes for comparison; name stays null when it has none. */
    private static final class ExpectedFile {
        String name;
        long size;
    }

    /**
     * Read-only local-files check for one saved run. Compares each selected item's source
     * file name and size with files the user picked. Never sends, skips, deletes or marks
     * anything, and never touches the transfer queue or private caches.
     */
    public static void localFiles(String key, ArrayList<LocalFileEvidence.SelectedFile> files,
                                  Utilities.Callback<LocalReport> done) {
        if (files == null) { done.run(null); return; }
        Utilities.globalQueue.postRunnable(() -> {
            Run run = read(key, false);
            AndroidUtilities.runOnUIThread(() -> {
                if (run == null || !stillOnOriginalAccount(run)
                        || !knownPermittedPeer(run, run.source, run.sourceKind)
                        || !knownPermittedPeer(run, run.target, run.targetKind)) { done.run(null); return; }
                ArrayList<Integer> ids = new ArrayList<>();
                for (int id : run.selected) ids.add(id);
                Collections.sort(ids);
                lookupSource(run, ids, 0, new HashMap<>(), files, done);
            });
        });
    }

    private static void lookupSource(Run run, ArrayList<Integer> ids, int offset,
                                     HashMap<Integer, ExpectedFile> expected,
                                     ArrayList<LocalFileEvidence.SelectedFile> files,
                                     Utilities.Callback<LocalReport> done) {
        if (!stillOnOriginalAccount(run)) { done.run(null); return; }
        if (dialogKind(run.account, run.source) != run.sourceKind) {
            done.run(localReport(run, expected, files, "Source identity or access could not be verified.")); return;
        }
        if (offset >= ids.size()) { done.run(localReport(run, expected, files, "")); return; }
        int end = Math.min(ids.size(), offset + LIMIT);
        List<Integer> batch = ids.subList(offset, end);
        TLObject request;
        if (run.sourceKind == TransferPeerBinding.CHANNEL) {
            TLRPC.Chat chat = MessagesController.getInstance(run.account).getChat(-run.source);
            if (chat == null || chat.id != -run.source || chat.access_hash == 0) {
                done.run(localReport(run, expected, files, "Source access could not be verified.")); return;
            }
            TLRPC.TL_inputChannel channel = new TLRPC.TL_inputChannel();
            channel.channel_id = chat.id; channel.access_hash = chat.access_hash;
            TLRPC.TL_channels_getMessages req = new TLRPC.TL_channels_getMessages();
            req.channel = channel; req.id.addAll(batch); request = req;
        } else {
            TLRPC.TL_messages_getMessages req = new TLRPC.TL_messages_getMessages();
            req.id.addAll(batch); request = req;
        }
        ConnectionsManager.getInstance(run.account).sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (!stillOnOriginalAccount(run)) { done.run(null); return; }
            if (dialogKind(run.account, run.source) != run.sourceKind || error != null || !(response instanceof TLRPC.messages_Messages)
                    || response instanceof TLRPC.TL_messages_messagesNotModified
                    || ((run.sourceKind == TransferPeerBinding.CHANNEL) != (response instanceof TLRPC.TL_messages_channelMessages))) {
                done.run(localReport(run, expected, files, "Source check stopped; unchecked items have no local-file verdict.")); return;
            }
            HashSet<Integer> seen = new HashSet<>();
            for (TLRPC.Message m : ((TLRPC.messages_Messages) response).messages) {
                if (m == null || !batch.contains(m.id) || !seen.add(m.id)) {
                    done.run(localReport(run, expected, files, "Source returned an unexpected batch; remaining items are unchecked.")); return;
                }
                if (m instanceof TLRPC.TL_messageEmpty) continue;
                if (!TransferPeerBinding.matches(run.sourceKind, run.source, rawKind(m.peer_id), rawDialog(m, run.owner))) continue;
                expected.put(m.id, expectedFile(m));
            }
            AndroidUtilities.runOnUIThread(() -> lookupSource(run, ids, end, expected, files, done), 400L);
        }));
    }

    private static ExpectedFile expectedFile(TLRPC.Message m) {
        ExpectedFile e = new ExpectedFile();
        if (m.media instanceof TLRPC.TL_messageMediaDocument) {
            TLRPC.Document document = m.media.document;
            if (document != null) {
                e.size = document.size;
                for (TLRPC.DocumentAttribute attribute : document.attributes) {
                    if (attribute instanceof TLRPC.TL_documentAttributeFilename
                            && attribute.file_name != null && !attribute.file_name.isEmpty()) {
                        e.name = attribute.file_name;
                        break;
                    }
                }
                if (e.name == null && document.file_name != null && !document.file_name.isEmpty()) {
                    e.name = document.file_name;
                }
            }
        }
        return e;
    }

    private static String shortName(String name) {
        return name.length() <= 60 ? name : name.substring(0, 57) + "...";
    }

    private static LocalReport localReport(Run run, HashMap<Integer, ExpectedFile> expected,
                                           ArrayList<LocalFileEvidence.SelectedFile> files, String note) {
        LocalReport report = new LocalReport(run);
        report.note = note;
        for (int id : run.selected) {
            ExpectedFile e = expected.get(id);
            if (e == null) {
                report.notChecked++;
                report.rows.add("#" + id + "  Not checked (source message unavailable)");
                continue;
            }
            boolean comparable = e.name != null && !e.name.isEmpty();
            LocalFileEvidence.SelectedFile candidate = LocalFileEvidence.bestCandidate(e.name, e.size, files);
            boolean sizeMatches = candidate != null && LocalFileEvidence.hasSize(candidate, e.size);
            switch (LocalFileEvidence.classify(false, comparable, candidate != null)) {
                case LOCAL_COPY_FOUND:
                    report.found++;
                    report.rows.add("#" + id + "  Local copy found (" + shortName(e.name) + ")");
                    break;
                case POSSIBLE_LOCAL_MATCH:
                    report.possible++;
                    report.rows.add("#" + id + "  Possible local match (" + shortName(e.name)
                            + (sizeMatches ? "; name and size match" : "; name matches, size differs or unknown") + ")");
                    break;
                case NO_MATCH_IN_SELECTED:
                    report.none++;
                    report.rows.add("#" + id + "  No match in selected files");
                    break;
                default:
                    report.notChecked++;
                    report.rows.add("#" + id + "  Not checked (no comparable file details)");
                    break;
            }
        }
        return report;
    }
}
