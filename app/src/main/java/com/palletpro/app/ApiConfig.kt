package com.palletpro.app

/**
 * Central configuration for PALLET PRO.
 *
 * ONLINE MODE: the app is online-ready. Point [BASE_URL] at the real backend
 * (REST JSON API) and [SyncManager] will push/pull listings, orders, requests
 * and notifications. Until a backend is deployed, the app runs in fully
 * working LOCAL mode (SharedPreferences/JSON storage) with identical flows.
 */
object ApiConfig {
    /** TODO: replace with the production API base URL when the server is live. */
    const val BASE_URL = "https://api.palletpro.example.com/v1/"

    /**
     * TODO: paste the Google OAuth **Web client ID** here to switch the
     * "Sign in with Gmail" screen to a real Google OAuth / Credential Manager
     * flow. The current build uses the Gmail-address session (email + name),
     * which is stored locally and is what [SyncManager] would exchange for a
     * backend token once [BASE_URL] is live.
     */
    const val GOOGLE_WEB_CLIENT_ID = ""

    /** Platform commission: 20% — €200 for every €1000 of sale value.
     *  (Owner decision, 2026-12-03: raised from 10% to 20%.) */
    const val COMMISSION_RATE = 0.20

    /**
     * THE one commission rule (owner, «البونص … على ألف متين»): exactly
     * 20% of the deal total — €200 per €1000 — rounded to WHOLE euros
     * (€1000 → €200, €999 → €200, €155 → €31). Every order-creation
     * site computes the commission through here and stores the result
     * on the order; every display (buyer payment instructions, admin
     * cards and confirmation dialogs, profit totals, deal emails)
     * reads that stored value, so the figure is identical everywhere.
     * Never open-code the rate or the rounding elsewhere.
     */
    fun commissionFor(total: Double): Double =
        Math.round(total * COMMISSION_RATE).toDouble()

    /**
     * The app owner's account (Ahmed Hamdan Mohamed Moussa Shoaib). PRIVACY RULE: collected-commission
     * totals / owner earnings are shown ONLY to this account — never to
     * traders or buyers.
     */
    const val OWNER_EMAIL = "hamdan@palletpro.fr"

    // ---------- Email (OTP) delivery ----------
    /**
     * The app's official Gmail mailbox — used BOTH as the default sending
     * account for verification/reset codes AND as the owner's notification
     * inbox ([OWNER_NOTIFICATION_EMAIL]): every important event (new order,
     * payment proof awaiting review, new offer, new buy request, new
     * listing) is emailed here immediately.
     *
     * REAL DELIVERY (v1.0.6): [Mailer] speaks SMTP directly (implicit SSL
     * to [SMTP_HOST]:[SMTP_PORT], AUTH LOGIN). The sending Gmail and its
     * Google **App Password** are configured by the owner in the admin
     * panel («إعداد بريد الإرسال») and stored ONLY in the encrypted store
     * (Store.mailUser / Store.mailAppPassword) — never in source code.
     * Until configured, codes are NOT shown anywhere in the app (no test
     * mode): the code flows refuse with an honest "mail not configured"
     * message.
     */
    const val SMTP_HOST = "smtp.gmail.com"
    const val SMTP_PORT = 465
    const val SMTP_USER = "palletpro.france@gmail.com"

    /** "From" address on every email the app sends (defaults to the
     *  configured sending Gmail when the admin changed it). */
    const val MAIL_FROM = "palletpro.france@gmail.com"

    /** Owner inbox: all important app events are emailed to this address. */
    const val OWNER_NOTIFICATION_EMAIL = "palletpro.france@gmail.com"

    /**
     * The INITIAL admin password, seeded as a salted hash ONLY on fresh
     * installs where no admin hash exists at all (see Store.init).
     * (v1.0.17, audit fix #1: up to v1.0.16 this constant was ALSO
     * accepted directly at sign-in as a migration/recovery path and
     * re-seeded the stored hash — a hardcoded backdoor that changing
     * the admin password could never revoke. That acceptance is gone:
     * sign-in verifies the stored hash only, so once the owner changes
     * his admin password this value stops working, and a forgotten
     * password is recovered by an emailed code to the owner mailbox
     * instead — «نسيت كلمة سر الأدمن» on the admin unlock screen.)
     */
    const val OWNER_ADMIN_PASSWORD = "eslamahmedfifty02"
}
