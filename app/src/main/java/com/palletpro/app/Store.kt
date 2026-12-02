package com.palletpro.app

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** One wholesale price tier: from [minQty] pallets, the unit price is [price] €. */
data class Tier(val minQty: Int, val price: Double)

fun tiersFromJson(arr: JSONArray?): List<Tier> {
    val out = mutableListOf<Tier>()
    if (arr != null) for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        out.add(Tier(o.optInt("minQty", 1), o.optDouble("price", 0.0)))
    }
    return out.sortedBy { it.minQty }
}

fun tiersToJson(tiers: List<Tier>): JSONArray {
    val arr = JSONArray()
    tiers.sortedBy { it.minQty }.forEach {
        arr.put(JSONObject().put("minQty", it.minQty).put("price", it.price))
    }
    return arr
}

/**
 * The unit price that applies for [qty] on a listing:
 * - per-piece mode -> the single piece price.
 * - wholesale mode  -> the tier with the largest minQty that is <= qty
 *   (below the first tier, the first tier price applies).
 */
fun priceForQty(listing: JSONObject, qty: Int): Double {
    if (listing.optString("pricingMode") == "tiers") {
        val tiers = tiersFromJson(listing.optJSONArray("tiers"))
        if (tiers.isNotEmpty()) {
            var p = tiers.first().price
            for (t in tiers) if (qty >= t.minQty) p = t.price
            return p
        }
    }
    return listing.optDouble("price", 0.0)
}

/** Lowest unit price on the listing (for "from €X" on cards). */
fun bestPrice(listing: JSONObject): Double {
    if (listing.optString("pricingMode") == "tiers") {
        val tiers = tiersFromJson(listing.optJSONArray("tiers"))
        if (tiers.isNotEmpty()) return tiers.minOf { it.price }
    }
    return listing.optDouble("price", 0.0)
}

fun money(v: Double): String = if (v == v.toLong().toDouble()) "€${v.toLong()}" else "€%.2f".format(v)

/**
 * Local storage (SharedPreferences + JSON). All marketplace flows work fully
 * in local mode; see [SyncManager] for the online-ready sync layer.
 */
object Store {
    private lateinit var prefs: SharedPreferences

    @Volatile
    private var initialized = false

    private val collections = listOf("users", "listings", "orders", "requests", "offers", "notifications", "payment_methods", "messages", "market_prices")

    fun init(ctx: Context) {
        if (initialized) return
        prefs = ctx.getSharedPreferences("palletpro_data", Context.MODE_PRIVATE)
        // Encrypted storage: all JSON collections are AES-GCM encrypted with a
        // Keystore key (see SecureStore). Legacy plaintext is migrated once.
        SecureStore.init()
        if (SecureStore.enabled) migratePlaintext()
        // Seed the single admin (owner) password ONLY when no admin hash
        // exists at all (fresh installs): a fresh SALTED hash of the
        // initial password (ApiConfig.OWNER_ADMIN_PASSWORD) is stored,
        // encrypted. The check is on the RAW preference (v1.0.17, audit
        // fix #4): an existing-but-undecryptable value must NEVER trigger
        // a re-seed — that would silently revert the owner's changed
        // password to the initial one. Once a hash exists, the initial
        // password is accepted only while it still matches that hash
        // (see verifyAdminPassword), and the admin can change the
        // password from the panel or recover it by emailed code.
        if (prefs.getString("admin_pw_hash", null) == null) {
            putSecret("admin_pw_hash", saltedHash(ApiConfig.OWNER_ADMIN_PASSWORD))
        }
        if (!prefs.getBoolean("seeded_v2", false)) {
            if (all("listings").isEmpty()) seed()
            else prefs.edit().putBoolean("seeded_v2", true).apply()
        }
        initialized = true
    }

    /** Preference keys holding SECRETS (hashes, mail credentials, session,
     *  pending codes, admins list) — encrypted exactly like collections. */
    private val secretKeys = listOf(
        "admin_pw_hash", "mail_user", "mail_app_password", "pending_flow",
        "session_email", "session_name", "session_role", "admin_emails",
        "admin_managers", "admin_recovery")

