package com.palletpro.app

/**
 * Delivers verification (OTP) codes by email.
 *
 * Until the owner configures the sending Gmail + App Password in
 * [ApiConfig.SMTP_USER] / [ApiConfig.SMTP_PASS], this runs in TEST MODE:
 * [sendCode] returns false and the app shows the code inside the same
 * sign-up / password-reset flow, clearly marked as test mode.
 */
object Mailer {

    fun isConfigured(): Boolean =
        ApiConfig.SMTP_USER.isNotEmpty() && ApiConfig.SMTP_PASS.isNotEmpty()

    /**
     * Returns true if the code was actually emailed.
     * TODO (production): send via SMTP — ApiConfig.SMTP_HOST:ApiConfig.SMTP_PORT
     * (STARTTLS), authenticating with SMTP_USER / SMTP_PASS.
     */
    fun sendCode(email: String, code: String): Boolean {
        if (!isConfigured()) return false
        // SMTP send not wired yet — fall back to test-mode display.
        return false
    }
}
