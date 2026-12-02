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

    fun init(ctx: Context) {
        prefs = ctx.getSharedPreferences("palletpro_data", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("seeded", false)) seed()
    }

    // ---------- generic JSON collection helpers ----------
    private fun getArr(key: String): JSONArray = try {
        JSONArray(prefs.getString(key, "[]") ?: "[]")
    } catch (e: Exception) { JSONArray() }

    private fun putArr(key: String, arr: JSONArray) {
        prefs.edit().putString(key, arr.toString()).apply()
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

    // ---------- session ----------
    var sessionEmail: String?
        get() = prefs.getString("session_email", null)
        set(v) { prefs.edit().putString("session_email", v).apply() }
    var sessionName: String?
        get() = prefs.getString("session_name", null)
        set(v) { prefs.edit().putString("session_name", v).apply() }
    var sessionRole: String?
        get() = prefs.getString("session_role", null)
        set(v) { prefs.edit().putString("session_role", v).apply() }
    var lang: String
        get() = prefs.getString("lang", "ar") ?: "ar"
        set(v) { prefs.edit().putString("lang", v).apply() }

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
        all("notifications").filter { it.optString("target") == "ALL" || it.optString("target") == email }
            .sortedByDescending { it.optLong("ts") }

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
        registerUser("Ahmed Hamdan", seller, "trader")
        fun listing(title: String, type: String, price: Double, qty: Int, city: String, img: String,
                    mode: String = "piece", tiers: List<Tier> = emptyList()) {
            val o = JSONObject()
                .put("sellerEmail", seller).put("sellerName", "Ahmed Hamdan")
                .put("title", title).put("type", type).put("price", price)
                .put("qty", qty).put("city", city).put("image", img)
                .put("desc", "").put("pricingMode", mode)
            if (mode == "tiers") o.put("tiers", tiersToJson(tiers))
            add("listings", o)
        }
        listing("EPAL Euro pallets — new, 1200×800", "type_new", 18.0, 2000, "Lyon", "drawable:pallet2")
        listing("EPAL pallets — used 1st choice, wholesale tiers", "type_used1", 12.5, 5000, "Lille", "drawable:pallet1",
            mode = "tiers", tiers = listOf(Tier(1, 14.0), Tier(100, 12.5), Tier(500, 10.5)))
        listing("EPAL pallets — reconditioned, bulk stock", "type_recond", 11.0, 3500, "Marseille", "drawable:pallet3")
        listing("One-way light pallets 1200×800", "type_oneway", 6.5, 8000, "Nantes", "drawable:pallet4")
        prefs.edit().putBoolean("seeded", true).apply()
    }
}

/**
 * Online sync stub: when [ApiConfig.BASE_URL] points at the live backend,
 * push/pull of listings/orders/requests/notifications happens here.
 * Local mode (current default) needs no network and never blocks the UI.
 */
object SyncManager {
    @Suppress("unused")
    fun syncNow() {
        // TODO: POST local changes to ApiConfig.BASE_URL, then merge server state.
        // Intentionally a no-op in local mode so startup stays instant (no lag).
    }
}