    private fun migratePlaintext() {
        val e = prefs.edit()
        for (k in collections + secretKeys) {
            val v = prefs.getString(k, null) ?: continue
            if (SecureStore.decrypt(v) != null) continue // already encrypted
            // Decrypt failed: migrate ONLY values that are recognizably
            // legacy PLAINTEXT. A value that looks like ciphertext (long
            // pure-Base64) but no longer decrypts — e.g. the Keystore key
            // was invalidated — is left EXACTLY as stored (v1.0.17, audit
            // fix #4): re-encrypting it as "plaintext" would corrupt the
            // data beyond recovery.
            if (looksLikeCiphertext(v)) continue
            SecureStore.encrypt(v)?.let { e.putString(k, it) }
        }
        e.apply()
    }

    /** Heuristic for migratePlaintext: could [v] be AES-GCM ciphertext
     *  (Base64 of IV‖ciphertext) rather than a legacy plaintext value?
     *  Legacy plaintext formats are excluded first: JSON collections /
     *  pending flows start with [ or {, emails contain @, salted hashes
     *  contain :, and a legacy plain SHA-256 hash is 64 hex chars. */
    private fun looksLikeCiphertext(v: String): Boolean {
        if (v.startsWith("[") || v.startsWith("{")) return false
        if (v.contains("@") || v.contains(":")) return false
        if (v.matches(Regex("^[0-9a-fA-F]{64}$"))) return false
        return v.length >= 40 && v.matches(Regex("^[A-Za-z0-9+/]+={0,2}$"))
    }

    // ---------- failed-read protection (v1.0.17, audit fix #4) ----------
    // A read that FAILS (value present but undecryptable / unparseable)
    // is fundamentally different from a MISSING key: the stored bytes
    // may still be recoverable (e.g. a transient Keystore failure), so
    // they must NEVER be overwritten by the empty result of that failed
    // read — the old getArr silently returned [] and the next add/update
    // wrote the emptiness back over the ciphertext, permanently wiping
    // the collection. Keys whose read failed are remembered for the
    // process lifetime and every write to them is refused; the data on
    // disk stays intact and a later app start can read it again.
    private val failedReads = mutableSetOf<String>()

    private fun markReadFailed(key: String) {
        synchronized(failedReads) { failedReads.add(key) }
    }

    private fun readFailed(key: String): Boolean =
        synchronized(failedReads) { key in failedReads }

    // ---------- generic JSON collection helpers (ENCRYPTED at rest) ----------
    // SECURITY (v1.0.7 audit): there is NO plaintext fallback anywhere.
    // Values are only ever written as AES-GCM ciphertext; if encryption
    // were unavailable the write is dropped rather than persisted in
    // plaintext, and reads of undecryptable values yield empty/null.
    private fun getArr(key: String): JSONArray {
        val raw = prefs.getString(key, null) ?: return JSONArray() // missing = empty, fine
        val plain = SecureStore.decrypt(raw)
        if (plain == null) {
            // Present but UNDECRYPTABLE: a failure, not emptiness.
            markReadFailed(key)
            return JSONArray()
        }
        return try {
            JSONArray(plain)
        } catch (e: Exception) {
            markReadFailed(key)
            JSONArray()
        }
    }

    private fun putArr(key: String, arr: JSONArray) {
        // Never overwrite data whose read failed with (possibly empty)
        // replacement content — the stored ciphertext stays intact.
        if (readFailed(key)) return
        val stored = SecureStore.encrypt(arr.toString()) ?: return
        prefs.edit().putString(key, stored).apply()
    }

    private fun getSecret(key: String): String? {
        val raw = prefs.getString(key, null) ?: return null // missing
        val v = SecureStore.decrypt(raw)
        if (v == null) markReadFailed(key) // present but undecryptable
        return v
    }

    private fun putSecret(key: String, v: String?) {
        if (v == null) {
            prefs.edit().remove(key).apply(); return
        }
        // Same rule as collections: never overwrite an unreadable value.
        if (readFailed(key)) return
        val stored = SecureStore.encrypt(v) ?: return
        prefs.edit().putString(key, stored).apply()
    }

