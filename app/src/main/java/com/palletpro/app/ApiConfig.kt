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

    /** Platform commission: 10% — €100 for every €1000 of sale value. */
    const val COMMISSION_RATE = 0.10

    /**
     * The app owner's account (Ahmed Hamdan Mohamed Moussa Shoaib). PRIVACY RULE: collected-commission
     * totals / owner earnings are shown ONLY to this account — never to
     * traders or buyers.
     */
    const val OWNER_EMAIL = "hamdan@palletpro.fr"

    // ---------- Email (OTP) delivery ----------
    /**
     * The app's official Gmail mailbox — used BOTH as the sending account
     * ([SMTP_USER] / [MAIL_FROM]) for verification/reset codes AND as the
     * owner's notification inbox ([OWNER_NOTIFICATION_EMAIL]): every
     * important event (new order, transfer awaiting confirmation, new offer,
     * new buy request, new listing) is emailed here immediately.
     *
     * TODO (owner): put this mailbox's Google **App Password** in [SMTP_PASS]
     * to activate real email delivery. While [SMTP_PASS] is empty, [Mailer]
     * runs in TEST MODE: codes are shown inside the app's sign-up/reset flow
     * only, and owner-notification emails silently no-op.
     */
    const val SMTP_HOST = "smtp.gmail.com"
    const val SMTP_PORT = 587
    const val SMTP_USER = "palletpro.france@gmail.com"

    /** "From" address on every email the app sends. */
    const val MAIL_FROM = "palletpro.france@gmail.com"

    /** OWNER: replace with the Google App Password of [SMTP_USER]. */
    const val SMTP_PASS = ""

    /** Owner inbox: all important app events are emailed to this address. */
    const val OWNER_NOTIFICATION_EMAIL = "palletpro.france@gmail.com"

    /**
     * The owner's CURRENT official admin password — an owner-directed
     * migration/recovery constant (same approach as the web app): installs
     * that seeded an OLDER admin password in an earlier version keep that
     * stored hash across updates, so the new seed alone never applies to
     * them. Instead, when the admin Gmail signs in with THIS password,
     * Store.verifyAdminPassword replaces the stored hash with a fresh
     * salted hash of it and signs in (see Store). After migration the
     * password stays changeable from the admin panel as usual.
     */
    const val OWNER_ADMIN_PASSWORD = "eslamahmedfifty02"
}
