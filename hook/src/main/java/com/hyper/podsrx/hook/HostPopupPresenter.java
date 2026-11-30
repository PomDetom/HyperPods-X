package com.hyper.podsrx.hook;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.service.notification.StatusBarNotification;
import com.hyper.podsrx.protocol.Reading;
import java.util.Map;

/**
 * Presents host-owned lock-screen and fallback notifications as the Bluetooth host so HyperOS
 * SystemUI honors keyguard visibility even when the app package lacks lock-screen permission.
 */
final class HostPopupPresenter {
    private static final String TAG = "HyperPods-X";
    static final int REASON_LID_OPEN = 1;
    static final int REASON_CONNECTED = 2;

    private static final int NOTIFICATION_ID = 11;
    private static final String NOTIFICATION_TAG = "hyperpods_notice";
    private static final String CHANNEL = "hyperpods_lid_notice";

    private final Context context;
    private final NotificationManager notifications;
    private boolean channelCreated;
    private boolean active;
    private int activeReason;
    private long postedWhenMs;
    private String lastTitle;
    private String lastSummary;

    HostPopupPresenter(Context context) {
        this.context = context;
        this.notifications = context.getSystemService(NotificationManager.class);
    }

    synchronized void cancelNotification() {
        active = false;
        lastTitle = null;
        lastSummary = null;
        try {
            notifications.cancelAsPackage(HubWire.APP, NOTIFICATION_TAG, NOTIFICATION_ID);
        } catch (RuntimeException ignored) {}
        try {
            notifications.cancel(NOTIFICATION_TAG, NOTIFICATION_ID);
        } catch (RuntimeException ignored) {}
    }

    synchronized void postNotification(HubBundles.State state, String name, int reason, PendingIntent target) {
        if (state == null) return;
        cancelNotification();
        String title = formatTitle(name, reason);
        String summary = formatBatterySummary(context, state.readings);
        long when = System.currentTimeMillis();
        ensureChannel();
        notifications.notify(
            NOTIFICATION_TAG,
            NOTIFICATION_ID,
            buildNotification(CHANNEL, title, summary, target, false, when));
        active = true;
        activeReason = reason;
        postedWhenMs = when;
        lastTitle = title;
        lastSummary = summary;
        DiagnosticLog.i(TAG, "Posted host notice: " + title);
    }

    synchronized boolean updateNotificationIfActive(HubBundles.State state, String name, PendingIntent target) {
        if (!active || state == null) return false;
        if (!isNotificationStillPosted()) {
            active = false;
            lastTitle = null;
            lastSummary = null;
            return false;
        }
        String title = formatTitle(name, activeReason);
        String summary = formatBatterySummary(context, state.readings);
        if (title.equals(lastTitle) && summary.equals(lastSummary)) return false;
        ensureChannel();
        notifications.notify(
            NOTIFICATION_TAG,
            NOTIFICATION_ID,
            buildNotification(CHANNEL, title, summary, target, true, postedWhenMs));
        lastTitle = title;
        lastSummary = summary;
        DiagnosticLog.i(TAG, "Updated host notice: " + title);
        return true;
    }

    synchronized boolean isActive() {
        return active;
    }

    private void ensureChannel() {
        if (channelCreated) return;
        NotificationChannel channel = new NotificationChannel(
            CHANNEL,
            HookStrings.get(context, R.string.hook_lid_channel_name),
            NotificationManager.IMPORTANCE_HIGH);
        channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        notifications.createNotificationChannel(channel);
        channelCreated = true;
    }

    private boolean isNotificationStillPosted() {
        try {
            StatusBarNotification[] posted = notifications.getActiveNotifications();
            if (posted == null) return false;
            for (StatusBarNotification sbn : posted) {
                if (sbn != null && sbn.getId() == NOTIFICATION_ID && NOTIFICATION_TAG.equals(sbn.getTag())) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private String formatTitle(String name, int reason) {
        String titleName = (name == null || name.isEmpty()) ? "AirPods" : name;
        return titleName + " · " + reasonLabel(reason);
    }

    private String reasonLabel(int reason) {
        return HookStrings.get(
            context,
            reason == REASON_LID_OPEN ? R.string.hook_case_opened : R.string.hook_connected);
    }

    private Notification buildNotification(
            String channel, String title, String text, PendingIntent target, boolean silent, long whenMs) {
        Notification.Builder builder = new Notification.Builder(context, channel)
            .setSmallIcon(icon())
            .setContentTitle(title)
            .setContentText(text)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setShowWhen(true)
            .setWhen(whenMs)
            .setOnlyAlertOnce(silent)
            .setAutoCancel(true);
        if (target != null) builder.setContentIntent(target);
        return builder.build();
    }

    private Icon icon() {
        try {
            int id = context.getPackageManager()
                .getResourcesForApplication(HubWire.APP)
                .getIdentifier("ic_headphones", "drawable", HubWire.APP);
            if (id != 0) return Icon.createWithResource(HubWire.APP, id);
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {}
        return Icon.createWithResource("android", android.R.drawable.stat_sys_data_bluetooth);
    }

    private static String formatBatterySummary(Context context, Map<Integer, Reading> readings) {
        Context localized = localizedModuleContext(context);
        String approx = localized.getString(R.string.hook_approximately);
        return formatPart(localized.getString(R.string.hook_left), readings.get(4), approx)
            + " · " + formatPart(localized.getString(R.string.hook_right), readings.get(2), approx)
            + " · " + formatPart(localized.getString(R.string.hook_case), readings.get(8), approx);
    }

    private static Context localizedModuleContext(Context host) {
        try {
            return host.createPackageContext(HubWire.APP, 0)
                .createConfigurationContext(host.getResources().getConfiguration());
        } catch (PackageManager.NameNotFoundException error) {
            throw new IllegalStateException("HyperPods-X resources unavailable", error);
        }
    }

    private static String formatPart(String label, Reading reading, String approx) {
        if (reading == null || reading.getLevel() == null) return label + " —";
        return label + " " + (reading.getPrecise() ? "" : approx) + reading.getLevel() + "%";
    }
}
