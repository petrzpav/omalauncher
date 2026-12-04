package dev.omalauncher.widgets

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import dev.omalauncher.MainActivity
import dev.omalauncher.R
import dev.omalauncher.widgets.lang.Value
import dev.omalauncher.widgets.runtime.WidgetNotification

class WidgetNotifications(
    private val context: Context,
) {
    private val nm = context.getSystemService(NotificationManager::class.java)

    private val shown = HashMap<String, WidgetNotification>()

    fun show(
        file: String,
        n: WidgetNotification?,
    ) {
        if (n == null) {
            shown.remove(file)
            nm.cancel(file, ID)
            return
        }
        if (shown[file] == n) return
        if (!nm.areNotificationsEnabled()) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.widgets_status_channel), NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            },
        )
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val clock = n.until ?: n.since
        val b =
            Notification
                .Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(n.title)
                .setContentText(n.text)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
        if (clock != null) {
            b
                .setWhen((clock * 1000).toLong())
                .setShowWhen(true)
                .setUsesChronometer(true)
                .setChronometerCountDown(n.until != null)
            if (Build.VERSION.SDK_INT >= 36 && Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) b.setRequestPromotedOngoing(true)
        } else {
            b.setShowWhen(false)
        }
        n.buttons.forEachIndexed { i, button ->
            val press = Intent(PRESS).setPackage(context.packageName).putExtra(EXTRA_FILE, file).putExtra(EXTRA_BUTTON, i)
            val pending = PendingIntent.getBroadcast(context, "$file\u0000$i".hashCode(), press, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            b.addAction(Notification.Action.Builder(null as Icon?, button.text, pending).build())
        }
        nm.notify(file, ID, b.build())
        shown[file] = n
    }

    fun pressed(
        file: String,
        i: Int,
    ): Value? = shown[file]?.buttons?.getOrNull(i)?.value

    fun keepOnly(files: Set<String>) {
        shown.keys.retainAll(files)
        runCatching { nm.activeNotifications }.getOrNull()?.forEach { s ->
            if (s.id == ID && s.tag != null && s.tag !in files) nm.cancel(s.tag, ID)
        }
    }

    companion object {
        const val PRESS = "dev.omalauncher.WIDGET_NOTIFICATION_BUTTON"
        const val EXTRA_FILE = "file"
        const val EXTRA_BUTTON = "button"
        private const val CHANNEL = "widget-status"

        private const val ID = 7701
    }
}
