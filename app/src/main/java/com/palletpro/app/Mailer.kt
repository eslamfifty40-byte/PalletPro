package com.palletpro.app

import android.util.Base64
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * REAL email delivery (v1.0.6) — a minimal built-in SMTP client, no
 * external dependencies:
 *  - implicit SSL socket to smtp.gmail.com:465,
 *  - AUTH LOGIN with the sending Gmail + its Google **App Password**,
 *  - plain-text messages (UTF-8, base64 transfer encoding).
 *
 * The credentials come from the encrypted store (Store.mailUser /
 * Store.mailAppPassword), configured by the owner in the admin panel
 * («إعداد بريد الإرسال»). There is no in-app code display anymore: when mail is
 * not configured, [isConfigured] is false and the code flows refuse
 * honestly instead of ever displaying a code inside the app.
 *
 * All sends happen on background threads — SMTP never touches the UI.
 */
object Mailer {

    /**
     * Mail counts as configured ONLY when a sender Gmail was actually
     * STORED from the admin panel and it matches the effective sending
     * address, and an app password is present (v1.0.18, audit item B).
     * The old check read Store.mailUser, whose getter silently falls
     * back to the ApiConfig.SMTP_USER constant — so an app password
     * stored for a DIFFERENT Gmail made mail look configured while every
     * send failed AUTH. Now the stored sender must be the account the
     * password belongs to (the panel always saves the pair together).
     */
    fun isConfigured(): Boolean {
        val stored = Store.mailUserStored?.takeIf { it.isNotBlank() } ?: return false
        if (!stored.equals(fromAddress(), ignoreCase = true)) return false
        return !Store.mailAppPassword.isNullOrBlank()
    }

    /** The effective sending address (admin-configured or the default). */
    fun fromAddress(): String = Store.mailUser?.takeIf { it.isNotBlank() } ?: ApiConfig.MAIL_FROM

    /**
     * Emails a 6-digit verification code. The SMTP attempt runs on a
     * background thread; [onResult] (also invoked off the UI thread —
     * callers wrap with runOnUiThread) reports the REAL outcome.
     * Returns false immediately when mail is not configured.
     *
     * RECIPIENT DISCIPLINE (owner's explicit rule): a code is sent
     * ONLY to [email] — the single mailbox the code belongs to (the
     * registering/resetting user, or the owner mailbox for the
     * admin-recovery code). Codes are NEVER fanned out to the admins
     * list; [notifyAdmins] is for deal alerts only.
     */
    fun sendCode(email: String, code: String, onResult: ((Boolean) -> Unit)? = null): Boolean {
        if (!isConfigured()) return false
        Thread {
            val ok = sendMailSync(
                email,
                "PALLET PRO — verification code / كود التأكيد",
                "Your PALLET PRO verification code is: $code\n" +
                    "It is valid for 10 minutes. If you did not request it, ignore this email.\n\n" +
                    "كود التأكيد بتاعك في PALLET PRO هو: $code\n" +
                    "الكود صالح لمدة 10 دقائق. لو ما طلبتوش، تجاهل الإيميل ده."
            ).first
            try { onResult?.invoke(ok) } catch (e: Exception) { /* UI gone */ }
        }.start()
        return true
    }

    /**
     * Immediately emails an important-event notification to the owner
     * inbox ([ApiConfig.OWNER_NOTIFICATION_EMAIL]) ONLY. Background
     * thread; silently no-ops while mail is not configured (in-app
     * notifications remain the source of truth). Deal alerts no longer
     * use this — they go through [notifyAdmins]; this remains the
     * owner-exclusive channel.
     */
    fun notifyOwner(subject: String, body: String) {
        if (!isConfigured()) return
        Thread {
            try {
                sendMailSync(ApiConfig.OWNER_NOTIFICATION_EMAIL, subject, body)
            } catch (e: Exception) {
                // Best-effort: in-app notifications remain the source of truth.
            }
        }.start()
    }

