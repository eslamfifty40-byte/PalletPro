package com.palletpro.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/** Android system notifications (works from the UI and from background jobs). */
object Notify {
    private const val CHANNEL = "palletpro"

    fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            ctx.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL, "PALLET PRO", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
    }

    fun post(ctx: Context, title: String, text: String) {
        ensureChannel(ctx)
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(ctx, CHANNEL)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(ctx)
        }
        val n = builder
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .build()
        ctx.getSystemService(NotificationManager::class.java)
            ?.notify((System.currentTimeMillis() % 100000).toInt(), n)
    }

    /** Fixed id for the update notification: re-posts replace, never stack. */
    private const val UPDATE_NOTIF_ID = 9001

    /**
     * «تحديث جديد متاح» system notification (v1.0.9). Tapping it opens the
     * app; MainActivity then shows the update dialog straight away from
     * the remembered [Store.pendingUpdateVersion]. Posted once per
     * version by [UpdateChecker.runBackgroundCheck].
     *
     * Returns TRUE only when the notification was actually posted
     * (v1.0.17, audit fix #14): when the POST_NOTIFICATIONS permission
     * is missing the post is skipped and the caller must NOT mark the
     * version as notified, so it can still be announced later once the
     * permission is granted.
     */
    fun postUpdate(ctx: Context, version: String): Boolean {
        ensureChannel(ctx)
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        val intent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(UpdateChecker.EXTRA_OPEN_UPDATE, version)
        }
        val pi = PendingIntent.getActivity(
            ctx, UPDATE_NOTIF_ID, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(ctx, CHANNEL)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(ctx)
        }
        val n = builder
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(Lang.t("update_title"))
            .setContentText(String.format(Lang.t("n_update_available"), "v$version"))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return false
        nm.notify(UPDATE_NOTIF_ID, n)
        return true
    }
}
