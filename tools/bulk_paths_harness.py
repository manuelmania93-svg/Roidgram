# Behavioral harness for Roidgram v4.44/v4.45 bulk paths.
# Pure simulation: control flow transcribed line-for-line from the shipped Java
# (forwardIdsInBatches SendMessagesHelper:2517-2640, sendDeleteChunks MessagesController:9895-9962,
#  bulkLoadPage SharedMediaLayout:7976-8047, continueSelectAll :7864-7909 + finish :8185-8195).
# Fake server is scripted per scenario. No network, no real ids, no real sends/deletes.
# Delays are recorded, not slept.

CHUNK = 100

class Sim:
    def __init__(self):
        self.toasts = []
        self.delays = []
        self.wakelock = 0   # +1 acquire, -1 release
        self.forwarded_ids = []
        self.deleted_ids = []
        self.pending_tasks = 0
        self.topic_refreshes = []  # v4.49: refreshForumTopicCountAfterBulkDelete calls

    def toast(self, s): self.toasts.append(s)

# ---------------- FORWARD (v4.45 forwardIdsInBatches) ----------------
# server.fetch(chunk_ids) -> ('ok', list_of_nonempty_ids) | ('flood', sec) | ('err',)
# server.forward(chunk_ids) -> ('landed', n) | ('fail',)
def run_forward(sim, ids, server, dedupe=None):
    sim.wakelock += 1  # acquireBulkForwardWakeLock
    sim.skipped = 0
    rec = {'chunks': 0, 'fetches': 0}
    pace = [10.0]  # v4.46 adaptive chunk delay, seconds
    rec['pace_log'] = []
    def flood(): pace[0] = min(20.0, pace[0] + 2.5)
    def okdecay(): pace[0] = max(10.0, pace[0] - 1.0)
    def walk(frm, sentSoFar, errRetries):
        if frm >= len(ids):
            sim.wakelock -= 1
            total = len(ids)
            skip_note = " %d already there (skipped)." % sim.skipped if sim.skipped else ""
            if sentSoFar + sim.skipped >= total:
                sim.toast("Done: %d forwarded.%s" % (sentSoFar, skip_note) if sim.skipped else "Forwarded all %d." % total)
            else:
                sim.toast("Forwarded %d of %d - %d did not go through (deleted or blocked).%s" % (sentSoFar, total, total - sentSoFar - sim.skipped, skip_note))
            return
        to = min(len(ids), frm + CHUNK)
        chunk = ids[frm:to]
        rec['fetches'] += 1
        r = server.fetch(chunk, frm // CHUNK)
        if r[0] == 'flood':
            flood()
            sim.toast("Telegram asks to wait %d s. Forwarding continues automatically." % r[1])
            sim.delays.append(r[1] + 1)
            walk(frm, sentSoFar, 0)          # 7-arg recursion resets errRetries
            return
        if r[0] == 'err':
            if errRetries < 3:
                sim.delays.append((errRetries + 1) * 15)
                walk(frm, sentSoFar, errRetries + 1)
            else:
                sim.wakelock -= 1
                sim.toast("Forwarding stopped at %d/%d (error, retried)." % (frm, len(ids)))
            return
        lst = [i for i in r[1]]  # TL_messageEmpty filtered server-side in fixture
        if dedupe is not None:
            before = len(lst)
            lst = [i for i in lst if server.key_of(i) not in dedupe]
            sim.skipped += before - len(lst)
        if not lst:
            sim.delays.append(pace[0])
            walk(to, sentSoFar, 0)
            return
        rec['chunks'] += 1
        f = server.forward(lst, frm // CHUNK)
        if f[0] == 'fail':
            if errRetries < 3:
                sim.delays.append((errRetries + 1) * 15)
                walk(frm, sentSoFar, errRetries + 1)
            else:
                sim.wakelock -= 1
                sim.toast("Forwarding stopped at %d/%d (error, retried)." % (frm, len(ids)))
            return
        sim.forwarded_ids.extend(lst[:f[1]])
        okdecay()
        rec['pace_log'].append(pace[0])
        sim.delays.append(pace[0])
        walk(to, sentSoFar + f[1], 0)
    walk(0, 0, 0)
    return rec

# ---------------- DELETE (v4.44 sendDeleteChunks) ----------------
# server.delete(chunk) -> ('ok',) | ('flood', sec) | ('err', text)
# ---------------- DELETE (v4.48 sendDeleteChunks) ----------------
# server.delete(chunk, idx) -> ('ok', pts_count) | ('flood', sec) | ('err', code)
# v4.48: the WHOLE remaining tail is persisted as one remainder task before each chunk;
# a kill (kill_at_call) loses only the in-memory chain; non-flood errors KEEP the remainder.
def run_delete(sim, ids, server, kill_at_call=None, topic_id=0):
    rec = {'chunks': 0, 'calls': 0, 'remainder': None}
    def walk(frm, deletedSoFar):
        rec['calls'] += 1
        if frm >= len(ids):
            rec['remainder'] = None
            sim.pending_tasks -= 1       # remainder task removed at the end
            sim.wakelock -= 1
            if topic_id:                 # v4.49: re-sync the topic header count from the server
                sim.topic_refreshes.append(topic_id)
            if len(ids) > 200:
                total = len(ids)
                sim.toast("Deleted %d messages." % total if deletedSoFar >= total
                          else "Deleted about %d of %d - the rest stays on the server." % (deletedSoFar, total))
            return
        if frm == 0:
            sim.wakelock += 1
        if rec['remainder'] is None:
            sim.pending_tasks += 1       # createPendingTask (later persists replace it: net 1)
        rec['remainder'] = ids[frm:]     # fresh remainder persisted BEFORE the chunk (old one replaced)
        if kill_at_call is not None and rec['calls'] == kill_at_call:
            sim.killed = True
            return                       # app dies with the request in flight; remainder survives
        to = min(len(ids), frm + CHUNK)
        chunk = ids[frm:to]
        rec['chunks'] += 1
        r = server.delete(chunk, frm // CHUNK)
        if r[0] == 'flood':
            sim.toast("Telegram asks to wait %d s. Deleting continues automatically." % r[1])
            sim.delays.append(r[1] + 1)
            walk(frm, deletedSoFar)
            return
        if r[0] == 'ok':
            sim.deleted_ids.extend(chunk[:r[1]])
            sim.delays.append(2)
            walk(to, deletedSoFar + r[1])   # v4.48: count pts_count, not chunk.size()
            return
        # non-flood error: remainder KEPT (v4.48), wake lock released, honest toast
        sim.wakelock -= 1
        if topic_id:                     # v4.49: count refresh also on stop (server state is settled)
            sim.topic_refreshes.append(topic_id)
        sim.toast("Deleted %d of %d - stopped (%s). The rest is still on the server and continues on the next app start." % (deletedSoFar, len(ids), r[1]))
    walk(0, 0)
    return rec

# ---------------- SEARCH-WALK SELECT-ALL (v4.45 bulkLoadPage) ----------------
# server.search(offset_id) -> ('ok', page_ids) | ('flood', sec) | ('err',)
def run_search_walk(sim, total, server):
    count = 0; retries = 0; stalls = 0; seen = set(); rec = {'pages': 0}
    def finish(problem):
        n = len(seen)
        sim.toast(problem if problem else "Selected all %d. Forward sends them in batches of 100." % n)
        return n
    def page(offset_id):
        nonlocal count, retries, stalls
        rec['pages'] += 1
        r = server.search(offset_id)
        if r[0] == 'flood':
            sim.delays.append(r[1] + 1); page(offset_id); return
        if r[0] == 'err':
            retries += 1
            if retries <= 8:
                sim.delays.append(2); page(offset_id)
            else:
                finish("Stopped at %d (network error). Selection kept so far." % count)
            return
        retries = 0
        msgs = r[1]
        last_id = 0
        for m in msgs:
            last_id = m if last_id == 0 else min(last_id, m)
            seen.add(m)
        count = len(seen)
        if not msgs or last_id == 0:
            if total > 0 and count < total * 9 // 10:
                stalls += 1
                if stalls <= 5:
                    sim.delays.append(2); page(offset_id)
                else:
                    finish("Found only %d of about %d (Telegram's search ended early). Forward sends only these." % (count, total))
                return
            finish(None); return
        if offset_id != 0 and last_id >= offset_id:
            stalls += 1
            if stalls <= 5:
                sim.delays.append(1.5); page(offset_id)
            else:
                finish("Stopped early at %d (paging stalled). Forward sends only these." % count)
            return
        stalls = 0
        page(last_id)
    page(0)
    return rec

# ---------------- TOPIC / LOADED-ITEMS WALK (continueSelectAll) ----------------
# server.load(max_id) -> ('ok', page_ids, end_reached) | ('noanswer',)  (noanswer = watchdog fires, nothing new)
def run_topic_walk(sim, approx_total, server):
    have = 0; stalls = 0; seen = []; end_reached = False; rec = {'pages': 0}
    while True:
        if end_reached:
            n = len(seen)
            sim.toast("Selected %d of about %d (Telegram stopped loading early). Tap select all again to try for the rest." % (n, approx_total)
                      if approx_total > n else "Selected %d." % n)
            return rec
        rec['pages'] += 1
        max_id = seen[-1] if seen else 0
        r = server.load(max_id)
        if r[0] == 'noanswer' or (r[0] == 'ok' and len(r[1]) == 0 and not r[2]):
            stalls += 1
            if stalls > 40:
                sim.toast("Select all stopped at %d: Telegram stopped answering. Tap select all again to continue." % have)
                return rec
            continue
        stalls = 0
        seen.extend(r[1]); have = len(seen)
        end_reached = r[2]

# ================= SCENARIOS =================
def ids(n): return list(range(1, n + 1))
results = []
def check(name, cond, detail=""):
    results.append((name, cond, detail))
    print(("PASS " if cond else "FAIL ") + name + (" | " + detail if detail else ""))

class CleanServer:
    def fetch(self, chunk, ci): return ('ok', chunk)
    def forward(self, lst, ci): return ('landed', len(lst))
    def delete(self, chunk, ci): return ('ok', len(chunk))
    def key_of(self, i): return i

# F1 clean 8000
s = Sim(); r = run_forward(s, ids(8000), CleanServer())
check("F1 clean 8000 forward", s.toasts[-1] == "Forwarded all 8000." and r['chunks'] == 80 and len(set(s.forwarded_ids)) == 8000 and s.wakelock == 0,
      "chunks=%d uniq=%d lock=%d" % (r['chunks'], len(set(s.forwarded_ids)), s.wakelock))

# F2 partial acks
class PartialServer(CleanServer):
    def forward(self, lst, ci):
        return ('landed', 60) if ci == 5 else ('landed', 90) if ci == 40 else ('landed', len(lst))
s = Sim(); r = run_forward(s, ids(8000), PartialServer())
check("F2 partial acks counted", s.toasts[-1] == "Forwarded 7950 of 8000 - 50 did not go through (deleted or blocked).", s.toasts[-1])

# F3 transient fetch error x2 then ok on chunk 10
class FlakyOnce(CleanServer):
    def __init__(self): self.left = 2
    def fetch(self, chunk, ci):
        if ci == 10 and self.left > 0: self.left -= 1; return ('err',)
        return ('ok', chunk)
s = Sim(); r = run_forward(s, ids(8000), FlakyOnce())
check("F3 transient retries recover", s.toasts[-1] == "Forwarded all 8000." and s.delays.count(15) == 1 and s.delays.count(30) == 1,
      "delays sample=%s" % [d for d in s.delays if d != 5][:4])

# F4 persistent fetch error from chunk 10
class DeadFrom10(CleanServer):
    def fetch(self, chunk, ci): return ('err',) if ci >= 10 else ('ok', chunk)
s = Sim(); r = run_forward(s, ids(8000), DeadFrom10())
check("F4 persistent error stops honestly", s.toasts[-1] == "Forwarding stopped at 1000/8000 (error, retried)." and s.wakelock == 0 and len(s.forwarded_ids) == 1000,
      s.toasts[-1])

# F5 FLOOD_WAIT_3 on chunk 20
class Flood20(CleanServer):
    def __init__(self): self.done = False
    def fetch(self, chunk, ci):
        if ci == 20 and not self.done: self.done = True; return ('flood', 3)
        return ('ok', chunk)
s = Sim(); r = run_forward(s, ids(8000), Flood20())
check("F5 flood wait recovers", s.toasts[-1] == "Forwarded all 8000." and any("wait 3 s" in t for t in s.toasts), "")

# F6 forward chunk !ok persistent on chunk 7
class FwdFail7(CleanServer):
    def forward(self, lst, ci): return ('fail',) if ci == 7 else ('landed', len(lst))
s = Sim(); r = run_forward(s, ids(8000), FwdFail7())
check("F6 failed chunk stops, no dupes", s.toasts[-1] == "Forwarding stopped at 700/8000 (error, retried)." and len(s.forwarded_ids) == 700 and len(set(s.forwarded_ids)) == 700,
      s.toasts[-1])

# F7 chunk of all-deleted (empty) messages skipped
class EmptyChunk3(CleanServer):
    def fetch(self, chunk, ci): return ('ok', []) if ci == 3 else ('ok', chunk)
s = Sim(); r = run_forward(s, ids(8000), EmptyChunk3())
check("F7 empty chunk skipped honestly", s.toasts[-1] == "Forwarded 7900 of 8000 - 100 did not go through (deleted or blocked).", s.toasts[-1])

# F8 adaptive pacing: floods at chunks 2 and 3 raise the delay toward 20s, clean chunks decay to the 10s floor
class Flood23(CleanServer):
    def __init__(self): self.seen = set()
    def fetch(self, chunk, ci):
        if ci in (2, 3) and ci not in self.seen: self.seen.add(ci); return ('flood', 3)
        return ('ok', chunk)
s = Sim(); r = run_forward(s, ids(8000), Flood23())
pl = r['pace_log']
check("F8 adaptive pacing 10-20s", s.toasts[-1] == "Forwarded all 8000." and pl[0] == 10.0 and pl[1] == 10.0 and pl[2] == 11.5 and pl[3] == 13.0 and pl[-1] == 10.0 and max(pl) <= 20.0 and min(pl) >= 10.0,
      "pace[0:5]=%s pace[-1]=%.1f min=%.1f max=%.1f" % (pl[:5], pl[-1], min(pl), max(pl)))

# D1 clean 8000 delete
s = Sim(); r = run_delete(s, ids(8000), CleanServer())
check("D1 clean 8000 delete", s.toasts[-1] == "Deleted 8000 messages." and r['chunks'] == 80 and len(set(s.deleted_ids)) == 8000 and s.pending_tasks == 0,
      "chunks=%d pending=%d" % (r['chunks'], s.pending_tasks))

# D2 flood then ok
class DelFlood5(CleanServer):
    def __init__(self): self.done = False
    def delete(self, chunk, ci):
        if ci == 5 and not self.done: self.done = True; return ('flood', 2)
        return ('ok', len(chunk))
s = Sim(); r = run_delete(s, ids(8000), DelFlood5())
check("D2 flood wait recovers", s.toasts[-1] == "Deleted 8000 messages." and any("wait 2 s" in t for t in s.toasts), "")

# D3 hard error at chunk 30
class DelErr30(CleanServer):
    def delete(self, chunk, ci): return ('err', 'MESSAGE_ID_INVALID') if ci == 30 else ('ok', len(chunk))
s = Sim(); r = run_delete(s, ids(8000), DelErr30())
check("D3 hard error keeps remainder for next start", s.toasts[-1] == "Deleted 3000 of 8000 - stopped (MESSAGE_ID_INVALID). The rest is still on the server and continues on the next app start." and s.pending_tasks == 1 and len(s.deleted_ids) == 3000 and r['remainder'] == ids(8000)[3000:],
      s.toasts[-1])

# D4 small delete 150 -> no final toast
s = Sim(); r = run_delete(s, ids(150), CleanServer())
check("D4 small delete stays silent (stock behavior)", len(s.toasts) == 0 and r['chunks'] == 2, "toasts=%d chunks=%d" % (len(s.toasts), r['chunks']))

# S1 search walk clean 8000
class SearchServer:
    def __init__(self, n): self.n = n
    def search(self, off):
        lo = 1 if off == 0 else off - 99  # descending pages of 100, ids n..1
        hi = self.n if off == 0 else off - 1
        if hi < 1: return ('ok', [])
        lo = max(1, hi - 99)
        return ('ok', list(range(hi, lo - 1, -1)))
s = Sim(); r = run_search_walk(s, 8000, SearchServer(8000))
check("S1 search walk clean 8000", s.toasts[-1] == "Selected all 8000. Forward sends them in batches of 100." and r['pages'] == 81, "pages=%d" % r['pages'])

# S2 empty page at 506 of 8000 (the observed bug shape)
class SearchEarlyEnd(SearchServer):
    def search(self, off):
        if off != 0 and off <= 7495: return ('ok', [])  # after id 7500 page -> nothing more (506 collected: ids 7501..8000 = 500... adjust: stop after 506)
        return super().search(off)
# build precisely: 506 ids collected = pages 8000..7495 (6 pages = 600)? Use ids 8000..7495 = 506 ids.
class SearchEarlyEnd2:
    def search(self, off):
        if off == 0: return ('ok', list(range(8000, 7900, -1)))
        if off > 7495: return ('ok', list(range(off - 1, max(off - 101, 7494), -1)))
        return ('ok', [])
s = Sim(); r = run_search_walk(s, 8000, SearchEarlyEnd2())
collected = s.toasts[-1]
check("S2 search ends early at 506 -> honest partial", collected == "Found only 506 of about 8000 (Telegram's search ended early). Forward sends only these.", collected)

# S3 empty page at 7800 (>=90%) -> treated as normal end
class SearchEnd7800:
    def search(self, off):
        if off == 0: return ('ok', list(range(8000, 7900, -1)))
        if off > 201: return ('ok', list(range(off - 1, max(off - 101, 200), -1)))
        return ('ok', [])
s = Sim(); r = run_search_walk(s, 8000, SearchEnd7800())
check("S3 >=90% end treated as complete (code tolerance)", s.toasts[-1].startswith("Selected all 7800"), s.toasts[-1])

# S4 no-progress page (server repeats same last id)
class SearchNoProgress:
    def __init__(self): self.n = 0
    def search(self, off):
        if self.n < 20: self.n += 1; return ('ok', list(range(8000 - self.n * 100, 8000 - (self.n + 1) * 100, -1)))
        return ('ok', [6000])  # last_id 6000 >= offset -> no progress
s = Sim(); r = run_search_walk(s, 8000, SearchNoProgress())
check("S4 paging stall -> honest stop", "Stopped early at" in s.toasts[-1] and "(paging stalled)" in s.toasts[-1], s.toasts[-1])

# S5 persistent network error
class SearchDead:
    def search(self, off): return ('err',)
s = Sim(); r = run_search_walk(s, 8000, SearchDead())
check("S5 network error stops at 9 tries", s.toasts[-1].startswith("Stopped at 0 (network error)"), s.toasts[-1])

# S6 flood then ok
class SearchFlood(SearchServer):
    def __init__(self, n): super().__init__(n); self.done = False
    def search(self, off):
        if off == 7900 and not self.done: self.done = True; return ('flood', 4)
        return super().search(off)
s = Sim(); r = run_search_walk(s, 8000, SearchFlood(8000))
check("S6 flood wait recovers", s.toasts[-1].startswith("Selected all 8000"), "")

# T1 topic walk clean 8000
class TopicServer:
    def __init__(self, n): self.n = n
    def load(self, max_id):
        hi = self.n if max_id == 0 else max_id - 1
        if hi < 1: return ('ok', [], True)
        lo = max(1, hi - 99)
        return ('ok', list(range(hi, lo - 1, -1)), lo == 1)
s = Sim(); r = run_topic_walk(s, 8000, TopicServer(8000))
check("T1 topic walk clean 8000", s.toasts[-1] == "Selected 8000.", s.toasts[-1])

# T2 topic walk: server stops answering at 506 (THE 506 HYPOTHESIS, topic path)
class TopicStuck:
    def __init__(self): self.pages = 0
    def load(self, max_id):
        if self.pages < 6:
            self.pages += 1
            hi = 8000 - (self.pages - 1) * 100
            lo = max(hi - 99, 7495)
            return ('ok', list(range(hi, lo - 1, -1)), False)  # 506 ids total, never endReached
        return ('noanswer',)
s = Sim(); r = run_topic_walk(s, 8000, TopicStuck())
check("T2 topic walk stuck at 506 -> 40-stall stop toast", s.toasts[-1] == "Select all stopped at 506: Telegram stopped answering. Tap select all again to continue.", s.toasts[-1])

# T3 topic walk: endReached at 506 with totalCount 8000 (v4.45 honest finish toast)
class TopicEndEarly:
    def __init__(self): self.pages = 0
    def load(self, max_id):
        if self.pages < 6:
            self.pages += 1
            hi = 8000 - (self.pages - 1) * 100
            lo = max(hi - 99, 7495)
            return ('ok', list(range(hi, lo - 1, -1)), self.pages == 6)
        return ('ok', [], True)
s = Sim(); r = run_topic_walk(s, 8000, TopicEndEarly())
check("T3 topic endReached at 506 -> honest count toast", s.toasts[-1] == "Selected 506 of about 8000 (Telegram stopped loading early). Tap select all again to try for the rest.", s.toasts[-1])

# DD1 forward-side dedupe: target already holds ids 1..300 -> those are skipped, rest forwards once
s = Sim(); r = run_forward(s, ids(8000), CleanServer(), dedupe=set(range(1, 301)))
check("DD1 dedupe skips existing 300", s.toasts[-1] == "Done: 7700 forwarded. 300 already there (skipped)." and len(s.forwarded_ids) == 7700 and not set(s.forwarded_ids) & set(range(1, 301)) and s.skipped == 300,
      s.toasts[-1])

# DD2 dedupe covers a whole chunk -> chunk skipped without sending, counted honestly
class EmptyWhenDeduped(CleanServer):
    pass
s = Sim(); r = run_forward(s, ids(300), CleanServer(), dedupe=set(range(101, 201)))  # chunk 2 fully duped
check("DD2 fully-duped chunk skipped", s.toasts[-1] == "Done: 200 forwarded. 100 already there (skipped)." and r['chunks'] == 2 and s.skipped == 100,
      "chunks=%d %s" % (r['chunks'], s.toasts[-1]))

# DUP1 dry-run counter: same name|size twice (re-upload) and same doc twice (forward) -> counted
def dupe_key(m):
    d = m.get('doc')
    if d:
        return ("n%s|%d" % (d['name'], d['size'])) if d.get('name') else "d%d" % d['id']
    p = m.get('photo')
    return "p%d" % p['id'] if p else None
def count_dupes(msgs):
    by = {}
    for m in msgs:
        k = dupe_key(m)
        if k: by[k] = by.get(k, 0) + 1
    groups = sum(1 for c in by.values() if c > 1)
    extra = sum(c - 1 for c in by.values() if c > 1)
    return groups, extra
fixture = ([{'doc': {'id': i, 'name': 'f%d.mkv' % i, 'size': 1000 + i}} for i in range(1, 101)]
           + [{'doc': {'id': 9001, 'name': 'f5.mkv', 'size': 1005}}]      # re-uploaded copy of f5
           + [{'doc': {'id': 9002, 'name': 'f7.mkv', 'size': 1007}}]      # re-uploaded copy of f7
           + [{'photo': {'id': 42}}, {'photo': {'id': 42}}]               # same photo forwarded twice
           + [{'doc': {'id': 50, 'name': 'f50.mkv', 'size': 1050}}])      # forwarded copy of f50 (same doc id AND name)
g, e = count_dupes(fixture)
check("DUP1 dry-run counts groups and newer copies", g == 4 and e == 4, "groups=%d extra=%d" % (g, e))

fails = [n for n, c, _ in results if not c]
print("\n%d/%d scenarios passed" % (len(results) - len(fails), len(results)))


class DelServer:
    def __init__(self, script): self.script = script
    def delete(self, chunk, idx):
        s = self.script.pop(idx, ('ok', len(chunk)))  # one-shot per chunk
        return ('ok', len(chunk)) if s == 'ok' else s

def test_v448_delete():
    ids = list(range(1, 351))  # 350 ids -> 4 chunks (100,100,100,50)

    # D48a clean run: all deleted, remainder cleared, wakelock balanced, full-count toast
    sim = Sim(); rem = run_delete(sim, ids, DelServer({}))['remainder']
    assert sim.deleted_ids == ids and rem is None and sim.wakelock == 0
    assert sim.toasts[-1] == "Deleted 350 messages."

    # D48b kill after 2 chunks: remainder holds the unsent tail; resume deletes it
    sim = Sim(); rem = run_delete(sim, ids, DelServer({}), kill_at_call=3)['remainder']
    assert sim.killed and rem == ids[200:] and len(sim.deleted_ids) == 200
    sim2 = Sim(); rem2 = run_delete(sim2, rem, DelServer({}))['remainder']
    assert sim2.deleted_ids == ids[200:] and rem2 is None and sim2.wakelock == 0
    # 150 < 200: no summary toast on the resume run by design

    # D48c non-flood error on chunk 2: remainder KEPT incl. failed chunk, honest toast, lock released
    sim = Sim(); rem = run_delete(sim, ids, DelServer({1: ('err', 'MESSAGE_ID_INVALID')}))['remainder']
    assert rem == ids[100:] and sim.wakelock == 0
    assert "continues on the next app start" in sim.toasts[-1] and "100 of 350" in sim.toasts[-1]

    # D48d pts_count honesty: server affects fewer than requested
    sim = Sim(); rem = run_delete(sim, ids, DelServer({0: ('ok', 80), 1: ('ok', 80), 2: ('ok', 80)}))['remainder']
    assert sim.toasts[-1] == "Deleted about 290 of 350 - the rest stays on the server."

    # D48e flood on chunk 1: waited, retried, completes
    sim = Sim(); rem = run_delete(sim, ids, DelServer({1: ('flood', 5)}))['remainder']
    assert 6 in sim.delays and rem is None and sim.deleted_ids == ids and sim.wakelock == 0

    print("v4.48 delete: 5/5")


test_v448_delete()


# ---------------- v4.49 ----------------
# (a) The old AlertsCreator deleteMessagesInBatches (>1000 ids, 1000-id requests, counted
# requested-not-affected, no persistence) is GONE; every selection above 100 ids routes
# through the v4.48 sendDeleteChunks machinery. Secret chats are excluded (random_ids path).
# (b) After a bulk delete finishes or stops, the forum topic's header count is re-synced
# from the server (reloadTopics on a stub topic), fixing stale counts like "657 messages"
# over an emptied topic.
def test_v449_delete():
    # D49a completion in a topic refreshes the counter once
    sim = Sim(); run_delete(sim, list(range(1, 351)), DelServer({}), topic_id=55)
    assert sim.topic_refreshes == [55]

    # D49b non-flood error also refreshes (deleted tail is settled server-side)
    sim = Sim(); run_delete(sim, list(range(1, 351)), DelServer({1: ('err', 'MESSAGE_ID_INVALID')}), topic_id=55)
    assert sim.topic_refreshes == [55]

    # D49c no topic (saved messages / non-forum dialog) -> no refresh
    sim = Sim(); run_delete(sim, list(range(1, 351)), DelServer({}))
    assert sim.topic_refreshes == []

    # D49d kill mid-run: no refresh (chain lost); the replayed remainder carries topic 0
    sim = Sim(); rem = run_delete(sim, list(range(1, 351)), DelServer({}), kill_at_call=3, topic_id=55)['remainder']
    assert sim.topic_refreshes == []
    sim2 = Sim(); run_delete(sim2, rem, DelServer({}))
    assert sim2.topic_refreshes == []

    # D49e his case: an 1800-id selection is 18 chunks of 100 through one machinery, full count
    sim = Sim(); run_delete(sim, list(range(1, 1801)), DelServer({}), topic_id=55)
    assert len(sim.deleted_ids) == 1800 and sim.toasts[-1] == "Deleted 1800 messages."
    assert sim.topic_refreshes == [55] and sim.wakelock == 0

    print("v4.49 delete: 5/5")


def test_v449_static():
    mc = open('TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java', encoding='utf-8').read()
    ac = open('TMessagesProj/src/main/java/org/telegram/ui/Components/AlertsCreator.java', encoding='utf-8').read()

    # old path fully removed
    for gone in ('deleteMessagesInBatches', 'BULK_DELETE_BATCH', 'bulkDeleteIds', 'bulkDeleteDialogs'):
        assert gone not in ac, gone

    # chunk routing excludes secret chats and passes the topic id
    assert 'taskRequest == null && encryptedChat == null && !scheduled && !quickReplies && !welcomeMessages && toSend != null && toSend.size() > 100' in mc
    assert 'sendDeleteChunks(dialogId, channelId, forAll, toSend, 0, 0, topicId);' in mc
    assert 'sendDeleteChunks(dialogId, replayChannelId, replayForAll, new ArrayList<>(replayIds), 0, 0, 0);' in mc

    # topic counter refresh wired into both settled exits and built as a stub reloadTopics
    assert mc.count('refreshForumTopicCountAfterBulkDelete(channelId, topicId);') == 2
    assert 'private void refreshForumTopicCountAfterBulkDelete(final long channelId, final int topicId)' in mc
    assert 'getTopicsController().reloadTopics(channelId, stubs, null)' in mc
    assert 't.id = topicId;' in mc

    print("v4.49 static: 4/4")


test_v449_delete()
test_v449_static()


# ---------------- v4.50 (Resync from server) ----------------
# Per-chat action: storage-only wipe of one dialog (MessagesStorage.deleteDialog(did, 1) -
# NO server request), forum topics reset (memory + topics table), dialogsNeedReload.
def test_v450_static():
    mc = open('TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java', encoding='utf-8').read()
    tc = open('TMessagesProj/src/main/java/org/telegram/messenger/TopicsController.java', encoding='utf-8').read()
    da = open('TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java', encoding='utf-8').read()

    # entry point: long-press preview menu item + confirm dialog -> resyncDialogFromServer
    assert 'resyncItem.setTextAndIcon("Resync from server", R.drawable.msg_retry)' in da
    assert "getMessagesController().resyncDialogFromServer(dialogId)" in da
    assert 'resyncBuilder.setPositiveButton("Resync"' in da

    # the wipe is storage-level only; the new code must NOT issue a server delete
    i = mc.index('public void resyncDialogFromServer(final long did)')
    body = mc[i:i+2600]
    assert 'getMessagesStorage().deleteDialog(did, 1);' in body
    assert 'AND mid < 0' in body and 'Resync cancelled' in body  # unsent/local-only guard runs before the wipe
    assert 'deleteHistory' not in body and 'sendRequest' not in body
    assert 'getTopicsController().resetChatTopics(chat.id);' in body
    assert 'NotificationCenter.dialogsNeedReload' in body

    # forum reset: clears the in-memory maps, the topics table rows, then refetches from server
    j = tc.index('public void resetChatTopics(final long chatId)')
    tbody = tc[j:j+1400]
    for needle in ('topicsByChatId.remove(chatId)', 'topicsMapByChatId.remove(chatId)',
                   'endIsReached.delete(chatId)', 'offsets.remove(chatId)',
                   'DELETE FROM topics WHERE did = ',
                   'loadTopics(chatId, false, LOAD_TYPE_PRELOAD)'):
        assert needle in tbody, needle

    print("v4.50 static: 3/3")


test_v450_static()


# ---------------- v4.51 (search-walk pacing + persisted forward tail) ----------------
# 1) The bulk-select search/filter walk pauses BETWEEN pages (adaptive 350ms..3s) instead of
#    firing messages.search back-to-back, which tripped escalating flood control and ended an
#    8000-item walk at ~2000 via the stall guard.
# 2) The remaining tail of a bulk forward is persisted before every 100-chunk (v4.48 remainder
#    pattern, pending-task type 104) and replayed on the next app start; a dedupe run re-scans
#    the target before replaying so the pre-kill part is not duplicated.
def test_v451_static():
    sml = open('TMessagesProj/src/main/java/org/telegram/ui/Components/SharedMediaLayout.java', encoding='utf-8').read()
    smh = open('TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java', encoding='utf-8').read()
    ms = open('TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java', encoding='utf-8').read()

    # pacing: constants, flood bump, and the delayed next-page call
    assert 'BULK_PAGE_DELAY_MIN_MS = 350' in sml and 'BULK_PAGE_DELAY_MAX_MS = 3000' in sml
    assert 'bulkPageDelayMs = Math.min(BULK_PAGE_DELAY_MAX_MS, bulkPageDelayMs + 750);' in sml
    assert 'runOnUIThread(() -> bulkLoadPage(tab, nextOffsetId, total), pageDelay);' in sml

    # tail persisted before each chunk; natural end consumes it
    assert 'final long freshTail = persistForwardTail(srcDialog, peer, topMsgId, forwardFromMyName, bulkForwardDedupe != null, ids, from, auditKey);' in smh
    assert 'data.writeInt32(auditKey == null ? 104 : 105);' in smh
    i = smh.index('final int sentSoFar, final int errRetries, final long tailTaskId, final String auditKey) {')
    worker = smh[i:i+12000]  # window covers the whole worker incl. v4.53 routing growth
    assert 'getMessagesStorage().removePendingTask(tailTaskId);' in worker
    assert worker.count('restTail') >= 6  # declaration + 5 threaded recursions

    # replay: consumes the old task, re-scans the target when dedupe was on
    j = smh.index('public void replayForwardTail(')
    body = smh[j:j+1800]
    assert 'getMessagesStorage().removePendingTask(taskId);' in body
    assert 'collectTargetMedia(peer, topMsgId, dedupe, null, ok ->' in body

    # replay wired into pending-task loading with bounds check
    k = ms.index('case 104:')
    cbody = ms[k:k+1500]
    assert 'fwdCount <= 0 || fwdCount > 200000' in cbody
    assert 'getSendMessagesHelper().replayForwardTail(fwdSrc, fwdPeer, fwdTopicId, fwdByName, fwdDedupe, fwdIds, taskId, auditKey)' in cbody

    print("v4.51 static: 3/3")


test_v451_static()


# ---------------- v4.52 (locked chunks -> LockedTransfer queue) ----------------
# Bulk-forward chunks that need the locked (AyuForward) path are enqueued as persisted
# LockedTransfer jobs (visible in "Locked transfers", resumable) instead of the in-memory
# AyuForward path. Counting stays honest: queued items are reported separately from sent.
def test_v452_static():
    smh = open('TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java', encoding='utf-8').read()

    # routing: locked chunk -> enqueue + start once, walk continues
    # (v4.53 merged the condition with the monitored branch; locked chunks still enqueue
    # with reupload=true via lockedChunk)
    assert 'hasAyuForwardMessages(list)' in smh
    assert 'LockedTransferRunner.enqueue(\n                            currentAccount, srcDialog, peer, topMsgId, false, true, srcTitle, list, lockedChunk, chunkAuditKey);' in smh
    assert 'LockedTransferRunner.start(queuedJob, null);' in smh
    assert 'if (!bulkForwardQueueStarted) {' in smh

    # accounting: queued tracked and part of the final count
    assert 'private int bulkForwardQueued;' in smh
    assert 'bulkForwardQueued = 0;' in smh
    assert 'final int missing = total - sentSoFar - skipped - queued;' in smh
    assert 'item(s) queued in Locked transfers.' in smh  # wording generalized in v4.53 (locked + monitored)

    print("v4.52 static: 2/2")


test_v452_static()


# ---------------- v4.52b (locked transfer auto-resume on rate limits/timeouts) ----------------
# A batch ending without the user asking (FLOOD_WAIT, timeout, connection drop, or 5 items
# failing in a row) no longer stops the job: the runner waits (honoring FLOOD_WAIT's
# duration, else exponential backoff) and resumes with the failed items pending again.
def test_v452b_static():
    r = open('TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransferRunner.java', encoding='utf-8').read()

    # auto-resume mechanism
    assert 'private static final int MAX_AUTO_RESUME = 8;' in r
    assert 'private static int autoResumeRetries;' in r
    assert 'autoResumeBatch(job,' in r

    # batch failure routes to auto-resume unless the user stopped it
    assert 'finish("Paused.");' in r and '} else if (stoppedOnUncertain) {' in r and 'autoResumeBatch(job, reason);' in r
    assert 'autoResumeBatch(job, MAX_FAIL_STREAK + " items in a row could not be sent");' in r

    # FLOOD_WAIT duration honored; other failures back off
    assert 'reason.contains("FLOOD_WAIT_")' in r
    assert 'Math.min(240, 15 << Math.min(autoResumeRetries - 1, 4));' in r

    # failed items get another chance; uncertain items are never re-sent
    assert "job.states[i] == LockedTransferJob.FAILED" in r
    assert "job.states[i] = LockedTransferJob.PENDING" in r

    # progress resets the counter; fresh start resets it (v4.53's forward-mode success
    # adds a third reset site)
    assert r.count('autoResumeRetries = 0;') >= 2

    # user stop during the wait still wins (delayed step() handles it)
    assert 'if (current == job) {\n                step();' in r

    print("v4.52b static: 2/2")


test_v452b_static()


# ---------------- v4.53 (monitored native forward queue for >1000 bulks) ----------------
# Unlocked bulk forwards strictly over 1000 items automatically go through the monitored
# queue (progress, resume, rate-limit handling) as NATIVE forwards - TL_messages_forwardMessages
# per batch with a real server ack, keeping "Forwarded from". 1000 and below stay native
# fire-and-forget. FLOOD_WAIT on the send is exact here, so the shared auto-resume waits the
# precise duration. A bad id is isolated (batch retried one by one) and marked failed.
def test_v453_static():
    smh = open('TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java', encoding='utf-8').read()
    job = open('TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransferJob.java', encoding='utf-8').read()
    store = open('TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransferStore.java', encoding='utf-8').read()
    runner = open('TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransferRunner.java', encoding='utf-8').read()

    # threshold: strictly >1000, evaluated per walk entry
    assert 'bulkForwardMonitored = ids.length - from > 1000;' in smh
    assert 'private boolean bulkForwardMonitored;' in smh

    # chunk size 250 for monitored runs, 100 otherwise
    assert 'bulkForwardMonitored ? 250 : 100' in smh

    # routing: locked or monitored chunks enqueue; monitored passes reupload=false
    assert 'if (hasAyuForwardMessages(list) || bulkForwardMonitored) {' in smh
    assert 'srcTitle, list, lockedChunk, chunkAuditKey);' in smh
    assert '"Large bulk: forwarding runs monitored in Locked transfers (progress + resume)."' in smh

    # job mode flag, persisted backward-compatibly (old jobs default to reupload)
    assert 'public boolean reupload = true;' in job
    assert 'public int requeueInflight()' in job
    assert 'o.put("reupload", j.reupload);' in store
    assert 'j.reupload = o.optBoolean("reupload", true);' in store

    # runner: forward-mode branch + native forward sender with real ack
    assert 'stepNativeForward(job);' in runner
    assert 'new TLRPC.TL_messages_forwardMessages()' in runner
    assert 'req.silent = !job.notify' in runner
    assert 'req.drop_author = job.hideCaption' in runner
    assert 'req.top_msg_id = job.threadId;' in runner

    # FLOOD_WAIT on send: exact duration via the shared auto-resume; nothing was delivered
    # so the batch goes back to pending (not uncertain)
    assert 'job.requeueInflight();\n                autoResumeBatch(job, error.text);' in runner

    # bad-id isolation: multi-id batch retries one by one, single failure is skipped
    assert 'private static boolean forwardIsolate;' in runner
    assert 'final int limit = forwardIsolate ? 1 : 10;' in runner
    assert 'forwardIsolate = true;' in runner

    print("v4.53 static: 2/2")


test_v453_static()


# ---------------- v4.54 (all selection-based locked forwards go into the queue) ----------------
# The v4.52 routing only existed in the media-tab bulk walk; standard selection forwards
# (chat multi-select, media gallery, PhotoViewer, albums) still ran locked chunks through a
# fresh in-memory AyuForward, so Locked transfers stayed empty. v4.54 routes them at the
# shared chokepoint (sendMessageSmart + sendMessageSmartChunks) into the persisted queue.
# Scheduled and paid forwards keep the in-memory path; the oversize-video question still
# asks first.
def test_v454_static():
    smh = open('TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java', encoding='utf-8').read()

    # the chokepoint helper exists and enqueues + starts with the same runner API
    assert 'private boolean enqueueLockedForward(' in smh
    assert 'LockedTransferRunner.enqueue(\n                currentAccount, srcDialog, peer, replyToTopMsg != null ? replyToTopMsg.getId() : 0, hideCaption, notify, title, messages);' in smh
    assert 'LockedTransferRunner.start(job, replyToTopMsg);' in smh
    assert '"Locked transfer queued: " + count + " items.' in smh

    # scheduled/paid forwards are excluded (cannot be persisted jobs)
    assert 'if (scheduleDate != 0 || payStars != 0 || messages == null || messages.isEmpty()) {' in smh

    # both locked branches route through it, oversize question keeps priority
    assert '&& !enqueueLockedForward(messages, peer, hideCaption, notify, scheduleDate, payStars, replyToTopMsg)) {' in smh
    assert 'if (enqueueLockedForward(chunk, peer, hideCaption, notify, scheduleDate, payStars, replyToTopMsg)) {' in smh
    assert smh.count('offerQueueForOversizeVideo(chunk, peer, replyToTopMsg, hideCaption, notify, scheduleDate, payStars, goAyuChunk)') == 1
    assert smh.count('offerQueueForOversizeVideo(messages, peer, replyToTopMsg, hideCaption, notify, scheduleDate, payStars, goAyu)') == 1

    # the chunk walk continues after enqueueing (queue serializes the jobs)
    assert smh.count('sendMessageSmartChunks(chunks, ayuForwardModes, index + 1, true, peer') >= 2

    print("v4.54 static: 2/2")


test_v454_static()


# ---------------- v4.55 (job card shows current item name, phase, and progress) ----------------
# The Locked transfers job card now shows which item is being worked on (real file name
# when available, else a media description), which phase it is in (downloading from
# source / uploading / server-side forwarding), a per-item progress bar (determinate when
# byte progress exists, indeterminate otherwise), and an always-on job-level bar.
def test_v455_static():
    job = open('TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransferJob.java', encoding='utf-8').read()
    store = open('TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransferStore.java', encoding='utf-8').read()
    runner = open('TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransferRunner.java', encoding='utf-8').read()
    act = open('TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransfersActivity.java', encoding='utf-8').read()

    # per-item labels: model + persistence (backward compatible)
    assert 'public final java.util.HashMap<Integer, String> labels = new java.util.HashMap<>();' in job
    assert 'optJSONObject("labels")' in store
    assert 'o.put("labels", lbs)' in store

    # labels are captured at enqueue for every message
    assert 'job.labels.put(m.getId(), labelFor(m));' in runner
    assert 'static String labelFor(MessageObject m)' in runner

    # runner exposes the active item's label/phase and polls source-download progress
    assert 'public static String getActiveItemLabel()' in runner
    assert 'public static int getActiveItemPct()' in runner
    assert 'private static final Runnable itemTicker' in runner
    assert 'ImageLoader.getInstance().getFileProgress(key)' in runner
    assert '"Downloading from source"' in runner
    assert '"Forwarding (server-side)"' in runner
    assert 'activeItemDownloading = false;' in runner

    # card: current-item line, always-on job bar, indeterminate per-item bar
    assert 'text("Current: " + label, false, false)' in act
    assert 'jobBar.setMax(total);' in act
    assert 'pb.setIndeterminate(true);' in act

    print("v4.55 static: 4/4")


test_v455_static()


# ---------------- v4.56 (real acks for every item + download-phase display) ----------------
# Album members no longer skip the delivery wait: every item counts as sent only after
# its real server ack (albums send serially; groupToken still groups them visually).
# The job card also stays alive during the batch download phase (before the first
# onItemStart): the ticker shows the first pending item's live download.
def test_v456_static():
    ayu = open('TMessagesProj/src/main/java/com/radolyn/ayugram/AyuForward.java', encoding='utf-8').read()
    runner = open('TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransferRunner.java', encoding='utf-8').read()

    # no item may skip the ack wait anymore
    assert 'boolean waitForMessage = groupState.groupToken == null || groupState.finalItem;' not in ayu
    assert 'boolean waitForUpload = groupState.groupToken == null;' not in ayu
    assert 'boolean waitForMessage = true;' in ayu
    assert 'boolean waitForUpload = true;' in ayu

    # unsupported media must not count as sent
    assert '"Unsupported media type - nothing was sent."' in ayu
    assert 'lastItemResult = AyuSequentialUtils.SEND_FAILED;\n        return false;\n    }' in ayu

    # download-phase display branch in the ticker
    assert 'v4.56: batch download phase' in runner
    assert 'int firstPending = current.nextPendingIndex(0);' in runner
    assert 'FileLoader.getInstance(current.account).isLoadingFile(dlKey)' in runner
    assert 'activeItemLabel = lbl != null ? lbl : labelFor(pm);' in runner

    print("v4.56 static: 4/4")

    # v4.58: a bound waiter completes only when ITS sending id leaves the queue (no size heuristic).
    waiter = open("TMessagesProj/src/main/java/com/radolyn/ayugram/utils/seq/DummyMessageWaiter.java", encoding="utf-8").read()
    assert "v4.58: a BOUND item completes only when ITS OWN id leaves the queue." in waiter
    assert "if (!currentIds.contains(sendingId)) {" in waiter
    assert "Never-bound fallback only" in waiter

    print("v4.58 static: 3/3")

    # v4.60: ETA honesty rules (warm-up, stall label, burst clamp, quantization).
    eta = open("TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/TransferEta.java", encoding="utf-8").read()
    assert "WARMUP_MS = 8000L" in eta
    assert '"  ·  stalled"' in eta
    assert "instantRate > 3.0 * s.rate" in eta
    assert "((secs + 4) / 5) * 5" in eta

    print("v4.60 static: 4/4")

    # v4.59+v4.61: background hardening + resume memory.
    runner2 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransferRunner.java", encoding="utf-8").read()
    svc = open("TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransferService.java", encoding="utf-8").read()
    launch = open("TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java", encoding="utf-8").read()
    manifest = open("TMessagesProj/src/main/AndroidManifest.xml", encoding="utf-8").read()
    assert "acquireWakeLock();" in runner2 and "releaseWakeLock();" in runner2
    assert "return START_STICKY;" in svc
    assert "LockedTransferRunner.resumeInterrupted();" in launch
    assert "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" in manifest

    print("v4.61 static: 4/4")

    # v4.62: per-item message-id receipts (waiter -> runner -> store -> UI).
    waiter2 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/utils/seq/DummyMessageWaiter.java", encoding="utf-8").read()
    job2 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransferJob.java", encoding="utf-8").read()
    store2 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransferStore.java", encoding="utf-8").read()
    act2 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransfersActivity.java", encoding="utf-8").read()
    assert "confirmedServerId" in waiter2 and "confirmedAt" in waiter2
    assert "noteSent" in job2 and "sentReceipts" in job2
    assert '"receipts"' in store2
    assert "Verified delivered: " in act2

    print("v4.62 static: 4/4")

    # v4.63: pause aborts the batch download wait.
    seq = open("TMessagesProj/src/main/java/com/radolyn/ayugram/utils/seq/AyuSequentialUtils.java", encoding="utf-8").read()
    ayu2 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/AyuForward.java", encoding="utf-8").read()
    assert "java.util.function.BooleanSupplier abort" in seq
    assert "waiter.cancelPendingDownloads();" in seq
    assert "() -> stopRequested || disposed" in ayu2

    print("v4.63 static: 3/3")

    # v4.65: strict order - uncertain blocks the queue.
    runner3 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransferRunner.java", encoding="utf-8").read()
    assert "stoppedOnUncertain = true;" in runner3
    assert "Stopped at an unconfirmed item" in runner3
    assert runner3.count("stoppedOnUncertain = false;") >= 1

    print("v4.65 static: 3/3")

    # v4.65b: cancel/abort plumbing + album position display.
    seq2 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/utils/seq/AyuSequentialUtils.java", encoding="utf-8").read()
    sw = open("TMessagesProj/src/main/java/com/radolyn/ayugram/utils/seq/SyncWaiter.java", encoding="utf-8").read()
    ayu3 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/AyuForward.java", encoding="utf-8").read()
    act3 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransfersActivity.java", encoding="utf-8").read()
    assert "cancelFileUpload(uploadPath, false)" in seq2 and "return SEND_UNCERTAIN;" in seq2
    assert "abortNow" in sw
    assert "() -> stopRequested || disposed" in ayu3
    assert "getActiveItemGroupInfo" in act3 and "left in queue" in act3

    print("v4.65b static: 4/4")

    # v4.66: rate-limit mechanic - detect, display, stagger, auto-continue in order.
    tracker = open("TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/FloodWaitTracker.java", encoding="utf-8").read()
    sw2 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/utils/seq/SyncWaiter.java", encoding="utf-8").read()
    waiter3 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/utils/seq/DummyMessageWaiter.java", encoding="utf-8").read()
    upo = open("TMessagesProj/src/main/java/org/telegram/messenger/FileUploadOperation.java", encoding="utf-8").read()
    smh = open("TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java", encoding="utf-8").read()
    runner4 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransferRunner.java", encoding="utf-8").read()
    ayu4 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/AyuForward.java", encoding="utf-8").read()
    act4 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransfersActivity.java", encoding="utf-8").read()
    assert "FLOOD_WAIT_" in tracker and "SLOWMODE_WAIT_" in tracker and "describe" in tracker
    assert "noteRejectedMessage" in tracker and "noteRejectedPath" in tracker
    assert "consumeRejected" in tracker and "shouldRequeueAfterFlood" in tracker
    assert "FloodWaitTracker.remainingMs(currentAccount)" in sw2
    assert "FloodWaitTracker.isActive(currentAccount)" in waiter3
    assert "FloodWaitTracker.noteRejectedPath(currentAccount, uploadingFilePath, error.text)" in upo
    assert "FloodWaitTracker.noteRejectedMessage(currentAccount, newMsgObj.id, error.text)" in smh
    assert "FloodWaitTracker.isActive(job.account)" in runner4 and "startFloodTicker();" in runner4
    assert "FloodWaitTracker.note(job.account, reason" in runner4
    assert "FloodWaitTracker.shouldRequeueAfterFlood(result" in runner4
    assert "job.requeueFlood(m.getId());" in runner4
    job3 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransferJob.java", encoding="utf-8").read()
    assert "public void requeueFlood(int messageId)" in job3
    seq3 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/utils/seq/AyuSequentialUtils.java", encoding="utf-8").read()
    assert "receipt.localId = messageWaiter.sendingId;" in seq3
    assert "lastItemFloodRejected" in ayu4 and "consumeRejected(currentAccount, receipt.localId" in ayu4
    assert "FloodWaitTracker.isActive(currentAccount) && !stopRequested && !disposed" in ayu4
    assert "FloodWaitTracker.describe(j.account)" in act4
    test4 = open("TMessagesProj/src/test/java/org/telegram/ui/FloodWaitTrackerTest.java", encoding="utf-8").read()
    assert "unrelatedAccountFloodDoesNotRequeueGenericFailure" in test4
    assert "lostAckUncertainIsNeverAutoRetried" in test4
    assert "evidenceIsConsumedOnce" in test4
    wf = open(".github/workflows/roidgram-build.yml", encoding="utf-8").read()
    assert "--tests 'org.telegram.ui.FloodWaitTrackerTest'" in wf

    print("v4.66 static: 16/16")

    # v4.67: mass-missing guard + verify-before-resend (duplicate protection) + attempt ledger.
    job5 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransferJob.java", encoding="utf-8").read()
    store5 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransferStore.java", encoding="utf-8").read()
    runner5 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransferRunner.java", encoding="utf-8").read()
    act5 = open("TMessagesProj/src/main/java/com/radolyn/ayugram/transfer/LockedTransfersActivity.java", encoding="utf-8").read()
    test5 = open("TMessagesProj/src/test/java/org/telegram/ui/LockedTransferJobTest.java", encoding="utf-8").read()
    assert "requeueForVerify" in job5 and "adoptVerified" in job5 and "noteAttempt" in job5
    assert "missingGuardHold" in job5 and "missingMarked" in job5
    assert '"verifyIds"' in store5 and '"attempts"' in store5 and '"missingHold"' in store5
    assert "missing.size() > 5 && missing.size() * 5 > want.size()" in runner5
    assert "verifyBeforeSend(job);" in runner5 and "countTargetMatches" in runner5
    assert "collectTargetMedia(job.targetDialogId, job.threadId" in runner5
    assert "job.noteAttempt(m.getId());" in runner5
    assert "job.states[i] == LockedTransferJob.UNCERTAIN" in runner5  # generalized strict-order block
    assert "j.requeueForVerify();" in act5 and "Skip missing" in act5
    assert "Missing in source: " in act5 and "j.verifyHold" in act5
    assert "requeueForVerifyFlagsUncertainOnly" in test5 and "adoptVerifiedMarksSentWithReceiptAndClearsFlag" in test5
    assert "noteAttemptKeepsTheFirstTimestamp" in test5

    print("v4.67 static: 11/11")


test_v456_static()