    /**
     * DEAL-ALERT email to EVERY admin (v1.0.18, owner request): the
     * primary owner mailbox AND each co-admin's Gmail receive the
     * buy/sell/order event alerts (new orders, proof submissions,
     * transfer-status replies, new listings / buy requests / offers).
     * Amounts, including the per-deal commission, are allowed — the
     * recipients are all admins (owner decision: co-admins see deal
     * figures and profit totals; app-wide totals live only in the
     * app, never in email).
     *
     * HARD SEPARATION from code mail (owner's explicit rule):
     * verification codes, password-reset codes and the admin-recovery
     * code are NEVER sent through here. Codes go exclusively through
     * [sendCode] to the ONE mailbox the code belongs to — a user's
     * code to that user only, and the admin-recovery code to the
     * owner mailbox only. No co-admin ever receives a code.
     *
     * Background thread; silently no-ops while mail is not configured.
     */
    fun notifyAdmins(subject: String, body: String) {
        if (!isConfigured()) return
        val recipients = Store.adminEmails
        Thread {
            for (to in recipients) {
                try {
                    sendMailSync(to, subject, body)
                } catch (e: Exception) {
                    // Best-effort per recipient: one bad address never
                    // blocks the other admins' copies.
                }
            }
        }.start()
    }

    /**
     * Sends a real test email to the owner mailbox so the admin can verify
     * his mail settings. MUST be called off the UI thread. Returns
     * (success, errorDescription) — reported honestly to the admin.
     */
    fun sendTestEmail(): Pair<Boolean, String?> {
        if (!isConfigured()) return false to "not configured"
        return sendMailSync(
            ApiConfig.OWNER_NOTIFICATION_EMAIL,
            "PALLET PRO — test email / إيميل تجريبي",
            "This is a test email from your PALLET PRO app.\n" +
                "If you received it, the sending mailbox is configured correctly " +
                "and verification codes will be delivered by email.\n\n" +
                "ده إيميل تجريبي من تطبيق PALLET PRO بتاعك.\n" +
                "لو وصلك، يبقى بريد الإرسال متظبط صح وأكواد التأكيد هتوصل بالإيميل."
        )
    }

    /**
     * Synchronous SMTP send (call from a background thread only).
     * Returns (true, null) only when Gmail accepted the message.
     */
    fun sendMailSync(to: String, subject: String, body: String): Pair<Boolean, String?> {
        val user = Store.mailUser?.takeIf { it.isNotBlank() } ?: return false to "no user"
        val pass = Store.mailAppPassword?.takeIf { it.isNotBlank() } ?: return false to "no password"
        var socket: SSLSocket? = null
        try {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            socket = factory.createSocket(ApiConfig.SMTP_HOST, ApiConfig.SMTP_PORT) as SSLSocket
            socket.soTimeout = 25_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))

            fun readResponse(): String {
                // SMTP replies may span lines: "250-..." until "250 ...".
                var line = reader.readLine() ?: throw Exception("connection closed")
                while (line.length >= 4 && line[3] == '-') {
                    line = reader.readLine() ?: throw Exception("connection closed")
                }
                return line
            }
            fun expect(code: Int, what: String): String {
                val r = readResponse()
                if (!r.startsWith(code.toString())) throw Exception("$what: $r")
                return r
            }
            fun cmd(line: String) {
                writer.write(line + "\r\n"); writer.flush()
            }

            expect(220, "greeting")
            cmd("EHLO palletpro.app")
            expect(250, "EHLO")
            cmd("AUTH LOGIN")
            expect(334, "AUTH LOGIN")
            cmd(Base64.encodeToString(user.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
            expect(334, "AUTH user")
            cmd(Base64.encodeToString(pass.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
            expect(235, "AUTH password")
            cmd("MAIL FROM:<$user>")
            expect(250, "MAIL FROM")
            cmd("RCPT TO:<$to>")
            val rcpt = readResponse()
            if (!rcpt.startsWith("250") && !rcpt.startsWith("251")) throw Exception("RCPT TO: $rcpt")
            cmd("DATA")
            expect(354, "DATA")
            val encodedSubject = "=?UTF-8?B?" +
                Base64.encodeToString(subject.toByteArray(Charsets.UTF_8), Base64.NO_WRAP) + "?="
            val encodedBody = Base64.encodeToString(body.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                .chunked(76).joinToString("\r\n")
            writer.write("From: PALLET PRO <$user>\r\n")
            writer.write("To: <$to>\r\n")
            writer.write("Subject: $encodedSubject\r\n")
            writer.write("MIME-Version: 1.0\r\n")
            writer.write("Content-Type: text/plain; charset=UTF-8\r\n")
            writer.write("Content-Transfer-Encoding: base64\r\n")
            writer.write("\r\n")
            writer.write(encodedBody)
            writer.write("\r\n.\r\n")
            writer.flush()
            expect(250, "message body")
            try { cmd("QUIT") } catch (e: Exception) { /* already accepted */ }
            return true to null
        } catch (e: Exception) {
            return false to (e.message ?: e.javaClass.simpleName)
        } finally {
            try { socket?.close() } catch (e: Exception) { /* ignore */ }
        }
    }
}
