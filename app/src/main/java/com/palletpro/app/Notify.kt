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

    /** Intent extra on a regular notification's tap action: open the
     *  app straight into the notifications tab (v1.0.18, audit item O —
     *  regular posts previously had no tap target at all). */
    const val EXTRA_OPEN_TAB = "palletpro_open_tab"

    /** Intent extras on a PAYMENT-flow notification's tap action
     *  (v1.0.21): open the app straight onto ONE order — the buyer's
     *  payment/proof screen, or the admin's proof-review card when
     *  [EXTRA_OPEN_AS_ADMIN] is set. Before this, payment events had
     *  no system notification at all, and every tap landed on the
     *  notifications tab, never on the transfer screen itself. */
    const val EXTRA_OPEN_ORDER = "palletpro_open_order"
    const val EXTRA_OPEN_AS_ADMIN = "palletpro_open_as_admin"

    private const val ID_PREFS = "palletpro_notify"

    /**
     * Stable, monotonically increasing notification ids (v1.0.18, audit
     * item D): the old `(now % 100000)` id collided whenever two posts
     * landed in the same 100-second window (and across the daily wrap),
     * so one notification silently replaced another. Ids now come from
     * a persisted counter starting well above the fixed update id.
     */
    @Synchronized
    private fun nextId(ctx: Context): Int {
        val p = ctx.getSharedPreferences(ID_PREFS, Context.MODE_PRIVATE)
        val next = p.getInt("next_id", 10000)
        p.edit().putInt("next_id", next + 1).apply()
        return next
    }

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
        val id = nextId(ctx)
        val intent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_TAB, "notifs")
        }
        val pi = PendingIntent.getActivity(
            ctx, id, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(ctx, CHANNEL)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(ctx)
        }
        val n = builder
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        ctx.getSystemService(NotificationManager::class.java)?.notify(id, n)
    }

    /**
     * System notification for a PAYMENT-flow event (v1.0.21): tapping
     * it opens the app directly on the order itself — the buyer's
     * payment section / proof form, or the admin's proof-review card
     * when [asAdmin] — via [EXTRA_OPEN_ORDER]. Same channel, same
     * permission rule and the same collision-free id counter as
     * [post]; only the tap target differs.
     */
    fun postOrder(ctx: Context, title: String, text: String, orderId: String, asAdmin: Boolean) {
        ensureChannel(ctx)
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val id = nextId(ctx)
        val intent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_ORDER, orderId)
            putExtra(EXTRA_OPEN_AS_ADMIN, asAdmin)
        }
        val pi = PendingIntent.getActivity(
            ctx, id, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(ctx, CHANNEL)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(ctx)
        }
        val n = builder
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        ctx.getSystemService(NotificationManager::class.java)?.notify(id, n)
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
