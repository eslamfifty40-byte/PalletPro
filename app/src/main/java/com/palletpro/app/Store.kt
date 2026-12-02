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

    private val collections = listOf("users", "listings", "orders", "requests", "offers", "notifications", "payment_methods")

    fun init(ctx: Context) {
        if (initialized) return
        prefs = ctx.getSharedPreferences("palletpro_data", Context.MODE_PRIVATE)
        // Encrypted storage: all JSON collections are AES-GCM encrypted with a
        // Keystore key (see SecureStore). Legacy plaintext is migrated once.
        SecureStore.init()
        if (SecureStore.enabled) migratePlaintext()
        // Seed the single admin (owner) password on FRESH installs only —
        // only a fresh SALTED hash is stored (encrypted). The initial
        // password is the owner's official one (ApiConfig.OWNER_ADMIN_PASSWORD;
        // the admin can change it later from the admin panel). Existing
        // installs keep their stored hash — see verifyAdminPassword for the
        // owner-directed migration that covers them.
        if (getSecret("admin_pw_hash") == null) {
            putSecret("admin_pw_hash", saltedHash(ApiConfig.OWNER_ADMIN_PASSWORD))
        }
        if (!prefs.getBoolean("seeded_v2", false)) {
            if (all("listings").isEmpty()) seed()
            else prefs.edit().putBoolean("seeded_v2", true).apply()
        }
        initialized = true
    }

    private fun migratePlaintext() {
        val e = prefs.edit()
        for (k in collections) {
            val v = prefs.getString(k, null) ?: continue
            if (SecureStore.decrypt(v) == null) {
                SecureStore.encrypt(v)?.let { e.putString(k, it) }
            }
        }
        e.apply()
    }

    // ---------- generic JSON collection helpers (encrypted at rest) ----------
    private fun getArr(key: String): JSONArray = try {
        val raw = prefs.getString(key, null) ?: return JSONArray()
        val json = if (SecureStore.enabled) (SecureStore.decrypt(raw) ?: "[]") else raw
        JSONArray(json)
    } catch (e: Exception) { JSONArray() }

    private fun putArr(key: String, arr: JSONArray) {
        val s = arr.toString()
        val stored = if (SecureStore.enabled) (SecureStore.encrypt(s) ?: s) else s
        prefs.edit().putString(key, stored).apply()
    }

    private fun getSecret(key: String): String? {
        val raw = prefs.getString(key, null) ?: return null
        return if (SecureStore.enabled) (SecureStore.decrypt(raw) ?: raw) else raw
    }

    private fun putSecret(key: String, v: String?) {
        if (v == null) {
            prefs.edit().remove(key).apply(); return
        }
        val stored = if (SecureStore.enabled) (SecureStore.encrypt(v) ?: v) else v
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
     * Admin SIGN-IN check, with the owner-directed password migration:
     * installs seeded by an earlier version still hold the OLD admin
     * password's hash (updates never re-seed), so the owner's current
     * password would never match on them. When the attempted password IS
     * the owner's current official password (ApiConfig.OWNER_ADMIN_PASSWORD)
     * but the stored hash does not match it, the stored hash is REPLACED
     * with a fresh salted hash of it and the sign-in succeeds. If the
     * stored hash already matches, this is just the normal path.
     * Any other password is verified against the stored hash only.
     */
    fun verifyAdminPassword(pw: String): Boolean {
        if (checkAdminPassword(pw)) return true
        if (pw == ApiConfig.OWNER_ADMIN_PASSWORD) {
            adminPwHash = saltedHash(pw)
            return true
        }
        return false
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

    /** First-launch runtime-permission flow has been shown. */
    var permsAsked: Boolean
        get() = prefs.getBoolean("perms_asked", false)
        set(v) { prefs.edit().putBoolean("perms_asked", v).apply() }

    /** Persisted city filter for Market / Buy-requests ("" = All France). */
    var cityFilter: String
        get() = prefs.getString("city_filter", "") ?: ""
        set(v) { prefs.edit().putString("city_filter", v).apply() }

    /** Persisted LOCATION SCOPE for Market / Buy-requests:
     *  "near" (📍 Near me — the DEFAULT), "france", "other", "all". */
    var locationScope: String
        get() = prefs.getString("location_scope", "near") ?: "near"
        set(v) { prefs.edit().putString("location_scope", v).apply() }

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
    fun notify(target: String, text: String) {
        add("notifications", JSONObject().put("target", target).put("text", text))
    }

    fun notificationsFor(email: String?): List<JSONObject> =
        all("notifications").filter {
            val tg = it.optString("target")
            // "ADMIN"-targeted notifications are visible only to admin sessions.
            tg == "ALL" || tg == email || (tg == "ADMIN" && sessionRole == "admin")
        }.sortedByDescending { it.optLong("ts") }

    fun unreadCount(email: String?): Int {
        val read = prefs.getStringSet("read_$email", emptySet()) ?: emptySet()
        return notificationsFor(email).count { it.optString("id") !in read }
    }

    fun markAllRead(email: String?) {
        val read = (prefs.getStringSet("read_$email", emptySet()) ?: emptySet()).toMutableSet()
        notificationsFor(email).forEach { read.add(it.optString("id")) }
        prefs.edit().putStringSet("read_$email", read).apply()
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
                val ts = o.optLong("ts")
                if (o.optString("sellerEmail") == me && o.optString("status") == "RELEASED") {
                    if (ts > newestOrder) newestOrder = ts
                    if (!firstRun && ts > lastOrder) {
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
    }
}
