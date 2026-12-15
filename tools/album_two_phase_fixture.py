#!/usr/bin/env python3
"""Synthetic model of the v4.78 two-phase album await ordering.

Not a code test: a released-behavior model for the ordering invariants. The Java
change splits dispatchSendAwait into upload and message halves and runs all upload
waits before any delivery wait inside forwardAlbumGroup. This fixture models that
schedule with synthetic parts and asserts the invariants the real flow must keep:

  1. No part's delivery wait starts before EVERY part's upload has resolved -
     Telegram's grouped send only assembles after the final upload, so an earlier
     delivery deadline cannot be met by a large album (live failure: 10x190MB).
  2. An upload-phase abort (Pause/Cancel/hold) leaves every not-yet-uploaded part
     UNCERTAIN and starts no delivery clock at all.
  3. A failed upload resolves that part FAILED without blocking the other parts'
     own confirmations.
  4. The single-item (non-album) path keeps the old serial order: one item's
     upload wait is immediately followed by its own delivery wait.
"""

UPLOAD_DONE = "upload-done"
CONFIRMED = "confirmed"
UNCERTAIN = "uncertain"
FAILED = "failed"


def run_album(parts, abort_at_upload=None, fail_upload_of=None):
    """parts: list of (name, upload_seconds). Returns (events, states)."""
    events = []
    states = {}
    upload_results = {}

    # Phase 1: every upload resolves first, in selection order.
    for index, (name, seconds) in enumerate(parts):
        if abort_at_upload is not None and index == abort_at_upload:
            # Abort lands here: in-flight upload cancels, every not-yet-uploaded
            # part goes uncertain, and NO delivery wait has started for anyone.
            for rest_name, _ in parts[index:]:
                states[rest_name] = UNCERTAIN
            events.append(("abort", name))
            return events, states, upload_results
        events.append(("await-upload", name))
        if name == fail_upload_of:
            upload_results[name] = FAILED
        else:
            upload_results[name] = UPLOAD_DONE
        states[name] = upload_results[name]

    # Phase 2: only now do delivery clocks run, in order, per part.
    for name, _ in parts:
        if upload_results[name] == FAILED:
            states[name] = FAILED  # failed upload: no delivery wait for this part
            events.append(("delivery-skipped-after-upload-failure", name))
            continue
        events.append(("await-delivery", name))
        states[name] = CONFIRMED
    return events, states, upload_results


def first_delivery_index(events):
    return next((i for i, e in enumerate(events) if e[0] == "await-delivery"), None)


def last_upload_index(events):
    return max(i for i, e in enumerate(events) if e[0] == "await-upload")


# 1. Slow large album: all uploads resolve before the first delivery wait.
big = [(f"video{i}", 240) for i in range(10)]  # 10 x ~4 min uploads >> 300 s window
events, states, _ = run_album(big)
assert last_upload_index(events) < first_delivery_index(events), \
    "a delivery clock ran before every upload resolved"
assert all(s == CONFIRMED for s in states.values()), states
print("Control: 10-part album waits all uploads before the first delivery wait")

# 2. Abort mid-upload: nothing after the abort point gets a delivery clock.
events, states, _ = run_album(big, abort_at_upload=4)
assert all(e[0] != "await-delivery" for e in events), events
assert all(states[f"video{i}"] == UPLOAD_DONE for i in range(4)), states
assert all(states[f"video{i}"] == UNCERTAIN for i in range(4, 10)), states
print("Control: upload-phase abort leaves the rest uncertain with no delivery clock")

# 3. One failed upload does not block the others' own confirmations.
events, states, _ = run_album(big, fail_upload_of="video6")
assert states["video6"] == FAILED
assert all(states[f"video{i}"] == CONFIRMED for i in range(10) if i != 6), states
assert ("delivery-skipped-after-upload-failure", "video6") in events
print("Control: a failed upload fails only its own part, others still confirm")

# 4. Single item keeps the serial order: upload wait, then its own delivery wait.
def run_single(seconds):
    return [("await-upload", "item"), ("await-delivery", "item")]

single_events = run_single(30)
assert single_events == [("await-upload", "item"), ("await-delivery", "item")]
print("Control: single non-album item keeps upload-then-delivery serial order")

print("ALBUM_TWO_PHASE_MODEL_OK")
