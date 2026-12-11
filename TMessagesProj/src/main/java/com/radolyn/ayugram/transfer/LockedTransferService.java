package com.radolyn.ayugram.transfer;

import android.app.Notification;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.NotificationsController;

/** Keeps the process alive while a locked-content job runs. */
public class LockedTransferService extends Service {
    private static final int ID = 7391;
    private static LockedTransferService instance;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private static Notification build() {
        NotificationsController.checkOtherNotificationsChannel();
        LockedTransferJob job = LockedTransferRunner.getCurrent();
        NotificationCompat.Builder b = new NotificationCompat.Builder(ApplicationLoader.applicationContext);
        b.setSmallIcon(android.R.drawable.stat_sys_upload);
        b.setChannelId(NotificationsController.OTHER_NOTIFICATIONS_CHANNEL);
        b.setContentTitle("Locked transfer");
        b.setOnlyAlertOnce(true);
        b.setOngoing(true);
        if (job != null) {
            int total = job.ids.size();
            int sent = job.count(LockedTransferJob.SENT);
            b.setContentText(sent + " / " + total + "  " + LockedTransferRunner.getStatus());
            if (LockedTransferRunner.getProgressPct() >= 0) {
                b.setContentText(LockedTransferRunner.getProgressPhase() + " " + LockedTransferRunner.getProgressPct() + "%  (" + sent + " / " + total + ")");
                b.setProgress(100, LockedTransferRunner.getProgressPct(), false);
            } else {
                b.setProgress(total, sent, false);
            }
        } else {
            b.setContentText(LockedTransferRunner.getStatus());
        }
        return b.build();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        instance = this;
        try {
            Notification n = build();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(ID, n);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        if (!LockedTransferRunner.isRunning()) {
            // v4.59: the system restarted the service after a process kill (null intent) -
            // pick up a job that was running (pending, no error, logged-in account) instead
            // of dying with the app. User-paused jobs carry lastError and are left alone.
            boolean resumedAny = false;
            for (LockedTransferJob next : LockedTransferStore.all()) {
                if (next.hasPending() && next.lastError == null && org.telegram.messenger.UserConfig.getInstance(next.account).isClientActivated()) {
                    LockedTransferRunner.start(next, null);
                    resumedAny = true;
                    break;
                }
            }
            if (!resumedAny) {
                stopSelf();
            }
        }
        return START_STICKY;
    }

    public static void update() {
        if (instance == null) {
            return;
        }
        try {
            NotificationManagerCompat.from(ApplicationLoader.applicationContext).notify(ID, build());
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    // Android 15 limits dataSync foreground services to about 6 hours per day.
    public void onTimeout(int startId, int fgsType) {
        LockedTransferRunner.onServiceTimeout();
        stopSelf();
    }

    public void onTimeout(int startId) {
        onTimeout(startId, 0);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (instance == this) {
            instance = null;
        }
        try {
            stopForeground(true);
        } catch (Throwable ignore) {
        }
        NotificationManagerCompat.from(ApplicationLoader.applicationContext).cancel(ID);
    }
}
