package com.palletpro.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * The buyer's promised-transfer reminder (v1.0.16 Part D): when the
 * buyer told the admin «🕐 سيتم التحويل في الساعة…», MainActivity
 * schedules a device-local inexact alarm for that time; this receiver
 * posts the reminder notification on the buyer's own device when it
 * fires. Best-effort by design — alarms do not survive a reboot and
 * no exact-alarm permission is requested.
 */
class PayReminderReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        try {
            Store.init(ctx)
            Lang.code = Store.lang
            // The alarm intent carries the order id (v1.0.21): tapping
            // the reminder opens THAT order's payment/proof screen
            // directly, not just the notifications tab.
            val oid = intent?.getStringExtra("orderId") ?: ""
            if (oid.isNotEmpty()) {
                Notify.postOrder(ctx, Lang.t("pay_reminder_title"), Lang.t("pay_reminder_text"),
                    oid, asAdmin = false)
            } else {
                Notify.post(ctx, Lang.t("pay_reminder_title"), Lang.t("pay_reminder_text"))
            }
        } catch (e: Exception) {
            // A reminder must never crash the process.
        }
    }
}
