package com.jaewon.foldersync.sync;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

import com.jaewon.foldersync.MainActivity;
import com.jaewon.foldersync.R;

/**
 * v2.2.5: transfer-result notifications (재원씨 제안, 2026-12-17).
 *
 * A pass that actually moved files tells the user so: "N files
 * sent to Drive" after a send pass that uploaded, "N files arrived
 * on your phone" after a receive pass that downloaded. A pass with
 * no transfers posts nothing — the 15-minute safety-net passes must
 * not pile up notifications.
 *
 * The single call site is AppState.setLastSummaryCounts /
 * setLastReceiveSummaryCounts: every pass path (watcher tick,
 * safety-net worker, manual sync — SAF and REST alike) finalizes
 * its counts through exactly one of those setters, and PassGate
 * keeps passes from overlapping, so a pass can never notify twice.
 * The auth-retry recursion in the REST paths only reaches the
 * setter on the attempt that completed, never on the failed one.
 *
 * Separate channel and IDs from the persistent watcher
 * notification (1001), the auth alert (1002) and the failure
 * alert (1003): the result notifications never overwrite those,
 * and each direction reuses one fixed ID, so a later transfer
 * replaces the earlier result instead of stacking.
 */
public final class SyncNotifier {

    private static final String RESULT_CHANNEL = "sync_result";
    private static final int SENT_NOTIF_ID = 1004;
    private static final int RECEIVED_NOTIF_ID = 1005;

    private SyncNotifier() {}

    /** A send pass uploaded {@code count} files — tell the user. */
    public static void notifySent(Context context, int count) {
        if (count <= 0) return;
        Context localized = Lang.wrap(context);
        post(context, localized, SENT_NOTIF_ID,
                localized.getResources().getQuantityString(
                        R.plurals.notif_sent_files, count, count));
    }

    /** A receive pass downloaded {@code count} files — tell the user. */
    public static void notifyReceived(Context context, int count) {
        if (count <= 0) return;
        Context localized = Lang.wrap(context);
        post(context, localized, RECEIVED_NOTIF_ID,
                localized.getResources().getQuantityString(
                        R.plurals.notif_received_files, count, count));
    }

    private static void post(Context context, Context localized,
                             int id, String text) {
        NotificationManager nm =
                context.getSystemService(NotificationManager.class);
        if (nm == null) return;
        // Idempotent: the worker may post before the watcher
        // service has ever run, so do not depend on its onCreate.
        nm.createNotificationChannel(new NotificationChannel(
                RESULT_CHANNEL,
                localized.getString(R.string.channel_result),
                NotificationManager.IMPORTANCE_DEFAULT));
        Intent open = new Intent(context, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent tap = PendingIntent.getActivity(context, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        Notification notif = new Notification.Builder(context, RESULT_CHANNEL)
                .setContentTitle(localized.getString(R.string.app_name))
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build();
        nm.notify(id, notif);
    }
}