    fun all(key: String): List<JSONObject> {
        val arr = getArr(key); val out = mutableListOf<JSONObject>()
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(it) }
        return out
    }

    fun add(key: String, obj: JSONObject): JSONObject {
        if (!obj.has("id")) obj.put("id", UUID.randomUUID().toString())
        if (!obj.has("ts")) obj.put("ts", System.currentTimeMillis())
        val arr = getArr(key); arr.put(obj); putArr(key, arr)
        return obj
    }

    fun update(key: String, id: String, mutate: (JSONObject) -> Unit) {
        val arr = getArr(key)
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id") == id) { mutate(o); break }
        }
        putArr(key, arr)
    }

    fun find(key: String, id: String): JSONObject? =
        all(key).firstOrNull { it.optString("id") == id }

    fun remove(key: String, id: String) {
        val arr = getArr(key)
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id") != id) out.put(o)
        }
        putArr(key, out)
    }

    // ---------- admin (owner) ----------
    /** Admin password hash (salted "salt:hash"; legacy plain SHA-256 hex
     *  from older versions still verifies), kept in the encrypted store. */
    var adminPwHash: String?
        get() = getSecret("admin_pw_hash")
        set(v) { putSecret("admin_pw_hash", v) }

    fun checkAdminPassword(pw: String): Boolean {
        val h = adminPwHash ?: return false
        return verifyAdminHash(pw, h)
    }

    /**
     * Admin SIGN-IN check (v1.0.17, audit fix #1): the password is
     * verified against the STORED hash ONLY. The pre-v1.0.17 build also
     * accepted the ApiConfig.OWNER_ADMIN_PASSWORD constant directly and
     * re-seeded the hash with it on every such sign-in — a hardcoded
     * backdoor that a password change could never revoke (the constant
     * ships inside the APK). That path is GONE: the constant now serves
     * solely as the INITIAL password seeded on fresh installs (only
     * when no admin hash exists at all — see init), and it keeps
     * working only while it still matches the stored hash. An owner who
     * changed his password and forgets it recovers through the emailed
     * code flow («نسيت كلمة سر الأدمن» on the admin unlock screen →
     * [adminRecoveryJson]), never through a constant.
     */
    fun verifyAdminPassword(pw: String): Boolean = checkAdminPassword(pw)

    /** In-progress ADMIN-password recovery flow (code, expiry, attempts)
     *  for the PRIMARY admin — encrypted, and kept separate from the
     *  user [pendingJson] flow so the two can never clobber each other.
     *  The code is emailed to the owner mailbox only; co-admins never
     *  get admin-password recovery. */
    var adminRecoveryJson: String?
        get() = getSecret("admin_recovery")
        set(v) { putSecret("admin_recovery", v) }

    // ---------- admins list (owner-managed, encrypted) ----------
    /**
     * Emails with a FULL admin session (v1.0.7 second-admin feature).
     * Stored as a JSON array in the encrypted store; the PRIMARY admin
     * (ApiConfig.OWNER_NOTIFICATION_EMAIL) is always a member and can
     * never be removed. Only the primary manages this list, changes THE
     * admin password, and configures the sending mailbox.
     */
    var adminEmails: List<String>
        get() {
            val out = mutableListOf<String>()
            val raw = getSecret("admin_emails")
            if (raw != null) try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val e = arr.optString(i).trim().lowercase()
                    if (e.contains("@") && e !in out) out.add(e)
                }
            } catch (e: Exception) { /* fall through with what we have */ }
            if (ApiConfig.OWNER_NOTIFICATION_EMAIL !in out) {
                out.add(0, ApiConfig.OWNER_NOTIFICATION_EMAIL)
            }
            return out
        }
        set(v) {
            val clean = (listOf(ApiConfig.OWNER_NOTIFICATION_EMAIL) +
                v.map { it.trim().lowercase() })
                .filter { it.contains("@") }.distinct()
            putSecret("admin_emails", JSONArray(clean).toString())
        }

    /** True when [email] belongs to the primary admin or a co-admin. */
    fun isAdminEmail(email: String?): Boolean =
        !email.isNullOrEmpty() && adminEmails.contains(email.trim().lowercase())

    /** Adds a co-admin; false when invalid or already an admin. */
    fun addAdminEmail(email: String): Boolean {
        val e = email.trim().lowercase()
        if (!e.contains("@") || !e.contains(".")) return false
        if (isAdminEmail(e)) return false
        adminEmails = adminEmails + e
        return true
    }

    /** Removes a co-admin. The PRIMARY admin can never be removed.
     *  Takes effect immediately: admin checks consult this list live.
     *  Removal also drops any «can add admins» grant, so a later
     *  re-add starts from the default (grant OFF). */
    fun removeAdminEmail(email: String) {
        val e = email.trim().lowercase()
        if (e == ApiConfig.OWNER_NOTIFICATION_EMAIL) return
        adminEmails = adminEmails - e
        adminManagers = adminManagers - e
    }

    /** Co-admins the PRIMARY granted the «يقدر يضيف أدمن» permission
     *  (canManageAdmins). Encrypted JSON array of emails; default EMPTY
     *  — a co-admin without the grant sees no trace that any other
     *  admin exists. */
    private var adminManagers: List<String>
        get() {
            val out = mutableListOf<String>()
            val raw = getSecret("admin_managers") ?: return out
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val e = arr.optString(i).trim().lowercase()
                    if (e.contains("@") && e !in out) out.add(e)
                }
            } catch (e: Exception) { /* keep what parsed */ }
            return out
        }
        set(v) {
            val clean = v.map { it.trim().lowercase() }
                .filter { it.contains("@") }.distinct()
            putSecret("admin_managers", JSONArray(clean).toString())
        }

    /** Whether [email] may see/use the ADMINS section: the primary
     *  always; a co-admin only when the primary switched ON his
     *  «يقدر يضيف أدمن» grant; non-admins never. */
    fun canManageAdmins(email: String?): Boolean {
        if (email.isNullOrEmpty()) return false
        val e = email.trim().lowercase()
        if (e == ApiConfig.OWNER_NOTIFICATION_EMAIL) return true
        return isAdminEmail(e) && adminManagers.contains(e)
    }

    /** Grant/revoke a co-admin's «can add admins» permission. The
     *  primary's power is inherent (no flag stored for him); only the
     *  primary's UI calls this. Takes effect on the co-admin's next
     *  render because every check consults the store live. */
    fun setCanManageAdmins(email: String, on: Boolean) {
        val e = email.trim().lowercase()
        if (e == ApiConfig.OWNER_NOTIFICATION_EMAIL) return
        adminManagers = if (on) adminManagers + e else adminManagers - e
    }

    // ---------- market price table (home reference prices) ----------
    /** Rows of the MARKET-tab price table («أسعار سوق البليتات في فرنسا»,
     *  rendered at the top of the Market tab since v1.0.16; on Home before):
     *  the "market_prices" collection of {labelKey | label, min, max}.
     *  Seeded ONCE with the researched France ranges (labels via Lang
     *  keys, so they render localized in all 10 languages); afterwards
     *  fully editable from the admin panel by ANY admin — editing a
     *  seeded row stores its label as free text, new rows are free
     *  text from the start. The numbers are the editable core. */
    fun marketPrices(): List<JSONObject> {
        val rows = all("market_prices")
        if (rows.isNotEmpty()) return rows
        val seed = listOf(
            Triple("price_new", 15.0, 25.0),
            Triple("price_used1", 10.0, 15.0),
            Triple("price_used2", 5.0, 10.0),
            Triple("price_recond", 8.0, 15.0),
            Triple("price_oneway", 6.0, 6.5)
        )
        for ((k, mn, mx) in seed) {
            add("market_prices", JSONObject()
                .put("labelKey", k).put("min", mn).put("max", mx))
        }
        return all("market_prices")
    }

    // ---------- user accounts (password + OTP) ----------
    fun findUser(email: String): JSONObject? =
        all("users").firstOrNull { it.optString("email") == email }

    fun createAccount(name: String, email: String, phone: String, role: String, pwHash: String) {
        add("users", JSONObject()
            .put("name", name).put("email", email).put("phone", phone)
            .put("role", role).put("pwHash", pwHash))
    }

    fun setUserPassword(email: String, pwHash: String) {
        val u = findUser(email) ?: return
        update("users", u.optString("id")) { it.put("pwHash", pwHash) }
    }

    /** Persist a user's role (trader/buyer) on the account record itself. */
    fun setUserRole(email: String, role: String) {
        val u = findUser(email) ?: return
        update("users", u.optString("id")) { it.put("role", role) }
    }

    /**
     * Profile editing (v1.0.10): display name, phone and profile photo
     * live on the user record. The PHONE stays private by design: it is
     * only ever surfaced to the counterparty of an order AFTER the admin
     * confirmed the payment and the order was RELEASED (see the order
     * card), and it is NEVER part of the public trust profile.
     * Creates the record when an account-less session (e.g. the owner
     * signing in with the admin password) saves a profile for the
     * first time.
     */
    fun saveProfile(email: String, name: String, phone: String, photo: String) {
        val u = findUser(email)
        if (u != null) {
            update("users", u.optString("id")) {
                it.put("name", name).put("phone", phone).put("photo", photo)
            }
        } else {
            add("users", JSONObject()
                .put("name", name).put("email", email).put("phone", phone)
                .put("photo", photo).put("role", ""))
        }
    }

    /** Completed (RELEASED) deals where [email] was the SELLER —
     *  shown on the public trust profile. */
    fun completedSales(email: String): Int = all("orders").count {
        it.optString("sellerEmail") == email && it.optString("status") == "RELEASED"
    }

    /** Completed (RELEASED) deals where [email] was the BUYER —
     *  shown on the public trust profile. */
    fun completedPurchases(email: String): Int = all("orders").count {
        it.optString("buyerEmail") == email && it.optString("status") == "RELEASED"
    }

    // ---------- previously used accounts (for the in-app Gmail picker) ----------
    fun rememberAccount(email: String) {
        if (email.isEmpty()) return
        val set = (prefs.getStringSet("known_accounts", emptySet()) ?: emptySet()).toMutableSet()
        set.add(email)
        prefs.edit().putStringSet("known_accounts", set).apply()
    }

    fun knownAccounts(): List<String> =
        (prefs.getStringSet("known_accounts", emptySet()) ?: emptySet()).sorted()

    /** In-progress sign-up / password-reset flow (code, expiry, attempts) — encrypted. */
    var pendingJson: String?
        get() = getSecret("pending_flow")
        set(v) { putSecret("pending_flow", v) }

    // ---------- sending-mailbox configuration (admin panel, encrypted) ----------
    /** The Gmail that SENDS verification codes and owner notifications.
     *  Set from the admin panel («إعداد بريد الإرسال»); falls back to the
     *  official mailbox constant when never set. Stored encrypted. */
    var mailUser: String?
        get() = getSecret("mail_user") ?: ApiConfig.SMTP_USER
        set(v) { putSecret("mail_user", v) }

    /** Google **App Password** of [mailUser]. Lives ONLY in the encrypted
     *  store — never in code, never in plaintext preferences. */
    var mailAppPassword: String?
        get() = getSecret("mail_app_password")
        set(v) { putSecret("mail_app_password", v) }

    // ---------- session (also encrypted at rest) ----------
    var sessionEmail: String?
        get() = getSecret("session_email")
        set(v) { putSecret("session_email", v) }
    var sessionName: String?
        get() = getSecret("session_name")
        set(v) { putSecret("session_name", v) }
    var sessionRole: String?
        get() = getSecret("session_role")
        set(v) { putSecret("session_role", v) }
    var lang: String
        get() = prefs.getString("lang", "ar") ?: "ar"
        set(v) { prefs.edit().putString("lang", v).apply() }

    // ---------- automatic app updates (v1.0.9) ----------
    // Plain (non-secret) prefs: a version string and timestamps only.
    /** Newest release version a check (foreground or background) found to
     *  be newer than the installed one; the update dialog is driven from
     *  this, so an update found while the app was closed is offered on
     *  the next foreground instead of being lost. */
    var pendingUpdateVersion: String?
        get() = prefs.getString("pending_update_version", null)
        set(v) {
            val e = prefs.edit()
            if (v == null) e.remove("pending_update_version") else e.putString("pending_update_version", v)
            e.apply()
        }

    /** Version the background job already posted a system notification
     *  for — prevents re-notifying the same version every 15 minutes. */
    var updateNotifiedVersion: String?
        get() = prefs.getString("update_notified_version", null)
        set(v) {
            val e = prefs.edit()
            if (v == null) e.remove("update_notified_version") else e.putString("update_notified_version", v)
            e.apply()
        }

    /** When the last update check ran (any trigger) — drives the
     *  30-minute throttle for resume checks. */
    var lastUpdateCheckTs: Long
        get() = prefs.getLong("last_update_check_ts", 0L)
        set(v) { prefs.edit().putLong("last_update_check_ts", v).apply() }

    /** First-launch runtime-permission flow has been shown. */
    var permsAsked: Boolean
        get() = prefs.getBoolean("perms_asked", false)
        set(v) { prefs.edit().putBoolean("perms_asked", v).apply() }

    /** Persisted city filter for Market / Buy-requests ("" = All France). */
    var cityFilter: String
        get() = prefs.getString("city_filter", "") ?: ""
        set(v) { prefs.edit().putString("city_filter", v).apply() }

    /** Persisted LOCATION SCOPE for Market / Buy-requests: "near"
     *  (📍 Near me — the DEFAULT), "france", or "all" — where "all" is
     *  the country-picker scope (see scopeCountry): «🌍 كل الدول» or one
     *  specific country. A stored "other" from v1.0.5–v1.0.7 (the
     *  removed «دول أخرى» option) migrates to "all"; unknown values
     *  fall back to "near". */
    var locationScope: String
        get() {
            val v = prefs.getString("location_scope", "near") ?: "near"
            return when (v) {
                "near", "france", "all" -> v
                "other" -> {
                    prefs.edit().putString("location_scope", "all").apply()
                    "all"
                }
                else -> "near"
            }
        }
        set(v) { prefs.edit().putString("location_scope", v).apply() }

    /** Country chosen under the «الكل» scope: the canonical English
     *  name, or "" for «🌍 كل الدول» (no country filter). */
    var scopeCountry: String
        get() = prefs.getString("scope_country", "") ?: ""
        set(v) { prefs.edit().putString("scope_country", v).apply() }

    /** Last detected user location (0.0 = unknown). */
    var userLat: Double
        get() = prefs.getFloat("user_lat", 0f).toDouble()
        set(v) { prefs.edit().putFloat("user_lat", v.toFloat()).apply() }
    var userLon: Double
        get() = prefs.getFloat("user_lon", 0f).toDouble()
        set(v) { prefs.edit().putFloat("user_lon", v.toFloat()).apply() }
    var userCity: String
        get() = prefs.getString("user_city", "") ?: ""
        set(v) { prefs.edit().putString("user_city", v).apply() }

    fun signOut() {
        prefs.edit().remove("session_email").remove("session_name").remove("session_role").apply()
    }

    fun registerUser(name: String, email: String, role: String) {
        if (all("users").none { it.optString("email") == email }) {
            add("users", JSONObject().put("name", name).put("email", email).put("role", role))
        }
    }

    // ---------- notifications ----------
    /** Broadcast = target "ALL" (every client sees it). Read state is per user. */
    fun notify(target: String, text: String, orderId: String = "", kind: String = "") {
        val n = JSONObject().put("target", target).put("text", text)
        // Optional deep-link payload (v1.0.16 Part D): the payment-request
        // notification carries its order id + kind so the notifications
        // tab can render the «حالة التحويل» reply control on it while
        // the order is still PAYMENT_REQUESTED.
        if (orderId.isNotEmpty()) n.put("orderId", orderId)
        if (kind.isNotEmpty()) n.put("kind", kind)
        add("notifications", n)
    }

    fun notificationsFor(email: String?): List<JSONObject> {
        // Per-user DELETED (dismissed) notifications never show again for
        // THIS user; broadcast/admin records are shared, so deletion is a
        // per-user dismissal set (ids only — same pattern as read state),
        // never a hard delete that would hide them from everyone else.
        val dismissed = prefs.getStringSet("dismissed_$email", emptySet()) ?: emptySet()
        return all("notifications").filter {
            if (it.optString("id") in dismissed) return@filter false
            val tg = it.optString("target")
            // "ADMIN"-targeted notifications are visible only to admin
            // sessions (primary or co-admin — checked against the live
            // admins list, so removal takes effect immediately).
            tg == "ALL" || tg == email || (tg == "ADMIN" && isAdminEmail(sessionEmail))
        }.sortedByDescending { it.optLong("ts") }
    }

    /** Deletes notifications FOR THIS USER ONLY (see notificationsFor). */
    fun dismissNotifications(email: String?, ids: Collection<String>) {
        if (ids.isEmpty()) return
        val set = (prefs.getStringSet("dismissed_$email", emptySet()) ?: emptySet()).toMutableSet()
        set.addAll(ids)
        prefs.edit().putStringSet("dismissed_$email", set).apply()
    }

    fun unreadCount(email: String?): Int {
        val read = prefs.getStringSet("read_$email", emptySet()) ?: emptySet()
        return notificationsFor(email).count { it.optString("id") !in read }
    }

    fun markAllRead(email: String?) {
        val read = (prefs.getStringSet("read_$email", emptySet()) ?: emptySet()).toMutableSet()
        notificationsFor(email).forEach { read.add(it.optString("id")) }
        prefs.edit().putStringSet("read_$email", read).apply()
    }

    // ---------- payment methods ----------
    /**
     * THE single source for "which payment methods can a buyer pay to":
     * the admin panel, the payment-request notification builder and the
     * buyer's payment block ALL read through here (same collection, same
     * active filter), so the paths can never diverge.
     */
    fun activePaymentMethods(): List<JSONObject> =
        all("payment_methods").filter { it.optBoolean("active", true) }

    // ---------- per-order chat (buyer <-> seller) ----------
    /**
     * Chat messages live in the encrypted "messages" collection, one
     * thread per order (orderId). The thread is only ever BUILT for
     * RELEASED orders and only for the order's own buyer/seller (see
     * MainActivity.chatView) — before release there is no thread and no
     * contact channel at all. Read state is a per-user set of message
     * ids (same pattern as notification read state — ids only).
     */
    fun messagesFor(orderId: String): List<JSONObject> =
        all("messages").filter { it.optString("orderId") == orderId }
            .sortedBy { it.optLong("ts") }

    /** Permanently deletes an order's whole chat thread (v1.0.17,
     *  audit fix #12): part of the admin's permanent order delete, so
     *  no orphan messages outlive their order. */
    fun removeMessagesFor(orderId: String) {
        val arr = getArr("messages")
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("orderId") != orderId) out.put(o)
        }
        putArr("messages", out)
    }

    /** Messages in [orderId]'s thread from the OTHER party that [email]
     *  has not opened the thread since. */
    fun chatUnreadCount(email: String?, orderId: String): Int {
        if (email == null) return 0
        val read = prefs.getStringSet("chat_read_$email", emptySet()) ?: emptySet()
        return messagesFor(orderId).count {
            it.optString("senderEmail") != email && it.optString("id") !in read
        }
    }

    fun markChatRead(email: String?, orderId: String) {
        if (email == null) return
        val read = (prefs.getStringSet("chat_read_$email", emptySet()) ?: emptySet()).toMutableSet()
        messagesFor(orderId).forEach { read.add(it.optString("id")) }
        prefs.edit().putStringSet("chat_read_$email", read).apply()
    }

    // ---------- seed data (user's own pallet photos, real France price ranges) ----------
    private fun seed() {
        val seller = "hamdan@palletpro.fr"
        registerUser("Ahmed Hamdan Mohamed Moussa Shoaib", seller, "trader")
        fun listing(title: String, type: String, price: Double, qty: Int, city: String, img: String,
                    mode: String = "piece", tiers: List<Tier> = emptyList()) {
            val o = JSONObject()
                .put("sellerEmail", seller).put("sellerName", "Ahmed Hamdan Mohamed Moussa Shoaib")
                .put("title", title).put("type", type).put("price", price)
                .put("qty", qty).put("city", city).put("country", "France").put("image", img)
                .put("desc", "").put("pricingMode", mode)
            if (mode == "tiers") o.put("tiers", tiersToJson(tiers))
            add("listings", o)
        }
        // 7 seeded listings — user's own photos, real France market prices.
        listing("EPAL Euro pallets — NEW 1200×800", "type_new", 18.0, 2000, "Lyon", "drawable:pallet2")
        listing("EPAL pallets — used 1st choice", "type_used1", 12.5, 3200, "Lille", "drawable:pallet1")
        listing("EPAL pallets — used 2nd choice", "type_used2", 7.5, 4500, "Marseille", "drawable:pallet3")
        listing("EPAL pallets — reconditioned, sorted stock", "type_recond", 11.0, 2600, "Bordeaux", "drawable:pallet3")
        listing("One-way light pallets 1200×800", "type_oneway", 6.5, 8000, "Nantes", "drawable:pallet4")
        listing("Half pallets 800×600 — display ready", "type_other", 14.0, 1500, "Paris", "drawable:pallet2")
        listing("EPAL used 1st choice — WHOLESALE by quantity", "type_used1", 10.5, 6000, "Strasbourg", "drawable:pallet1",
            mode = "tiers", tiers = listOf(Tier(1, 14.0), Tier(100, 12.0), Tier(500, 10.5)))
        prefs.edit().putBoolean("seeded_v2", true).apply()
    }
}

