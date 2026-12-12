package com.radolyn.ayugram.utils.seq;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.NotificationCenter;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public abstract class SyncWaiter implements NotificationCenter.NotificationCenterDelegate {

    private static final long DEFAULT_TIMEOUT_SECONDS = 300L;

    protected final int currentAccount;
    protected final ArrayList<Integer> notifications = new ArrayList<>();

    private final CountDownLatch latch = new CountDownLatch(1);
    private final AtomicBoolean subscribed = new AtomicBoolean(false);
    private final AtomicBoolean released = new AtomicBoolean(false);

    private volatile boolean timedOut;

    protected SyncWaiter(int currentAccount) {
        this.currentAccount = currentAccount;
    }

    public void subscribe() {
        if (notifications.isEmpty()) {
            throw new IllegalStateException("No notifications configured");
        }
        runOnUiThreadBlocking(() -> {
            if (!subscribed.compareAndSet(false, true)) {
                return;
            }
            for (int i = 0; i < notifications.size(); i++) {
                NotificationCenter.getInstance(currentAccount).addObserver(this, notifications.get(i));
            }
        });
    }

    protected void unsubscribe() {
        release();
    }

    /** v4.65: external abort (Pause/Cancel) - releases the latch; callers must check their own abort flag. */
    public final void abortNow() {
        release();
    }

    protected final void release() {
        if (!released.compareAndSet(false, true)) {
            return;
        }
        runOnUiThreadBlocking(() -> {
            if (!subscribed.compareAndSet(true, false)) {
                return;
            }
            for (int i = 0; i < notifications.size(); i++) {
                NotificationCenter.getInstance(currentAccount).removeObserver(this, notifications.get(i));
            }
        });
        latch.countDown();
    }

    private volatile long deadline;

    /**
     * Extends the wait window from now. Upload waiters call this on every progress
     * event, so a healthy long upload never times out - only a stalled one does.
     */
    protected final void touch() {
        deadline = System.currentTimeMillis() + DEFAULT_TIMEOUT_SECONDS * 1000L;
    }

    public boolean await() {
        if (deadline == 0) {
            touch();
        }
        boolean completed = false;
        while (!completed) {
            // v4.66: a known Telegram rate limit must never expire the window into
            // "uncertain" - the ack can only arrive after the flood, so wait it out
            // (plus a 30 s grace for the send to land).
            long floodMs = com.radolyn.ayugram.transfer.FloodWaitTracker.remainingMs(currentAccount);
            if (floodMs > 0) {
                deadline = Math.max(deadline, System.currentTimeMillis() + floodMs + 30000L);
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            try {
                completed = latch.await(remaining, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        timedOut = !completed;
        if (!completed) {
            release();
        }
        return completed;
    }

    public boolean isTimedOut() {
        return timedOut;
    }

    protected final boolean isReleased() {
        return released.get();
    }

    private void runOnUiThreadBlocking(Runnable action) {
        if (Thread.currentThread() == ApplicationLoader.applicationHandler.getLooper().getThread()) {
            action.run();
            return;
        }
        CountDownLatch done = new CountDownLatch(1);
        AndroidUtilities.runOnUIThread(() -> {
            try {
                action.run();
            } finally {
                done.countDown();
            }
        });
        try {
            done.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
