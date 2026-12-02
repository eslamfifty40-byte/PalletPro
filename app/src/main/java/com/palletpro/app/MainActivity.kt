package com.palletpro.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var content: FrameLayout
    private lateinit var notifBadge: TextView
    private var currentTab = "home"
    private var langInitDone = false

    // --- add-listing / add-request form photo state ---
    private var formImageRef: String = ""
    private var formPreview: ImageView? = null
    private var formPhotoStatus: TextView? = null
    private var cameraFile: File? = null

    private val cameraLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok && cameraFile != null) {
            formImageRef = "file:" + cameraFile!!.absolutePath
            formPreview?.let { loadInto(it, formImageRef) }
            formPhotoStatus?.text = Lang.t("photo_ok")
        }
    }

    private val docLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) { /* read permission may still work for session */ }
            formImageRef = uri.toString()
            formPreview?.let { loadInto(it, formImageRef) }
            formPhotoStatus?.text = Lang.t("photo_ok")
        }
    }

    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        Lang.code = Store.lang
        // Integrity: release builds refuse to run with a debugger attached or
        // a mismatched signing certificate (see AppSecurity).
        if (!AppSecurity.verifyOrBlock(this)) {
            Toast.makeText(this, "PALLET PRO — integrity check failed", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        SyncManager.syncNow()
        // Background operation: periodic job checks for new listings/orders/
        // offers and notifies even while the app is closed.
        SyncJobService.schedule(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#14100B"))
            layoutDirection = if (Lang.code == "ar") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        }
        root.addView(buildHeader())
        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(buildNav())
        setContentView(root)

        createNotifChannel()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        showTab("home")
    }

    // ---------------- UI helpers ----------------
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun tv(text: String, size: Float = 15f, bold: Boolean = false, color: Int = Color.parseColor("#1D1710")): TextView =
        TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(4), dp(3), dp(4), dp(3))
        }

    private fun goldBtn(text: String): Button = Button(this).apply {
        this.text = text; setTextColor(Color.WHITE); textSize = 15f
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#C99700")); cornerRadius = dp(10).toFloat()
        }
        setPadding(dp(14), dp(10), dp(14), dp(10))
    }

    private fun darkBtn(text: String): Button = Button(this).apply {
        this.text = text; setTextColor(Color.parseColor("#F5D67B")); textSize = 14f
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#2A2118")); cornerRadius = dp(10).toFloat()
        }
        setPadding(dp(12), dp(8), dp(12), dp(8))
    }

    private fun input(hint: String, numeric: Boolean = false): EditText = EditText(this).apply {
        this.hint = hint; textSize = 15f; setTextColor(Color.parseColor("#1D1710"))
        setHintTextColor(Color.parseColor("#8A7B63"))
        background = GradientDrawable().apply {
            setColor(Color.WHITE); cornerRadius = dp(8).toFloat()
            setStroke(dp(1), Color.parseColor("#C9B896"))
        }
        setPadding(dp(12), dp(10), dp(12), dp(10))
        if (numeric) inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(0, dp(4), 0, dp(8)) }
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#FFF9EE")); cornerRadius = dp(14).toFloat()
        }
        setPadding(dp(14), dp(12), dp(14), dp(12))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(dp(10), dp(6), dp(10), dp(6)) }
    }

    private fun scrollOf(inner: View): ScrollView = ScrollView(this).apply {
        addView(inner)
        layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    private fun column(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    fun loadInto(iv: ImageView, ref: String) {
        try {
            when {
                ref.startsWith("drawable:") -> {
                    val name = ref.removePrefix("drawable:")
                    val id = resources.getIdentifier(name, "drawable", packageName)
                    if (id != 0) iv.setImageResource(id)
                }
                ref.startsWith("file:") -> {
                    val p = ref.removePrefix("file:")
                    if (File(p).exists()) iv.setImageBitmap(BitmapFactory.decodeFile(p))
                }
                ref.isNotEmpty() -> iv.setImageURI(Uri.parse(ref))
            }
        } catch (e: Exception) { /* keep placeholder background */ }
        iv.scaleType = ImageView.ScaleType.CENTER_CROP
        iv.setBackgroundColor(Color.parseColor("#E8DCC3"))
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    // ---------------- header & nav ----------------
    private fun buildHeader(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setBackgroundColor(Color.parseColor("#14100B"))
        }
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.logo_full)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        }
        bar.addView(logo)
        bar.addView(tv("PALLET PRO", 19f, true, Color.parseColor("#E8B923")))
        val spacer = View(this); bar.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))
        val spinner = Spinner(this)
        val names = Lang.names.map { it.second }
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
        spinner.setSelection(Lang.names.indexOfFirst { it.first == Lang.code }.coerceAtLeast(0))
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (!langInitDone) { langInitDone = true; return }
                val newCode = Lang.names[pos].first
                if (newCode != Lang.code) {
                    Store.lang = newCode; Lang.code = newCode; recreate()
                }
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        bar.addView(spinner)
        return bar
    }

    private fun buildNav(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#1E170E"))
            setPadding(dp(2), dp(6), dp(2), dp(6))
        }
        val tabs = listOf(
            "home" to "tab_home", "market" to "tab_market", "requests" to "tab_requests",
            "notifs" to "tab_notifs", "account" to "tab_account"
        )
        for ((key, labelKey) in tabs) {
            val wrap = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                isClickable = true
                setOnClickListener { showTab(key) }
            }
            wrap.addView(tv(Lang.t(labelKey), 12f, key == currentTab, Color.parseColor("#F5D67B")).apply { gravity = Gravity.CENTER })
            if (key == "notifs") {
                notifBadge = tv("", 11f, true, Color.WHITE).apply {
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#C0392B")); cornerRadius = dp(9).toFloat()
                    }
                    setPadding(dp(6), 0, dp(6), 0)
                }
                wrap.addView(notifBadge)
            }
            bar.addView(wrap)
        }
        return bar
    }

    private fun refreshBadge() {
        if (!::notifBadge.isInitialized) return
        val n = Store.unreadCount(Store.sessionEmail)
        notifBadge.text = if (n > 0) n.toString() else ""
        notifBadge.visibility = if (n > 0) View.VISIBLE else View.GONE
    }

    private fun showTab(key: String) {
        currentTab = key
        val view = when (key) {
            "market" -> marketView()
            "requests" -> requestsView()
            "notifs" -> notificationsView()
            "account" -> accountView()
            else -> homeView()
        }
        content.removeAllViews()
        content.addView(view)
        refreshBadge()
    }

    private fun showRaw(view: View) {
        content.removeAllViews()
        content.addView(view)
        refreshBadge()
    }

    // ---------------- notifications ----------------
    private fun createNotifChannel() {
        Notify.ensureChannel(this)
    }

    private fun pushSystemNotification(title: String, text: String) {
        Notify.post(this, title, text)
    }

    // ---------------- home ----------------
    private fun homeView(): View {
        val col = column()
        val hero = card()
        val logoIv = ImageView(this).apply {
            setImageResource(R.drawable.logo_full)
            layoutParams = LinearLayout.LayoutParams(dp(120), dp(120)).apply { gravity = Gravity.CENTER_HORIZONTAL }
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        hero.addView(logoIv)
        hero.addView(tv(Lang.t("company"), 16f, true).apply { gravity = Gravity.CENTER })
        val founderIv = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(260))
        }
        loadInto(founderIv, "drawable:founder")
        hero.addView(founderIv)
        hero.addView(tv(Lang.t("founder_name"), 20f, true))
        hero.addView(tv(Lang.t("founder_title"), 14f))
        hero.addView(tv(Lang.t("founder_bio"), 14f))
        hero.addView(tv(Lang.t("slogan"), 15f, true, Color.parseColor("#8A6800")))
        col.addView(hero)

        val prices = card()
        prices.addView(tv(Lang.t("prices_title"), 17f, true))
        val rows = listOf(
            "price_new" to "€15 – €25", "price_used1" to "€10 – €15", "price_used2" to "€5 – €10",
            "price_recond" to "€8 – €15", "price_oneway" to "€6 – €6.50"
        )
        for ((k, v) in rows) {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            r.addView(tv(Lang.t(k), 14f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            r.addView(tv(v, 14f, true, Color.parseColor("#8A6800")))
            prices.addView(r)
        }
        col.addView(prices)

        col.addView(tv(Lang.t("latest"), 18f, true, Color.parseColor("#E8B923")))
        Store.all("listings").takeLast(3).reversed().forEach { col.addView(listingCard(it)) }
        return scrollOf(col)
    }

    // ---------------- market ----------------
    private fun typeLabel(key: String): String = Lang.t(key)

    private fun listingCard(l: JSONObject): View {
        val c = card()
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val iv = ImageView(this).apply { layoutParams = LinearLayout.LayoutParams(dp(110), dp(110)) }
        loadInto(iv, l.optString("image"))
        row.addView(iv)
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(10), 0, 0, 0)
        }
        info.addView(tv(l.optString("title"), 16f, true))
        info.addView(tv(typeLabel(l.optString("type")) + " · " + l.optString("city"), 13f))
        info.addView(tv(Lang.t("available") + " " + l.optInt("qty"), 13f))
        val priceLine = if (l.optString("pricingMode") == "tiers") {
            Lang.t("from_price") + " " + money(bestPrice(l)) + " — " + Lang.t("mode_wholesale")
        } else {
            money(l.optDouble("price")) + " " + Lang.t("per_pallet")
        }
        info.addView(tv(priceLine, 15f, true, Color.parseColor("#8A6800")))
        row.addView(info)
        c.addView(row)
        c.isClickable = true
        c.setOnClickListener { showRaw(listingDetail(l.optString("id"))) }
        return c
    }

    private fun marketView(): View {
        val col = column()
        col.addView(tv(Lang.t("market_title"), 20f, true, Color.parseColor("#E8B923")))
        if (Store.sessionRole == "trader") {
            val b = goldBtn(Lang.t("add_listing"))
            b.setOnClickListener { showRaw(addListingView()) }
            col.addView(b)
        } else if (Store.sessionEmail == null) {
            col.addView(tv(Lang.t("need_signin"), 13f, false, Color.parseColor("#F5D67B")))
        }
        val listings = Store.all("listings")
        if (listings.isEmpty()) col.addView(tv(Lang.t("no_listings"), 14f, false, Color.WHITE))
        listings.reversed().forEach { col.addView(listingCard(it)) }
        return scrollOf(col)
    }

    private fun listingDetail(id: String): View {
        val l = Store.find("listings", id) ?: return marketView()
        val col = column()
        val back = darkBtn("← " + Lang.t("tab_market"))
        back.setOnClickListener { showTab("market") }
        col.addView(back)
        val c = card()
        val iv = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(240))
        }
        loadInto(iv, l.optString("image"))
        c.addView(iv)
        c.addView(tv(l.optString("title"), 19f, true))
        c.addView(tv(typeLabel(l.optString("type")) + " · " + l.optString("city"), 14f))
        c.addView(tv(Lang.t("seller") + ": " + l.optString("sellerName"), 14f))
        c.addView(tv(Lang.t("available") + " " + l.optInt("qty"), 14f))
        if (l.optString("desc").isNotEmpty()) c.addView(tv(l.optString("desc"), 14f))

        // ---- pricing display: per-piece or wholesale tier table ----
        if (l.optString("pricingMode") == "tiers") {
            c.addView(tv(Lang.t("tiers_title"), 16f, true, Color.parseColor("#8A6800")))
            for (tier in tiersFromJson(l.optJSONArray("tiers"))) {
                c.addView(tv(String.format(Lang.t("tier_row"), tier.minQty, "%.2f".format(tier.price)), 14f))
            }
        } else {
            c.addView(tv(money(l.optDouble("price")) + " " + Lang.t("per_pallet"), 17f, true, Color.parseColor("#8A6800")))
        }

        val me = Store.sessionEmail
        if (me == null) {
            c.addView(tv(Lang.t("need_signin"), 14f, true, Color.parseColor("#C0392B")))
        } else if (me != l.optString("sellerEmail")) {
            // ---- order form: unit price follows the quantity tier automatically ----
            c.addView(tv(Lang.t("order_now"), 17f, true))
            val qtyInput = input(Lang.t("order_qty"), numeric = true)
            qtyInput.setText("100")
            c.addView(qtyInput)
            val summary = tv("", 15f, true)
            fun recalc() {
                val q = qtyInput.text.toString().toIntOrNull() ?: 0
                val unit = priceForQty(l, q)
                val total = unit * q
                // PRIVACY RULE: here the buyer sees only the applied unit price
                // and the goods total. The commission amount appears ONLY on
                // his own payment step (his held order under Account), and the
                // seller's net is never displayed anywhere.
                summary.text = Lang.t("unit_applied") + " " + money(unit) + "\n" +
                    Lang.t("total") + " " + money(total)
            }
            qtyInput.addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) { recalc() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, n: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, n: Int) {}
            })
            recalc()
            c.addView(summary)
            c.addView(tv(Lang.t("held_msg"), 13f))
            val confirm = goldBtn(Lang.t("confirm_order"))
            confirm.setOnClickListener {
                val q = qtyInput.text.toString().toIntOrNull() ?: 0
                if (q <= 0) return@setOnClickListener
                val unit = priceForQty(l, q)
                val total = unit * q
                Store.add("orders", JSONObject()
                    .put("buyerEmail", me).put("buyerName", Store.sessionName ?: "")
                    .put("sellerEmail", l.optString("sellerEmail")).put("sellerName", l.optString("sellerName"))
                    .put("listingId", l.optString("id")).put("title", l.optString("title"))
                    .put("qty", q).put("unitPrice", unit).put("total", total)
                    .put("commission", total * ApiConfig.COMMISSION_RATE)
                    .put("status", "HELD"))
                // Owner email (amounts allowed — owner only): new order held.
                Mailer.notifyOwner(
                    "PALLET PRO — New order (HELD)",
                    "Listing: ${l.optString("title")}\nBuyer: ${Store.sessionName} ($me)\n" +
                        "Qty: $q × ${money(unit)} = ${money(total)}\n" +
                        "Commission (10%): ${money(total * ApiConfig.COMMISSION_RATE)}")
                toast(Lang.t("order_created"))
                showTab("account")
            }
            c.addView(confirm)
        }
        col.addView(c)
        return scrollOf(col)
    }

    // ---------------- photo picking (camera + files) ----------------
    private fun photoRow(): View {
        formImageRef = ""
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        formPreview = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(150))
            setBackgroundColor(Color.parseColor("#E8DCC3"))
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        box.addView(formPreview)
        formPhotoStatus = tv("", 13f)
        box.addView(formPhotoStatus)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val cam = darkBtn(Lang.t("btn_camera"))
        cam.setOnClickListener {
            val dir = File(cacheDir, "camera").apply { mkdirs() }
            cameraFile = File(dir, "photo_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", cameraFile!!)
            cameraLauncher.launch(uri)
        }
        val files = darkBtn(Lang.t("btn_files"))
        files.setOnClickListener { docLauncher.launch(arrayOf("image/*")) }
        row.addView(cam, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(files, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(row)
        return box
    }

    private fun typeSpinner(): Spinner {
        val keys = listOf("type_new", "type_used1", "type_used2", "type_recond", "type_oneway", "type_other")
        val sp = Spinner(this)
        sp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, keys.map { Lang.t(it) })
        sp.tag = keys
        return sp
    }

    private fun spinnerType(sp: Spinner): String {
        @Suppress("UNCHECKED_CAST")
        val keys = sp.tag as List<String>
        return keys[sp.selectedItemPosition.coerceIn(0, keys.size - 1)]
    }

    // ---------------- add listing (with per-piece / wholesale tiers) ----------------
    private fun addListingView(): View {
        val col = column()
        val back = darkBtn("← " + Lang.t("tab_market")); back.setOnClickListener { showTab("market") }
        col.addView(back)
        val c = card()
        c.addView(tv(Lang.t("add_listing"), 18f, true))
        val titleIn = input(Lang.t("field_title")); c.addView(titleIn)
        c.addView(tv(Lang.t("listing_type"), 14f, true))
        val typeSp = typeSpinner(); c.addView(typeSp)

        // pricing mode: per piece OR wholesale tiers by quantity
        c.addView(tv(Lang.t("price_mode"), 14f, true))
        val modeGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val rbPiece = RadioButton(this).apply { text = Lang.t("mode_piece"); id = View.generateViewId() }
        val rbTiers = RadioButton(this).apply { text = Lang.t("mode_wholesale"); id = View.generateViewId() }
        modeGroup.addView(rbPiece); modeGroup.addView(rbTiers)
        modeGroup.check(rbPiece.id)
        c.addView(modeGroup)

        val pieceBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val priceIn = input(Lang.t("field_price"), numeric = true)
        pieceBox.addView(priceIn)
        c.addView(pieceBox)

        val tiersBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        tiersBox.addView(tv(Lang.t("tiers_title"), 14f, true))
        val tierMins = mutableListOf<EditText>(); val tierPrices = mutableListOf<EditText>()
        val defaultMins = listOf("1", "100", "500")
        for (i in 0 until 3) {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val minIn = input(Lang.t("tier_min"), numeric = true).apply { setText(defaultMins[i]) }
            val prIn = input(Lang.t("tier_price"), numeric = true)
            r.addView(minIn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            r.addView(prIn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            tiersBox.addView(r)
            tierMins.add(minIn); tierPrices.add(prIn)
        }
        c.addView(tiersBox)
        modeGroup.setOnCheckedChangeListener { _, checkedId ->
            pieceBox.visibility = if (checkedId == rbPiece.id) View.VISIBLE else View.GONE
            tiersBox.visibility = if (checkedId == rbTiers.id) View.VISIBLE else View.GONE
        }

        val qtyIn = input(Lang.t("field_qty"), numeric = true); c.addView(qtyIn)
        val cityIn = input(Lang.t("field_city")); c.addView(cityIn)
        val descIn = input(Lang.t("field_desc")); c.addView(descIn)
        c.addView(photoRow())

        val pub = goldBtn(Lang.t("btn_publish"))
        pub.setOnClickListener {
            val title = titleIn.text.toString().trim()
            val isTiers = modeGroup.checkedRadioButtonId == rbTiers.id
            val tiers = mutableListOf<Tier>()
            if (isTiers) {
                for (i in 0 until 3) {
                    val mn = tierMins[i].text.toString().toIntOrNull()
                    val pr = tierPrices[i].text.toString().toDoubleOrNull()
                    if (mn != null && pr != null && pr > 0) tiers.add(Tier(mn, pr))
                }
            }
            val piecePrice = priceIn.text.toString().toDoubleOrNull() ?: 0.0
            if (title.isEmpty() || (isTiers && tiers.isEmpty()) || (!isTiers && piecePrice <= 0)) {
                toast(Lang.t("field_title") + " / " + Lang.t("field_price"))
                return@setOnClickListener
            }
            val o = JSONObject()
                .put("sellerEmail", Store.sessionEmail).put("sellerName", Store.sessionName ?: "")
                .put("title", title).put("type", spinnerType(typeSp))
                .put("qty", qtyIn.text.toString().toIntOrNull() ?: 0)
                .put("city", cityIn.text.toString().trim())
                .put("desc", descIn.text.toString().trim())
                .put("image", if (formImageRef.isNotEmpty()) formImageRef else "drawable:pallet2")
                .put("pricingMode", if (isTiers) "tiers" else "piece")
                .put("price", if (isTiers) tiers.minOf { it.price } else piecePrice)
            if (isTiers) o.put("tiers", tiersToJson(tiers))
            Store.add("listings", o)
            // Broadcast: a NEW listing notifies ALL clients
            Store.notify("ALL", Lang.t("n_new_listing") + " " + title)
            // Owner email: new listing posted.
            Mailer.notifyOwner(
                "PALLET PRO — New listing posted",
                "Title: $title\nSeller: ${Store.sessionName} (${Store.sessionEmail})\n" +
                    "City: ${o.optString("city")} · Stock: ${o.optInt("qty")} · From: ${money(bestPrice(o))}")
            pushSystemNotification("PALLET PRO", Lang.t("n_new_listing") + " " + title)
            toast(Lang.t("published"))
            showTab("market")
        }
        c.addView(pub)
        col.addView(c)
        return scrollOf(col)
    }

    // ---------------- buy requests board ----------------
    private fun requestsView(): View {
        val col = column()
        col.addView(tv(Lang.t("requests_title"), 20f, true, Color.parseColor("#E8B923")))
        if (Store.sessionEmail != null) {
            val b = goldBtn(Lang.t("add_request"))
            b.setOnClickListener { showRaw(addRequestView()) }
            col.addView(b)
        } else {
            col.addView(tv(Lang.t("need_signin"), 13f, false, Color.parseColor("#F5D67B")))
        }
        val reqs = Store.all("requests")
        if (reqs.isEmpty()) col.addView(tv(Lang.t("no_requests"), 14f, false, Color.WHITE))
        reqs.reversed().forEach { r ->
            val c = card()
            c.addView(tv(typeLabel(r.optString("type")), 16f, true))
            c.addView(tv(Lang.t("order_qty") + ": " + r.optInt("qty") + " · " + r.optString("city"), 13f))
            c.addView(tv(Lang.t("req_target") + " " + money(r.optDouble("targetPrice")), 14f, true, Color.parseColor("#8A6800")))
            c.addView(tv(Lang.t("buyer") + ": " + r.optString("ownerName"), 13f))
            c.isClickable = true
            c.setOnClickListener { showRaw(requestDetail(r.optString("id"))) }
            col.addView(c)
        }
        return scrollOf(col)
    }

    private fun addRequestView(): View {
        val col = column()
        val back = darkBtn("← " + Lang.t("tab_requests")); back.setOnClickListener { showTab("requests") }
        col.addView(back)
        val c = card()
        c.addView(tv(Lang.t("add_request"), 18f, true))
        c.addView(tv(Lang.t("listing_type"), 14f, true))
        val typeSp = typeSpinner(); c.addView(typeSp)
        val qtyIn = input(Lang.t("order_qty"), numeric = true); c.addView(qtyIn)
        val cityIn = input(Lang.t("field_city")); c.addView(cityIn)
        val targetIn = input(Lang.t("req_target"), numeric = true); c.addView(targetIn)
        c.addView(photoRow())
        val pub = goldBtn(Lang.t("publish_request"))
        pub.setOnClickListener {
            Store.add("requests", JSONObject()
                .put("ownerEmail", Store.sessionEmail).put("ownerName", Store.sessionName ?: "")
                .put("type", spinnerType(typeSp))
                .put("qty", qtyIn.text.toString().toIntOrNull() ?: 0)
                .put("city", cityIn.text.toString().trim())
                .put("targetPrice", targetIn.text.toString().toDoubleOrNull() ?: 0.0)
                .put("image", formImageRef))
            // Owner email: new buy request posted.
            Mailer.notifyOwner(
                "PALLET PRO — New buy request",
                "Type: ${spinnerType(typeSp)}\nBy: ${Store.sessionName} (${Store.sessionEmail})\n" +
                    "Qty: ${qtyIn.text} · City: ${cityIn.text} · Target: ${money(targetIn.text.toString().toDoubleOrNull() ?: 0.0)}")
            toast(Lang.t("request_published"))
            showTab("requests")
        }
        c.addView(pub)
        col.addView(c)
        return scrollOf(col)
    }

    private fun requestDetail(id: String): View {
        val r = Store.find("requests", id) ?: return requestsView()
        val col = column()
        val back = darkBtn("← " + Lang.t("tab_requests")); back.setOnClickListener { showTab("requests") }
        col.addView(back)
        val c = card()
        if (r.optString("image").isNotEmpty()) {
            val iv = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200))
            }
            loadInto(iv, r.optString("image"))
            c.addView(iv)
        }
        c.addView(tv(typeLabel(r.optString("type")), 18f, true))
        c.addView(tv(Lang.t("order_qty") + ": " + r.optInt("qty") + " · " + r.optString("city"), 14f))
        c.addView(tv(Lang.t("req_target") + " " + money(r.optDouble("targetPrice")), 15f, true, Color.parseColor("#8A6800")))
        val me = Store.sessionEmail
        val offers = Store.all("offers").filter { it.optString("requestId") == id }
        if (me != null && me == r.optString("ownerEmail")) {
            c.addView(tv(Lang.t("offers"), 17f, true))
            if (offers.isEmpty()) c.addView(tv(Lang.t("no_offers"), 13f))
            for (of in offers) {
                val deal = Store.all("orders").firstOrNull { it.optString("offerId") == of.optString("id") }
                val released = deal != null && deal.optString("status") == "RELEASED"
                val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6), 0, dp(6)) }
                if (released) {
                    box.addView(tv(Lang.t("seller") + ": " + of.optString("offererName") + " (" + of.optString("offererEmail") + ")", 14f, true))
                    box.addView(tv(of.optString("message"), 13f))
                } else {
                    box.addView(tv(Lang.t("offer_anon"), 14f, true))
                    box.addView(tv(Lang.t("contact_locked"), 12f))
                }
                box.addView(tv(money(of.optDouble("price")) + " " + Lang.t("per_pallet") + " × " + of.optInt("qty"), 14f))
                if (deal == null) {
                    val acc = goldBtn(Lang.t("accept_offer"))
                    acc.setOnClickListener {
                        val total = of.optDouble("price") * of.optInt("qty")
                        Store.add("orders", JSONObject()
                            .put("buyerEmail", me).put("buyerName", Store.sessionName ?: "")
                            .put("sellerEmail", of.optString("offererEmail")).put("sellerName", of.optString("offererName"))
                            .put("offerId", of.optString("id"))
                            .put("title", typeLabel(r.optString("type")) + " — " + r.optString("city"))
                            .put("qty", of.optInt("qty")).put("unitPrice", of.optDouble("price"))
                            .put("total", total).put("commission", total * ApiConfig.COMMISSION_RATE)
                            .put("status", "HELD"))
                        // Owner email (amounts allowed — owner only): deal/order held.
                        Mailer.notifyOwner(
                            "PALLET PRO — New deal from accepted offer (HELD)",
                            "Listing: ${typeLabel(r.optString("type"))} — ${r.optString("city")}\n" +
                                "Buyer: ${Store.sessionName} ($me)\nSeller: ${of.optString("offererName")} (${of.optString("offererEmail")})\n" +
                                "Qty: ${of.optInt("qty")} × ${money(of.optDouble("price"))} = ${money(total)}\n" +
                                "Commission (10%): ${money(total * ApiConfig.COMMISSION_RATE)}")
                        toast(Lang.t("deal_created"))
                        showTab("account")
                    }
                    box.addView(acc)
                } else if (deal.optString("status") == "HELD") {
                    box.addView(tv(Lang.t("status_held"), 13f, true, Color.parseColor("#C0392B")))
                }
                c.addView(box)
            }
        } else if (me != null) {
            c.addView(tv(Lang.t("make_offer"), 17f, true))
            val priceIn = input(Lang.t("offer_price"), numeric = true); c.addView(priceIn)
            val qtyIn = input(Lang.t("order_qty"), numeric = true).apply { setText(r.optInt("qty").toString()) }; c.addView(qtyIn)
            val msgIn = input(Lang.t("offer_msg")); c.addView(msgIn)
            val send = goldBtn(Lang.t("send_offer"))
            send.setOnClickListener {
                val p = priceIn.text.toString().toDoubleOrNull() ?: 0.0
                if (p <= 0) return@setOnClickListener
                Store.add("offers", JSONObject()
                    .put("requestId", id)
                    .put("offererEmail", me).put("offererName", Store.sessionName ?: "")
                    .put("price", p).put("qty", qtyIn.text.toString().toIntOrNull() ?: 0)
                    .put("message", msgIn.text.toString().trim()))
                Store.notify(r.optString("ownerEmail"), Lang.t("n_offer"))
                // Owner email: new offer on a buy request.
                Mailer.notifyOwner(
                    "PALLET PRO — New offer on a buy request",
                    "Request: ${typeLabel(r.optString("type"))} — ${r.optString("city")} (by ${r.optString("ownerName")})\n" +
                        "Offer by: ${Store.sessionName} ($me)\n" +
                        "Price: ${money(p)} × ${qtyIn.text}")
                toast(Lang.t("offer_sent"))
                showTab("requests")
            }
            c.addView(send)
        } else {
            c.addView(tv(Lang.t("need_signin"), 14f, true, Color.parseColor("#C0392B")))
        }
        col.addView(c)
        return scrollOf(col)
    }

    // ---------------- accounts: sign-up + email OTP + reset ----------------
    private fun pendingObj(): JSONObject? = try {
        Store.pendingJson?.let { JSONObject(it) }
    } catch (e: Exception) { null }

    /** Validates the entered code against the pending flow (expiry + 5 attempts). */
    private fun checkPendingCode(entered: String): Boolean {
        val p = pendingObj() ?: return false
        if (System.currentTimeMillis() > p.optLong("expiresAt")) {
            Store.pendingJson = null; return false
        }
        val attempts = p.optInt("attempts")
        if (attempts >= 5) {
            Store.pendingJson = null; return false
        }
        if (entered != p.optString("code")) {
            p.put("attempts", attempts + 1)
            Store.pendingJson = p.toString()
            return false
        }
        return true
    }

    private fun testModeNotice(c: LinearLayout, p: JSONObject) {
        if (!Mailer.isConfigured()) {
            // TEST MODE (no sending Gmail configured): the code is shown only
            // here, inside this same sign-up/reset flow — never elsewhere.
            c.addView(tv(
                Lang.t("test_mode_msg") + "\n" + p.optString("code"),
                17f, true, Color.parseColor("#C0392B")))
        }
    }

    private fun signupCard(): View {
        val c = card()
        c.addView(tv(Lang.t("signup_title"), 17f, true))
        val roleGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val rbT = RadioButton(this).apply { text = Lang.t("role_trader"); id = View.generateViewId() }
        val rbB = RadioButton(this).apply { text = Lang.t("role_buyer"); id = View.generateViewId() }
        roleGroup.addView(rbT); roleGroup.addView(rbB); roleGroup.check(rbB.id)
        c.addView(roleGroup)
        val nameIn = input(Lang.t("field_name")); c.addView(nameIn)
        val mailIn = input(Lang.t("field_gmail")); c.addView(mailIn)
        val phoneIn = input(Lang.t("field_phone")); c.addView(phoneIn)
        val pwIn = input(Lang.t("field_password")).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        c.addView(pwIn)
        val btn = goldBtn(Lang.t("btn_signup"))
        btn.setOnClickListener {
            val email = mailIn.text.toString().trim().lowercase()
            val name = nameIn.text.toString().trim()
            val pw = pwIn.text.toString()
            if (!email.contains("@") || !email.contains(".") || name.isEmpty() || pw.length < 6) {
                toast(Lang.t("invalid_gmail")); return@setOnClickListener
            }
            if (Store.findUser(email) != null) {
                toast(Lang.t("email_taken")); return@setOnClickListener
            }
            val code = (100000..999999).random().toString()
            Store.pendingJson = JSONObject()
                .put("kind", "signup").put("name", name).put("email", email)
                .put("phone", phoneIn.text.toString().trim())
                .put("role", if (roleGroup.checkedRadioButtonId == rbT.id) "trader" else "buyer")
                .put("pwHash", sha256Hex(pw)).put("code", code)
                .put("expiresAt", System.currentTimeMillis() + 10 * 60 * 1000L)
                .put("attempts", 0).toString()
            Mailer.sendCode(email, code)
            showRaw(verifyView())
        }
        c.addView(btn)
        return c
    }

    private fun verifyView(): View {
        val col = column()
        val back = darkBtn("← " + Lang.t("tab_account")); back.setOnClickListener { showTab("account") }
        col.addView(back)
        val c = card()
        val p = pendingObj()
        c.addView(tv(Lang.t("verify_title"), 18f, true))
        c.addView(tv(Lang.t("verify_msg"), 13f))
        if (p == null) { col.addView(c); return scrollOf(col) }
        testModeNotice(c, p)
        val codeIn = input(Lang.t("field_code"), numeric = true); c.addView(codeIn)
        val btn = goldBtn(Lang.t("btn_verify"))
        btn.setOnClickListener {
            if (!checkPendingCode(codeIn.text.toString().trim())) {
                toast(Lang.t("code_wrong")); return@setOnClickListener
            }
            Store.createAccount(
                p.optString("name"), p.optString("email"), p.optString("phone"),
                p.optString("role"), p.optString("pwHash"))
            Store.sessionEmail = p.optString("email")
            Store.sessionName = p.optString("name")
            Store.sessionRole = p.optString("role")
            Store.pendingJson = null
            toast(Lang.t("welcome"))
            showTab("account")
        }
        c.addView(btn)
        col.addView(c)
        return scrollOf(col)
    }

    private fun forgotView(): View {
        val col = column()
        val back = darkBtn("← " + Lang.t("tab_account")); back.setOnClickListener { showTab("account") }
        col.addView(back)
        val c = card()
        c.addView(tv(Lang.t("reset_title"), 18f, true))
        val mailIn = input(Lang.t("field_gmail")); c.addView(mailIn)
        val btn = goldBtn(Lang.t("btn_send_code"))
        btn.setOnClickListener {
            val email = mailIn.text.toString().trim().lowercase()
            if (Store.findUser(email) == null) {
                toast(Lang.t("account_not_found")); return@setOnClickListener
            }
            val code = (100000..999999).random().toString()
            Store.pendingJson = JSONObject()
                .put("kind", "reset").put("email", email).put("code", code)
                .put("expiresAt", System.currentTimeMillis() + 10 * 60 * 1000L)
                .put("attempts", 0).toString()
            Mailer.sendCode(email, code)
            showRaw(resetView())
        }
        c.addView(btn)
        col.addView(c)
        return scrollOf(col)
    }

    private fun resetView(): View {
        val col = column()
        val back = darkBtn("← " + Lang.t("tab_account")); back.setOnClickListener { showTab("account") }
        col.addView(back)
        val c = card()
        val p = pendingObj()
        c.addView(tv(Lang.t("reset_title"), 18f, true))
        c.addView(tv(Lang.t("verify_msg"), 13f))
        if (p == null) { col.addView(c); return scrollOf(col) }
        testModeNotice(c, p)
        val codeIn = input(Lang.t("field_code"), numeric = true); c.addView(codeIn)
        val newPwIn = input(Lang.t("field_new_pw")).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        c.addView(newPwIn)
        val btn = goldBtn(Lang.t("btn_reset"))
        btn.setOnClickListener {
            val np = newPwIn.text.toString()
            if (np.length < 6) return@setOnClickListener
            if (!checkPendingCode(codeIn.text.toString().trim())) {
                toast(Lang.t("code_wrong")); return@setOnClickListener
            }
            val email = p.optString("email")
            Store.setUserPassword(email, sha256Hex(np))
            val user = Store.findUser(email)
            Store.sessionEmail = email
            Store.sessionName = user?.optString("name") ?: ""
            Store.sessionRole = user?.optString("role") ?: "buyer"
            Store.pendingJson = null
            toast(Lang.t("pw_updated"))
            showTab("account")
        }
        c.addView(btn)
        col.addView(c)
        return scrollOf(col)
    }

    // ---------------- account: Gmail sign-in + orders ----------------
    private fun accountView(): View {
        val col = column()
        val me = Store.sessionEmail
        if (me == null) {
            // IN-APP Gmail sign-in: the role choice + Gmail sign-in form run
            // entirely INSIDE the app — no browser or external page is ever
            // opened. The session persists (Store) and the signed-in profile
            // (name, Gmail, role) is shown right here inside the app.
            // Production OAuth: plug the real Google web client ID into
            // ApiConfig.GOOGLE_WEB_CLIENT_ID to swap this email session for
            // a Google OAuth token flow without changing this screen.
            val c = card()
            val logoIv = ImageView(this).apply {
                setImageResource(R.drawable.logo_full)
                layoutParams = LinearLayout.LayoutParams(dp(90), dp(90)).apply { gravity = Gravity.CENTER_HORIZONTAL }
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            c.addView(logoIv)
            // Centered column under the logo: heading, then subtitle — both centered.
            c.addView(tv(Lang.t("signin_title"), 19f, true).apply { gravity = Gravity.CENTER })
            c.addView(tv(Lang.t("signin_sub"), 13f).apply { gravity = Gravity.CENTER })
            c.addView(tv(Lang.t("role"), 14f, true))
            val roleGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
            val rbTrader = RadioButton(this).apply { text = Lang.t("role_trader"); id = View.generateViewId() }
            val rbBuyer = RadioButton(this).apply { text = Lang.t("role_buyer"); id = View.generateViewId() }
            val rbAdmin = RadioButton(this).apply { text = Lang.t("role_admin"); id = View.generateViewId() }
            roleGroup.addView(rbTrader); roleGroup.addView(rbBuyer); roleGroup.addView(rbAdmin)
            roleGroup.check(rbBuyer.id)
            c.addView(roleGroup)
            val mailIn = input(Lang.t("field_gmail")); c.addView(mailIn)
            // Account password — for the Admin role this is the admin password.
            val pwIn = input(Lang.t("field_password")).apply {
                inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            c.addView(pwIn)
            val btn = goldBtn("G — " + Lang.t("btn_gmail"))
            btn.setOnClickListener {
                val email = mailIn.text.toString().trim().lowercase()
                val pw = pwIn.text.toString()
                if (!email.contains("@") || !email.contains(".")) {
                    toast(Lang.t("invalid_gmail")); return@setOnClickListener
                }
                val chosen = when (roleGroup.checkedRadioButtonId) {
                    rbTrader.id -> "trader"
                    rbAdmin.id -> "admin"
                    else -> "buyer"
                }
                if (chosen == "admin") {
                    if (!Store.checkAdminPassword(pw)) {
                        toast(Lang.t("invalid_admin_pw")); return@setOnClickListener
                    }
                    Store.sessionEmail = email
                    Store.sessionName = "Ahmed Hamdan"
                    Store.sessionRole = "admin"
                } else {
                    val user = Store.findUser(email)
                    if (user == null) {
                        toast(Lang.t("account_not_found")); return@setOnClickListener
                    }
                    val stored = user.optString("pwHash")
                    if (stored.isNotEmpty() && stored != sha256Hex(pw)) {
                        toast(Lang.t("invalid_password")); return@setOnClickListener
                    }
                    // Legacy account without a password yet: claim it with this one.
                    if (stored.isEmpty()) Store.setUserPassword(email, sha256Hex(pw))
                    Store.sessionEmail = email
                    Store.sessionName = user.optString("name")
                    Store.sessionRole = user.optString("role", chosen)
                }
                toast(Lang.t("welcome"))
                showTab("account")
            }
            c.addView(btn)
            val forgot = darkBtn(Lang.t("forgot_pw"))
            forgot.setOnClickListener { showRaw(forgotView()) }
            c.addView(forgot)
            col.addView(c)
            col.addView(signupCard())
            return scrollOf(col)
        }

        val profile = card()
        profile.addView(tv(Store.sessionName ?: "", 18f, true))
        profile.addView(tv(Lang.t("signed_as") + " " + me, 13f))
        profile.addView(tv(when (Store.sessionRole) {
            "trader" -> Lang.t("role_trader")
            "admin" -> Lang.t("role_admin")
            else -> Lang.t("role_buyer")
        }, 13f))
        val out = darkBtn(Lang.t("btn_signout"))
        out.setOnClickListener { Store.signOut(); showTab("account") }
        profile.addView(out)
        col.addView(profile)

        // Change password (buyer/trader accounts; admin has his own in the panel).
        if (Store.sessionRole != "admin") {
            val pwc = card()
            pwc.addView(tv(Lang.t("change_pw"), 15f, true))
            val oldIn = input(Lang.t("field_old_pw")).apply {
                inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            val newIn = input(Lang.t("field_new_pw")).apply {
                inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            pwc.addView(oldIn); pwc.addView(newIn)
            val b = goldBtn(Lang.t("change_pw"))
            b.setOnClickListener {
                val stored = Store.findUser(me)?.optString("pwHash") ?: ""
                if (stored.isNotEmpty() && stored != sha256Hex(oldIn.text.toString())) {
                    toast(Lang.t("invalid_password")); return@setOnClickListener
                }
                if (newIn.text.toString().length < 6) return@setOnClickListener
                Store.setUserPassword(me, sha256Hex(newIn.text.toString()))
                toast(Lang.t("pw_updated"))
                showTab("account")
            }
            pwc.addView(b)
            col.addView(pwc)
        }

        // OWNER ONLY: collected-commission totals are visible exclusively to
        // the owner account (Ahmed Hamdan) — hidden from traders and buyers.
        if (me == ApiConfig.OWNER_EMAIL || Store.sessionRole == "admin") {
            val releasedOrders = Store.all("orders").filter { it.optString("status") == "RELEASED" }
            val collected = releasedOrders.sumOf { it.optDouble("commission") }
            val ownerCard = card()
            ownerCard.addView(tv(Lang.t("owner_panel"), 17f, true, Color.parseColor("#8A6800")))
            ownerCard.addView(tv(Lang.t("owner_collected") + " " + money(collected), 15f, true))
            ownerCard.addView(tv(Lang.t("owner_deals") + " " + releasedOrders.size, 13f))
            col.addView(ownerCard)
        }

        // ADMIN (owner): payment methods, password change, all-orders dashboard.
        if (Store.sessionRole == "admin") {
            col.addView(adminPanel())
        }

        col.addView(tv(Lang.t("my_orders"), 17f, true, Color.parseColor("#E8B923")))
        val myOrders = Store.all("orders").filter { it.optString("buyerEmail") == me }
        if (myOrders.isEmpty()) col.addView(tv(Lang.t("no_orders"), 13f, false, Color.WHITE))
        myOrders.reversed().forEach { col.addView(orderCard(it, mine = true)) }

        col.addView(tv(Lang.t("incoming_orders"), 17f, true, Color.parseColor("#E8B923")))
        // HELD orders are completely invisible to the seller — only RELEASED ones appear.
        val incoming = Store.all("orders").filter {
            it.optString("sellerEmail") == me && it.optString("status") == "RELEASED"
        }
        if (incoming.isEmpty()) col.addView(tv(Lang.t("no_orders"), 13f, false, Color.WHITE))
        incoming.reversed().forEach { col.addView(orderCard(it, mine = false)) }
        return scrollOf(col)
    }

    private fun orderCard(o: JSONObject, mine: Boolean): View {
        val c = card()
        c.addView(tv(o.optString("title"), 15f, true))
        // Goods total only (qty × the seller's own unit price). Commission
        // amounts are private: the seller NEVER sees them on orders he
        // receives, and the buyer sees them only on his own payment step.
        c.addView(tv(
            o.optInt("qty").toString() + " × " + money(o.optDouble("unitPrice")) + " = " + money(o.optDouble("total")), 13f))
        val status = o.optString("status")
        if (status == "HELD" || status == "AWAITING") {
            c.addView(tv(
                if (status == "HELD") Lang.t("status_held") else Lang.t("status_awaiting"),
                13f, true, Color.parseColor("#C0392B")))
            c.addView(tv(Lang.t("contact_locked"), 12f))
            if (mine && status == "HELD") {
                // The ONLY place a commission amount is ever shown: the
                // buyer's own payment step for his own order — together with
                // the admin's active payment methods. The buyer transfers
                // externally and taps "I sent the transfer"; that alone does
                // NOT release anything — only the admin confirming receipt
                // releases the order to the seller (see adminPanel).
                c.addView(tv(
                    Lang.t("commission") + " " + money(o.optDouble("commission")) + "\n" + Lang.t("commission_rule"),
                    13f, true, Color.parseColor("#8A6800")))
                c.addView(tv(Lang.t("held_msg"), 12f))
                c.addView(tv(Lang.t("payment_methods"), 14f, true))
                val methods = Store.all("payment_methods").filter { it.optBoolean("active", true) }
                if (methods.isEmpty()) {
                    c.addView(tv(Lang.t("no_payment_methods"), 12f))
                }
                for (m in methods) {
                    c.addView(tv(
                        "• " + m.optString("name") + "\n" + m.optString("details") + "\n" + m.optString("instructions"),
                        12f))
                }
                val sent = goldBtn(Lang.t("btn_sent"))
                sent.setOnClickListener {
                    Store.update("orders", o.optString("id")) { it.put("status", "AWAITING") }
                    Store.notify("ADMIN", Lang.t("n_admin_payment") + " " + o.optString("title"))
                    // Owner email (amounts allowed — owner only): buyer says the
                    // transfer was sent; awaiting admin confirmation of receipt.
                    Mailer.notifyOwner(
                        "PALLET PRO — Transfer sent, awaiting your confirmation",
                        "Order: ${o.optString("title")}\n" +
                            "Buyer: ${o.optString("buyerName")} (${o.optString("buyerEmail")})\n" +
                            "Seller: ${o.optString("sellerName")} (${o.optString("sellerEmail")})\n" +
                            "Qty: ${o.optInt("qty")} × ${money(o.optDouble("unitPrice"))} = ${money(o.optDouble("total"))}\n" +
                            "Commission to confirm (10%): ${money(o.optDouble("commission"))}")
                    toast(Lang.t("sent_msg"))
                    showTab("account")
                }
                c.addView(sent)
            } else if (mine) {
                c.addView(tv(Lang.t("status_awaiting"), 12f))
            }
        } else {
            c.addView(tv(Lang.t("status_released"), 13f, true, Color.parseColor("#1E8449")))
            if (mine) {
                c.addView(tv(Lang.t("contact_seller") + " " + o.optString("sellerName") + " (" + o.optString("sellerEmail") + ")", 13f, true))
            } else {
                c.addView(tv(Lang.t("contact_buyer") + " " + o.optString("buyerName") + " (" + o.optString("buyerEmail") + ")", 13f, true))
            }
        }
        return c
    }

    // ---------------- admin (owner) panel ----------------
    private var adminFilter = "ALL"

    private fun adminPanel(): View {
        val col = column()
        col.addView(tv(Lang.t("admin_panel"), 19f, true, Color.parseColor("#E8B923")))
        // Read-only: the mailbox that receives owner notifications + sends codes.
        col.addView(tv(Lang.t("admin_mailbox") + " " + ApiConfig.OWNER_NOTIFICATION_EMAIL, 12f))

        // --- payment methods CRUD (stored encrypted; buyer sees active ones) ---
        val pm = card()
        pm.addView(tv(Lang.t("payment_methods"), 16f, true))
        for (m in Store.all("payment_methods")) {
            val active = m.optBoolean("active", true)
            pm.addView(tv(
                m.optString("name") + " — " + if (active) Lang.t("pm_active") else Lang.t("pm_inactive"),
                14f, true))
            pm.addView(tv(m.optString("details") + "\n" + m.optString("instructions"), 12f))
            val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val tog = darkBtn(if (active) Lang.t("pm_deactivate") else Lang.t("pm_activate"))
            tog.setOnClickListener {
                Store.update("payment_methods", m.optString("id")) { it.put("active", !active) }
                showTab("account")
            }
            val del = darkBtn(Lang.t("pm_delete"))
            del.setOnClickListener {
                Store.remove("payment_methods", m.optString("id"))
                showTab("account")
            }
            btns.addView(tog); btns.addView(del)
            pm.addView(btns)
        }
        val pmName = input(Lang.t("pm_name")); pm.addView(pmName)
        val pmDetails = input(Lang.t("pm_details")); pm.addView(pmDetails)
        val pmInstr = input(Lang.t("pm_instructions")); pm.addView(pmInstr)
        val pmAdd = goldBtn(Lang.t("pm_add"))
        pmAdd.setOnClickListener {
            if (pmName.text.toString().trim().isEmpty()) return@setOnClickListener
            Store.add("payment_methods", JSONObject()
                .put("name", pmName.text.toString().trim())
                .put("details", pmDetails.text.toString().trim())
                .put("instructions", pmInstr.text.toString().trim())
                .put("active", true))
            showTab("account")
        }
        pm.addView(pmAdd)
        col.addView(pm)

        // --- change admin password (stored only as SHA-256 hash) ---
        val pw = card()
        pw.addView(tv(Lang.t("change_pw"), 16f, true))
        val oldIn = input(Lang.t("field_old_pw")).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val newIn = input(Lang.t("field_new_pw")).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        pw.addView(oldIn); pw.addView(newIn)
        val pwBtn = goldBtn(Lang.t("change_pw"))
        pwBtn.setOnClickListener {
            if (!Store.checkAdminPassword(oldIn.text.toString())) {
                toast(Lang.t("invalid_admin_pw")); return@setOnClickListener
            }
            val np = newIn.text.toString()
            if (np.length < 6) return@setOnClickListener
            Store.adminPwHash = sha256Hex(np)
            toast(Lang.t("pw_changed"))
            showTab("account")
        }
        pw.addView(pwBtn)
        col.addView(pw)

        // --- all orders: filter + confirm-release (commission visible ONLY here) ---
        col.addView(tv(Lang.t("all_orders"), 17f, true, Color.parseColor("#E8B923")))
        val filters = listOf(
            "ALL" to "filter_all", "HELD" to "status_held",
            "AWAITING" to "status_awaiting", "RELEASED" to "status_released"
        )
        val frow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((code, key) in filters) {
            val b = darkBtn(Lang.t(key))
            if (adminFilter == code) b.setTextColor(Color.WHITE)
            b.setOnClickListener { adminFilter = code; showTab("account") }
            frow.addView(b)
        }
        col.addView(frow)
        val orders = Store.all("orders").filter {
            adminFilter == "ALL" || it.optString("status") == adminFilter
        }
        if (orders.isEmpty()) col.addView(tv(Lang.t("no_orders"), 13f, false, Color.WHITE))
        orders.reversed().forEach { col.addView(adminOrderCard(it)) }
        return col
    }

    private fun adminOrderCard(o: JSONObject): View {
        val c = card()
        c.addView(tv(o.optString("title"), 15f, true))
        c.addView(tv(Lang.t("buyer") + ": " + o.optString("buyerName") + " (" + o.optString("buyerEmail") + ")", 12f))
        c.addView(tv(Lang.t("seller") + ": " + o.optString("sellerName") + " (" + o.optString("sellerEmail") + ")", 12f))
        // Commission amount is visible ONLY in this admin dashboard.
        c.addView(tv(
            o.optInt("qty").toString() + " × " + money(o.optDouble("unitPrice")) + " = " + money(o.optDouble("total")) +
                "\n" + Lang.t("commission") + " " + money(o.optDouble("commission")), 13f))
        when (o.optString("status")) {
            "HELD" -> c.addView(tv(Lang.t("status_held"), 13f, true, Color.parseColor("#C0392B")))
            "AWAITING" -> {
                c.addView(tv(Lang.t("status_awaiting"), 13f, true, Color.parseColor("#B9770E")))
                val confirm = goldBtn(Lang.t("admin_confirm"))
                confirm.setOnClickListener {
                    // ONLY this admin action releases the order to the seller
                    // and unlocks contact for both sides.
                    Store.update("orders", o.optString("id")) { it.put("status", "RELEASED") }
                    Store.notify(o.optString("sellerEmail"),
                        Lang.t("n_order_released") + " " + o.optString("title"))
                    Store.notify(o.optString("buyerEmail"),
                        Lang.t("n_order_confirmed") + " " + o.optString("title"))
                    pushSystemNotification("PALLET PRO", Lang.t("admin_confirmed_msg"))
                    toast(Lang.t("admin_confirmed_msg"))
                    showTab("account")
                }
                c.addView(confirm)
            }
            else -> c.addView(tv(Lang.t("status_released"), 13f, true, Color.parseColor("#1E8449")))
        }
        return c
    }

    // ---------------- notifications ----------------
    private fun notificationsView(): View {
        val col = column()
        col.addView(tv(Lang.t("notifs_title"), 20f, true, Color.parseColor("#E8B923")))
        val list = Store.notificationsFor(Store.sessionEmail)
        if (list.isEmpty()) col.addView(tv(Lang.t("no_notifs"), 14f, false, Color.WHITE))
        list.forEach { n ->
            val c = card()
            c.addView(tv(n.optString("text"), 14f))
            c.addView(tv(java.text.SimpleDateFormat("dd/MM HH:mm").format(java.util.Date(n.optLong("ts"))), 11f))
            col.addView(c)
        }
        val v = scrollOf(col)
        v.post { Store.markAllRead(Store.sessionEmail); refreshBadge() }
        return v
    }
}
