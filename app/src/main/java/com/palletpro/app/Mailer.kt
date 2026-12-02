package com.palletpro.app

/**
 * Delivers verification (OTP) codes by email, and immediate notification
 * emails to the app owner ([ApiConfig.OWNER_NOTIFICATION_EMAIL]) for every
 * important event (new order, transfer awaiting admin confirmation, new
 * offer, new buy request, new listing).
 *
 * Until the owner fills in the Google **App Password** in
 * [ApiConfig.SMTP_PASS], this runs in TEST MODE: [sendCode] returns false
 * (the app shows the code inside the same sign-up / password-reset flow,
 * clearly marked as test mode) and [notifyOwner] silently no-ops.
 */
object Mailer {

    fun isConfigured(): Boolean =
        ApiConfig.SMTP_USER.isNotEmpty() && ApiConfig.SMTP_PASS.isNotEmpty()

    /**
     * Returns true if the code was actually emailed.
     * TODO (production): send via SMTP — ApiConfig.SMTP_HOST:ApiConfig.SMTP_PORT
     * (STARTTLS), authenticating with SMTP_USER / SMTP_PASS, from MAIL_FROM.
     */
    fun sendCode(email: String, code: String): Boolean {
        if (!isConfigured()) return false
        // SMTP send not wired yet — fall back to test-mode display.
        return false
    }

    /**
     * Immediately emails an important-event notification to the owner inbox
     * ([ApiConfig.OWNER_NOTIFICATION_EMAIL]). Amounts are allowed in these
     * emails — they go ONLY to the owner. Runs on a background thread so it
     * never blocks or delays the UI; silently no-ops in test mode.
     */
    fun notifyOwner(subject: String, body: String) {
        if (!isConfigured()) return // test mode: silently no-op
        Thread {
            try {
                sendMail(ApiConfig.OWNER_NOTIFICATION_EMAIL, subject, body)
            } catch (e: Exception) {
                // Best-effort: in-app notifications remain the source of truth.
            }
        }.start()
    }

    /**
     * TODO (production): real SMTP send — ApiConfig.SMTP_HOST:ApiConfig.SMTP_PORT
     * (STARTTLS), auth SMTP_USER / SMTP_PASS, From: ApiConfig.MAIL_FROM.
     * Returns true only when the message was accepted by the server.
     */
    private fun sendMail(to: String, subject: String, body: String): Boolean {
        if (!isConfigured()) return false
        // SMTP transport not wired yet.
        return false
    }
}