/**
 * Online sync layer: when [ApiConfig.BASE_URL] points at the live backend,
 * push/pull of listings/orders/requests/notifications happens here.
 * Local mode (current default) needs no network and never blocks the UI.
 */
object SyncManager {
    @Suppress("unused")
    fun syncNow() {
        // TODO: POST local changes to ApiConfig.BASE_URL, then merge server state.
        // Intentionally a no-op in local mode so startup stays instant (no lag).
    }

    /**
     * Background check used by [SyncJobService] — runs even when the app is
     * closed. Compares stored watermarks and posts system notifications for:
     * new listings (any seller), orders released to me, offers on my requests.
     * First run only sets the watermarks (no notification flood).
     */
    fun checkForUpdates(ctx: android.content.Context) {
        val serverOnline = !ApiConfig.BASE_URL.contains("example.com")
        if (serverOnline) {
            // TODO (online): GET ${ApiConfig.BASE_URL}sync with the session
            // token, merge server listings/orders/offers into Store, then run
            // the same local watermark pass below.
        }
        Lang.code = Store.lang
        val wm = ctx.getSharedPreferences("palletpro_sync", android.content.Context.MODE_PRIVATE)
        val me = Store.sessionEmail
        val firstRun = !wm.contains("last_listing_ts")

        var lastListing = wm.getLong("last_listing_ts", 0L)
        var newestListing = lastListing
        for (l in Store.all("listings")) {
            val ts = l.optLong("ts")
            if (ts > newestListing) newestListing = ts
            if (!firstRun && ts > lastListing && l.optString("sellerEmail") != me) {
                Notify.post(ctx, "PALLET PRO", Lang.t("n_new_listing") + " " + l.optString("title"))
            }
        }

        var newestOrder = wm.getLong("last_order_ts", 0L)
        var newestOffer = wm.getLong("last_offer_ts", 0L)
        if (me != null) {
            val lastOrder = wm.getLong("last_order_ts", 0L)
            for (o in Store.all("orders")) {
                if (o.optString("sellerEmail") == me && o.optString("status") == "RELEASED") {
                    // Release detection keys off the RELEASE time
                    // (v1.0.17, audit fix #10): the order's creation ts
                    // never changes at release, so a long-pending order
                    // released late was permanently suppressed by any
                    // newer released order's watermark. Orders released
                    // before v1.0.17 have no releasedAt — fall back to
                    // their creation ts for those.
                    val relTs = o.optLong("releasedAt").let {
                        if (it > 0L) it else o.optLong("ts")
                    }
                    if (relTs > newestOrder) newestOrder = relTs
                    if (!firstRun && relTs > lastOrder) {
                        Notify.post(ctx, "PALLET PRO", Lang.t("n_order_released") + " " + o.optString("title"))
                    }
                }
            }
            val lastOffer = wm.getLong("last_offer_ts", 0L)
            val myReqIds = Store.all("requests")
                .filter { it.optString("ownerEmail") == me }
                .map { it.optString("id") }.toSet()
            for (of in Store.all("offers")) {
                val ts = of.optLong("ts")
                if (of.optString("requestId") in myReqIds) {
                    if (ts > newestOffer) newestOffer = ts
                    if (!firstRun && ts > lastOffer) {
                        Notify.post(ctx, "PALLET PRO", Lang.t("n_offer"))
                    }
                }
            }
        }
        wm.edit()
            .putLong("last_listing_ts", newestListing)
            .putLong("last_order_ts", newestOrder)
            .putLong("last_offer_ts", newestOffer)
            .apply()

        // App-update check (v1.0.9): this same periodic job also looks for
        // a newer PALLET PRO release while the app is closed. A found
        // update is remembered in Store (so the next foreground shows the
        // dialog) and announced once per version with a system
        // notification that opens the app into that dialog.
        try { UpdateChecker.runBackgroundCheck(ctx) } catch (e: Exception) {
            // Best-effort: the next job run / resume / manual check retries.
        }
    }
}
