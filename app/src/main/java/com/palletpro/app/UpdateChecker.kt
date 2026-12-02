package com.palletpro.app

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Automatic app updates (v1.0.9).
 *
 * Why this exists: up to v1.0.8 the update check lived ONLY in
 * MainActivity, ran exactly once when the activity was created, used a
 * single call to api.github.com (unauthenticated = ~60 requests/hour per
 * IP, easily rate-limited on shared/mobile IPs), and swallowed EVERY
 * failure silently (`catch { /* stay silent */ }`). A rate limit, a warm
 * start (activity not re-created), or a transient network error at that
 * one moment meant no prompt — ever, with no trace and no retry.
 *
 * This checker is shared by the UI and the background job and is built
 * to not get stuck:
 *  - the latest tag is fetched from the GitHub API, and on ANY failure
 *    (including HTTP 403 rate limiting) it falls back to resolving the
 *    tag from the redirect Location of the plain releases/latest web
 *    page, which has no API quota; the whole fetch is retried once;
 *  - every trigger (cold start, throttled resume, periodic background
 *    job, manual button) runs the same [runCheck];
 *  - a found update is REMEMBERED ([Store.pendingUpdateVersion]) so the
 *    dialog can be shown on the next foreground even when the check ran
 *    in the background, and the background path also posts a system
 *    notification (once per version) that opens the app into the dialog.
 *
 * Call [runCheck]/[runBackgroundCheck] from a background thread only —
 * they do network I/O. Store must be initialized first.
 */
object UpdateChecker {

    /** Permanent download address: every release ships a constant-name
     *  "PalletPro.apk" asset, so this always serves the newest build. */
    const val APK_URL =
        "https://github.com/eslamfifty40-byte/PalletPro/releases/latest/download/PalletPro.apk"

    /** Intent extra on the update notification's tap action. */
    const val EXTRA_OPEN_UPDATE = "palletpro_open_update"

    private const val API_URL =
        "https://api.github.com/repos/eslamfifty40-byte/PalletPro/releases/latest"
    private const val LATEST_PAGE_URL =
        "https://github.com/eslamfifty40-byte/PalletPro/releases/latest"

    enum class Status { FOUND, UP_TO_DATE, FAILED }

    class Outcome(val status: Status, val version: String?)

    fun installedVersion(ctx: Context): String = try {
        @Suppress("DEPRECATION")
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"
    } catch (e: Exception) { "0" }

    /** Numeric dotted-version comparison ("1.0.10" > "1.0.9"). */
    fun isNewer(remote: String, local: String): Boolean {
        fun parts(v: String) = v.split(".").map { it.toIntOrNull() ?: 0 }
        val r = parts(remote); val l = parts(local)
        for (i in 0 until maxOf(r.size, l.size)) {
            val rv = r.getOrElse(i) { 0 }; val lv = l.getOrElse(i) { 0 }
            if (rv != lv) return rv > lv
        }
        return false
    }

    /** Latest release tag (without the "v" prefix) via the GitHub API,
     *  or null on any failure — including rate limiting (HTTP 403). */
    private fun fetchTagViaApi(): String? {
        val conn = URL(API_URL).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 8000; conn.readTimeout = 8000
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "PALLET PRO Android")
            if (conn.responseCode != 200) return null
            val json = JSONObject(conn.inputStream.bufferedReader().readText())
            return json.optString("tag_name").removePrefix("v").trim()
                .ifEmpty { null }
        } finally {
            conn.disconnect()
        }
    }

    /** Latest release tag via the releases/latest web redirect — plain
     *  github.com, no API quota, so it still works when the API is
     *  rate-limited. The page 302-redirects to .../releases/tag/vX.Y.Z. */
    private fun fetchTagViaRedirect(): String? {
        val conn = URL(LATEST_PAGE_URL).openConnection() as HttpURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 8000; conn.readTimeout = 8000
            conn.setRequestProperty("User-Agent", "PALLET PRO Android")
            val loc = conn.getHeaderField("Location") ?: return null
            val tag = loc.substringAfter("/tag/", "").trim().trim('/')
            return tag.removePrefix("v").ifEmpty { null }
        } finally {
            conn.disconnect()
        }
    }

    /** API first, redirect fallback, one full retry before giving up. */
    fun fetchLatestTag(): String? {
        repeat(2) {
            try { fetchTagViaApi()?.let { return it } } catch (e: Exception) { }
            try { fetchTagViaRedirect()?.let { return it } } catch (e: Exception) { }
        }
        return null
    }

    /**
     * Runs one check NOW. The throttle timestamp is recorded ONLY on a
     * SUCCESSFUL check (v1.0.18, audit item J): recording the attempt
     * time up front meant a single failed fetch (airplane mode, rate
     * limit) suppressed every retry for the full 30-minute throttle
     * window. A found update is remembered in
     * [Store.pendingUpdateVersion]; a stale remembered update that is
     * no longer newer than the installed version (e.g. after the user
     * updated through another path) is cleared.
     */
    fun runCheck(ctx: Context): Outcome {
        val tag = fetchLatestTag() ?: return Outcome(Status.FAILED, null)
        Store.lastUpdateCheckTs = System.currentTimeMillis()
        val installed = installedVersion(ctx)
        return if (isNewer(tag, installed)) {
            Store.pendingUpdateVersion = tag
            Outcome(Status.FOUND, tag)
        } else {
            val p = Store.pendingUpdateVersion
            if (p != null && !isNewer(p, installed)) Store.pendingUpdateVersion = null
            Outcome(Status.UP_TO_DATE, tag)
        }
    }

    /**
     * Background-job entry point: check, remember, and — once per
     * version — post the «تحديث جديد متاح» system notification whose tap
     * opens the app straight into the update dialog.
     */
    fun runBackgroundCheck(ctx: Context) {
        val out = runCheck(ctx)
        if (out.status == Status.FOUND) {
            val v = out.version ?: return
            if (Store.updateNotifiedVersion != v) {
                Lang.code = Store.lang
                // Mark notified ONLY after the notification actually
                // posted (v1.0.17, audit fix #14): if the notifications
                // permission is missing, postUpdate returns false and
                // the version stays un-notified, so a later run — after
                // the user grants the permission — announces it then.
                // (The in-app dialog path via pendingUpdateVersion is
                // unaffected either way.)
                if (Notify.postUpdate(ctx, v)) {
                    Store.updateNotifiedVersion = v
                }
            }
        }
    }
}
