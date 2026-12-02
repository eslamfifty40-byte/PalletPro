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
     * The app owner's account (Ahmed Hamdan). PRIVACY RULE: collected-commission
     * totals / owner earnings are shown ONLY to this account — never to
     * traders or buyers.
     */
    const val OWNER_EMAIL = "hamdan@palletpro.fr"

    // ---------- Email (OTP) delivery ----------
    /**
     * TODO (owner): put the app's sending Gmail address in [SMTP_USER] and its
     * Google **App Password** in [SMTP_PASS] to deliver verification/reset
     * codes by real email. While these are empty, [Mailer] runs in TEST MODE:
     * the code is shown inside the app's sign-up/reset flow only.
     */
    const val SMTP_HOST = "smtp.gmail.com"
    const val SMTP_PORT = 587
    const val SMTP_USER = ""
    const val SMTP_PASS = ""
}
