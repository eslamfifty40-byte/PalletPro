package com.palletpro.app

import android.Manifest
import android.app.AlarmManager
import android.app.AlertDialog
import android.app.PendingIntent
import android.location.Geocoder
import android.location.LocationManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.TimePicker
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var content: FrameLayout
    private lateinit var backBar: LinearLayout
    private var backAction: (() -> Unit)? = null
    private lateinit var notifBadge: TextView
    private var currentTab = "home"
    private var langInitDone = false

    // --- shared photo-attachment helpers (v1.0.14: photo removal) ---

    /** Deletes a temp crop file (filesDir/crops/crop_*.jpg) so removing
     *  or replacing an UNSAVED photo attachment leaves no orphan file
     *  behind. Refs that are not crop temps (content URIs, seeded or
     *  already-saved images) are ignored. */
    private fun deleteCropTemp(ref: String) {
        if (!ref.startsWith("file:")) return
        try {
            val f = File(ref.removePrefix("file:"))
            if (f.parentFile == File(filesDir, "crops") && f.exists()) f.delete()
        } catch (e: Exception) { /* best effort */ }
    }

    /** The «✕ حذف الصورة» control placed under a photo preview once a
     *  photo is attached (v1.0.14, owner request): starts hidden, the
     *  picker's apply* shows it, tapping it clears the attachment. */
    private fun removePhotoBtn(onRemove: () -> Unit): Button {
        val b = darkBtn(Lang.t("remove_photo"))
        b.setTextColor(Color.parseColor("#E57373"))
        b.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(0, dp(4), 0, dp(4)) }
        b.visibility = View.GONE
        b.setOnClickListener { onRemove() }
        return b
    }

    // --- add-listing / add-request form photo state ---
    private var formImageRef: String = ""
    private var formPreview: ImageView? = null
    private var formPhotoStatus: TextView? = null
    private var formRemoveBtn: Button? = null
    private var cameraFile: File? = null

    // ---------- camera survival (v1.0.18, audit item G) ----------
    // While the camera app is open, Android may destroy and recreate
    // this activity (memory pressure, rotation); the in-memory File
    // fields below would come back null and the captured photo was
    // lost (the launcher callback fired with nothing to route). The
    // pending capture paths are therefore persisted in a small prefs
    // file at every launch, restored in onCreate, and cleared when
    // the corresponding callback consumes them.
    private val camPrefs by lazy {
        getSharedPreferences("palletpro_camera", MODE_PRIVATE)
    }

    private fun persistCamFile(key: String, f: File?) {
        camPrefs.edit().putString(key, f?.absolutePath).apply()
    }

    private fun restoreCamFile(key: String): File? =
        camPrefs.getString(key, null)?.let { File(it) }

    private fun restoreCameraState() {
        cameraFile = restoreCamFile("cam_form")
        proofCameraFile = restoreCamFile("cam_proof")
        editCameraFile = restoreCamFile("cam_edit")
        profileCameraFile = restoreCamFile("cam_profile")
        proofPickingOrderId = camPrefs.getString("cam_proof_oid", null)
    }

    private fun applyFormPhoto(ref: String) {
        // Replacing an unsaved pick deletes its temp crop (no orphans).
        if (formImageRef != ref) deleteCropTemp(formImageRef)
        formImageRef = ref
        formPreview?.let { it.visibility = View.VISIBLE; loadInto(it, ref) }
        formPhotoStatus?.text = Lang.t("photo_ok")
        formRemoveBtn?.visibility = View.VISIBLE
    }

    /** «✕ حذف الصورة» on the add-form picker: clears the attachment —
     *  temp crop deleted, preview hidden; the form publishes photo-less. */
    private fun clearFormPhoto() {
        deleteCropTemp(formImageRef)
        formImageRef = ""
        formPreview?.visibility = View.GONE
        formPhotoStatus?.text = ""
        formRemoveBtn?.visibility = View.GONE
    }

    private val cameraLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val f = cameraFile
        persistCamFile("cam_form", null)
        if (ok && f != null) {
            routePhotoToCrop("file:" + f.absolutePath, 900) { applyFormPhoto(it) }
        }
    }

    private val docLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) { /* read permission may still work for session */ }
            routePhotoToCrop(uri.toString(), 900) { applyFormPhoto(it) }
        }
    }

    // --- payment-proof photo state (buyer submits a transfer screenshot) ---
    // PER-ORDER state (v1.0.17, audit fix #5): the proof form lives
    // inside each order card, and several PAYMENT_REQUESTED cards can
    // be on screen at the same time. The old code kept ONE global
    // ref/preview/remove-button for all of them: the preview and the
    // remove button bound to the last-built card, and ANY order's
    // submit used the single shared ref — a screenshot could be
    // attached to, or submitted against, the WRONG order. Now every
    // order id owns its state, and the shared camera/file launchers
    // route their result by [proofPickingOrderId], set at the moment
    // that order's picker opens.
    private class ProofState {
        var ref: String = ""
        var preview: ImageView? = null
        var status: TextView? = null
        var removeBtn: Button? = null
    }

    private val proofStates = mutableMapOf<String, ProofState>()
    private var proofPickingOrderId: String? = null
    private var proofCameraFile: File? = null

    private fun proofState(orderId: String): ProofState =
        proofStates.getOrPut(orderId) { ProofState() }

    private fun applyProofPhoto(orderId: String, ref: String) {
        val st = proofState(orderId)
        if (st.ref != ref) deleteCropTemp(st.ref)
        st.ref = ref
        st.preview?.let { it.visibility = View.VISIBLE; loadInto(it, ref) }
        st.status?.text = Lang.t("photo_ok")
        st.removeBtn?.visibility = View.VISIBLE
    }

    /** «✕ حذف الصورة» on a payment-proof picker: clears THAT order's
     *  attached screenshot only (temp crop deleted, preview hidden). */
    private fun clearProofPhoto(orderId: String) {
        val st = proofState(orderId)
        deleteCropTemp(st.ref)
        st.ref = ""
        st.preview?.visibility = View.GONE
        st.status?.text = ""
        st.removeBtn?.visibility = View.GONE
    }

    // ---------- no-duplication rules for payment proofs (v1.0.22) ----------
    // The owner: «مش عاوز يكون في تكرار لرقم معاملة خالص» — one real
    // transfer may pay for ONE order only, ever. BOTH halves of a
    // proof are therefore unique across orders: the transaction
    // NUMBER and the SCREENSHOT. The fields are never cleared from
    // an order (the admin's reject / shortfall keep them — see
    // adminOrderCard), so scanning the stored orders covers every
    // proof EVER submitted, including ones later rejected, shorted,
    // cancelled or released. The order itself is always excluded
    // from its own check, so re-submitting the same proof for the
    // SAME order after a reject/shortfall still works.

    /** Canonical form of a transaction number for comparison:
     *  trimmed, ALL whitespace removed, case folded — "AB 123",
     *  "ab123" and " AB123 " are the same number. */
    private fun normalizeTxn(raw: String): String =
        raw.filter { !it.isWhitespace() }.uppercase(java.util.Locale.ROOT)

    /** The OTHER order already carrying this (normalized) transaction
     *  number, or null when the number is free (or empty). */
    private fun txnUsedByOtherOrder(normalized: String, excludeId: String): JSONObject? {
        if (normalized.isEmpty()) return null
        return Store.all("orders").firstOrNull {
            it.optString("id") != excludeId &&
                normalizeTxn(it.optString("proofTxn")) == normalized
        }
    }

    /** Content hashes of image refs, memoized for the process:
     *  stored crop files are write-once, so a ref's bytes never
     *  change under the same name. */
    private val imageHashCache = mutableMapOf<String, String?>()

    /** SHA-256 (hex) of the bytes behind an image ref — "file:"
     *  crops and content URIs. Null when no bytes can be read
     *  (missing file, drawable ref): no duplicate judgement is made
     *  on an unreadable image. */
    private fun imageRefHash(ref: String): String? {
        if (ref.isEmpty() || ref.startsWith("drawable:")) return null
        if (imageHashCache.containsKey(ref)) return imageHashCache[ref]
        val hash = try {
            val bytes = if (ref.startsWith("file:")) {
                File(ref.removePrefix("file:")).takeIf { f -> f.exists() }?.readBytes()
            } else {
                contentResolver.openInputStream(Uri.parse(ref))?.use { s -> s.readBytes() }
            }
            bytes?.let { b ->
                java.security.MessageDigest.getInstance("SHA-256").digest(b)
                    .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }
            }
        } catch (e: Exception) { null }
        imageHashCache[ref] = hash
        return hash
    }

    /** The OTHER order whose stored proof screenshot is byte-identical
     *  to [hash], or null. (Re-picking the same source photo for a
     *  different order yields the same stored crop bytes only when it
     *  is cropped identically — exactly the reuse this guards.) */
    private fun proofImageUsedByOtherOrder(hash: String?, excludeId: String): JSONObject? {
        if (hash == null) return null
        return Store.all("orders").firstOrNull {
            it.optString("id") != excludeId &&
                it.optString("proofImage").isNotEmpty() &&
                imageRefHash(it.optString("proofImage")) == hash
        }
    }

    private val proofCameraLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val f = proofCameraFile
        val oid = proofPickingOrderId
        persistCamFile("cam_proof", null)
        camPrefs.edit().remove("cam_proof_oid").apply()
        if (ok && f != null && oid != null) {
            routePhotoToCrop("file:" + f.absolutePath, 900) { applyProofPhoto(oid, it) }
        }
    }

    private val proofDocLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) { /* read permission may still work for session */ }
            val oid = proofPickingOrderId ?: return@registerForActivityResult
            routePhotoToCrop(uri.toString(), 900) { applyProofPhoto(oid, it) }
        }
    }

    /** Photo picker for ONE order's payment-proof form: preview hidden
     *  until a photo is chosen for THIS order, then the big stacked
     *  source buttons. The order's chosen ref survives view rebuilds
     *  (it lives in [proofStates], not in the views). */
    private fun proofPhotoRow(orderId: String): View {
        val st = proofState(orderId)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val preview = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220))
            setBackgroundColor(Color.parseColor("#E8DCC3"))
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = if (st.ref.isNotEmpty()) View.VISIBLE else View.GONE
        }
        makeSquare(preview)
        if (st.ref.isNotEmpty()) loadInto(preview, st.ref)
        st.preview = preview
        box.addView(preview)
        val rm = removePhotoBtn { clearProofPhoto(orderId) }
        rm.visibility = if (st.ref.isNotEmpty()) View.VISIBLE else View.GONE
        st.removeBtn = rm
        box.addView(rm)
        val status = tv(if (st.ref.isNotEmpty()) Lang.t("photo_ok") else "", 13f)
        st.status = status
        box.addView(status)
        box.addView(bigPhotoButtons(
            onCamera = {
                proofPickingOrderId = orderId
                val dir = File(cacheDir, "camera").apply { mkdirs() }
                proofCameraFile = File(dir, "proof_${System.currentTimeMillis()}.jpg")
                persistCamFile("cam_proof", proofCameraFile)
                camPrefs.edit().putString("cam_proof_oid", orderId).apply()
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", proofCameraFile!!)
                proofCameraLauncher.launch(uri)
            },
            onFiles = {
                proofPickingOrderId = orderId
                proofDocLauncher.launch(arrayOf("image/*"))
            }
        ))
        return box
    }

    // --- admin listing-edit photo state (change a listing's photo) ---
    private var editImageRef: String = ""
    private var editPreview: ImageView? = null
    private var editPhotoStatus: TextView? = null
    private var editRemoveBtn: Button? = null
    private var editCameraFile: File? = null
    /** The listing's CURRENT photo when the edit form opened, and the
     *  «photo cleared» flag: saving with it set stores an empty image
     *  (the plain empty [editImageRef] keeps meaning "keep current"). */
    private var editOrigRef: String = ""
    private var editPhotoCleared: Boolean = false

    private fun applyEditPhoto(ref: String) {
        if (editImageRef != ref) deleteCropTemp(editImageRef)
        editImageRef = ref
        editPhotoCleared = false
        editPreview?.let { it.visibility = View.VISIBLE; loadInto(it, ref) }
        editPhotoStatus?.text = Lang.t("photo_ok")
        editRemoveBtn?.visibility = View.VISIBLE
    }

    /** «✕ حذف الصورة» on the admin listing-edit picker: with a NEW pick
     *  attached it drops the pick (temp crop deleted) and falls back to
     *  the listing's current photo; with only the current photo shown it
     *  marks the photo cleared, applied on save (preview hides). */
    private fun clearEditPhoto() {
        if (editImageRef.isNotEmpty()) {
            deleteCropTemp(editImageRef)
            editImageRef = ""
            if (editOrigRef.isNotEmpty()) {
                editPreview?.let { it.visibility = View.VISIBLE; loadInto(it, editOrigRef) }
            } else {
                editPreview?.visibility = View.GONE
                editRemoveBtn?.visibility = View.GONE
            }
        } else if (editOrigRef.isNotEmpty() && !editPhotoCleared) {
            editPhotoCleared = true
            editPreview?.visibility = View.GONE
            editRemoveBtn?.visibility = View.GONE
        }
        editPhotoStatus?.text = ""
    }

    private val editCameraLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val f = editCameraFile
        persistCamFile("cam_edit", null)
        if (ok && f != null) {
            routePhotoToCrop("file:" + f.absolutePath, 900) { applyEditPhoto(it) }
        }
    }

    private val editDocLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) { /* read permission may still work for session */ }
            routePhotoToCrop(uri.toString(), 900) { applyEditPhoto(it) }
        }
    }

    /** Photo picker for the admin listing-edit form, prefilled with
     *  the listing's current photo (preview hidden when there is none);
     *  [editImageRef] stays empty until the admin actually picks one. */
    private fun editPhotoRow(currentRef: String): View {
        // Drop an unsaved pick left over from a previous edit session
        // AND delete its temp crop (v1.0.18, audit item H).
        if (editImageRef.isNotEmpty()) deleteCropTemp(editImageRef)
        editImageRef = ""
        editOrigRef = currentRef
        editPhotoCleared = false
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(tv(Lang.t("change_photo"), 14f, true))
        editPreview = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220))
            setBackgroundColor(Color.parseColor("#E8DCC3"))
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = if (currentRef.isNotEmpty()) View.VISIBLE else View.GONE
        }
        makeSquare(editPreview!!)
        if (currentRef.isNotEmpty()) loadInto(editPreview!!, currentRef)
        box.addView(editPreview)
        editRemoveBtn = removePhotoBtn { clearEditPhoto() }
        editRemoveBtn?.visibility = if (currentRef.isNotEmpty()) View.VISIBLE else View.GONE
        box.addView(editRemoveBtn)
        editPhotoStatus = tv("", 13f)
        box.addView(editPhotoStatus)
        box.addView(bigPhotoButtons(
            onCamera = {
                val dir = File(cacheDir, "camera").apply { mkdirs() }
                editCameraFile = File(dir, "edit_${System.currentTimeMillis()}.jpg")
                persistCamFile("cam_edit", editCameraFile)
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", editCameraFile!!)
                editCameraLauncher.launch(uri)
            },
            onFiles = { editDocLauncher.launch(arrayOf("image/*")) }
        ))
        return box
    }

    // --- profile photo state (user's own avatar, Account tab) ---
    private var profileImageRef: String = ""
    private var profilePreview: ImageView? = null
    private var profileLetter: TextView? = null
    private var profilePhotoStatus: TextView? = null
    private var profileRemoveBtn: Button? = null
    private var profileCameraFile: File? = null
    /** The SAVED avatar when the edit dialog opened: removing a new pick
     *  reverts to it; it is only cleaned up after a successful save, so
     *  cancelling the dialog can never break the current avatar. */
    private var profileOrigRef: String = ""

    /** ONE place that renders the edit-profile photo area from
     *  [profileImageRef] (v1.0.16): a photo ref shows the photo; an
     *  empty ref shows the initial-letter placeholder (the same
     *  fallback the account header uses). The «✕ حذف الصورة» button is
     *  ALWAYS rendered directly under the fixed photo frame (owner
     *  report, v1.0.18: he could not see it when it was hidden/shown
     *  by state) — ENABLED when a photo exists (saved or new pick),
     *  greyed + disabled when there is none, so its presence is
     *  undeniable on every device and dialog height. Called when the
     *  dialog opens, on every pick and on every remove, so the
     *  preview, the placeholder and the button can never disagree. */
    private fun refreshProfilePhotoUi() {
        val has = profileImageRef.isNotEmpty()
        if (has) {
            profilePreview?.let { it.visibility = View.VISIBLE; loadInto(it, profileImageRef) }
            profileLetter?.visibility = View.GONE
        } else {
            profilePreview?.visibility = View.GONE
            profileLetter?.visibility = View.VISIBLE
        }
        profileRemoveBtn?.let {
            it.visibility = View.VISIBLE
            it.isEnabled = has
            it.alpha = if (has) 1f else 0.45f
        }
    }

    private fun applyProfilePhoto(ref: String) {
        if (profileImageRef != profileOrigRef && profileImageRef != ref) {
            deleteCropTemp(profileImageRef)
        }
        profileImageRef = ref
        profilePhotoStatus?.text = Lang.t("photo_ok")
        refreshProfilePhotoUi()
    }

    /** «✕ حذف الصورة» in the edit-profile dialog: with a NEW pick
     *  attached it drops the pick (temp crop deleted) and reverts to
     *  the saved photo; pressed on the saved photo itself it clears
     *  it — the preview immediately falls back to the initial-letter
     *  placeholder, and on save the cleared ref ("") is what
     *  Store.saveProfile persists (the save handler also deletes the
     *  old crop file), so the account header and the trust profile
     *  show the letter avatar and the photo stays deleted across
     *  restart and re-login. */
    private fun clearProfilePhoto() {
        if (profileImageRef != profileOrigRef) {
            deleteCropTemp(profileImageRef)
            profileImageRef = profileOrigRef
        } else if (profileImageRef.isNotEmpty()) {
            profileImageRef = ""
        }
        profilePhotoStatus?.text = ""
        refreshProfilePhotoUi()
    }

    private val profileCameraLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val f = profileCameraFile
        persistCamFile("cam_profile", null)
        if (ok && f != null) {
            routePhotoToCrop("file:" + f.absolutePath, 512) { applyProfilePhoto(it) }
        }
    }

    private val profileDocLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) { /* read permission may still work for session */ }
            routePhotoToCrop(uri.toString(), 512) { applyProfilePhoto(it) }
        }
    }

    /** Decodes a photo (file: ref or content URI) for the crop step,
     *  applying EXIF rotation (camera shots) and capping the size at
     *  2048px so panning/zooming stays smooth. Null on any failure. */
    private fun decodeBitmapForCrop(ref: String): Bitmap? {
        return try {
            var raw: Bitmap? = when {
                ref.startsWith("file:") ->
                    BitmapFactory.decodeFile(ref.removePrefix("file:"))
                else -> contentResolver.openInputStream(Uri.parse(ref))?.use {
                    BitmapFactory.decodeStream(it)
                }
            } ?: return null
            if (ref.startsWith("file:")) {
                try {
                    val exif = android.media.ExifInterface(ref.removePrefix("file:"))
                    val deg = when (exif.getAttributeInt(
                        android.media.ExifInterface.TAG_ORIENTATION,
                        android.media.ExifInterface.ORIENTATION_NORMAL)) {
                        android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                        android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                        android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                        else -> 0f
                    }
                    if (deg != 0f) {
                        val m = Matrix().apply { postRotate(deg) }
                        raw = Bitmap.createBitmap(raw!!, 0, 0, raw!!.width, raw!!.height, m, true)
                    }
                } catch (e: Exception) { /* keep the unrotated bitmap */ }
            }
            val maxDim = maxOf(raw!!.width, raw!!.height)
            if (maxDim > 2048) {
                val k = 2048f / maxDim
                raw = Bitmap.createScaledBitmap(
                    raw!!, (raw!!.width * k).toInt(), (raw!!.height * k).toInt(), true)
            }
            raw
        } catch (e: Exception) { null }
    }

    /**
     * Square crop view for the shared ADJUST step (v1.0.11): the photo
     * is drawn inside a centered square window; one finger drags
     * (pan), two fingers pinch to zoom, and a slider zooms too. The
     * bitmap always COVERS the square (offsets are clamped), so
     * [result] renders exactly what the user framed — a square bitmap.
     */
    private inner class CropView(private val src: Bitmap) : View(this@MainActivity) {
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private var side = 0f; private var sqX = 0f; private var sqY = 0f
        private var baseScale = 1f   // scale where the bitmap just covers the square
        private var userScale = 1f   // 1..4 on top of baseScale
        private var dx = 0f; private var dy = 0f  // bitmap top-left, view coords
        private var laidOut = false
        private var lastX = 0f; private var lastY = 0f
        private var pinchDist = 0f

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            side = minOf(w, h).toFloat()
            sqX = (w - side) / 2f; sqY = (h - side) / 2f
            baseScale = maxOf(side / src.width, side / src.height)
            if (!laidOut) {
                laidOut = true
                val s = baseScale * userScale
                dx = sqX + (side - src.width * s) / 2f
                dy = sqY + (side - src.height * s) / 2f
            }
            clampOffset()
        }

        private fun scale() = baseScale * userScale

        private fun clampOffset() {
            if (side == 0f) return
            val s = scale()
            dx = dx.coerceIn(sqX + side - src.width * s, sqX)
            dy = dy.coerceIn(sqY + side - src.height * s, sqY)
        }

        /** Zooms around a focus point (square center for the slider,
         *  pinch midpoint for fingers), keeping that point fixed. */
        fun zoomTo(newUser: Float, focusX: Float, focusY: Float) {
            val oldS = scale()
            userScale = newUser.coerceIn(1f, 4f)
            val newS = scale()
            if (oldS > 0f) {
                dx = focusX - (focusX - dx) * (newS / oldS)
                dy = focusY - (focusY - dy) * (newS / oldS)
            }
            clampOffset(); invalidate()
        }

        fun zoomFraction(): Float = (userScale - 1f) / 3f

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { lastX = e.x; lastY = e.y }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (e.pointerCount == 2) pinchDist = pointerDist(e)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (e.pointerCount == 2) {
                        val d = pointerDist(e)
                        if (pinchDist > 0f && d > 0f) {
                            val mx = (e.getX(0) + e.getX(1)) / 2f
                            val my = (e.getY(0) + e.getY(1)) / 2f
                            zoomTo(userScale * d / pinchDist, mx, my)
                        }
                        pinchDist = d
                    } else if (e.pointerCount == 1 && pinchDist == 0f) {
                        dx += e.x - lastX; dy += e.y - lastY
                        lastX = e.x; lastY = e.y
                        clampOffset(); invalidate()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> pinchDist = 0f
                MotionEvent.ACTION_POINTER_UP -> {
                    pinchDist = 0f
                    if (e.pointerCount > 1) {
                        val i = if (e.actionIndex == 0) 1 else 0
                        lastX = e.getX(i); lastY = e.getY(i)
                    }
                }
            }
            return true
        }

        private fun pointerDist(e: MotionEvent): Float {
            val x = e.getX(0) - e.getX(1); val y = e.getY(0) - e.getY(1)
            return kotlin.math.sqrt(x * x + y * y)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(Color.parseColor("#14100B"))
            if (side == 0f) return
            canvas.save()
            canvas.clipRect(sqX, sqY, sqX + side, sqY + side)
            val m = Matrix().apply { setScale(scale(), scale()); postTranslate(dx, dy) }
            canvas.drawBitmap(src, m, paint)
            canvas.restore()
            val border = Paint().apply {
                style = Paint.Style.STROKE; strokeWidth = dp(2).toFloat()
                color = Color.parseColor("#C99700")
            }
            canvas.drawRect(sqX, sqY, sqX + side, sqY + side, border)
        }

        /** Renders the framed square at [size]×[size] — the saved crop. */
        fun result(size: Int): Bitmap {
            val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            c.drawColor(Color.parseColor("#E8DCC3"))
            val k = size / side
            c.translate((dx - sqX) * k, (dy - sqY) * k)
            c.scale(scale() * k, scale() * k)
            c.drawBitmap(src, 0f, 0f, paint)
            return out
        }
    }

    /**
     * UNIVERSAL PHOTO ADJUST (v1.0.11, owner request): EVERY photo
     * picked anywhere in the app — profile, listing, buy request,
     * payment proof, admin photo edit — is decoded and routed through
     * this ONE shared crop step; [apply] receives the final ref (the
     * chosen crop, stored under filesDir/crops) or, only if decoding
     * fails, the original ref as-is. The chosen bitmap is what's
     * stored and shown everywhere — never a re-framed original.
     */
    private fun routePhotoToCrop(ref: String, outSize: Int, apply: (String) -> Unit) {
        // Decoding a full-size photo (EXIF rotation + downscale) runs
        // OFF the main thread (v1.0.18, audit item I) — doing it inline
        // visibly froze the UI on large camera shots. The dialog (or
        // the fallback apply) is delivered back on the UI thread.
        Thread {
            val bmp = decodeBitmapForCrop(ref)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (bmp != null) showCropDialog(bmp, outSize, apply) else apply(ref)
            }
        }.start()
    }

    /**
     * The shared ADJUST step: the user frames the photo in a square
     * crop (drag + pinch/slider zoom), and the saved image is exactly
     * that square crop at [outSize]×[outSize]. [onCropped] receives
     * the crop's file ref.
     */
    private fun showCropDialog(src: Bitmap, outSize: Int, onCropped: (String) -> Unit) {
        val crop = CropView(src)
        val slider = SeekBar(this).apply {
            max = 100; progress = 0
            setPadding(dp(16), dp(6), dp(16), dp(6))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) crop.zoomTo(1f + 3f * p / 100f,
                        crop.width / 2f, crop.height / 2f)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        // Keep the slider in sync when the user pinches.
        crop.setOnTouchListener { v, e ->
            val handled = v.onTouchEvent(e)
            slider.progress = (crop.zoomFraction() * 100).toInt()
            handled
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(4))
            addView(tv(Lang.t("crop_hint"), 13f, false, Color.parseColor("#8A7B63")))
            addView(crop, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(300)))
            addView(slider)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(Lang.t("crop_title"))
            .setView(box)
            .setPositiveButton(Lang.t("btn_save"), null)
            .setNegativeButton(Lang.t("btn_cancel"), null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val btn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                btn.isEnabled = false
                // Rendering the crop is view work (UI thread); the JPEG
                // compression + file write move OFF the main thread
                // (v1.0.18, audit item I). The filename carries a unique
                // suffix (item O) — two crops in the same millisecond
                // used to overwrite each other.
                val rendered = try { crop.result(outSize) } catch (e: Exception) { null }
                if (rendered == null) {
                    toast(Lang.t("generic_error"))
                    dialog.dismiss()
                    return@setOnClickListener
                }
                Thread {
                    try {
                        val dir = File(filesDir, "crops").apply { mkdirs() }
                        val suffix = java.util.UUID.randomUUID().toString().take(8)
                        val outFile = File(dir, "crop_${System.currentTimeMillis()}_$suffix.jpg")
                        FileOutputStream(outFile).use { fos ->
                            rendered.compress(Bitmap.CompressFormat.JPEG, 90, fos)
                        }
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                onCropped("file:" + outFile.absolutePath)
                            }
                            dialog.dismiss()
                        }
                    } catch (e: Exception) {
                        runOnUiThread {
                            toast(Lang.t("generic_error"))
                            dialog.dismiss()
                        }
                    }
                }.start()
            }
        }
        dialog.show()
    }

    /**
     * Squares an ImageView's frame to its own laid-out width, so a
     * square-cropped photo fills the frame EXACTLY — CENTER_CROP of a
     * square bitmap inside a square frame shows the user's chosen
     * crop with no further reframing (v1.0.11, universal crop).
     */
    private fun makeSquare(iv: ImageView) {
        iv.addOnLayoutChangeListener { v, left, _, right, _, _, _, _, _ ->
            val w = right - left
            if (w > 0 && v.layoutParams.height != w) {
                val lp = v.layoutParams; lp.height = w; v.layoutParams = lp
            }
        }
    }

    /**
     * BIG stacked photo-source buttons (v1.0.11 — the same system in
     * every form): a tall full-width camera button (large 📷 label),
     * and UNDER it a tall full-width «اختيار صورة من الملفات» button.
     * Never side-by-side.
     */
    private fun bigPhotoButtons(onCamera: () -> Unit, onFiles: () -> Unit): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val cam = darkBtn(Lang.t("btn_camera")).apply {
            textSize = 17f; minHeight = dp(60)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(0, dp(4), 0, dp(6)) }
        }
        cam.setOnClickListener { onCamera() }
        box.addView(cam)
        val files = darkBtn(Lang.t("btn_files")).apply {
            textSize = 17f; minHeight = dp(60)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(0, dp(2), 0, dp(4)) }
        }
        files.setOnClickListener { onFiles() }
        box.addView(files)
        return box
    }

    /** Photo picker for the EDIT-PROFILE dialog, prefilled with the
     *  current avatar; unlike the add-form rows, [profileImageRef] starts
     *  as the CURRENT photo so saving without picking keeps it.
     *  v1.0.16 layout: a FIXED 168dp square frame centered at the top —
     *  the photo and the initial-letter placeholder swap inside this
     *  one frame — with «✕ حذف الصورة» directly under it whenever a
     *  photo exists, then the two source buttons stacked FULL-WIDTH
     *  and tall (bigPhotoButtons). ROOT CAUSE of the owner's "no
     *  delete button for my saved photo" report: the v1.0.11 preview
     *  was a MATCH_PARENT ImageView whose height was rewritten to its
     *  full laid-out width (~300dp) by makeSquare's layout-change
     *  listener INSIDE the AlertDialog's ScrollView, ballooning the
     *  dialog content well past the visible area; the remove button
     *  sat sandwiched between that giant preview and the two 60dp
     *  source buttons in content the dialog presented scrolled/clipped
     *  on the owner's device, so in practice it was never seen. The
     *  fixed compact frame keeps the whole dialog on one screen — no
     *  scrolling — and refreshProfilePhotoUi() drives the photo, the
     *  placeholder and the button from the one state field. */
    private fun profilePhotoRow(currentRef: String, displayName: String): View {
        profileImageRef = currentRef
        profileOrigRef = currentRef
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(tv(Lang.t("change_photo"), 14f, true))
        val frame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(168), dp(168)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, dp(6), 0, dp(8))
            }
        }
        profileLetter = tv(displayName.trim().firstOrNull()?.toString() ?: "👤",
            70f, true, Color.parseColor("#F5D67B")).apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#2A2118"))
                setStroke(dp(1), Color.parseColor("#C99700"))
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        frame.addView(profileLetter)
        profilePreview = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(Color.parseColor("#E8DCC3"))
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        frame.addView(profilePreview)
        box.addView(frame)
        profileRemoveBtn = removePhotoBtn { clearProfilePhoto() }
        box.addView(profileRemoveBtn)
        profilePhotoStatus = tv("", 13f)
        box.addView(profilePhotoStatus)
        box.addView(bigPhotoButtons(
            onCamera = {
                val dir = File(cacheDir, "camera").apply { mkdirs() }
                profileCameraFile = File(dir, "profile_${System.currentTimeMillis()}.jpg")
                persistCamFile("cam_profile", profileCameraFile)
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", profileCameraFile!!)
                profileCameraLauncher.launch(uri)
            },
            onFiles = { profileDocLauncher.launch(arrayOf("image/*")) }
        ))
        refreshProfilePhotoUi()
        return box
    }

    // First-launch permission chain — each step continues whatever the
    // result (denial is graceful, the app keeps working):
    // notifications -> camera -> location -> files/media.
    private val mediaPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        Store.permsAsked = true
        detectLocation()
    }
    private val locationPermLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        requestMediaPermission()
    }
    private val cameraPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        requestLocationPermission()
    }
    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        requestCameraPermission()
    }

    private fun hasPerm(perm: String): Boolean =
        checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    private fun requestCameraPermission() {
        if (hasPerm(Manifest.permission.CAMERA)) requestLocationPermission()
        else cameraPermLauncher.launch(Manifest.permission.CAMERA)
    }

    private fun requestLocationPermission() {
        if (hasPerm(Manifest.permission.ACCESS_FINE_LOCATION) ||
            hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION)) requestMediaPermission()
        else locationPermLauncher.launch(arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    private fun requestMediaPermission() {
        val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES
            else Manifest.permission.READ_EXTERNAL_STORAGE
        if (hasPerm(perm)) {
            Store.permsAsked = true
            detectLocation()
        } else mediaPermLauncher.launch(perm)
    }

    private fun startPermissionFlow() {
        if (Store.permsAsked) { detectLocation(); return }
        AlertDialog.Builder(this)
            .setTitle(Lang.t("perm_title"))
            .setMessage(Lang.t("perm_msg"))
            .setPositiveButton(Lang.t("perm_continue")) { _, _ ->
                if (Build.VERSION.SDK_INT >= 33 && !hasPerm(Manifest.permission.POST_NOTIFICATIONS)) {
                    notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else requestCameraPermission()
            }
            .setNegativeButton(Lang.t("update_later")) { _, _ -> Store.permsAsked = true }
            .show()
    }

    /** Best-effort location: last known fix -> nearest known city (table),
     *  with a Geocoder fallback for the exact locality label. Never blocks. */
    private fun detectLocation() {
        try {
            if (!hasPerm(Manifest.permission.ACCESS_FINE_LOCATION) &&
                !hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION)) return
            val lm = getSystemService(android.content.Context.LOCATION_SERVICE) as LocationManager
            val loc = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .mapNotNull { prov -> try { lm.getLastKnownLocation(prov) } catch (e: Exception) { null } }
                .maxByOrNull { it.time } ?: return
            Store.userLat = loc.latitude
            Store.userLon = loc.longitude
            val near = Geo.nearestCity(loc.latitude, loc.longitude)
            if (near != null && near.second < 80) Store.userCity = near.first
            Thread {
                try {
                    val g = Geocoder(this, java.util.Locale.getDefault())
                    @Suppress("DEPRECATION")
                    val res = g.getFromLocation(loc.latitude, loc.longitude, 1)
                    val city = res?.firstOrNull()?.locality
                    if (!city.isNullOrEmpty()) Store.userCity = city
                } catch (e: Exception) { /* table result already stored */ }
            }.start()
        } catch (e: Exception) { /* location is optional */ }
    }

    /** Country of a known city: the [CityData] dataset reverse
     *  lookup (v1.0.19 — covers every dataset city, not just the old
     *  hand-listed few); France remains the fallback for unknown
     *  cities, matching the app's France-first data convention. Used
     *  by the add-form location fill. */
    private fun tableCountryForCity(city: String): String =
        CityData.countryForCity(city) ?: "France"

    /** «📍 استخدام موقعي الحالي» button for the add-listing /
     *  add-request forms (owner request): one tap fills the country
     *  and the city from the device's detected location. The city is
     *  delivered through [onCity] so the form can refresh its
     *  country→city cascade field against the filled country. */
    private fun myLocationButton(choice: CountryChoice, countryBtn: Button, onCity: (String) -> Unit): Button {
        val b = darkBtn(Lang.t("use_my_location"))
        b.setOnClickListener { fillFromMyLocation(choice, countryBtn, onCity) }
        return b
    }

    /**
     * Fills the form's country + city from the detected location,
     * reusing the near-me plumbing (last-known fix + Geocoder + the
     * Geo table). The Geocoder runs with an ENGLISH locale so the
     * stored names stay canonical — the same names the Geo table and
     * the city filter use. When no location can be determined
     * (permission missing, no fix yet), a clear toast says so and
     * manual entry is left untouched.
     */
    private fun fillFromMyLocation(choice: CountryChoice, countryBtn: Button, onCity: (String) -> Unit) {
        if (!hasPerm(Manifest.permission.ACCESS_FINE_LOCATION) &&
            !hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            toast(Lang.t("location_unavailable"))
            return
        }
        val loc = try {
            val lm = getSystemService(android.content.Context.LOCATION_SERVICE) as LocationManager
            listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .mapNotNull { prov -> try { lm.getLastKnownLocation(prov) } catch (e: Exception) { null } }
                .maxByOrNull { it.time }
        } catch (e: Exception) { null }
        if (loc == null) {
            // No cached fix: kick the shared detection for next time
            // and report honestly now.
            detectLocation()
            toast(Lang.t("location_unavailable"))
            return
        }
        Store.userLat = loc.latitude
        Store.userLon = loc.longitude
        val near = Geo.nearestCity(loc.latitude, loc.longitude)
        Thread {
            var geoCity: String? = null
            var geoCountry: String? = null
            try {
                val g = Geocoder(this, java.util.Locale.ENGLISH)
                @Suppress("DEPRECATION")
                val a = g.getFromLocation(loc.latitude, loc.longitude, 1)?.firstOrNull()
                geoCity = a?.locality ?: a?.subAdminArea
                geoCountry = a?.countryName
            } catch (e: Exception) { /* Geo-table fallback below */ }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                var city = geoCity?.takeIf { it.isNotBlank() }
                var country = geoCountry?.takeIf { it.isNotBlank() }
                if (near != null && near.second < 80) {
                    if (city == null) city = near.first
                    if (country == null) country = tableCountryForCity(near.first)
                }
                if (city == null && Store.userCity.isNotEmpty()) city = Store.userCity
                if (city == null) {
                    toast(Lang.t("location_unavailable"))
                    return@runOnUiThread
                }
                // Country FIRST, then the city: the form's cascade
                // field rebuilds against the filled country before the
                // city lands in it (v1.0.19).
                if (country != null) {
                    choice.canonical = country
                    countryBtn.text = "🌍 " + countryDisplayName(country)
                }
                Store.userCity = city
                onCity(city)
                toast(Lang.t("my_city") + " " + city)
            }
        }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        Lang.code = Store.lang
        // Camera survival (v1.0.18, audit item G): if the activity was
        // recreated while a camera capture was in flight, restore the
        // pending capture paths before any launcher callback can fire.
        restoreCameraState()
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
        root.addView(buildBackBar())
        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(buildNav())
        setContentView(root)

        // Hardware/gesture back follows the same path as the on-screen
        // back arrow whenever an inner screen is showing.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (::backBar.isInitialized && backBar.visibility == View.VISIBLE && backAction != null) {
                    backAction?.invoke()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
        createNotifChannel()
        // The city filter is a PER-SESSION choice only (v1.0.18, owner
        // report): a city picked in a PREVIOUS session stayed persisted
        // and silently hid every listing outside it (his Paris listing
        // vanished behind a stale «Reims» filter). Every cold start
        // (savedInstanceState == null — not a rotation recreation)
        // therefore begins with NO city filter; the detected location
        // is used for sorting/distances only, never as a filter.
        if (savedInstanceState == null) Store.cityFilter = ""
        showTab("home")
        // Keystore failure honesty (v1.0.18, audit item M): if data
        // could not be encrypted, the user is TOLD — data keeps working
        // in memory for this session but will not survive a restart.
        if (Store.encryptionUnavailable) toast(Lang.t("storage_warning"))
        // A tap on a regular system notification opens the app into
        // the notifications tab (v1.0.18, audit item O).
        if (intent?.getStringExtra(Notify.EXTRA_OPEN_TAB) == "notifs") showTab("notifs")
        // A tap on a PAYMENT-flow system notification opens the app
        // directly on the order's transfer screen (v1.0.21): the
        // buyer's payment/proof form, or the admin's proof-review
        // card. This takes precedence over the tab extra.
        handleOpenOrderIntent(intent)
        // First-launch permission flow (with in-app explanation).
        startPermissionFlow()
        // Automatic updates (v1.0.9): if a background check already found
        // an update, its dialog is shown immediately; then a fresh check
        // runs at cold start. Further checks happen on resume (throttled)
        // and in the periodic background job — see UpdateChecker.
        maybeShowPendingUpdate()
        runAutoUpdateCheck()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Notification tap target (v1.0.18, audit item O): a regular
        // system notification brings the running app to the
        // notifications tab instead of just foregrounding it.
        if (intent.getStringExtra(Notify.EXTRA_OPEN_TAB) == "notifs") showTab("notifs")
        // Payment-flow deep link (v1.0.21): land on the order itself.
        handleOpenOrderIntent(intent)
        maybeShowPendingUpdate()
    }

    override fun onResume() {
        super.onResume()
        // The unread badge follows notifications that arrived while the
        // app sat on a tab (v1.0.18, audit item J) — refresh on resume
        // as well as on every tab build.
        refreshBadge()
        // An update found while the app was in the background (or closed)
        // is offered as soon as the app returns to the foreground...
        maybeShowPendingUpdate()
        // ...and a fresh check runs at most once every 30 minutes, so
        // updates are picked up WITHOUT restarting the app.
        if (System.currentTimeMillis() - Store.lastUpdateCheckTs >= 30 * 60 * 1000L) {
            runAutoUpdateCheck()
        }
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

    /**
     * Wraps a password [field] in a row with an eye toggle button at the
     * END side of the field (framework-only, no new dependencies): the
     * eye is added LAST in the horizontal row, so in the RTL Arabic
     * layout it lands on the LEFT of the field and in LTR languages on
     * the RIGHT — always the end side, uniformly on every screen, as the
     * owner specified (this deliberately reverses the v1.0.6 start-side
     * placement). The row also pins its OWN layout direction from the UI
     * language, so the placement cannot be flipped by any ancestor. Tapping
     * the eye switches the field between masked dots
     * (PasswordTransformationMethod) and plain text
     * (HideReturnsTransformationMethod), preserving the cursor position
     * and the field's own styling — the eye button lights up gold while
     * the password is visible. Used by EVERY password field in the app
     * (sign-in, sign-up, reset, change-password, admin, mail setup,
     * admin unlock).
     */
    private fun passwordRow(field: EditText): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // Pin the row's direction to the UI language itself so the
            // eye's END-side placement is identical on every screen,
            // independent of the surrounding hierarchy.
            layoutDirection = if (Lang.code == "ar")
                View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        field.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .apply { setMargins(0, dp(4), 0, dp(8)) }
        // Text side (owner request, v1.0.9): the hint («كلمة السر») AND
        // the typed password sit on the RIGHT in Arabic and on the LEFT
        // in the LTR languages — driven by the UI language (Lang.code),
        // never the device locale. ABSOLUTE gravity (RIGHT/LEFT, not
        // START/END) so the row's pinned layout direction cannot flip
        // it; the password dots grow from that side and the cursor and
        // selection follow it. Applies to every password field, since
        // they all funnel through this one helper.
        field.gravity = Gravity.CENTER_VERTICAL or
            if (Lang.code == "ar") Gravity.RIGHT else Gravity.LEFT
        var shown = false
        val eye = Button(this).apply {
            text = "👁"
            textSize = 18f
            minWidth = 0; minimumWidth = 0
            setPadding(dp(4), 0, dp(4), 0)
            contentDescription = Lang.t("pw_show")
            background = GradientDrawable().apply {
                setColor(Color.WHITE); cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#C99700"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(50), dp(46))
                .apply { setMargins(0, dp(4), 0, dp(8)); marginStart = dp(6) }
            setOnClickListener {
                shown = !shown
                val selStart = field.selectionStart
                val selEnd = field.selectionEnd
                field.transformationMethod = if (shown)
                    android.text.method.HideReturnsTransformationMethod.getInstance()
                else
                    android.text.method.PasswordTransformationMethod.getInstance()
                (background as? GradientDrawable)?.setColor(
                    Color.parseColor(if (shown) "#F5D67B" else "#FFFFFF"))
                contentDescription = Lang.t(if (shown) "pw_hide" else "pw_show")
                val len = field.text?.length ?: 0
                if (selStart >= 0) field.setSelection(
                    selStart.coerceIn(0, len), selEnd.coerceIn(0, len))
            }
        }
        // Field FIRST, eye LAST (end side) — in both directions.
        row.addView(field)
        row.addView(eye)
        return row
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

    /** Target decode size for [loadInto]: the view's laid-out size,
     *  else its declared layout size, else a sane 512px cap — decoding
     *  a 4000px camera photo into a 300px card was pure memory churn
     *  (v1.0.18, audit item I). */
    private fun loadTargetSize(iv: ImageView): Pair<Int, Int> {
        var w = iv.width
        var h = iv.height
        if (w <= 0) w = iv.layoutParams?.width?.takeIf { it > 0 } ?: 0
        if (h <= 0) h = iv.layoutParams?.height?.takeIf { it > 0 } ?: 0
        if (w <= 0) w = 512
        if (h <= 0) h = w
        return w to h
    }

    private fun sampleSizeFor(srcW: Int, srcH: Int, reqW: Int, reqH: Int): Int {
        var s = 1
        while (srcW / (s * 2) >= reqW && srcH / (s * 2) >= reqH) s *= 2
        return s
    }

    private fun decodeSampledFile(path: String, reqW: Int, reqH: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, reqW, reqH)
        }
        return BitmapFactory.decodeFile(path, opts)
    }

    private fun decodeSampledUri(uri: Uri, reqW: Int, reqH: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        } ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, reqW, reqH)
        }
        return contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        }
    }

    fun loadInto(iv: ImageView, ref: String) {
        var loaded = false
        try {
            when {
                ref.startsWith("drawable:") -> {
                    val name = ref.removePrefix("drawable:")
                    val id = resources.getIdentifier(name, "drawable", packageName)
                    if (id != 0) { iv.setImageResource(id); loaded = true }
                }
                ref.startsWith("file:") -> {
                    val p = ref.removePrefix("file:")
                    if (File(p).exists()) {
                        val (tw, th) = loadTargetSize(iv)
                        val bmp = decodeSampledFile(p, tw, th)
                        if (bmp != null) { iv.setImageBitmap(bmp); loaded = true }
                    }
                }
                ref.isNotEmpty() -> {
                    val uri = Uri.parse(ref)
                    val (tw, th) = loadTargetSize(iv)
                    val bmp = decodeSampledUri(uri, tw, th)
                    if (bmp != null) {
                        iv.setImageBitmap(bmp); loaded = true
                    } else {
                        // Sampled decode unavailable for this provider —
                        // fall back to the classic full load.
                        iv.setImageURI(uri); loaded = true
                    }
                }
            }
        } catch (e: Exception) { loaded = false }
        // A failed/empty load shows a real PLACEHOLDER image (v1.0.18,
        // audit item O) instead of an anonymous blank beige box.
        if (!loaded) {
            try { iv.setImageResource(R.drawable.ic_placeholder) } catch (e: Exception) { }
        }
        iv.scaleType = ImageView.ScaleType.CENTER_CROP
        iv.setBackgroundColor(Color.parseColor("#E8DCC3"))
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    /**
     * CONTRAST RULE (owner-reported bug class): the app theme is DARK, so
     * stock widgets (RadioButton, Spinner) inherit near-WHITE text — which
     * is invisible on the cream cards. Every widget placed on a cream card
     * must therefore set its text color EXPLICITLY to dark brown.
     */
    private fun darkRadio(text: String): RadioButton = RadioButton(this).apply {
        this.text = text; id = View.generateViewId()
        setTextColor(Color.parseColor("#1D1710")); textSize = 15f
        setPadding(dp(6), dp(4), dp(6), dp(4))
    }

    /** Spinner for cream cards: white field, gold border, DARK text everywhere. */
    private fun styledSpinner(items: List<String>): Spinner {
        val adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            private fun style(v: View): View {
                (v as? TextView)?.apply {
                    setTextColor(Color.parseColor("#1D1710")); textSize = 15f
                    setSingleLine(true)
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                }
                return v
            }
            override fun getView(pos: Int, convert: View?, parent: ViewGroup): View =
                style(super.getView(pos, convert, parent))
            override fun getDropDownView(pos: Int, convert: View?, parent: ViewGroup): View =
                style(super.getDropDownView(pos, convert, parent))
        }
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        return Spinner(this).apply {
            this.adapter = adapter
            background = GradientDrawable().apply {
                setColor(Color.WHITE); cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#C99700"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(0, dp(4), 0, dp(8)) }
        }
    }

    // ---------------- header & nav ----------------
    private fun statusBarHeightPx(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id != 0) resources.getDimensionPixelSize(id) else 0
    }

    private fun buildHeader(): View {
        // The header always clears the status bar: its top padding is the
        // status-bar height (or the live window inset, whichever is larger)
        // plus comfortable spacing, so the logo, the "PALLET PRO" title and
        // the language selector are never clipped or overlapped.
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), statusBarHeightPx() + dp(10), dp(12), dp(10))
            setBackgroundColor(Color.parseColor("#14100B"))
        }
        ViewCompat.setOnApplyWindowInsetsListener(bar) { v, insets ->
            val sysTop = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            v.setPadding(dp(12), maxOf(sysTop, statusBarHeightPx()) + dp(10), dp(12), dp(10))
            insets
        }
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.logo_full)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
        }
        bar.addView(logo)
        val title = tv("PALLET PRO", 19f, true, Color.parseColor("#E8B923")).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(8); marginEnd = dp(8) }
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
        }
        bar.addView(title)
        val names = Lang.names.map { it.second }
        val spinnerAdapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, names) {
            private fun style(v: View): View {
                (v as? TextView)?.apply {
                    setTextColor(Color.parseColor("#1D1710")); textSize = 14f
                    setSingleLine(true); gravity = Gravity.CENTER
                    setPadding(dp(4), dp(2), dp(4), dp(2))
                }
                return v
            }
            override fun getView(pos: Int, convert: View?, parent: ViewGroup): View =
                style(super.getView(pos, convert, parent))
            override fun getDropDownView(pos: Int, convert: View?, parent: ViewGroup): View =
                style(super.getDropDownView(pos, convert, parent))
        }
        spinnerAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        val spinner = Spinner(this).apply {
            adapter = spinnerAdapter
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FFF9EE")); cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#C99700"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(118), dp(42))
            setPadding(dp(6), 0, dp(2), 0)
            setSelection(Lang.names.indexOfFirst { it.first == Lang.code }.coerceAtLeast(0))
        }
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

    // Persistent back bar: sits BELOW the header (never underneath it) and
    // is visible only on inner screens. The arrow glyph flips with the
    // layout direction so it always points "back" (› in RTL Arabic, ‹ in LTR).
    private fun buildBackBar(): View {
        backBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#1E170E"))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            visibility = View.GONE
        }
        val arrow = if (Lang.code == "ar") "›" else "‹"
        val btn = Button(this).apply {
            text = arrow + "  " + Lang.t("back")
            textSize = 16f; setTextColor(Color.parseColor("#F5D67B"))
            setTypeface(typeface, Typeface.BOLD)
            minWidth = dp(104); minHeight = dp(48)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2A2118")); cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#C99700"))
            }
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { backAction?.invoke() }
        }
        backBar.addView(btn)
        return backBar
    }

    // Bottom-nav tab views (icon box + label), kept so the active tab can
    // be re-styled (gold) on every tab switch. The first element is the
    // FIXED-SIZE icon box (see buildNav), never the raw glyph view.
    private val navItems = mutableMapOf<String, Pair<View, TextView>>()

    // The fixed bottom-nav icon box: ONE size for all six items, so every
    // icon shares the same vertical center (level-row rule, buildNav).
    private val ICON_BOX_W get() = dp(54)
    private val ICON_BOX_H get() = dp(38)

    private fun buildNav(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#1E170E"))
            setPadding(dp(2), dp(6), dp(2), dp(8))
        }
        // LEVEL-ROW RULE (owner, v1.0.13: «مفيش واحدة طالعة وواحدة نازلة»):
        // EVERY item — emoji tabs AND the WhatsApp drawable — puts its icon
        // inside a FIXED-SIZE box (ICON_BOX_W x ICON_BOX_H, identical for
        // all six) with the content gravity-centered, and every label gets
        // the SAME size and the SAME top margin. Emoji glyphs render at
        // slightly different visual heights per glyph/font; the fixed box
        // absorbs that, so all icons share one vertical center and all
        // label baselines line up exactly.
        // The active tab gets a gold-outlined pill behind its icon box + a
        // bright-gold bold label; inactive labels stay bold and bright
        // (full contrast on the dark bar — never faded or clipped).
        // Order = bar start -> end: «المطور» FIRST (rightmost in Arabic,
        // mirroring with layout direction), then the five tabs.
        val tabs = listOf(
            Triple("developer", "tab_developer", ""),          // WhatsApp «المطور» — FIRST item (bar start), an ACTION, not a tab (see branch below)
            Triple("home", "tab_home", "\uD83C\uDFE0"),        // 🏠 home
            Triple("market", "tab_market", "\uD83D\uDED2"),    // 🛒 market/cart (🏪 removed: its glyph bakes in a «24» sign on OPPO/ColorOS)
            Triple("requests", "tab_requests", "\uD83D\uDCCB"), // 📋 buy requests
            Triple("notifs", "tab_notifs", "\uD83D\uDD14"),    // 🔔 notifications
            Triple("account", "tab_account", "\uD83D\uDC64")   // 👤 account
        )
        navItems.clear()
        for ((key, labelKey, icon) in tabs) {
            val wrap = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                isClickable = true
                setOnClickListener { if (key == "developer") openWhatsApp() else showTab(key) }
            }
            val labelTv = tv(Lang.t(labelKey), 12f, true, Color.parseColor("#E9D9AE")).apply {
                gravity = Gravity.CENTER
                // Never clipped: allow a second line for long labels
                // (e.g. «طلبات الشراء») instead of cutting the text off.
                maxLines = 2
                setSingleLine(false)
                setLineSpacing(0f, 0.95f)
                setPadding(dp(1), 0, dp(1), 0)
                // ONE shared label top margin for all six items.
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(2) }
            }
            // The fixed-size icon box: identical dimensions for every item,
            // content centered both axes. The active-tab pill is painted on
            // THIS box (updateNavStyles), so the highlight is level too.
            val iconBox = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(ICON_BOX_W, ICON_BOX_H)
            }
            if (key == "developer") {
                // «التواصل بالمطور»: an ACTION item, not a tab — the real
                // WhatsApp app icon (ic_whatsapp PNG in drawable-nodpi:
                // processed from the OWNER'S OWN icon image — cropped to
                // the green square with transparent rounded corners; the
                // v1.0.13 vector redraw never matched it) opens the
                // developer's WhatsApp chat directly. Rendered at dp(29) — the same slot
                // size as the 29sp emoji glyphs — centered in the same fixed
                // box as every other icon. It is deliberately NOT registered
                // in navItems, so updateNavStyles() can never paint it as
                // the selected tab.
                val waIcon = ImageView(this@MainActivity).apply {
                    setImageResource(R.drawable.ic_whatsapp)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    layoutParams = FrameLayout.LayoutParams(dp(29), dp(29))
                        .apply { gravity = Gravity.CENTER }
                }
                iconBox.addView(waIcon)
                wrap.addView(iconBox)
                wrap.addView(labelTv)
                bar.addView(wrap)
                continue
            }
            val iconTv = tv(icon, 29f).apply {
                gravity = Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            iconBox.addView(iconTv)
            if (key == "notifs") {
                // Unread badge overlays the bell icon box's top corner —
                // anchored to the same fixed box as every other icon.
                notifBadge = tv("", 11f, true, Color.WHITE).apply {
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#C0392B")); cornerRadius = dp(9).toFloat()
                    }
                    setPadding(dp(6), 0, dp(6), 0)
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                        .apply { gravity = Gravity.TOP or Gravity.END }
                    visibility = View.GONE
                }
                iconBox.addView(notifBadge)
            }
            wrap.addView(iconBox)
            wrap.addView(labelTv)
            navItems[key] = iconBox to labelTv
            bar.addView(wrap)
        }
        updateNavStyles()
        return bar
    }

    private fun updateNavStyles() {
        for ((key, views) in navItems) {
            val (iconBox, labelTv) = views
            val active = key == currentTab
            iconBox.background = if (active) GradientDrawable().apply {
                setColor(Color.parseColor("#3A2C10")); cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.parseColor("#C99700"))
            } else null
            // Labels are ALWAYS bold; only the color changes with state —
            // bright gold when active, warm bright cream when not.
            labelTv.setTypeface(labelTv.typeface, Typeface.BOLD)
            labelTv.setTextColor(Color.parseColor(if (active) "#FFC93C" else "#E9D9AE"))
        }
    }

    /** «التواصل بالمطور»: opens the developer's WhatsApp chat via his
     *  wa.me link. WhatsApp handles the link when it is installed; when it
     *  is absent the system falls back to the browser. Wrapped so it can
     *  never crash the app: direct intent first, chooser as fallback. */
    private fun openWhatsApp() {
        val link = "https://wa.me/201027503464"
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
        } catch (e: Exception) {
            try {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW, Uri.parse(link)), null))
            } catch (e2: Exception) {
                // No handler at all: SAY so (v1.0.18, audit item O) —
                // a silently dead «المطور» button reads as a broken app.
                toast(Lang.t("whatsapp_unavailable"))
            }
        }
    }

    private fun refreshBadge() {
        if (!::notifBadge.isInitialized) return
        val n = Store.unreadCount(Store.sessionEmail)
        // Capped label (v1.0.18, audit item J): 3+ digits overflow the
        // small badge circle.
        notifBadge.text = if (n > 99) "99+" else if (n > 0) n.toString() else ""
        notifBadge.visibility = if (n > 0) View.VISIBLE else View.GONE
    }

    /**
     * SESSION/ADMIN RECONCILIATION (v1.0.15): keeps the persisted
     * session role in lockstep with the LIVE admins list, in both
     * directions, so a co-admin's presentation can never drift:
     *  - PROMOTE: the signed-in email IS on the admins list but the
     *    persisted role is stale — he was added as co-admin WHILE
     *    signed in as trader/buyer, or the session was restored from
     *    an older build whose sign-in path missed the promotion.
     *    Without this, the admin panel (gated live) renders while the
     *    Account header badge still shows his old role and role gates
     *    disagree. The session becomes "admin".
     *  - DEMOTE: the role says "admin" but the email is no longer
     *    listed (a removed co-admin) -> fall back to the account's
     *    own role, so no admin labeling survives anywhere.
     * Every interactive sign-in path already promotes listed emails
     * (v1.0.14 audit); this covers the restored/stale-session case.
     * Runs at the top of showTab — i.e. before EVERY tab render — and
     * from accountView (also reached via showRaw fallbacks).
     */
    private fun reconcileAdminSessionRole() {
        val me = Store.sessionEmail ?: return
        if (Store.isAdminEmail(me)) {
            if (Store.sessionRole != "admin") Store.sessionRole = "admin"
        } else if (Store.sessionRole == "admin") {
            // Demotion (v1.0.17, audit fix #15): fall back to the
            // account's OWN stored role. Role-less records (created by
            // saveProfile for account-less sessions) have none — the
            // session role then stays null, and accountView presents
            // the one-time role choice instead of the old dead end: a
            // header that merely SAID «choose role» with no way to
            // choose until sign-out/in.
            Store.sessionRole = Store.findUser(me)?.optString("role")
                ?.takeIf { it == "trader" || it == "buyer" }
        }
    }

    private fun showTab(key: String) {
        reconcileAdminSessionRole()
        currentTab = key
        updateNavStyles()
        backAction = null
        if (::backBar.isInitialized) backBar.visibility = View.GONE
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

    /** Inner screen whose back arrow returns to [returnTab] (the tab it was opened from). */
    private fun showRaw(view: View, returnTab: String = currentTab) {
        backAction = { showTab(returnTab) }
        displayRaw(view)
    }

    /** Inner screen with a custom back target (e.g. reset -> forgot-password). */
    private fun showRaw(view: View, customBack: () -> Unit) {
        backAction = customBack
        displayRaw(view)
    }

    private fun displayRaw(view: View) {
        // Session/admin reconciliation also covers showRaw screens
        // (v1.0.18, audit item O): they bypass showTab, so a stale
        // session role could otherwise survive onto inner screens.
        reconcileAdminSessionRole()
        if (::backBar.isInitialized) backBar.visibility = View.VISIBLE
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
        // Founder card: ONLY the founder photo, then his name and bio —
        // no app logo and no company line above the photo.
        val hero = card()
        val founderIv = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(420))
        }
        loadInto(founderIv, "drawable:founder")
        // Show the WHOLE portrait (1122x1402): size the view to the photo's
        // real aspect ratio once its width is known, and fit-center it so
        // nothing (head, shoulders, arms) is cropped away.
        founderIv.scaleType = ImageView.ScaleType.FIT_CENTER
        founderIv.adjustViewBounds = true
        founderIv.post {
            val w = founderIv.width
            if (w > 0) {
                val lp = founderIv.layoutParams
                lp.height = (w * 1402f / 1122f).toInt()
                founderIv.layoutParams = lp
            }
        }
        hero.addView(founderIv)
        hero.addView(tv(Lang.t("founder_name"), 26f, true).apply {
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        hero.addView(tv(Lang.t("founder_title"), 14f))
        hero.addView(tv(Lang.t("founder_bio"), 14f))
        hero.addView(tv(Lang.t("slogan"), 15f, true, Color.parseColor("#8A6800")))
        col.addView(hero)

        // HOME IS ONLY THE FOUNDER CARD (v1.0.16, owner decision):
        // the market-prices table moved to the TOP of the Market tab
        // (marketPricesCard below) and the «أحدث العروض»
        // latest-listings section was removed from Home entirely.
        return scrollOf(col)
    }

    /** The «أسعار سوق البليتات في فرنسا» reference table — rendered
     *  at the TOP of the MARKET tab since v1.0.16 (it lived on Home
     *  before). DATA-DRIVEN (v1.0.8): the rows live in the store and
     *  are edited from the admin panel («أسعار السوق») by any admin;
     *  this card reads the same single source (Store.marketPrices),
     *  so panel edits are reflected here exactly as they were on
     *  Home. Seeded rows carry a Lang labelKey (localized in all 10
     *  languages); admin-added/edited rows carry a free-text label
     *  shown exactly as typed. */
    private fun marketPricesCard(): View {
        val prices = card()
        prices.addView(tv(Lang.t("prices_title"), 17f, true))
        for (row in Store.marketPrices()) {
            val label = row.optString("labelKey").takeIf { it.isNotEmpty() }
                ?.let { Lang.t(it) } ?: row.optString("label")
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            r.addView(tv(label, 14f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            r.addView(tv("€" + fmtPrice(row.optDouble("min")) + " – €" + fmtPrice(row.optDouble("max")),
                14f, true, Color.parseColor("#8A6800")))
            prices.addView(r)
        }
        return prices
    }

    /** Price-range number format: 15.0 → "15", 6.5 → "6.50". */
    private fun fmtPrice(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString()
        else String.format(java.util.Locale.US, "%.2f", v)

    // ---------------- market ----------------
    private fun typeLabel(key: String): String = Lang.t(key)

    /** UI locale for localized COUNTRY names (the platform's CLDR data
     *  covers all 10 UI languages). */
    private fun uiLocale(): java.util.Locale = when (Lang.code) {
        "fr" -> java.util.Locale("fr")
        "it" -> java.util.Locale("it")
        "es" -> java.util.Locale("es")
        "pt" -> java.util.Locale("pt")
        "de" -> java.util.Locale("de")
        "nl" -> java.util.Locale("nl")
        "pl" -> java.util.Locale("pl")
        "ro" -> java.util.Locale("ro")
        "ar" -> java.util.Locale("ar")
        else -> java.util.Locale.ENGLISH
    }

    /** ALL world countries as (canonical English name, localized
     *  display name) pairs sorted by the localized name. The CANONICAL
     *  name is what gets STORED on listings/requests (the convention
     *  since v1.0.5, so filtering works the same in every UI language);
     *  display names come from Locale/CLDR — no bundled table. */
    private fun allCountries(): List<Pair<String, String>> {
        val ui = uiLocale()
        val seen = mutableSetOf<String>()
        val out = mutableListOf<Pair<String, String>>()
        for (code in java.util.Locale.getISOCountries()) {
            val loc = java.util.Locale("", code)
            val canonical = loc.getDisplayCountry(java.util.Locale.ENGLISH)
            if (canonical.isEmpty() || !seen.add(canonical)) continue
            val localized = loc.getDisplayCountry(ui).ifEmpty { canonical }
            out.add(canonical to localized)
        }
        return out.sortedBy { it.second.lowercase() }
    }

    /** Localized display name for a stored canonical country name;
     *  legacy free-text values (typed in old versions) show as stored. */
    private fun countryDisplayName(canonical: String): String {
        if (canonical.isEmpty()) return canonical
        return allCountries().firstOrNull {
            it.first.equals(canonical, ignoreCase = true)
        }?.second ?: canonical
    }

    /**
     * The FULL country picker: a searchable, scrollable dialog listing
     * every country by its localized name. With [includeAll] the first
     * row is «🌍 كل الدول», which reports "" (no country filter).
     * [onPick] receives the CANONICAL English name; [onCancel] fires
     * when the dialog is dismissed without a pick.
     */
    private fun openCountryPicker(
        includeAll: Boolean,
        onPick: (String) -> Unit,
        onCancel: () -> Unit = {}
    ) {
        val countries = allCountries()
        var picked = false
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val search = input(Lang.t("country_search"))
        box.addView(search)
        val listView = android.widget.ListView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(380))
        }
        box.addView(listView)
        var filtered: List<Pair<String, String>> = countries
        fun labels(): List<String> =
            (if (includeAll) listOf(Lang.t("scope_all_countries")) else emptyList()) +
                filtered.map { it.second }
        val adapter = object : ArrayAdapter<String>(
            this, android.R.layout.simple_list_item_1, mutableListOf<String>()) {
            override fun getView(pos: Int, convert: View?, parent: ViewGroup): View {
                val v = super.getView(pos, convert, parent) as TextView
                v.setTextColor(Color.parseColor("#1D1710"))
                v.textSize = 15f
                v.setPadding(dp(10), dp(10), dp(10), dp(10))
                return v
            }
        }
        adapter.addAll(labels())
        listView.adapter = adapter
        val dialog = AlertDialog.Builder(this)
            .setTitle(Lang.t("field_country"))
            .setView(box)
            .setNegativeButton(Lang.t("btn_cancel"), null)
            .create()
        listView.setOnItemClickListener { _, _, pos, _ ->
            picked = true
            val canonical = if (includeAll) {
                if (pos == 0) "" else filtered[pos - 1].first
            } else filtered[pos].first
            dialog.dismiss()
            onPick(canonical)
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString()?.trim()?.lowercase() ?: ""
                filtered = if (q.isEmpty()) countries else countries.filter {
                    it.second.lowercase().contains(q) || it.first.lowercase().contains(q)
                }
                adapter.clear(); adapter.addAll(labels()); adapter.notifyDataSetChanged()
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, n: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, n: Int) {}
        })
        dialog.setOnDismissListener { if (!picked) onCancel() }
        dialog.show()
    }

    /** Country field state for the add forms (canonical English name,
     *  France pre-selected — the stored convention). */
    private class CountryChoice(var canonical: String = "France")

    /** Country field for the add-listing / add-request forms: a button
     *  showing the chosen country (localized) that opens the FULL
     *  country list — the same picker as the scope selector.
     *  [onChanged] fires when a DIFFERENT country is picked, so the
     *  form can clear and rebuild its city field (v1.0.19 cascade:
     *  changing the country replaces the city list). */
    private fun countryField(choice: CountryChoice, onChanged: () -> Unit = {}): View {
        val btn = darkBtn("🌍 " + countryDisplayName(choice.canonical))
        btn.setOnClickListener {
            openCountryPicker(includeAll = false, onPick = { picked ->
                val changed = !picked.equals(choice.canonical, ignoreCase = true)
                choice.canonical = picked
                btn.text = "🌍 " + countryDisplayName(picked)
                if (changed) onChanged()
            })
        }
        return btn
    }

    /** City field state for the forms: the CANONICAL city name as
     *  stored on the listing/request ("" = not chosen yet). */
    private class CityChoice(var name: String = "")

    /** Display label for a dataset city in the current UI language:
     *  the Arabic name in Arabic UI when one exists, else canonical. */
    private fun cityLabel(city: CityData.City): String =
        if (Lang.code == "ar" && city.ar.isNotEmpty()) city.ar else city.name

    /** What a form's city button shows: the chosen city's label, or
     *  the «اختر المدينة» hint while nothing is chosen. A chosen value
     *  outside the dataset (filled from the device location) shows
     *  as-is. */
    private fun cityChoiceLabel(country: String, choice: CityChoice): String {
        if (choice.name.isBlank()) return "🏙 " + Lang.t("choose_city")
        val c = CityData.find(country, choice.name)
        return "🏙 " + (c?.let { cityLabel(it) } ?: choice.name)
    }

    /**
     * The CITY picker (v1.0.19): a searchable dialog fed ONLY by the
     * selected country's [CityData] list — France shows French cities,
     * Germany German ones, Egypt Egyptian ones (incl. the Greater
     * Cairo districts). With [includeAll] the first row is «كل المدن»,
     * reporting "" (no city filter). [extraCities] are raw stored
     * names appended after the dataset (the FILTER passes cities
     * actually present in this country's data but missing from the
     * dataset, so legacy free-text listings stay filterable — never
     * another country's cities). [onPick] receives the CANONICAL name
     * for dataset rows, or the raw stored name for extra rows.
     */
    private fun openCityPicker(
        country: String,
        includeAll: Boolean,
        extraCities: List<String> = emptyList(),
        onPick: (String) -> Unit
    ) {
        val dataset = CityData.citiesFor(country) ?: emptyList()
        val datasetNames = dataset.map { it.name.lowercase() }.toSet()
        val extras = extraCities
            .filter { it.isNotBlank() && it.lowercase() !in datasetNames }
            .distinctBy { it.lowercase() }.sorted()
        // Rows: (value reported on pick, label shown)
        val allRows: List<Pair<String, String>> =
            dataset.map { it.name to cityLabel(it) } +
                extras.map { it to it }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val search = input(Lang.t("city_search"))
        box.addView(search)
        val listView = android.widget.ListView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(380))
        }
        box.addView(listView)
        var filtered: List<Pair<String, String>> = allRows
        fun labels(): List<String> =
            (if (includeAll) listOf(Lang.t("all_cities")) else emptyList()) +
                filtered.map { it.second }
        val adapter = object : ArrayAdapter<String>(
            this, android.R.layout.simple_list_item_1, mutableListOf<String>()) {
            override fun getView(pos: Int, convert: View?, parent: ViewGroup): View {
                val v = super.getView(pos, convert, parent) as TextView
                v.setTextColor(Color.parseColor("#1D1710"))
                v.textSize = 15f
                v.setPadding(dp(10), dp(10), dp(10), dp(10))
                return v
            }
        }
        adapter.addAll(labels())
        listView.adapter = adapter
        val dialog = AlertDialog.Builder(this)
            .setTitle(Lang.t("field_city"))
            .setView(box)
            .setNegativeButton(Lang.t("btn_cancel"), null)
            .create()
        listView.setOnItemClickListener { _, _, pos, _ ->
            val value = if (includeAll) {
                if (pos == 0) "" else filtered[pos - 1].first
            } else filtered[pos].first
            dialog.dismiss()
            onPick(value)
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString()?.trim()?.lowercase() ?: ""
                filtered = if (q.isEmpty()) allRows else allRows.filter { row ->
                    row.first.lowercase().contains(q) || row.second.lowercase().contains(q) ||
                        (CityData.find(country, row.first)?.ar?.lowercase()?.contains(q) == true)
                }
                adapter.clear(); adapter.addAll(labels()); adapter.notifyDataSetChanged()
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, n: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, n: Int) {}
        })
        dialog.show()
    }

    /**
     * Builds the city field for [country] into [slot] (v1.0.19
     * cascade): a picker BUTTON when the country has a dataset; a
     * free-text input when it has none (the pre-v1.0.19 behavior —
     * never another country's list). The caller rebuilds the slot
     * whenever the country changes, after clearing the choice.
     */
    private fun buildCityField(slot: LinearLayout, country: String, choice: CityChoice) {
        slot.removeAllViews()
        if (CityData.citiesFor(country) == null) {
            val inp = input(Lang.t("field_city"))
            inp.setText(choice.name)
            inp.addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    choice.name = s?.toString() ?: ""
                }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, n: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, n: Int) {}
            })
            slot.addView(inp)
        } else {
            val btn = darkBtn(cityChoiceLabel(country, choice))
            btn.setOnClickListener {
                openCityPicker(country, includeAll = false) { picked ->
                    choice.name = picked
                    btn.text = cityChoiceLabel(country, choice)
                }
            }
            slot.addView(btn)
        }
    }

    /** True when a stored item country belongs to [filterCountry]:
     *  France matches the app's France convention (empty = France,
     *  any France spelling); other countries compare through the
     *  alias-resolving canonical form. */
    private fun itemInCountry(itemCountry: String, filterCountry: String): Boolean {
        if (Geo.isFrance(filterCountry)) return Geo.isFrance(itemCountry)
        if (itemCountry.isBlank()) return false
        return CityData.canonicalCountry(itemCountry)
            .equals(CityData.canonicalCountry(filterCountry), ignoreCase = true)
    }

    /** True when an item's stored city matches the active city
     *  filter: exact (case-insensitive), or the same dataset city via
     *  its canonical/Arabic name pair — a listing stored as «مدينة
     *  نصر» still matches the «Nasr City» filter and vice versa. */
    private fun cityMatchesFilter(itemCity: String, filter: String, country: String): Boolean {
        if (itemCity.equals(filter, ignoreCase = true)) return true
        val fc = CityData.find(country, filter) ?: return false
        if (itemCity.equals(fc.name, ignoreCase = true)) return true
        if (fc.ar.isNotEmpty() && itemCity.equals(fc.ar, ignoreCase = true)) return true
        val ic = CityData.find(country, itemCity) ?: return false
        return ic.name.equals(fc.name, ignoreCase = true)
    }

    /** The country the city filter currently applies to: France in
     *  the France scope, the picked country under «الكل», or null
     *  when no single country is in force (near-me / كل الدول) — in
     *  which case there is no city filter at all. */
    private fun filterCountryForScope(): String? = when {
        Store.locationScope == "france" -> "France"
        Store.locationScope == "all" && Store.scopeCountry.isNotEmpty() ->
            if (Geo.isFrance(Store.scopeCountry)) "France"
            else CityData.canonicalCountry(Store.scopeCountry)
        else -> null
    }

    /**
     * Location controls at the top of Market and Buy-requests:
     *  - SCOPE selector with EXACTLY three options (owner's final
     *    word): 📍 Near me (the DEFAULT) / France / «الكل» — persisted
     *    (Store.locationScope). «الكل» is the gateway to the FULL
     *    COUNTRY PICKER: its first row is «🌍 كل الدول» (no filter);
     *    picking a country filters both tabs to it and the chip under
     *    the selector shows that country's name (tapping the chip
     *    reopens the list). There is NO standalone «دول أخرى» option.
     *  - Under any single-country scope (France, or a picked country),
     *    the CITY filter appears under it: «كل المدن» or one city from
     *    THAT country's dataset only (v1.0.19 cascade). The third
     *    scope entry always reads «الكل» itself (v1.0.19).
     * NEAR-ME IS THE DEFAULT VIEW: whenever the user's location is known,
     * the lists open sorted nearest-first in every scope.
     */
    private fun locationSelectorView(tab: String): View {
        val box = card()
        box.addView(tv(Lang.t("location_scope"), 14f, true))
        val scopeKeys = listOf("near", "france", "all")
        // The third entry ALWAYS reads «الكل» (v1.0.19, owner report:
        // substituting the picked country's name into this slot made
        // «الكل» itself seem to disappear from the flow). The chosen
        // country is shown by the chip under the selector instead.
        val scopeLabels = listOf(Lang.t("scope_near"), Lang.t("scope_france"), Lang.t("scope_all"))
        val scopeSp = styledSpinner(scopeLabels)
        scopeSp.setSelection(scopeKeys.indexOf(Store.locationScope).coerceAtLeast(0))
        scopeSp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val chosen = scopeKeys[pos]
                if (chosen == "all") {
                    // Entering «الكل» opens the country list; the scope
                    // changes only on a pick (or «🌍 كل الدول»). Already
                    // in "all", re-picking happens via the chip below —
                    // a Spinner does not re-fire for the same position.
                    if (Store.locationScope != "all") openScopeCountryPicker(tab)
                } else if (chosen != Store.locationScope) {
                    Store.locationScope = chosen
                    // A city filter belongs to ONE country: switching
                    // scope drops it, so a German city can never hide
                    // the France board (and vice versa).
                    Store.cityFilter = ""
                    showTab(tab)
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        box.addView(scopeSp)
        if (Store.locationScope == "all") {
            // The scope CHIP: «🌍 كل الدول» or the chosen country —
            // tapping it reopens the country list to change country or
            // return to «كل الدول».
            val chip = darkBtn(
                (if (Store.scopeCountry.isEmpty()) Lang.t("scope_all_countries")
                 else "🌍 " + countryDisplayName(Store.scopeCountry)) +
                    " — " + Lang.t("change_country"))
            chip.setOnClickListener { openScopeCountryPicker(tab) }
            box.addView(chip)
        }
        if (Store.userCity.isNotEmpty()) {
            box.addView(tv(Lang.t("my_city") + " " + Store.userCity, 12f, false, Color.parseColor("#1E8449")))
        }
        // CITY FILTER (v1.0.19 cascade): shown whenever ONE country is
        // in force — France scope, or a specific country under «الكل».
        // The picker is fed by THAT country's dataset only (the old
        // spinner mixed the whole Geo table — Brussels and Berlin
        // under «فرنسا» — which is exactly what the owner reported),
        // with «كل المدن» on top. Cities present in this country's
        // data but missing from the dataset ride along as extra rows
        // so legacy listings stay filterable.
        val filterCountry = filterCountryForScope()
        if (filterCountry != null) {
            box.addView(tv(Lang.t("city_filter"), 14f, true))
            val current = Store.cityFilter
            val btnLabel = if (current.isEmpty()) Lang.t("all_cities") else {
                val c = CityData.find(filterCountry, current)
                if (c != null) cityLabel(c) else current
            }
            val cityBtn = darkBtn("🏙 " + btnLabel)
            cityBtn.setOnClickListener {
                val extras = (Store.all("listings") + Store.all("requests"))
                    .filter { itemInCountry(it.optString("country"), filterCountry) }
                    .map { it.optString("city") }
                openCityPicker(filterCountry, includeAll = true, extraCities = extras) { picked ->
                    if (!picked.equals(Store.cityFilter, ignoreCase = true)) {
                        Store.cityFilter = picked
                        showTab(tab)
                    }
                }
            }
            box.addView(cityBtn)
        }
        return box
    }

    /** Country list behind the «الكل» scope: first row «🌍 كل الدول»
     *  (no filter); a specific country filters BOTH tabs to it.
     *  Cancelling leaves the previous scope untouched — the tab simply
     *  re-renders, which also resets the spinner's visual selection. */
    private fun openScopeCountryPicker(tab: String) {
        openCountryPicker(includeAll = true,
            onPick = { canonical ->
                Store.locationScope = "all"
                Store.scopeCountry = canonical
                // Changing the country REPLACES the city filter
                // (v1.0.19 cascade): the old country's city must
                // never filter the new country's board.
                Store.cityFilter = ""
                showTab(tab)
            },
            onCancel = { showTab(tab) })
    }

    /**
     * Applies the LOCATION SCOPE filter, then orders the list:
     *  - "france": only France items (missing country = France);
     *  - "all": everything when «🌍 كل الدول» is chosen, otherwise only
     *    the picked country's items;
     *  - "near": everything, regardless of country.
     * The CITY filter applies inside whichever single country is in
     * force (France scope, or the picked country under «الكل»).
     * Whenever the user's location is known the result is sorted
     * NEAREST-FIRST by the item's CITY coordinates — in near-me that
     * is the whole point (owner: «العروض اللي قريبة مني»): offers
     * whose city has no known coordinates go LAST, never hidden;
     * without a location, newest first.
     */
    private fun orderForDisplay(items: List<JSONObject>): List<JSONObject> {
        var filtered = when (Store.locationScope) {
            "france" -> items.filter { Geo.isFrance(it.optString("country")) }
            "all" -> when {
                Store.scopeCountry.isEmpty() -> items
                else -> items.filter {
                    itemInCountry(it.optString("country"), Store.scopeCountry)
                }
            }
            else -> items
        }
        val filterCountry = filterCountryForScope()
        if (filterCountry != null && Store.cityFilter.isNotEmpty()) {
            filtered = filtered.filter {
                cityMatchesFilter(it.optString("city"), Store.cityFilter, filterCountry)
            }
        }
        return if (Store.userLat != 0.0 || Store.userLon != 0.0) {
            filtered.sortedBy {
                Geo.distanceToCity(Store.userLat, Store.userLon,
                    it.optString("city")) ?: Double.MAX_VALUE
            }
        } else filtered.reversed()
    }

    /**
     * Zero results BECAUSE of the active filters (v1.0.18, owner
     * report): an honest «لا توجد عروض مطابقة للفلاتر» plus a one-tap
     * «عرض كل العروض» that clears the city filter AND the scope/country
     * filter (back to the default near-me view, which filters nothing)
     * — a filter must never silently swallow the whole board.
     */
    private fun noFilterResultsView(tab: String): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(tv(Lang.t("no_results_filtered"), 14f, false, Color.WHITE))
        val b = goldBtn(Lang.t("show_all_listings"))
        b.setOnClickListener {
            Store.cityFilter = ""
            Store.scopeCountry = ""
            Store.locationScope = "near"
            showTab(tab)
        }
        box.addView(b)
        return box
    }

    /** «يبعد عنك ≈ X كم» line for a card — the distance to the item's
     *  CITY, the same value the near-me ordering sorts by (v1.0.19);
     *  null (hidden) when the user's location or the city's
     *  coordinates are unknown. */
    private fun distanceLine(city: String, country: String): String? {
        val d = Geo.distanceToCity(Store.userLat, Store.userLon, city) ?: return null
        return "\uD83D\uDCCD " + String.format(Lang.t("km_away"), d.toInt()) + " · " + Lang.t("near_you")
    }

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
        info.addView(tv(typeLabel(l.optString("type")) + " · " + l.optString("city") +
            if (Geo.isFrance(l.optString("country"))) "" else " · " + l.optString("country"), 13f))
        distanceLine(l.optString("city"), l.optString("country"))?.let {
            info.addView(tv(it, 12f, true, Color.parseColor("#1E8449")))
        }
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
        // LIVE role check (v1.0.18, audit item A): read the role from
        // the account record NOW — the persisted session role can be
        // stale (role set after this session started, record edited).
        val meNow = Store.sessionEmail
        val liveRole = meNow?.let { Store.findUser(it)?.optString("role") }
        if (meNow != null && liveRole == "trader") {
            val b = goldBtn(Lang.t("add_listing"))
            b.setOnClickListener { showRaw(addListingView()) }
            col.addView(b)
        } else if (meNow == null) {
            col.addView(tv(Lang.t("need_signin"), 13f, false, Color.parseColor("#F5D67B")))
        }
        // Market-prices reference table at the TOP of the Market tab,
        // above the listings (v1.0.16 — moved here from Home; same
        // Store.marketPrices source the admin panel edits).
        col.addView(marketPricesCard())
        col.addView(locationSelectorView("market"))
        // Listings render DIRECTLY under the scope/country card.
        val allListings = Store.all("listings")
        val listings = orderForDisplay(allListings)
        if (listings.isEmpty()) {
            if (allListings.isEmpty()) {
                col.addView(tv(Lang.t("no_listings"), 14f, false, Color.WHITE))
            } else {
                // Listings EXIST but the active filters hide them all:
                // say so, and offer the one-tap way out (v1.0.18).
                col.addView(noFilterResultsView("market"))
            }
        }
        listings.forEach { col.addView(listingCard(it)) }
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
        makeSquare(iv) // square frame: the seller's chosen crop shows exactly
        c.addView(iv)
        c.addView(tv(l.optString("title"), 19f, true))
        c.addView(tv(typeLabel(l.optString("type")) + " · " + l.optString("city"), 14f))
        // Seller name OPENS his PUBLIC TRUST PROFILE (v1.0.10):
        // avatar, role and completed deal counts — no phone, no
        // email, no contact button (anti-scam reputation check).
        val sellerLine = tv(Lang.t("seller") + ": " + l.optString("sellerName"),
            14f, true, Color.parseColor("#8A6800"))
        sellerLine.isClickable = true
        sellerLine.setOnClickListener {
            showRaw(publicProfileView(
                l.optString("sellerEmail"), l.optString("sellerName"), "trader"))
        }
        c.addView(sellerLine)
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
            // CASH-ON-DELIVERY WARNING (v1.0.10) at the order
            // placement area: never pay the GOODS price to the seller
            // by bank transfer — cash on delivery is safer. (The app
            // commission flow to the admin is separate and unchanged.)
            c.addView(scamWarningView())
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
            // ---- buyer details (the admin reviews them BEFORE anything
            // reaches the seller; nobody can contact the trader before
            // ordering): name, contact phone, address, delivery method. ----
            val myRecord = Store.findUser(me)
            val nameIn = input(Lang.t("field_name")).apply { setText(Store.sessionName ?: "") }
            c.addView(nameIn)
            val phoneIn = input(Lang.t("field_phone")).apply {
                setText(myRecord?.optString("phone") ?: "")
                inputType = android.text.InputType.TYPE_CLASS_PHONE
            }
            c.addView(phoneIn)
            val addressIn = input(Lang.t("field_address")); c.addView(addressIn)
            c.addView(tv(Lang.t("delivery_method"), 14f, true))
            val deliveryGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
            val rbPickup = darkRadio(Lang.t("delivery_pickup"))
            val rbShip = darkRadio(Lang.t("delivery_ship"))
            deliveryGroup.addView(rbPickup); deliveryGroup.addView(rbShip)
            deliveryGroup.check(rbPickup.id)
            c.addView(deliveryGroup)
            c.addView(tv(Lang.t("held_msg"), 13f))
            val confirm = goldBtn(Lang.t("confirm_order"))
            confirm.setOnClickListener {
                // Double-tap guard (v1.0.17, audit fix #9): the button
                // disables on the first tap; every validation return
                // below re-enables it. A second tap can no longer slip
                // a duplicate order in before the screen rebuilds.
                if (!confirm.isEnabled) return@setOnClickListener
                confirm.isEnabled = false
                val q = qtyInput.text.toString().toIntOrNull() ?: 0
                if (q <= 0) { confirm.isEnabled = true; return@setOnClickListener }
                val buyerName = nameIn.text.toString().trim()
                val buyerPhone = phoneIn.text.toString().trim()
                val buyerAddress = addressIn.text.toString().trim()
                val ship = deliveryGroup.checkedRadioButtonId == rbShip.id
                if (buyerName.isEmpty() || buyerPhone.isEmpty() || (ship && buyerAddress.isEmpty())) {
                    toast(Lang.t("field_name") + " / " + Lang.t("field_phone") +
                        (if (ship) " / " + Lang.t("field_address") else ""))
                    confirm.isEnabled = true
                    return@setOnClickListener
                }
                // STOCK GUARD (v1.0.17, audit fix #8): re-read the
                // listing NOW — its stock may have changed since this
                // screen opened — and refuse more than is available.
                // (There was no guard at all: any quantity could be
                // ordered, and the same stock sold repeatedly.)
                val fresh = Store.find("listings", l.optString("id"))
                if (fresh == null) { confirm.isEnabled = true; return@setOnClickListener }
                val available = fresh.optInt("qty")
                if (q > available) {
                    toast(String.format(Lang.t("qty_exceeds_stock"), available))
                    confirm.isEnabled = true
                    return@setOnClickListener
                }
                // DUPLICATE GUARD (v1.0.17, audit fix #9): one open
                // order per buyer + listing — a second one is refused
                // with a clear message instead of silently creating a
                // second commission demand for the same deal.
                val duplicate = Store.all("orders").any {
                    it.optString("buyerEmail") == me &&
                        it.optString("listingId") == l.optString("id") &&
                        it.optString("status") in listOf(
                            "PENDING_ADMIN", "PAYMENT_REQUESTED", "PROOF_SUBMITTED", "HELD", "AWAITING")
                }
                if (duplicate) {
                    toast(Lang.t("order_already_exists"))
                    confirm.isEnabled = true
                    return@setOnClickListener
                }
                val unit = priceForQty(fresh, q)
                val total = unit * q
                // RESERVE the stock at creation (fix #8): the listing's
                // available quantity drops by the ordered amount now,
                // and is restored if the order is cancelled or deleted
                // before release (see restoreOrderStock).
                Store.update("listings", fresh.optString("id")) {
                    it.put("qty", available - q)
                }
                // NEW FLOW: the order goes to the ADMIN FIRST (PENDING_ADMIN)
                // — invisible to the seller until the admin accepts it, the
                // buyer pays the commission and the admin accepts the proof.
                val newOrder = Store.add("orders", JSONObject()
                    .put("buyerEmail", me).put("buyerName", buyerName)
                    .put("buyerPhone", buyerPhone).put("buyerAddress", buyerAddress)
                    .put("deliveryMethod", if (ship) "ship" else "pickup")
                    .put("sellerEmail", fresh.optString("sellerEmail")).put("sellerName", fresh.optString("sellerName"))
                    .put("listingId", fresh.optString("id")).put("title", fresh.optString("title"))
                    .put("qty", q).put("unitPrice", unit).put("total", total)
                    .put("commission", ApiConfig.commissionFor(total))
                    .put("stockReserved", true)
                    .put("status", "PENDING_ADMIN"))
                // Carries the order id (v1.0.21): the admin's «فتح
                // الطلب» action on the notification opens this order.
                Store.notifyAdmins(Lang.t("n_admin_new_order") + " " + l.optString("title"),
                    newOrder.optString("id"), "NEW_ORDER")
                // Deal-alert email to ALL admins (v1.0.18): primary + co-admins.
                Mailer.notifyAdmins(
                    "PALLET PRO — New order (PENDING ADMIN APPROVAL)",
                    "Listing: ${l.optString("title")}\nBuyer: $buyerName ($me) · $buyerPhone\n" +
                        "Delivery: ${if (ship) "ship to: $buyerAddress" else "pickup at trader"}\n" +
                        "Qty: $q × ${money(unit)} = ${money(total)}\n" +
                        "Commission (20%): ${money(ApiConfig.commissionFor(total))}")
                toast(Lang.t("order_created"))
                showTab("account")
            }
            c.addView(confirm)
        }
        col.addView(c)
        return scrollOf(col)
    }

    // ---------------- photo picking (camera + files) ----------------
    /** Photo picker for the add-listing / add-request forms (v1.0.11):
     *  the preview box is HIDDEN while no photo is attached (an empty
     *  beige box confused the owner) and appears — square, showing the
     *  adjusted crop — only after a photo is chosen. Source buttons are
     *  the big stacked pair (bigPhotoButtons). */
    private fun photoRow(): View {
        // An unsaved pick from a previous form session is dropped AND
        // its temp crop deleted (v1.0.18, audit item H — orphan crops).
        if (formImageRef.isNotEmpty()) deleteCropTemp(formImageRef)
        formImageRef = ""
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        formPreview = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220))
            setBackgroundColor(Color.parseColor("#E8DCC3"))
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }
        makeSquare(formPreview!!)
        box.addView(formPreview)
        formRemoveBtn = removePhotoBtn { clearFormPhoto() }
        box.addView(formRemoveBtn)
        formPhotoStatus = tv("", 13f)
        box.addView(formPhotoStatus)
        box.addView(bigPhotoButtons(
            onCamera = {
                val dir = File(cacheDir, "camera").apply { mkdirs() }
                cameraFile = File(dir, "photo_${System.currentTimeMillis()}.jpg")
                persistCamFile("cam_form", cameraFile)
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", cameraFile!!)
                cameraLauncher.launch(uri)
            },
            onFiles = { docLauncher.launch(arrayOf("image/*")) }
        ))
        return box
    }

    private fun typeSpinner(): Spinner {
        val keys = listOf("type_new", "type_used1", "type_used2", "type_recond", "type_oneway", "type_other")
        val sp = styledSpinner(keys.map { Lang.t(it) })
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
        // LIVE gate (v1.0.18, audit item A): re-read the session and the
        // account's role NOW instead of trusting state captured when a
        // previous screen was built — only traders (and admin sessions)
        // may open this form at all.
        val meNow = Store.sessionEmail ?: return accountView()
        if (Store.findUser(meNow)?.optString("role") != "trader" && !isAdminSession()) {
            return marketView()
        }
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
        val rbPiece = darkRadio(Lang.t("mode_piece"))
        val rbTiers = darkRadio(Lang.t("mode_wholesale"))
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
        // Field order (v1.0.11, owner): «الدولة» FIRST, «المدينة» directly under it.
        // Seller location (owner request, v1.0.18): the «📍 استخدام
        // موقعي الحالي» button sits ABOVE the country/city fields and
        // fills both from the detected location; the city is REQUIRED
        // (validated in the publish handler below).
        // COUNTRY→CITY CASCADE (v1.0.19): the city field is a picker
        // fed by the SELECTED country's dataset; changing the country
        // clears the city and rebuilds the field for the new country.
        val countryChoice = CountryChoice()
        val cityChoice = CityChoice()
        val citySlot = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val countryBtn = countryField(countryChoice) {
            cityChoice.name = ""
            buildCityField(citySlot, countryChoice.canonical, cityChoice)
        } as Button
        buildCityField(citySlot, countryChoice.canonical, cityChoice)
        c.addView(myLocationButton(countryChoice, countryBtn) { filled ->
            cityChoice.name = filled
            buildCityField(citySlot, countryChoice.canonical, cityChoice)
        })
        c.addView(tv(Lang.t("field_country"), 14f, true))
        c.addView(countryBtn)
        c.addView(tv(Lang.t("field_city"), 14f, true))
        c.addView(citySlot)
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
            // CITY IS REQUIRED (owner request, v1.0.18): a listing
            // without the seller's city breaks the near-me sorting and
            // the France city filter for everyone else.
            if (cityChoice.name.trim().isEmpty()) {
                toast(Lang.t("city_required"))
                return@setOnClickListener
            }
            if (title.isEmpty() || (isTiers && tiers.isEmpty()) || (!isTiers && piecePrice <= 0)) {
                toast(Lang.t("field_title") + " / " + Lang.t("field_price"))
                return@setOnClickListener
            }
            val o = JSONObject()
                .put("sellerEmail", Store.sessionEmail).put("sellerName", Store.sessionName ?: "")
                .put("title", title).put("type", spinnerType(typeSp))
                .put("qty", qtyIn.text.toString().toIntOrNull() ?: 0)
                .put("city", cityChoice.name.trim())
                .put("country", countryChoice.canonical)
                .put("desc", descIn.text.toString().trim())
                .put("image", if (formImageRef.isNotEmpty()) formImageRef else "drawable:pallet2")
                .put("pricingMode", if (isTiers) "tiers" else "piece")
                .put("price", if (isTiers) tiers.minOf { it.price } else piecePrice)
            if (isTiers) o.put("tiers", tiersToJson(tiers))
            Store.add("listings", o)
            // Broadcast: a NEW listing notifies ALL clients
            Store.notify("ALL", Lang.t("n_new_listing") + " " + title)
            // Deal-alert email to ALL admins (v1.0.18): new listing posted.
            Mailer.notifyAdmins(
                "PALLET PRO — New listing posted",
                "Title: $title\nSeller: ${Store.sessionName} (${Store.sessionEmail})\n" +
                    "City: ${o.optString("city")} · Stock: ${o.optInt("qty")} · From: ${money(bestPrice(o))}")
            // NO system notification to the publisher himself (v1.0.18,
            // audit item D): the in-app broadcast above reaches everyone
            // (himself included); the background job notifies OTHERS.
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
        col.addView(locationSelectorView("requests"))
        val allRequests = Store.all("requests")
        val reqs = orderForDisplay(allRequests)
        if (reqs.isEmpty()) {
            if (allRequests.isEmpty()) {
                col.addView(tv(Lang.t("no_requests"), 14f, false, Color.WHITE))
            } else {
                col.addView(noFilterResultsView("requests"))
            }
        }
        reqs.forEach { r ->
            val c = card()
            c.addView(tv(typeLabel(r.optString("type")), 16f, true))
            c.addView(tv(Lang.t("order_qty") + ": " + r.optInt("qty") + " · " + r.optString("city") +
                if (Geo.isFrance(r.optString("country"))) "" else " · " + r.optString("country"), 13f))
            distanceLine(r.optString("city"), r.optString("country"))?.let {
                c.addView(tv(it, 12f, true, Color.parseColor("#1E8449")))
            }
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
        // Field order (v1.0.11, owner): «الدولة» FIRST, «المدينة» directly under it.
        // Same seller-location block as the add-listing form
        // (v1.0.18): «📍 استخدام موقعي الحالي» above the fields, and
        // the city is REQUIRED (validated in the publish handler).
        // Same country→city cascade as the listing form (v1.0.19).
        val countryChoice = CountryChoice()
        val cityChoice = CityChoice()
        val citySlot = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val countryBtn = countryField(countryChoice) {
            cityChoice.name = ""
            buildCityField(citySlot, countryChoice.canonical, cityChoice)
        } as Button
        buildCityField(citySlot, countryChoice.canonical, cityChoice)
        c.addView(myLocationButton(countryChoice, countryBtn) { filled ->
            cityChoice.name = filled
            buildCityField(citySlot, countryChoice.canonical, cityChoice)
        })
        c.addView(tv(Lang.t("field_country"), 14f, true))
        c.addView(countryBtn)
        c.addView(tv(Lang.t("field_city"), 14f, true))
        c.addView(citySlot)
        val targetIn = input(Lang.t("req_target"), numeric = true); c.addView(targetIn)
        c.addView(photoRow())
        val pub = goldBtn(Lang.t("publish_request"))
        pub.setOnClickListener {
            // CITY IS REQUIRED (owner request, v1.0.18) — same rule as
            // listings: a request without a city breaks near-me
            // sorting and the France city filter.
            if (cityChoice.name.trim().isEmpty()) {
                toast(Lang.t("city_required"))
                return@setOnClickListener
            }
            Store.add("requests", JSONObject()
                .put("ownerEmail", Store.sessionEmail).put("ownerName", Store.sessionName ?: "")
                .put("type", spinnerType(typeSp))
                .put("qty", qtyIn.text.toString().toIntOrNull() ?: 0)
                .put("city", cityChoice.name.trim())
                .put("country", countryChoice.canonical)
                .put("targetPrice", targetIn.text.toString().toDoubleOrNull() ?: 0.0)
                .put("image", formImageRef))
            // Deal-alert email to ALL admins (v1.0.18): new buy request posted.
            Mailer.notifyAdmins(
                "PALLET PRO — New buy request",
                "Type: ${spinnerType(typeSp)}\nBy: ${Store.sessionName} (${Store.sessionEmail})\n" +
                    "Qty: ${qtyIn.text} · City: ${cityChoice.name.trim()} · Target: ${money(targetIn.text.toString().toDoubleOrNull() ?: 0.0)}")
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
            makeSquare(iv) // square frame: the buyer's chosen crop shows exactly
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
                        // Double-tap + state re-check (v1.0.17, audit
                        // fix #9): disable on the first tap, then verify
                        // no order for this offer appeared meanwhile —
                        // a duplicate would mean two commission demands
                        // for one deal. (No listing stock is involved
                        // on the offer path — the offerer supplies the
                        // quantity — so fix #8's guard lives on the
                        // listing-order path only.)
                        if (!acc.isEnabled) return@setOnClickListener
                        acc.isEnabled = false
                        val existing = Store.all("orders").firstOrNull {
                            it.optString("offerId") == of.optString("id") &&
                                it.optString("status") != "CANCELLED"
                        }
                        if (existing != null) {
                            toast(Lang.t("order_already_exists"))
                            showTab("account")
                            return@setOnClickListener
                        }
                        // Buyer PHONE required (v1.0.18, audit item O):
                        // the listing-order path collects it on the
                        // order form; the offer path silently stored ""
                        // — the seller then had no way to reach the
                        // buyer after release. Same rule both paths.
                        val myPhone = Store.findUser(me)?.optString("phone") ?: ""
                        if (myPhone.isEmpty()) {
                            toast(Lang.t("phone_required"))
                            acc.isEnabled = true
                            return@setOnClickListener
                        }
                        val total = of.optDouble("price") * of.optInt("qty")
                        // Same rule as listing orders: the deal goes to the
                        // ADMIN FIRST (PENDING_ADMIN) before anything else.
                        val newOrder = Store.add("orders", JSONObject()
                            .put("buyerEmail", me).put("buyerName", Store.sessionName ?: "")
                            .put("buyerPhone", myPhone)
                            .put("buyerAddress", "").put("deliveryMethod", "pickup")
                            .put("sellerEmail", of.optString("offererEmail")).put("sellerName", of.optString("offererName"))
                            .put("offerId", of.optString("id"))
                            .put("title", typeLabel(r.optString("type")) + " — " + r.optString("city"))
                            .put("qty", of.optInt("qty")).put("unitPrice", of.optDouble("price"))
                            .put("total", total).put("commission", ApiConfig.commissionFor(total))
                            .put("status", "PENDING_ADMIN"))
                        Store.notifyAdmins(Lang.t("n_admin_new_order") + " " +
                            typeLabel(r.optString("type")) + " — " + r.optString("city"),
                            newOrder.optString("id"), "NEW_ORDER")
                        // Deal-alert email to ALL admins (v1.0.18).
                        Mailer.notifyAdmins(
                            "PALLET PRO — New deal from accepted offer (PENDING ADMIN APPROVAL)",
                            "Listing: ${typeLabel(r.optString("type"))} — ${r.optString("city")}\n" +
                                "Buyer: ${Store.sessionName} ($me)\nSeller: ${of.optString("offererName")} (${of.optString("offererEmail")})\n" +
                                "Qty: ${of.optInt("qty")} × ${money(of.optDouble("price"))} = ${money(total)}\n" +
                                "Commission (20%): ${money(ApiConfig.commissionFor(total))}")
                        toast(Lang.t("deal_created"))
                        showTab("account")
                    }
                    box.addView(acc)
                } else if (deal.optString("status") != "RELEASED" && deal.optString("status") != "CANCELLED") {
                    box.addView(tv(Lang.t("status_pending_admin"), 13f, true, Color.parseColor("#C0392B")))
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
                // Deal-alert email to ALL admins (v1.0.18): new offer on a buy request.
                Mailer.notifyAdmins(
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

    /** OTP codes come from a CSPRNG (v1.0.18, audit item K) — the
     *  default kotlin.random source is not suitable for security codes. */
    private fun newOtpCode(): String =
        (100000 + java.security.SecureRandom().nextInt(900000)).toString()

    /** Per-flow TOTAL wrong-attempt ceiling (v1.0.18, audit item K):
     *  resending a code resets the per-code counter but NEVER this one,
     *  so unlimited resends cannot be turned into unlimited guesses. */
    private val MAX_TOTAL_ATTEMPTS = 20

    // ---------- sign-in throttling (v1.0.18, audit item K) ----------
    // Per-email consecutive-failure counter with a PROGRESSIVE lockout:
    // after 5 failures the wait doubles from 30s up to a 15-minute cap.
    // A successful sign-in clears the counter. Stored in plain prefs —
    // timestamps and a counter only, no secrets.
    private fun throttlePrefs() = getSharedPreferences("palletpro_throttle", MODE_PRIVATE)

    /** Seconds the caller must still wait, or 0 when not throttled. */
    private fun throttleBlockedSeconds(scope: String, email: String): Long {
        val p = throttlePrefs()
        val fails = p.getInt("th_${scope}_${email}_n", 0)
        if (fails < 5) return 0
        val last = p.getLong("th_${scope}_${email}_t", 0L)
        val waitSec = minOf(30L * (1L shl minOf(fails - 5, 5)), 900L)
        val remainMs = last + waitSec * 1000L - System.currentTimeMillis()
        return if (remainMs > 0) remainMs / 1000 + 1 else 0
    }

    private fun throttleFail(scope: String, email: String) {
        val p = throttlePrefs()
        val nKey = "th_${scope}_${email}_n"
        p.edit()
            .putInt(nKey, p.getInt(nKey, 0) + 1)
            .putLong("th_${scope}_${email}_t", System.currentTimeMillis())
            .apply()
    }

    private fun throttleReset(scope: String, email: String) {
        val p = throttlePrefs()
        p.edit().remove("th_${scope}_${email}_n")
            .remove("th_${scope}_${email}_t").apply()
    }

    /** Reports (and enforces) a throttle block; true when blocked. */
    private fun throttleBlocked(scope: String, email: String): Boolean {
        val wait = throttleBlockedSeconds(scope, email)
        if (wait <= 0) return false
        toast(String.format(Lang.t("too_many_attempts"), wait))
        return true
    }

    /**
     * Validates the entered code against the pending flow.
     * v1.0.18 (audit items K + O):
     *  - the flow KIND must match the screen asking ([expectedKind]) —
     *    a reset code can never complete a sign-up flow or vice versa;
     *  - the code is MATCHED BEFORE any attempt is burned, so a correct
     *    code entered on the last allowed attempt still succeeds (the
     *    old order checked the cap first and rejected it);
     *  - wrong guesses count against BOTH the per-code cap (5) and the
     *    per-flow TOTAL cap (20) that resending does not reset.
     */
    private fun checkPendingCode(entered: String, expectedKind: String): Boolean {
        val p = pendingObj() ?: return false
        if (p.optString("kind") != expectedKind) return false
        if (System.currentTimeMillis() > p.optLong("expiresAt")) {
            Store.pendingJson = null; return false
        }
        if (entered == p.optString("code")) {
            // Even a correct code is refused once the flow's TOTAL
            // wrong-guess ceiling was hit — the flow is burned.
            if (p.optInt("totalAttempts") >= MAX_TOTAL_ATTEMPTS) {
                Store.pendingJson = null; return false
            }
            return true
        }
        val attempts = p.optInt("attempts") + 1
        val total = p.optInt("totalAttempts") + 1
        if (attempts >= 5 || total >= MAX_TOTAL_ATTEMPTS) {
            Store.pendingJson = null; return false
        }
        p.put("attempts", attempts)
        p.put("totalAttempts", total)
        Store.pendingJson = p.toString()
        return false
    }

    /**
     * REAL EMAIL ONLY (v1.0.6): verification codes are delivered by REAL
     * email only and are never displayed inside the app. When the sending
     * mailbox is not configured yet, every code flow stops here with an
     * honest message and NO pending flow is created. Returns true when
     * mail is configured and the flow may proceed.
     */
    private fun requireMailConfigured(): Boolean {
        if (!Mailer.isConfigured()) {
            toast(Lang.t("mail_not_configured"))
            return false
        }
        return true
    }

    /** Sends a code by real email; if the SMTP attempt itself fails, the
     *  user is told honestly (on the UI thread) instead of waiting forever. */
    private fun sendCodeOrReport(email: String, code: String) {
        Mailer.sendCode(email, code) { ok ->
            if (!ok) runOnUiThread { toast(Lang.t("mail_send_failed")) }
        }
    }

    /**
     * RESEND CODE (v1.0.17, audit fix #11): every verify screen (sign-up,
     * password reset, Gmail sign-in) gets a «إعادة إرسال الكود» button.
     * Before this, an SMTP failure stranded the user on a code-entry
     * screen for a code that never arrived, with no way to ask for
     * another one. Resending generates a NEW code — the previous code
     * stops matching immediately — restarts the 10-minute expiry and
     * resets the attempt counter for the NEW code only. A 60-second
     * cooldown from the stored sentAt gates repeated resends (tapping
     * early reports the remaining wait instead of sending).
     */
    private fun resendPendingCode() {
        val p = pendingObj() ?: return
        val sentAt = p.optLong("sentAt")
        val remainMs = 60_000L - (System.currentTimeMillis() - sentAt)
        if (sentAt > 0 && remainMs > 0) {
            toast(String.format(Lang.t("resend_wait"), (remainMs / 1000) + 1))
            return
        }
        if (!requireMailConfigured()) return
        val email = p.optString("email")
        if (email.isEmpty()) return
        val code = newOtpCode()
        p.put("code", code)
        p.put("expiresAt", System.currentTimeMillis() + 10 * 60 * 1000L)
        // Only the PER-CODE counter resets for the new code; the
        // per-flow totalAttempts (item K) deliberately carries over.
        p.put("attempts", 0)
        p.put("sentAt", System.currentTimeMillis())
        Store.pendingJson = p.toString()
        sendCodeOrReport(email, code)
        toast(Lang.t("code_resent"))
    }

    /** The «إعادة إرسال الكود» button shared by the verify screens. */
    private fun resendCodeBtn(): Button {
        val b = darkBtn(Lang.t("resend_code"))
        b.setOnClickListener { resendPendingCode() }
        return b
    }

    private fun signupCard(): View {
        val c = card()
        c.addView(tv(Lang.t("signup_title"), 17f, true))
        val roleGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val rbT = darkRadio(Lang.t("role_trader"))
        val rbB = darkRadio(Lang.t("role_buyer"))
        roleGroup.addView(rbT); roleGroup.addView(rbB); roleGroup.check(rbB.id)
        c.addView(roleGroup)
        val nameIn = input(Lang.t("field_name")); c.addView(nameIn)
        val mailIn = input(Lang.t("field_gmail")); c.addView(mailIn)
        val phoneIn = input(Lang.t("field_phone")); c.addView(phoneIn)
        val pwIn = input(Lang.t("field_password")).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        c.addView(passwordRow(pwIn))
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
            // Codes go by REAL email only — no mail config, no code flow.
            if (!requireMailConfigured()) return@setOnClickListener
            val code = newOtpCode()
            Store.pendingJson = JSONObject()
                .put("kind", "signup").put("name", name).put("email", email)
                .put("phone", phoneIn.text.toString().trim())
                .put("role", if (roleGroup.checkedRadioButtonId == rbT.id) "trader" else "buyer")
                .put("pwHash", saltedHash(pw)).put("code", code)
                .put("expiresAt", System.currentTimeMillis() + 10 * 60 * 1000L)
                .put("attempts", 0).put("totalAttempts", 0)
                .put("sentAt", System.currentTimeMillis()).toString()
            sendCodeOrReport(email, code)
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
        val codeIn = input(Lang.t("field_code"), numeric = true); c.addView(codeIn)
        val btn = goldBtn(Lang.t("btn_verify"))
        btn.setOnClickListener {
            if (!checkPendingCode(codeIn.text.toString().trim(), "signup")) {
                toast(Lang.t("code_wrong")); return@setOnClickListener
            }
            // Duplicate guard (v1.0.18, audit item N): the email was
            // free when the code was sent, but an account may have
            // appeared meanwhile (another flow, an admin action) —
            // never create a second record for the same email.
            if (Store.findUser(p.optString("email")) != null) {
                Store.pendingJson = null
                toast(Lang.t("email_taken"))
                showTab("account")
                return@setOnClickListener
            }
            Store.createAccount(
                p.optString("name"), p.optString("email"), p.optString("phone"),
                p.optString("role"), p.optString("pwHash"))
            // SECOND ADMIN: a listed email lands in an admin session —
            // this sign-up completion was the one path missing the
            // promotion every other flow already had (v1.0.14 audit).
            // Session persisted atomically (item K).
            val finalRole =
                if (Store.isAdminEmail(p.optString("email"))) "admin" else p.optString("role")
            Store.setSession(p.optString("email"), p.optString("name"), finalRole)
            Store.rememberAccount(p.optString("email"))
            Store.pendingJson = null
            toast(Lang.t("welcome"))
            showTab("account")
        }
        c.addView(btn)
        c.addView(resendCodeBtn())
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
            // Codes go by REAL email only — no mail config, no code flow.
            if (!requireMailConfigured()) return@setOnClickListener
            val code = newOtpCode()
            Store.pendingJson = JSONObject()
                .put("kind", "reset").put("email", email).put("code", code)
                .put("expiresAt", System.currentTimeMillis() + 10 * 60 * 1000L)
                .put("attempts", 0).put("totalAttempts", 0)
                .put("sentAt", System.currentTimeMillis()).toString()
            sendCodeOrReport(email, code)
            showRaw(resetView()) { showRaw(forgotView(), "account") }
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
        val codeIn = input(Lang.t("field_code"), numeric = true); c.addView(codeIn)
        val newPwIn = input(Lang.t("field_new_pw")).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        c.addView(passwordRow(newPwIn))
        val btn = goldBtn(Lang.t("btn_reset"))
        btn.setOnClickListener {
            val np = newPwIn.text.toString()
            if (np.length < 6) return@setOnClickListener
            if (!checkPendingCode(codeIn.text.toString().trim(), "reset")) {
                toast(Lang.t("code_wrong")); return@setOnClickListener
            }
            val email = p.optString("email")
            Store.setUserPassword(email, saltedHash(np))
            val user = Store.findUser(email)
            val r = user?.optString("role") ?: ""
            // SECOND ADMIN: a listed email lands in an admin session.
            // Session persisted atomically (v1.0.18, item K).
            val finalRole = when {
                Store.isAdminEmail(email) -> "admin"
                r == "trader" || r == "buyer" -> r
                else -> null
            }
            Store.setSession(email, user?.optString("name") ?: "", finalRole)
            Store.rememberAccount(email)
            Store.pendingJson = null
            toast(Lang.t("pw_updated"))
            showTab("account")
        }
        c.addView(btn)
        c.addView(resendCodeBtn())
        col.addView(c)
        return scrollOf(col)
    }

    // ---------------- sign-in: admin auto-detect + role-after-login ----------------

    /**
     * Sign-in with NO role picker on the sign-in screen:
     * 1) ADMIN FIRST — if the Gmail is the owner's official address
     *    (ApiConfig.OWNER_NOTIFICATION_EMAIL = palletpro.france@gmail.com)
     *    and the password matches the admin password, sign straight into
     *    the admin panel. NO pre-existing account is required, so the admin
     *    can never hit "account not found".
     * 2) Regular users — Gmail + password against their stored account.
     * After sign-in, a regular user with no role yet is asked ONCE
     * (roleChoiceView). The role is PERMANENT: v1.0.10 removed role
     * switching entirely (the registration choice is final).
     */
    private fun attemptSignIn(email: String, pw: String) {
        if (!email.contains("@") || !email.contains(".")) {
            toast(Lang.t("invalid_gmail")); return
        }
        // Progressive throttling (v1.0.18, audit item K): repeated
        // password failures against this email lock further attempts
        // for a growing delay.
        if (throttleBlocked("signin", email)) return
        if (email == ApiConfig.OWNER_NOTIFICATION_EMAIL) {
            // The admin password is verified against the stored hash
            // ONLY (v1.0.17, audit fix #1 — the old constant-acceptance
            // migration is gone). A forgotten admin password is
            // recovered by emailed code from the admin unlock screen.
            if (!Store.verifyAdminPassword(pw)) {
                throttleFail("signin", email)
                toast(Lang.t("invalid_admin_pw")); return
            }
            throttleReset("signin", email)
            // Silent hash upgrade (item L): a legacy-format admin hash
            // is re-stored as PBKDF2 after this successful verify.
            Store.adminPwHash?.let {
                if (hashNeedsUpgrade(it)) Store.adminPwHash = saltedHash(pw)
            }
            Store.setSession(email, Lang.t("founder_name"), "admin")
            Store.rememberAccount(email)
            toast(Lang.t("welcome"))
            showTab("account")
            return
        }
        val user = Store.findUser(email)
        if (user == null) {
            toast(Lang.t("account_not_found")); return
        }
        val stored = user.optString("pwHash")
        // NO EMPTY-HASH BYPASS (v1.0.17, audit fix #2): an account with
        // NO password yet (e.g. registered through the Gmail code flow)
        // can NEVER be signed into — let alone claimed — from this form:
        // whatever password was typed used to BECOME the account's
        // password, so anyone who knew the email took the account over
        // (a listed co-admin email meant a full admin session). The
        // form now refuses and points to the Gmail code flow, where the
        // mailbox owner proves ownership and can then set a password
        // from the Account tab (showChangePasswordDialog).
        if (stored.isEmpty()) {
            toast(Lang.t("no_password_use_gmail")); return
        }
        if (!verifyPasswordHash(pw, stored)) {
            throttleFail("signin", email)
            toast(Lang.t("invalid_password")); return
        }
        throttleReset("signin", email)
        // Silent hash upgrade (v1.0.18, audit item L): any legacy hash
        // format (plain SHA-256, or the v1.0.7 salted SHA-256) is
        // re-stored as PBKDF2 on this successful sign-in.
        if (hashNeedsUpgrade(stored)) {
            Store.setUserPassword(email, saltedHash(pw))
        }
        Store.rememberAccount(email)
        // SECOND ADMIN: an email on the admins list gets a full admin
        // session however it signed in (here: email + own password).
        // Session persisted atomically (item K).
        if (Store.isAdminEmail(email)) {
            Store.setSession(email, user.optString("name"), "admin")
            toast(Lang.t("welcome"))
            showTab("account")
            return
        }
        val role = user.optString("role")
        if (role != "trader" && role != "buyer") {
            // No role set yet: ask once on the post-login role screen.
            Store.setSession(email, user.optString("name"), null)
            showRaw(roleChoiceView())
        } else {
            Store.setSession(email, user.optString("name"), role)
            toast(Lang.t("welcome"))
            showTab("account")
        }
    }

    /**
     * ONE-TIME role choice: shown only when an account still has NO
     * role (post-login / post-verification). This is the registration
     * choice — once picked it is PERMANENT; v1.0.10 removed the
     * Account-tab «تغيير الدور» entry point, so this screen can never
     * be reached again for an account that already has a role.
     */
    private fun roleChoiceView(): View {
        val col = column()
        val c = card()
        c.addView(tv(Lang.t("choose_role_title"), 19f, true).apply { gravity = Gravity.CENTER })
        c.addView(tv(Lang.t("choose_role_msg"), 14f).apply { gravity = Gravity.CENTER })
        val current = Store.sessionRole
        val traderBtn = goldBtn(Lang.t("role_trader") + if (current == "trader") " ✓" else "")
        traderBtn.setOnClickListener { applyRole("trader") }
        c.addView(traderBtn)
        val buyerBtn = darkBtn(Lang.t("role_buyer") + if (current == "buyer") " ✓" else "")
        buyerBtn.setOnClickListener { applyRole("buyer") }
        c.addView(buyerBtn)
        col.addView(c)
        return scrollOf(col)
    }

    private fun applyRole(role: String) {
        val email = Store.sessionEmail ?: return
        Store.setUserRole(email, role)
        Store.sessionRole = role
        toast(Lang.t("role_saved"))
        showTab("account")
    }

    // ---------------- in-app Gmail account picker ----------------
    private var pickerMailIn: EditText? = null
    private var pickerPwIn: EditText? = null

    private val accountsPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()) {
        // Granted or not, continue to the SYSTEM account chooser: it lists
        // the device's real Google accounts natively and needs no account
        // visibility permission to return the picked account.
        openSystemAccountChooser()
    }

    private val accountChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()) { res ->
        val email = res.data?.getStringExtra(android.accounts.AccountManager.KEY_ACCOUNT_NAME)
            ?.trim()?.lowercase()
        if (res.resultCode == android.app.Activity.RESULT_OK &&
            !email.isNullOrEmpty() && email.contains("@")) {
            startGmailCodeSignIn(email)
        } else {
            // Chooser cancelled or returned nothing usable: fall back to
            // the in-app list (previously used accounts + type-in).
            showGmailPickerDialog()
        }
    }

    /**
     * Opens the SYSTEM account chooser restricted to Google accounts, so
     * the device's real Gmail accounts ALWAYS appear — even on installs
     * that were updated from an older version and never granted
     * GET_ACCOUNTS (getAccountsByType silently returns an empty list for
     * those). Falls back to the in-app list if the chooser can't open.
     */
    private fun openSystemAccountChooser() {
        try {
            val intent = android.accounts.AccountManager.newChooseAccountIntent(
                null, null, arrayOf("com.google"), null, null, null, null)
            accountChooserLauncher.launch(intent)
        } catch (e: Exception) {
            showGmailPickerDialog()
        }
    }

    /** Device Google/Gmail accounts via AccountManager (needs GET_ACCOUNTS). */
    private fun deviceGmailAccounts(): List<String> {
        val out = mutableListOf<String>()
        try {
            if (hasPerm(Manifest.permission.GET_ACCOUNTS)) {
                val am = android.accounts.AccountManager.get(this)
                for (a in am.getAccountsByType("com.google")) {
                    val e = a.name.trim().lowercase()
                    if (e.contains("@") && e !in out) out.add(e)
                }
            }
        } catch (e: Exception) { /* picker falls back to known accounts */ }
        return out
    }

    private fun showGmailPicker(mailIn: EditText, pwIn: EditText) {
        pickerMailIn = mailIn; pickerPwIn = pwIn
        // If GET_ACCOUNTS was never granted (e.g. the install was updated
        // from an older version), request it AT THIS MOMENT; the launcher
        // callback then opens the system account chooser either way.
        if (hasPerm(Manifest.permission.GET_ACCOUNTS)) openSystemAccountChooser()
        else accountsPermLauncher.launch(Manifest.permission.GET_ACCOUNTS)
    }

    /**
     * FALLBACK picker (in-app list), used only when the system account
     * chooser is unavailable or was cancelled: lists the device's Gmail
     * accounts (when visible) plus previously used accounts, and
     * «استخدام حساب آخر» to type a different Gmail. Picking an account
     * starts the Gmail verification-code flow (startGmailCodeSignIn).
     */
    private fun showGmailPickerDialog() {
        val mailIn = pickerMailIn ?: return
        val accounts = (deviceGmailAccounts() + Store.knownAccounts()).distinct()
        val items = accounts + Lang.t("use_other_account")
        AlertDialog.Builder(this)
            .setTitle(Lang.t("pick_account"))
            .setItems(items.toTypedArray()) { _, which ->
                if (which < accounts.size) {
                    startGmailCodeSignIn(accounts[which])
                } else {
                    // "Use another account": focus the Gmail field so the
                    // user types it, then taps «الدخول بالجيميل» again.
                    mailIn.requestFocus()
                }
            }
            .setNegativeButton(Lang.t("btn_cancel"), null)
            .show()
    }

    /**
     * «الدخول بالجيميل» flow: a 6-digit verification code is sent by REAL
     * email to the chosen Gmail (Mailer), then gmailVerifyView collects
     * it. Real email only: without a configured sending mailbox the flow
     * refuses honestly and creates nothing. EXCEPTION: an ADMIN Gmail —
     * the primary owner's OR any co-admin on the admins list (v1.0.14) —
     * routes to the dedicated admin unlock view (adminUnlockView), where
     * he enters a password — the old toast-only dead end is gone.
     */
    private fun startGmailCodeSignIn(email: String) {
        if (!email.contains("@") || !email.contains(".")) {
            toast(Lang.t("invalid_gmail")); return
        }
        if (Store.isAdminEmail(email)) {
            // Admin picked via Gmail: hint toast, then straight to the
            // admin unlock screen (password field + «دخول الأدمن»).
            toast(Lang.t("admin_use_password"))
            showRaw(adminUnlockView(email))
            return
        }
        beginGmailCodeFlow(email)
    }

    /** Sends the 6-digit Gmail verification code and opens the verify
     *  view (the regular «الدخول بالجيميل» path, also offered on the
     *  co-admin unlock screen for accounts without a password yet). */
    private fun beginGmailCodeFlow(email: String) {
        if (!requireMailConfigured()) return
        val code = newOtpCode()
        Store.pendingJson = JSONObject()
            .put("kind", "gmail").put("email", email).put("code", code)
            .put("expiresAt", System.currentTimeMillis() + 10 * 60 * 1000L)
            .put("attempts", 0).put("totalAttempts", 0)
            .put("sentAt", System.currentTimeMillis()).toString()
        sendCodeOrReport(email, code)
        showRaw(gmailVerifyView())
    }

    /**
     * ADMIN UNLOCK (v1.0.7; co-admins v1.0.14): reached when an admin
     * Gmail — the primary owner's OR a co-admin's (any email on the
     * admins list) — is picked/typed in the Gmail flow. Shows THAT
     * admin's email, ONE password field (with the standard eye toggle)
     * and a gold «دخول الأدمن» button; a correct password opens the
     * admin session + panel. The credential differs by design:
     *  - PRIMARY: the admin password (Store.verifyAdminPassword —
     *    stored-hash check only since v1.0.17; a forgotten password is
     *    recovered by the emailed-code flow linked from this screen).
     *  - CO-ADMIN: his OWN account password — never the main admin
     *    password (the owner's hard rule: the main password stays the
     *    owner's alone). A legacy unsalted hash is upgraded on success,
     *    exactly like attemptSignIn.
     * A co-admin whose account has no password yet (or no account at
     * all) is told so and gets a «verification code by email» button —
     * the verify/registration flow grants listed emails the admin
     * session just like the other sign-in paths, so there is no dead
     * end. A wrong password shows a clear error and STAYS here. Back
     * returns to the sign-in (account) tab.
     */
    private fun adminUnlockView(email: String): View {
        val col = column()
        val back = darkBtn("← " + Lang.t("tab_account")); back.setOnClickListener { showTab("account") }
        col.addView(back)
        val c = card()
        val isPrimary = email == ApiConfig.OWNER_NOTIFICATION_EMAIL
        c.addView(tv(Lang.t("admin_unlock_title"), 18f, true))
        c.addView(tv(email, 14f, true, Color.parseColor("#8A6800")))
        c.addView(tv(Lang.t("admin_use_password"), 13f))
        val pwIn = input(Lang.t("field_password")).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        c.addView(passwordRow(pwIn))
        val btn = goldBtn(Lang.t("btn_admin_login"))
        btn.setOnClickListener {
            val pw = pwIn.text.toString()
            // Progressive throttling (v1.0.18, audit item K) — the
            // admin unlock is the most sensitive password prompt in
            // the app, so it gets the same lockout as sign-in.
            if (throttleBlocked("adminunlock", email)) return@setOnClickListener
            if (isPrimary) {
                if (!Store.verifyAdminPassword(pw)) {
                    throttleFail("adminunlock", email)
                    toast(Lang.t("invalid_admin_pw")); return@setOnClickListener
                }
                throttleReset("adminunlock", email)
                // Silent hash upgrade (item L): legacy admin hash
                // formats are re-stored as PBKDF2 on success.
                Store.adminPwHash?.let {
                    if (hashNeedsUpgrade(it)) Store.adminPwHash = saltedHash(pw)
                }
                Store.setSession(email, Lang.t("founder_name"), "admin")
            } else {
                val user = Store.findUser(email)
                val stored = user?.optString("pwHash") ?: ""
                if (stored.isEmpty()) {
                    toast(Lang.t("admin_unlock_use_code")); return@setOnClickListener
                }
                if (!verifyPasswordHash(pw, stored)) {
                    throttleFail("adminunlock", email)
                    toast(Lang.t("invalid_password")); return@setOnClickListener
                }
                throttleReset("adminunlock", email)
                // Legacy hash formats upgrade to PBKDF2 (item L).
                if (hashNeedsUpgrade(stored)) Store.setUserPassword(email, saltedHash(pw))
                Store.setSession(email, user?.optString("name") ?: "", "admin")
            }
            Store.rememberAccount(email)
            toast(Lang.t("welcome"))
            showTab("account")
        }
        c.addView(btn)
        if (isPrimary) {
            // PRIMARY-only recovery (v1.0.17, audit fix #1): a 6-digit
            // code goes to the OWNER mailbox and lets him set a NEW
            // admin password — the safe replacement for the removed
            // hardcoded-constant backdoor. Co-admins never get this:
            // admin-password recovery is the owner's alone.
            val forgotAdmin = darkBtn(Lang.t("forgot_admin_pw"))
            forgotAdmin.setOnClickListener { startAdminRecovery() }
            c.addView(forgotAdmin)
        }
        if (!isPrimary) {
            val codeBtn = darkBtn(Lang.t("admin_unlock_code_btn"))
            codeBtn.setOnClickListener { beginGmailCodeFlow(email) }
            c.addView(codeBtn)
        }
        col.addView(c)
        return scrollOf(col)
    }

    /** Validates a code against the pending ADMIN-recovery flow — the
     *  same rules as checkPendingCode (v1.0.18): match BEFORE burning
     *  an attempt, per-code cap 5, per-flow TOTAL cap that resends
     *  never reset. */
    private fun checkAdminRecoveryCode(entered: String): Boolean {
        val p = try {
            Store.adminRecoveryJson?.let { JSONObject(it) }
        } catch (e: Exception) { null } ?: return false
        if (System.currentTimeMillis() > p.optLong("expiresAt")) {
            Store.adminRecoveryJson = null; return false
        }
        if (entered == p.optString("code")) {
            if (p.optInt("totalAttempts") >= MAX_TOTAL_ATTEMPTS) {
                Store.adminRecoveryJson = null; return false
            }
            return true
        }
        val attempts = p.optInt("attempts") + 1
        val total = p.optInt("totalAttempts") + 1
        if (attempts >= 5 || total >= MAX_TOTAL_ATTEMPTS) {
            Store.adminRecoveryJson = null; return false
        }
        p.put("attempts", attempts)
        p.put("totalAttempts", total)
        Store.adminRecoveryJson = p.toString()
        return false
    }

    /** Starts the PRIMARY admin's password recovery: a fresh 6-digit
     *  code is emailed to the OWNER mailbox
     *  (ApiConfig.OWNER_NOTIFICATION_EMAIL) and the recovery view
     *  opens. Mail must be configured — otherwise the flow refuses
     *  honestly, exactly like the user code flows. */
    private fun startAdminRecovery() {
        if (!requireMailConfigured()) return
        val code = newOtpCode()
        Store.adminRecoveryJson = JSONObject()
            .put("code", code)
            .put("expiresAt", System.currentTimeMillis() + 10 * 60 * 1000L)
            .put("attempts", 0).put("totalAttempts", 0)
            .put("sentAt", System.currentTimeMillis()).toString()
        sendCodeOrReport(ApiConfig.OWNER_NOTIFICATION_EMAIL, code)
        showRaw(adminRecoveryView())
    }

    /** Resend for the admin-recovery code: 60-second cooldown, and the
     *  NEW code invalidates the previous one (same rules as the user
     *  flows' resend — v1.0.17, audit fix #11). */
    private fun resendAdminRecoveryCode() {
        val p = try {
            Store.adminRecoveryJson?.let { JSONObject(it) }
        } catch (e: Exception) { null } ?: return
        val sentAt = p.optLong("sentAt")
        val remainMs = 60_000L - (System.currentTimeMillis() - sentAt)
        if (sentAt > 0 && remainMs > 0) {
            toast(String.format(Lang.t("resend_wait"), (remainMs / 1000) + 1))
            return
        }
        if (!requireMailConfigured()) return
        val code = newOtpCode()
        p.put("code", code)
        p.put("expiresAt", System.currentTimeMillis() + 10 * 60 * 1000L)
        // Per-code counter resets for the new code; totalAttempts
        // (v1.0.18, item K) deliberately carries over.
        p.put("attempts", 0)
        p.put("sentAt", System.currentTimeMillis())
        Store.adminRecoveryJson = p.toString()
        sendCodeOrReport(ApiConfig.OWNER_NOTIFICATION_EMAIL, code)
        toast(Lang.t("code_resent"))
    }

    /**
     * ADMIN PASSWORD RECOVERY (v1.0.17, audit fix #1): the PRIMARY
     * admin — and only him — sets a NEW admin password after entering
     * the 6-digit code emailed to the owner mailbox. This is the safe
     * replacement for the removed hardcoded-constant backdoor: no
     * constant opens the admin anymore, and co-admins never see this
     * flow (their unlock screen offers their own account password /
     * Gmail code instead).
     */
    private fun adminRecoveryView(): View {
        val col = column()
        val back = darkBtn("← " + Lang.t("tab_account")); back.setOnClickListener { showTab("account") }
        col.addView(back)
        val c = card()
        c.addView(tv(Lang.t("admin_recovery_title"), 18f, true))
        c.addView(tv(ApiConfig.OWNER_NOTIFICATION_EMAIL, 14f, true, Color.parseColor("#8A6800")))
        c.addView(tv(Lang.t("admin_recovery_msg"), 13f))
        val codeIn = input(Lang.t("field_code"), numeric = true); c.addView(codeIn)
        val newPwIn = input(Lang.t("field_new_pw")).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        c.addView(passwordRow(newPwIn))
        val btn = goldBtn(Lang.t("btn_reset"))
        btn.setOnClickListener {
            val np = newPwIn.text.toString()
            if (np.length < 6) return@setOnClickListener
            if (!checkAdminRecoveryCode(codeIn.text.toString().trim())) {
                toast(Lang.t("code_wrong")); return@setOnClickListener
            }
            Store.adminPwHash = saltedHash(np)
            Store.adminRecoveryJson = null
            Store.setSession(
                ApiConfig.OWNER_NOTIFICATION_EMAIL, Lang.t("founder_name"), "admin")
            Store.rememberAccount(ApiConfig.OWNER_NOTIFICATION_EMAIL)
            toast(Lang.t("pw_changed"))
            showTab("account")
        }
        c.addView(btn)
        val resend = darkBtn(Lang.t("resend_code"))
        resend.setOnClickListener { resendAdminRecoveryCode() }
        c.addView(resend)
        col.addView(c)
        return scrollOf(col)
    }

    private fun gmailVerifyView(): View {
        val col = column()
        val back = darkBtn("← " + Lang.t("tab_account")); back.setOnClickListener { showTab("account") }
        col.addView(back)
        val c = card()
        val p = pendingObj()
        c.addView(tv(Lang.t("verify_title"), 18f, true))
        c.addView(tv(Lang.t("verify_msg"), 13f))
        if (p == null) { col.addView(c); return scrollOf(col) }
        val codeIn = input(Lang.t("field_code"), numeric = true); c.addView(codeIn)
        val btn = goldBtn(Lang.t("btn_verify"))
        btn.setOnClickListener {
            if (!checkPendingCode(codeIn.text.toString().trim(), "gmail")) {
                toast(Lang.t("code_wrong")); return@setOnClickListener
            }
            val email = p.optString("email")
            Store.pendingJson = null
            Store.rememberAccount(email)
            val user = Store.findUser(email)
            if (user != null) {
                // ONE GMAIL = ONE ACCOUNT: an existing account is signed
                // in — a second account for the same Gmail is never created.
                // Session persisted atomically (v1.0.18, item K).
                val r = user.optString("role")
                if (Store.isAdminEmail(email)) {
                    // SECOND ADMIN: listed emails get a full admin session
                    // (here: via the Gmail verification-code flow).
                    Store.setSession(email, user.optString("name"), "admin")
                    toast(Lang.t("welcome"))
                    showTab("account")
                } else if (r == "trader" || r == "buyer") {
                    Store.setSession(email, user.optString("name"), r)
                    toast(Lang.t("welcome"))
                    showTab("account")
                } else {
                    Store.setSession(email, user.optString("name"), null)
                    showRaw(roleChoiceView())
                }
            } else {
                // No account for this Gmail yet: finish creating it here —
                // the role (بائع/مشتري) is asked ONCE, at registration.
                showRaw(gmailRegisterView(email))
            }
        }
        c.addView(btn)
        c.addView(resendCodeBtn())
        col.addView(c)
        return scrollOf(col)
    }

    /** Gmail-flow registration: name + the one-time role choice. */
    private fun gmailRegisterView(email: String): View {
        val col = column()
        val c = card()
        c.addView(tv(Lang.t("complete_signup"), 18f, true))
        c.addView(tv(email, 14f, true, Color.parseColor("#8A6800")))
        val nameIn = input(Lang.t("field_name")); c.addView(nameIn)
        c.addView(tv(Lang.t("choose_role_title"), 15f, true))
        val roleGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val rbT = darkRadio(Lang.t("role_trader"))
        val rbB = darkRadio(Lang.t("role_buyer"))
        roleGroup.addView(rbT); roleGroup.addView(rbB); roleGroup.check(rbB.id)
        c.addView(roleGroup)
        val btn = goldBtn(Lang.t("btn_signup"))
        btn.setOnClickListener {
            // ONE GMAIL = ONE ACCOUNT — re-checked at submit time.
            if (Store.findUser(email) != null) {
                toast(Lang.t("email_taken")); return@setOnClickListener
            }
            val name = nameIn.text.toString().trim()
                .ifEmpty { email.substringBefore("@") }
            val role = if (roleGroup.checkedRadioButtonId == rbT.id) "trader" else "buyer"
            // Verified by the Gmail code, so no password yet (empty hash);
            // the user can set one later from the Account tab.
            Store.createAccount(name, email, "", role, "")
            // SECOND ADMIN: a freshly registered listed email is admin too.
            // Session persisted atomically (v1.0.18, item K).
            Store.setSession(email, name, if (Store.isAdminEmail(email)) "admin" else role)
            Store.rememberAccount(email)
            toast(Lang.t("welcome"))
            showTab("account")
        }
        c.addView(btn)
        col.addView(c)
        return scrollOf(col)
    }

    /**
     * SQUARE avatar for a user (v1.0.11 — the owner wants square, NOT
     * circular): his profile photo when he set one, otherwise a gold
     * initial-letter square with his name's first letter. Used on the
     * Account profile header, the PUBLIC trust profile and dialogs —
     * the square rendering applies everywhere an avatar appears.
     */
    private fun avatarView(photoRef: String, name: String, sizeDp: Int): View {
        if (photoRef.isNotEmpty()) {
            val iv = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: android.graphics.Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(10).toFloat())
                    }
                }
            }
            loadInto(iv, photoRef)
            return iv
        }
        return tv(name.trim().firstOrNull()?.toString() ?: "👤", sizeDp * 0.42f, true,
            Color.parseColor("#F5D67B")).apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#2A2118"))
                setStroke(dp(1), Color.parseColor("#C99700"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        }
    }

    /**
     * CASH-ON-DELIVERY WARNING (v1.0.10, owner's exact intent): warns
     * against paying the GOODS price to the seller by bank transfer —
     * cash on delivery is safer. Shown on the listing detail (order
     * placement area) and at the top of the released order chat. It is
     * ONLY about the goods price between buyer and seller; the app
     * commission is still paid to the ADMIN by transfer, as before —
     * the wording never touches that flow.
     */
    private fun scamWarningView(): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FDECEA")); cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#C0392B"))
            }
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(0, dp(6), 0, dp(6)) }
        }
        box.addView(tv(Lang.t("scam_warning"), 13f, true, Color.parseColor("#C0392B")))
        return box
    }

    /**
     * EDIT-PROFILE dialog (v1.0.10): the signed-in user changes his
     * profile PHOTO (camera/files), display NAME and PHONE number.
     * Everything is stored on his account record (Store.saveProfile).
     * The phone stays PRIVATE: it is never rendered on the public
     * trust profile or anywhere public — the counterparty of an order
     * sees it only after the admin confirmed the payment and the
     * order was released (the order card's existing rule).
     */
    private fun showEditProfileDialog() {
        val me = Store.sessionEmail ?: return
        val record = Store.findUser(me)
        val curPhoto = record?.optString("photo") ?: ""
        val curName = record?.optString("name")?.takeIf { it.isNotEmpty() }
            ?: Store.sessionName ?: ""
        val nameIn = input(Lang.t("field_name")).apply {
            setText(curName)
        }
        val phoneIn = input(Lang.t("field_phone")).apply {
            setText(record?.optString("phone") ?: "")
            inputType = android.text.InputType.TYPE_CLASS_PHONE
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(12), dp(22), dp(6))
            addView(profilePhotoRow(curPhoto, curName))
            addView(nameIn)
            addView(phoneIn)
            addView(tv(Lang.t("phone_private_note"), 12f, false, Color.parseColor("#8A7B63")))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(Lang.t("edit_profile"))
            .setView(box)
            .setPositiveButton(Lang.t("btn_save"), null)
            .setNegativeButton(Lang.t("btn_cancel"), null)
            .create()
        var savedProfile = false
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = nameIn.text.toString().trim()
                if (name.isEmpty()) { toast(Lang.t("err_fields")); return@setOnClickListener }
                Store.saveProfile(me, name, phoneIn.text.toString().trim(), profileImageRef)
                // The photo changed (replaced or cleared): the old saved
                // crop is now unreferenced — delete it, no orphans.
                if (profileImageRef != curPhoto) deleteCropTemp(curPhoto)
                Store.sessionName = name
                savedProfile = true
                toast(Lang.t("profile_saved"))
                dialog.dismiss()
                showTab("account")
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                // Cancelling with an unsaved new pick deletes its temp crop.
                if (profileImageRef != curPhoto) deleteCropTemp(profileImageRef)
                dialog.dismiss()
            }
        }
        // Dismissing by tapping OUTSIDE or pressing back bypasses the
        // negative button (v1.0.18, audit item H): an unsaved pick's
        // temp crop must be deleted on EVERY unsaved exit path.
        dialog.setOnDismissListener {
            if (!savedProfile && profileImageRef != curPhoto &&
                profileImageRef != profileOrigRef) {
                deleteCropTemp(profileImageRef)
            }
        }
        dialog.show()
    }

    /**
     * PUBLIC TRUST PROFILE (v1.0.10, anti-scam): a READ-ONLY page about
     * another user — avatar, name, role, completed-sales count,
     * completed-purchases count (RELEASED deals only) and member-since.
     * Deliberately NO phone, NO email and NO contact/message button:
     * contact stays exclusively through released orders and their chat,
     * exactly as before. The point (owner's words): people can judge
     * whether this person is real or a scammer before dealing with him.
     */
    private fun publicProfileView(email: String, fallbackName: String, fallbackRole: String): View {
        val col = column()
        val record = Store.findUser(email)
        val name = record?.optString("name")?.takeIf { it.isNotEmpty() }
            ?: fallbackName.ifEmpty { email.substringBefore("@") }
        val roleKey = when {
            Store.isAdminEmail(email) -> "role_admin"
            record?.optString("role") == "trader" || fallbackRole == "trader" -> "role_trader"
            record?.optString("role") == "buyer" || fallbackRole == "buyer" -> "role_buyer"
            else -> "role_buyer"
        }
        col.addView(tv(Lang.t("profile_title"), 20f, true, Color.parseColor("#E8B923")))
        val c = card()
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(avatarView(record?.optString("photo") ?: "", name, 72))
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(12), 0, 0, 0)
        }
        info.addView(tv(name, 19f, true))
        info.addView(tv(Lang.t(roleKey), 14f, true, Color.parseColor("#8A6800")))
        head.addView(info)
        c.addView(head)
        c.addView(tv(String.format(Lang.t("profile_sales"), Store.completedSales(email)), 15f, true))
        c.addView(tv(String.format(Lang.t("profile_purchases"), Store.completedPurchases(email)), 15f, true))
        val since = record?.optLong("ts") ?: 0L
        if (since > 0) {
            val fmt = java.text.SimpleDateFormat("dd/MM/yyyy")
            c.addView(tv(String.format(Lang.t("profile_member_since"), fmt.format(java.util.Date(since))), 13f))
        }
        col.addView(c)
        return scrollOf(col)
    }

    // ---------------- account: Gmail sign-in + orders ----------------
    private fun accountView(): View {
        val col = column()
        val me = Store.sessionEmail
        if (me == null) {
            // IN-APP sign-in — entirely INSIDE the app, no browser is ever
            // opened, and there is NO role picker on this screen:
            //  - the admin is auto-detected (his Gmail + admin password,
            //    checked FIRST by attemptSignIn — no account needed);
            //  - regular users sign in with Gmail + password;
            //  - a user's role (trader/buyer) is asked once, at
            //    registration / first sign-in, and is PERMANENT —
            //    there is no role switching anywhere (v1.0.10).
            // Two buttons: (a) big «تسجيل الدخول» for the typed credentials,
            // (b) «تسجيل الدخول بـ Gmail» opening the in-app account picker.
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
            val mailIn = input(Lang.t("field_gmail")); c.addView(mailIn)
            // Password field — for the admin Gmail this is the admin password.
            val pwIn = input(Lang.t("field_password")).apply {
                inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            c.addView(passwordRow(pwIn))
            // (a) Primary button: big «تسجيل الدخول» for the typed Gmail + password.
            val signInBtn = goldBtn(Lang.t("btn_signin"))
            signInBtn.setOnClickListener {
                attemptSignIn(mailIn.text.toString().trim().lowercase(), pwIn.text.toString())
            }
            c.addView(signInBtn)
            // (b) «تسجيل الدخول بـ Gmail» button (white, Google-style) with
            // the official multicolor Google "G" in a badge beside the label.
            // It opens the IN-APP Gmail account picker, then a 6-digit code
            // is sent to the picked Gmail (see startGmailCodeSignIn).
            val btn = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
                isClickable = true; isFocusable = true
                background = GradientDrawable().apply {
                    setColor(Color.WHITE); cornerRadius = dp(10).toFloat()
                    setStroke(dp(1), Color.parseColor("#C99700"))
                }
                setPadding(dp(14), dp(8), dp(14), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { setMargins(0, dp(6), 0, dp(6)) }
                val badge = ImageView(this@MainActivity).apply {
                    setImageResource(R.drawable.ic_google_g)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setPadding(dp(5), dp(5), dp(5), dp(5))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL; setColor(Color.parseColor("#F5EFE0"))
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
                }
                addView(badge)
                addView(tv(Lang.t("btn_gmail"), 15f, true, Color.parseColor("#1D1710")).apply {
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                        .apply { marginStart = dp(10) }
                })
            }
            btn.setOnClickListener {
                // Typed Gmail -> straight to the verification-code flow;
                // empty field -> open the in-app account picker first.
                val typed = mailIn.text.toString().trim().lowercase()
                if (typed.contains("@") && typed.contains(".")) startGmailCodeSignIn(typed)
                else showGmailPicker(mailIn, pwIn)
            }
            c.addView(btn)
            val forgot = darkBtn(Lang.t("forgot_pw"))
            forgot.setOnClickListener { showRaw(forgotView()) }
            c.addView(forgot)
            col.addView(c)
            col.addView(signupCard())
            // Manual update check is reachable signed-out too (v1.0.9).
            val updCard = card()
            val updBtn2 = darkBtn(Lang.t("update_check_btn"))
            updBtn2.setOnClickListener { manualUpdateCheck(updBtn2) }
            updCard.addView(updBtn2)
            col.addView(updCard)
            return scrollOf(col)
        }

        // The persisted session role is reconciled with the LIVE admins
        // list (v1.0.15): a removed co-admin is demoted immediately, and
        // a listed co-admin with a stale persisted role is promoted —
        // so the header badge below («صاحب التطبيق (أدمن)») and the
        // panel always agree. (Also runs in showTab before every render.)
        reconcileAdminSessionRole()

        // ROLE-LESS EXISTING ACCOUNT (v1.0.17, audit fix #15): a signed-in
        // non-admin session with NO role (e.g. a demoted co-admin whose
        // record never carried one) gets the one-time role choice HERE —
        // never the dead header-only state the audit found. Picking a
        // role persists it on the account (applyRole), so this shows
        // exactly once.
        if (Store.sessionRole == null && !isAdminSession()) {
            return roleChoiceView()
        }

        // PROFILE CARD (v1.0.11 — owner's layout): the photo ALONE,
        // CENTERED, SQUARE and LARGE; directly under it the NAME
        // (registration/profile name), under that the EMAIL, under
        // that the ROLE — all centered. Editing is a small PENCIL
        // icon at the card's TOP CORNER (end side: left in Arabic,
        // right in LTR) — there is NO big edit button anymore.
        // The role is PERMANENT — chosen once at registration — so
        // there is NO «تغيير الدور» button anywhere (owner's decision).
        val myRecord = Store.findUser(me)
        val myName = myRecord?.optString("name")?.takeIf { it.isNotEmpty() }
            ?: Store.sessionName ?: ""
        val profile = card()
        val frame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val pCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val avatar = avatarView(myRecord?.optString("photo") ?: "", myName, 150)
        avatar.layoutParams = LinearLayout.LayoutParams(dp(150), dp(150)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setMargins(0, dp(4), 0, dp(6))
        }
        pCol.addView(avatar)
        fun centeredTv(text: String, size: Float, bold: Boolean, color: Int): TextView =
            tv(text, size, bold, color).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        pCol.addView(centeredTv(myName, 20f, true, Color.parseColor("#1D1710")))
        pCol.addView(centeredTv(me, 14f, false, Color.parseColor("#1D1710")))
        pCol.addView(centeredTv(when (Store.sessionRole) {
            "trader" -> Lang.t("role_trader")
            "admin" -> Lang.t("role_admin")
            "buyer" -> Lang.t("role_buyer")
            else -> Lang.t("choose_role_title")
        }, 14f, true, Color.parseColor("#8A6800")))
        frame.addView(pCol)
        val pencil = Button(this).apply {
            text = "✏️"; textSize = 15f
            minWidth = 0; minimumWidth = 0
            setPadding(dp(9), dp(5), dp(9), dp(5))
            contentDescription = Lang.t("edit_profile")
            background = GradientDrawable().apply {
                setColor(Color.WHITE); cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#C99700"))
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { gravity = Gravity.TOP or Gravity.END }
            setOnClickListener { showEditProfileDialog() }
        }
        frame.addView(pencil)
        profile.addView(frame)
        col.addView(profile)

        // ORDER STATS directly under the profile card (v1.0.14 — moved
        // UP from the bottom of the tab): period chips + the purchases /
        // incoming count rows; tapping a row opens the full list.
        col.addView(ordersStatsBlock(me))

        // ADMIN SESSION (owner decision update, v1.0.18 — supersedes
        // the v1.0.17 primary-only restriction): app-wide collected-
        // commission totals are visible to ANY live admin session —
        // the primary AND his co-admins, who the owner has decided get
        // everything in the app. The gate is STRICTLY isAdminSession()
        // (checked live against the admins list): the seeded seller
        // account and every non-admin remain excluded — the v1.0.17
        // leak to the seeded seller stays closed. Same gate in the
        // panel's profits block.
        if (isAdminSession()) {
            val releasedOrders = Store.all("orders").filter { it.optString("status") == "RELEASED" }
            val collected = releasedOrders.sumOf { it.optDouble("commission") }
            val ownerCard = card()
            ownerCard.addView(tv(Lang.t("owner_panel"), 17f, true, Color.parseColor("#8A6800")))
            ownerCard.addView(tv(Lang.t("owner_collected") + " " + money(collected), 15f, true))
            ownerCard.addView(tv(Lang.t("owner_deals") + " " + releasedOrders.size, 13f))
            col.addView(ownerCard)
        }

        // ADMIN (owner): payment methods, password change, all-orders dashboard.
        if (isAdminSession()) {
            col.addView(adminPanel())
        }

        // ACTION ICONS ROW at the VERY BOTTOM of the tab (v1.0.11 order;
        // moved to the bottom in v1.0.14; each action is its OWN
        // icon+label button):
        // 1) 🔑 «تغيير كلمة السر» — opens showChangePasswordDialog();
        //    the form NEVER sits open in this tab.
        // 2) 🔄 «التحديثات» — manual update check (v1.0.9; label shortened
        //    in v1.0.14): always reports visibly, no silent path.
        // 3) 🚪 «تسجيل الخروج» — LAST.
        // All three share ONE FIXED height and the label stays on ONE
        // line (ellipsized, never wrapped), so the row is perfectly
        // even — the old two-line updates label grew the middle button.
        val actions = card()
        val actRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun actBtn(icon: String, label: String): Button = Button(this).apply {
            text = icon + "\n" + label; textSize = 13f
            setTextColor(Color.parseColor("#F5D67B"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2A2118")); cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(6), dp(8), dp(6), dp(8))
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                0, dp(64), 1f)
                .apply { setMargins(dp(3), dp(2), dp(3), dp(2)) }
        }
        if (Store.sessionRole != "admin") {
            val pwBtn = actBtn("🔑", Lang.t("change_pw_user"))
            pwBtn.setOnClickListener { showChangePasswordDialog() }
            actRow.addView(pwBtn)
        }
        val updBtn = actBtn("🔄", Lang.t("update_check_btn"))
        updBtn.setOnClickListener { manualUpdateCheck(updBtn) }
        actRow.addView(updBtn)
        val outBtn = actBtn("🚪", Lang.t("btn_signout"))
        outBtn.setOnClickListener { Store.signOut(); showTab("account") }
        actRow.addView(outBtn)
        actions.addView(actRow)
        col.addView(actions)

        // BIG «🔑 تغيير كلمة السر» on its OWN row at the VERY BOTTOM —
        // ADMIN sessions only (v1.0.15, owner request): the row above
        // deliberately carries no compact 🔑 for admins (only 🔄/🚪, as
        // in the owner's screenshot), so admins get the change-password
        // action here instead — full-width, alone, same fixed height
        // and the same dark/gold icon-above-label look as actBtn.
        // Password target by session: PRIMARY admin -> THE admin
        // password (showAdminChangePasswordDialog — same store and
        // validation as the panel's admin-password card); co-admin ->
        // his OWN account password (showChangePasswordDialog).
        if (isAdminSession()) {
            val pwCard = card()
            val bigPwBtn = Button(this).apply {
                text = "🔑\n" + Lang.t("change_pw_user"); textSize = 13f
                setTextColor(Color.parseColor("#F5D67B"))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#2A2118")); cornerRadius = dp(10).toFloat()
                }
                setPadding(dp(6), dp(8), dp(6), dp(8))
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(64))
                    .apply { setMargins(dp(3), dp(2), dp(3), dp(2)) }
            }
            bigPwBtn.setOnClickListener {
                if (!isAdminSession()) return@setOnClickListener
                if (isPrimaryAdminSession()) showAdminChangePasswordDialog()
                else showChangePasswordDialog()
            }
            pwCard.addView(bigPwBtn)
            col.addView(pwCard)
        }
        return scrollOf(col)
    }

    /** Selected stats period (days) for the Account-tab order counts. */
    private var statsPeriodDays = 30

    /**
     * COMPACT ORDER STATS (v1.0.11, owner request): period chips
     * «الأسبوع | الشهر | السنة» (default الشهر) and two small tappable
     * rows — «مشترياتي: N» (orders where I am the buyer) and «طلبات
     * واردة (بائع): N» (RELEASED orders where I am the seller, the
     * same set the old inline list showed) — N counting only orders
     * inside the selected period. Tapping a row opens the FULL list.
     */
    private fun ordersStatsBlock(me: String): View {
        val box = card()
        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((days, key) in listOf(
            7 to "stats_week", 30 to "stats_month", 365 to "stats_year")) {
            val selected = days == statsPeriodDays
            chips.addView(Button(this).apply {
                text = Lang.t(key); textSize = 14f
                setTextColor(if (selected) Color.WHITE else Color.parseColor("#F5D67B"))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (selected) "#C99700" else "#2A2118"))
                    cornerRadius = dp(10).toFloat()
                }
                setPadding(dp(8), dp(8), dp(8), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { setMargins(dp(3), dp(2), dp(3), dp(6)) }
                setOnClickListener { statsPeriodDays = days; showTab("account") }
            })
        }
        box.addView(chips)
        val cutoff = System.currentTimeMillis() - statsPeriodDays.toLong() * 86_400_000L
        val purchases = Store.all("orders").count {
            it.optString("buyerEmail") == me && it.optLong("ts") >= cutoff
        }
        val incoming = Store.all("orders").count {
            it.optString("sellerEmail") == me && it.optString("status") == "RELEASED" &&
                it.optLong("ts") >= cutoff
        }
        val pRow = darkBtn(String.format(Lang.t("stats_purchases"), purchases)).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(0, dp(4), 0, dp(4)) }
        }
        pRow.setOnClickListener { showRaw(ordersListView(mine = true)) }
        box.addView(pRow)
        val iRow = darkBtn(String.format(Lang.t("stats_incoming"), incoming)).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(0, dp(4), 0, dp(4)) }
        }
        iRow.setOnClickListener { showRaw(ordersListView(mine = false)) }
        box.addView(iRow)
        return box
    }

    /**
     * FULL orders list for one side, opened from the compact stats
     * rows — exactly the sets the Account tab used to render inline:
     * my orders in every status; incoming only RELEASED (held orders
     * stay completely invisible to the seller).
     */
    private fun ordersListView(mine: Boolean): View {
        val me = Store.sessionEmail ?: return column()
        val col = column()
        col.addView(tv(Lang.t(if (mine) "my_orders" else "incoming_orders"),
            18f, true, Color.parseColor("#E8B923")))
        val orders = Store.all("orders").filter {
            if (mine) it.optString("buyerEmail") == me
            else it.optString("sellerEmail") == me && it.optString("status") == "RELEASED"
        }
        if (orders.isEmpty()) col.addView(tv(Lang.t("no_orders"), 13f, false, Color.WHITE))
        orders.reversed().forEach { col.addView(orderCard(it, mine)) }
        return scrollOf(col)
    }

    // ---------------- direct order opening (v1.0.21) ----------------
    // The payment/transfer flow used to be reachable ONLY by digging:
    // Account tab → stats row → orders list → the order's card — and
    // notifications (in-app and system) were dead ends that never led
    // to the transfer screen at all. These helpers give every payment
    // notification ONE destination: the order itself, rendered exactly
    // as in the lists (buyer card with the payment section + proof
    // form, or the admin's proof-review card).

    /** Single-order screen for a party (buyer or seller): the very
     *  same [orderCard] the orders list renders, alone in a scroll. */
    private fun orderDetailView(orderId: String, mine: Boolean): View {
        val col = column()
        val o = Store.find("orders", orderId)
        if (o == null) {
            col.addView(tv(Lang.t("no_orders"), 13f, false, Color.WHITE))
        } else {
            col.addView(orderCard(o, mine))
        }
        return scrollOf(col)
    }

    /** Single-order screen for an admin: the [adminOrderCard] with
     *  the proof details, screenshot and review actions. */
    private fun adminOrderDetailView(orderId: String): View {
        val col = column()
        if (!isAdminSession()) return col
        val o = Store.find("orders", orderId)
        if (o == null) {
            col.addView(tv(Lang.t("no_orders"), 13f, false, Color.WHITE))
        } else {
            col.addView(adminOrderCard(o))
        }
        return scrollOf(col)
    }

    /**
     * Opens ONE order directly (from a notification's «فتح الطلب»
     * button or a system-notification deep link). Routing:
     * [asAdmin] callers (admin notifications, admin deep links) land
     * on the proof-review card when the session is an admin and is
     * NOT the order's buyer — an admin who IS the buyer still needs
     * his payment form, so the buyer card wins for him. A party lands
     * on his own card. Anyone else (signed out, unrelated account)
     * falls back to the notifications tab — an order is never shown
     * to a non-party, non-admin session.
     */
    private fun openOrder(orderId: String, asAdmin: Boolean, returnTab: String = "notifs") {
        val o = Store.find("orders", orderId)
        val me = Store.sessionEmail
        if (o == null || me == null) { showTab("notifs"); return }
        val iAmBuyer = o.optString("buyerEmail") == me
        val iAmSeller = o.optString("sellerEmail") == me
        when {
            asAdmin && isAdminSession() && !iAmBuyer ->
                showRaw(adminOrderDetailView(orderId), returnTab)
            iAmBuyer -> showRaw(orderDetailView(orderId, mine = true), returnTab)
            iAmSeller -> showRaw(orderDetailView(orderId, mine = false), returnTab)
            isAdminSession() -> showRaw(adminOrderDetailView(orderId), returnTab)
            else -> showTab("notifs")
        }
    }

    /** System-notification deep link (Notify.EXTRA_OPEN_ORDER): the
     *  payment-request / proof / pay-reply posts land on the order's
     *  transfer screen instead of the notifications tab (v1.0.21). */
    private fun handleOpenOrderIntent(intent: Intent?) {
        val oid = intent?.getStringExtra(Notify.EXTRA_OPEN_ORDER) ?: return
        if (oid.isEmpty()) return
        openOrder(oid, intent.getBooleanExtra(Notify.EXTRA_OPEN_AS_ADMIN, false))
    }

    /**
     * User change-password DIALOG (v1.0.9, owner request): opened from
     * the compact «🔑 تغيير كلمة السر» button in the Account tab — the
     * form no longer sits open in the tab. Same validation and behavior
     * as the old always-visible card: verify the current password, new
     * password ≥ 6 chars, save as a salted hash, «pw_updated» toast.
     * A failed attempt keeps the dialog open (like the card kept the
     * form), so the positive button is wired after show().
     * (The ADMIN panel's admin-password card is separate and unchanged.)
     */
    private fun showChangePasswordDialog() {
        val me = Store.sessionEmail ?: return
        val oldIn = input(Lang.t("field_old_pw")).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val newIn = input(Lang.t("field_new_pw")).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(12), dp(22), dp(6))
            addView(passwordRow(oldIn))
            addView(passwordRow(newIn))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(Lang.t("change_pw_user"))
            .setView(box)
            .setPositiveButton(Lang.t("btn_save"), null)
            .setNegativeButton(Lang.t("btn_cancel"), null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val stored = Store.findUser(me)?.optString("pwHash") ?: ""
                if (stored.isNotEmpty() && !verifyPasswordHash(oldIn.text.toString(), stored)) {
                    toast(Lang.t("invalid_password")); return@setOnClickListener
                }
                if (newIn.text.toString().length < 6) return@setOnClickListener
                Store.setUserPassword(me, saltedHash(newIn.text.toString()))
                toast(Lang.t("pw_updated"))
                dialog.dismiss()
                showTab("account")
            }
        }
        dialog.show()
    }

    /**
     * ADMIN change-password DIALOG (v1.0.15): opened from the BIG
     * full-width «🔑 تغيير كلمة السر» button at the very bottom of the
     * ADMIN account view. PRIMARY admin only — it changes THE admin
     * password with exactly the panel card's store and validation
     * (Store.checkAdminPassword to verify the current password, a
     * salted hash into Store.adminPwHash, new password ≥ 6 chars,
     * «invalid_admin_pw» / «pw_changed» toasts). Co-admins never reach
     * this dialog: their big button opens showChangePasswordDialog()
     * (their OWN account password) instead. A failed attempt keeps
     * the dialog open, same as the user dialog.
     */
    private fun showAdminChangePasswordDialog() {
        if (!isPrimaryAdminSession()) return
        val oldIn = input(Lang.t("field_old_pw")).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val newIn = input(Lang.t("field_new_pw")).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(12), dp(22), dp(6))
            addView(passwordRow(oldIn))
            addView(passwordRow(newIn))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(Lang.t("change_pw"))
            .setView(box)
            .setPositiveButton(Lang.t("btn_save"), null)
            .setNegativeButton(Lang.t("btn_cancel"), null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (!isPrimaryAdminSession()) return@setOnClickListener
                if (!Store.checkAdminPassword(oldIn.text.toString())) {
                    toast(Lang.t("invalid_admin_pw")); return@setOnClickListener
                }
                val np = newIn.text.toString()
                if (np.length < 6) return@setOnClickListener
                Store.adminPwHash = saltedHash(np)
                toast(Lang.t("pw_changed"))
                dialog.dismiss()
                showTab("account")
            }
        }
        dialog.show()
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
        // The proof form's transaction field, captured so the
        // transfer-status reply («✓ تم التحويل») can shortcut the
        // buyer straight into it (v1.0.16 Part D).
        var proofTxnField: EditText? = null
        when {
            status == "RELEASED" -> {
                c.addView(tv(Lang.t("status_released"), 13f, true, Color.parseColor("#1E8449")))
                if (mine) {
                    // Tapping the counterparty's name opens his PUBLIC
                    // TRUST PROFILE (v1.0.10) — reputation counts only;
                    // the profile itself shows no phone/email.
                    val sellerContact = tv(Lang.t("contact_seller") + " " + o.optString("sellerName") + " (" + o.optString("sellerEmail") + ")", 13f, true)
                    sellerContact.isClickable = true
                    sellerContact.setOnClickListener {
                        showRaw(publicProfileView(
                            o.optString("sellerEmail"), o.optString("sellerName"), "trader"))
                    }
                    c.addView(sellerContact)
                    c.addView(chatButton(o))
                } else {
                    val buyerContact = tv(Lang.t("contact_buyer") + " " + o.optString("buyerName") + " (" + o.optString("buyerEmail") + ")", 13f, true)
                    buyerContact.isClickable = true
                    buyerContact.setOnClickListener {
                        showRaw(publicProfileView(
                            o.optString("buyerEmail"), o.optString("buyerName"), "buyer"))
                    }
                    c.addView(buyerContact)
                    if (o.optString("buyerPhone").isNotEmpty()) {
                        c.addView(tv(Lang.t("field_phone") + ": " + o.optString("buyerPhone"), 13f, true))
                    }
                    val dm = o.optString("deliveryMethod")
                    if (dm.isNotEmpty()) {
                        c.addView(tv(Lang.t("delivery_method") + " " +
                            Lang.t(if (dm == "ship") "delivery_ship" else "delivery_pickup"), 13f))
                    }
                    if (dm == "ship" && o.optString("buyerAddress").isNotEmpty()) {
                        c.addView(tv(Lang.t("field_address") + ": " + o.optString("buyerAddress"), 13f))
                    }
                    c.addView(chatButton(o))
                }
            }
            status == "CANCELLED" -> {
                c.addView(tv(Lang.t("status_cancelled"), 13f, true, Color.parseColor("#C0392B")))
            }
            !mine -> {
                // Non-released orders never reach the seller's lists; if one
                // is rendered anyway, show no details and NO commission.
                c.addView(tv(Lang.t("contact_locked"), 12f))
            }
            // ---- buyer side of the admin-first flow ----
            status == "PENDING_ADMIN" || status == "HELD" -> {
                // Step 1: the ADMIN reviews and accepts first. The seller
                // knows nothing yet and contacts stay locked.
                c.addView(tv(Lang.t("status_pending_admin"), 13f, true, Color.parseColor("#C0392B")))
                c.addView(tv(Lang.t("contact_locked"), 12f))
            }
            status == "PAYMENT_REQUESTED" -> {
                // Step 2: admin accepted → the buyer pays the commission to
                // the admin's account, then submits the payment PROOF.
                c.addView(tv(Lang.t("status_payment_requested"), 13f, true, Color.parseColor("#B9770E")))
                if (o.optString("adminComment").isNotEmpty()) {
                    c.addView(tv(Lang.t("admin_comment_lbl") + " " + o.optString("adminComment"),
                        13f, true, Color.parseColor("#C0392B")))
                }
                // The ONLY place a commission amount is ever shown: the
                // buyer's own payment step for his own order. The block
                // carries the FULL instruction: transfer the exact
                // commission to the account(s) below, then send the
                // screenshot + transaction number + the account/wallet
                // paid from. Methods are read LIVE through the single
                // Store.activePaymentMethods() helper — the same source
                // the admin panel and the notification use.
                c.addView(tv(Lang.t("pay_now_title"), 14f, true, Color.parseColor("#8A6800")))
                c.addView(tv(
                    String.format(Lang.t("pay_instructions_full"), money(o.optDouble("commission"))) +
                        "\n" + Lang.t("commission_rule"),
                    13f, true, Color.parseColor("#8A6800")))
                val methods = Store.activePaymentMethods()
                if (methods.isEmpty()) {
                    c.addView(tv(Lang.t("no_payment_methods"), 12f))
                }
                for (m in methods) {
                    val typeLbl = pmTypeLabel(m.optString("type"))
                    val head = if (typeLbl.isEmpty()) m.optString("name") else typeLbl + " — " + m.optString("name")
                    c.addView(tv(
                        "• " + head + "\n" + m.optString("details") + "\n" + m.optString("instructions"),
                        12f))
                }
                c.addView(tv(Lang.t("pay_instructions_send"), 12f, true, Color.parseColor("#C0392B")))
                // ---- transfer-status reply (v1.0.16 Part D): the
                // buyer answers the admin's payment message right here
                // — transferred / not transferred / promised at a time.
                // The same dialog is also offered on the payment
                // notification itself (notifications tab). ----
                c.addView(tv(Lang.t("pay_reply_btn"), 15f, true))
                val replyLine = tv("", 13f, true, Color.parseColor("#1E8449"))
                val refreshReplyLine = {
                    val f = Store.find("orders", o.optString("id")) ?: o
                    val t = payReplyText(f)
                    replyLine.text = if (t.isEmpty()) "" else
                        String.format(Lang.t("pay_reply_current"), t)
                    replyLine.visibility = if (t.isEmpty()) View.GONE else View.VISIBLE
                }
                refreshReplyLine()
                c.addView(replyLine)
                val replyBtn = darkBtn(Lang.t("pay_reply_btn"))
                replyBtn.setOnClickListener {
                    showPayReplyDialog(o) { reply ->
                        refreshReplyLine()
                        if (reply == "PAID") {
                            // Shortcut: «تم التحويل» drops him straight
                            // into the proof form below.
                            toast(Lang.t("pay_reply_goto_proof"))
                            proofTxnField?.requestFocus()
                        }
                    }
                }
                c.addView(replyBtn)
                // ---- proof submission form ----
                c.addView(tv(Lang.t("proof_title"), 15f, true))
                val txnIn = input(Lang.t("proof_txn")); proofTxnField = txnIn; c.addView(txnIn)
                val payerIn = input(Lang.t("proof_payer")).apply { setText(o.optString("buyerName")) }
                c.addView(payerIn)
                val fromIn = input(Lang.t("proof_from")); c.addView(fromIn)
                c.addView(tv(Lang.t("proof_photo"), 13f, true))
                // Per-order proof state (v1.0.17, audit fix #5): this
                // card's screenshot lives under THIS order's id only.
                val orderId = o.optString("id")
                c.addView(proofPhotoRow(orderId))
                val submit = goldBtn(Lang.t("btn_submit_proof"))
                submit.setOnClickListener {
                    // IDEMPOTENT SUBMIT (v1.0.22): the button disables
                    // on the FIRST tap, so a double-tap can never run
                    // this handler twice; every refusal below
                    // re-enables it (the success path navigates away).
                    // The fresh-state re-check further down is the
                    // second line of defence: a submit that somehow
                    // fires while the order is already PROOF_SUBMITTED
                    // is refused BEFORE any state change or admin
                    // notification can repeat.
                    if (!submit.isEnabled) return@setOnClickListener
                    submit.isEnabled = false
                    val txn = txnIn.text.toString().trim()
                    val payer = payerIn.text.toString().trim()
                    val from = fromIn.text.toString().trim()
                    val shot = proofState(orderId).ref
                    // ALL fields required (v1.0.18, audit item O): the
                    // paid-from account was demanded by the admin's own
                    // instructions but not enforced here.
                    if (txn.isEmpty() || payer.isEmpty() || from.isEmpty() || shot.isEmpty()) {
                        toast(Lang.t("proof_required"))
                        submit.isEnabled = true
                        return@setOnClickListener
                    }
                    // FRESH state re-check inside the handler (v1.0.18,
                    // audit item A): the card was built earlier — the
                    // order may have been cancelled/advanced meanwhile,
                    // and only THIS order's buyer may submit its proof.
                    val freshOrder = Store.find("orders", orderId)
                    if (freshOrder == null ||
                        freshOrder.optString("status") != "PAYMENT_REQUESTED" ||
                        freshOrder.optString("buyerEmail") != Store.sessionEmail) {
                        // Already submitted (v1.0.22): say so plainly
                        // instead of a generic error — and change
                        // NOTHING (no duplicate admin notification,
                        // no duplicate state write).
                        if (freshOrder != null &&
                            freshOrder.optString("buyerEmail") == Store.sessionEmail &&
                            (freshOrder.optString("status") == "PROOF_SUBMITTED" ||
                                freshOrder.optString("status") == "AWAITING")) {
                            toast(Lang.t("proof_already_sent"))
                        } else {
                            toast(Lang.t("generic_error"))
                        }
                        showTab("account")
                        return@setOnClickListener
                    }
                    // NO DUPLICATE TRANSACTION NUMBER (v1.0.22): the
                    // normalized number must not exist on ANY other
                    // order — one transfer pays for one order only.
                    // Blocked BEFORE any state change; the form (and
                    // the picked screenshot) stay intact so the buyer
                    // can correct the number and send again.
                    if (txnUsedByOtherOrder(normalizeTxn(txn), orderId) != null) {
                        toast(Lang.t("proof_txn_used"))
                        submit.isEnabled = true
                        return@setOnClickListener
                    }
                    // NO DUPLICATE SCREENSHOT (v1.0.22): the same
                    // rule for the image itself — byte-identical
                    // proof screenshots (SHA-256 of the stored crop)
                    // may not serve two different orders.
                    if (proofImageUsedByOtherOrder(imageRefHash(shot), orderId) != null) {
                        toast(Lang.t("proof_img_used"))
                        submit.isEnabled = true
                        return@setOnClickListener
                    }
                    // The screenshot is now the ORDER's proof image:
                    // drop the picker state WITHOUT deleting the file.
                    proofStates.remove(orderId)
                    Store.update("orders", o.optString("id")) {
                        it.put("status", "PROOF_SUBMITTED")
                        it.put("proofTxn", txn).put("proofPayer", payer)
                        it.put("proofFrom", from).put("proofImage", shot)
                        // proofAt: the background job's watermark for
                        // the admin's system notification (v1.0.21).
                        it.put("proofAt", System.currentTimeMillis())
                        it.remove("adminComment")
                    }
                    // Proof sent: a promised-transfer reminder (if any)
                    // has served its purpose — cancel it.
                    cancelPayReminder(o.optString("id"))
                    // Carries the order id + kind (v1.0.21): tapping the
                    // notification's «فتح الطلب» lands the admin on this
                    // order's proof-review card — it used to be dead text.
                    Store.notifyAdmins(Lang.t("n_admin_proof") + " " + o.optString("title"),
                        o.optString("id"), "PROOF_SUBMITTED")
                    // Deal-alert email to ALL admins (v1.0.18): proof to review.
                    Mailer.notifyAdmins(
                        "PALLET PRO — Payment proof submitted, review it",
                        "Order: ${o.optString("title")}\n" +
                            "Buyer: ${o.optString("buyerName")} (${o.optString("buyerEmail")})\n" +
                            "Transaction #: $txn · Payer: $payer · Paid from: $from\n" +
                            "Commission (20%): ${money(o.optDouble("commission"))}\n" +
                            "The screenshot is attached to the order inside the app.")
                    toast(Lang.t("proof_submitted_msg"))
                    showTab("account")
                }
                c.addView(submit)
            }
            status == "PROOF_SUBMITTED" || status == "AWAITING" -> {
                // Step 3: proof is with the admin (AWAITING = legacy
                // "transfer sent" from the old flow, same review step).
                c.addView(tv(Lang.t("status_proof_review"), 13f, true, Color.parseColor("#B9770E")))
                if (o.optString("proofTxn").isNotEmpty()) {
                    c.addView(tv(Lang.t("proof_txn") + ": " + o.optString("proofTxn") +
                        " · " + o.optString("proofPayer"), 12f))
                }
                c.addView(tv(Lang.t("contact_locked"), 12f))
            }
            else -> c.addView(tv(Lang.t("contact_locked"), 12f))
        }
        return c
    }

    // ---------------- buyer transfer-status reply (v1.0.16 Part D) ----
    // While his order is PAYMENT_REQUESTED, the buyer can answer the
    // admin's payment-accounts message with «حالة التحويل»: transferred,
    // not transferred, or promised at a chosen time. The reply is stored
    // on the order, shown on the admin's order card, sent to the ADMIN
    // as a notification (+ owner email), and a promised time schedules
    // a device-local reminder for the buyer himself. This is a reply
    // TO THE ADMIN about the commission — never a buyer<->seller
    // channel (Part D1: no side contact exists outside the per-order
    // post-release chat; verified — the only wa.me link in the app is
    // the owner's own developer nav item, chatButton is only ever
    // added on RELEASED cards, and the trust profile has no contact
    // affordance).

    /** Display text for the buyer's stored transfer-status reply. */
    private fun payReplyText(o: JSONObject): String = when (o.optString("payReply")) {
        "PAID" -> Lang.t("pay_reply_val_paid")
        "NOT_PAID" -> Lang.t("pay_reply_val_notpaid")
        "PROMISED" -> String.format(Lang.t("pay_reply_val_promised"), o.optString("payReplyTime"))
        else -> ""
    }

    private fun payReminderIntent(orderId: String): PendingIntent {
        val intent = Intent(this, PayReminderReceiver::class.java).apply {
            action = "com.palletpro.app.PAY_REMINDER"
            putExtra("orderId", orderId)
        }
        return PendingIntent.getBroadcast(this, orderId.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    /** Best-effort device-local reminder at the promised time: an
     *  inexact alarm (no exact-alarm permission requested). Promising
     *  again replaces the previous alarm because the PendingIntent
     *  identity (order id) is stable. */
    private fun schedulePayReminder(orderId: String, atMillis: Long) {
        try {
            val am = getSystemService(AlarmManager::class.java) ?: return
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, payReminderIntent(orderId))
        } catch (e: Exception) { /* best-effort: the reply itself is already stored */ }
    }

    private fun cancelPayReminder(orderId: String) {
        try {
            val am = getSystemService(AlarmManager::class.java) ?: return
            am.cancel(payReminderIntent(orderId))
        } catch (e: Exception) { /* best-effort */ }
    }

    /** Stores the buyer's reply on the order, (re)schedules or cancels
     *  his promise reminder, and reports the reply to the ADMIN
     *  (in-app notification + owner email, like every deal event). */
    private fun setPayReply(o: JSONObject, reply: String, timeStr: String, atMillis: Long) {
        val oid = o.optString("id")
        // IDEMPOTENCY (v1.0.22): the reply dialog can fire twice for
        // ONE intent (a double-tap on a choice, or on the time
        // picker's save). Work from the FRESH order, not the card's
        // stale copy:
        // - No longer PAYMENT_REQUESTED → the reply is meaningless
        //   now (the proof already went in, or the order moved on):
        //   drop it silently, notify nobody.
        // - The stored reply is already EXACTLY this one (same kind,
        //   and for PROMISED the same promised time) → a duplicate
        //   fire: keep the buyer's reminder consistent, but do NOT
        //   store again, do NOT notify or email the admins a second
        //   time — they already hold this exact state.
        // A genuinely CHANGED reply (different kind, or a new
        // promised time) is a correction, not a duplicate: it takes
        // the full path below and the admins see the latest state.
        val freshOrder = Store.find("orders", oid)
        if (freshOrder == null || freshOrder.optString("status") != "PAYMENT_REQUESTED") return
        if (freshOrder.optString("payReply") == reply &&
            (reply != "PROMISED" || freshOrder.optString("payReplyTime") == timeStr)) {
            if (reply == "PROMISED" && atMillis > System.currentTimeMillis()) {
                schedulePayReminder(oid, atMillis)
            } else {
                cancelPayReminder(oid)
            }
            toast(Lang.t("pay_reply_saved"))
            return
        }
        Store.update("orders", oid) {
            it.put("payReply", reply)
            it.put("payReplyTime", timeStr)
            it.put("payReplyAt", atMillis)
            // payReplyTs = when the reply was GIVEN (payReplyAt is the
            // promised clock time / 0): the background job's watermark
            // for the admin's system notification (v1.0.21).
            it.put("payReplyTs", System.currentTimeMillis())
        }
        if (reply == "PROMISED" && atMillis > System.currentTimeMillis()) {
            schedulePayReminder(oid, atMillis)
        } else {
            cancelPayReminder(oid)
        }
        val statusText = when (reply) {
            "PAID" -> Lang.t("pay_reply_val_paid")
            "NOT_PAID" -> Lang.t("pay_reply_val_notpaid")
            else -> String.format(Lang.t("pay_reply_val_promised"), timeStr)
        }
        // Carries the order id + kind (v1.0.21): the admin can jump
        // from this notification straight to the order's card, where
        // the reply (incl. the promised time) is displayed.
        Store.notifyAdmins(
            Lang.t("n_pay_reply_title") + " — " + o.optString("title") + "\n" +
                o.optString("buyerName") + ": " + statusText,
            oid, "PAY_REPLY")
        Mailer.notifyAdmins(
            "PALLET PRO — Buyer transfer status",
            "Order: ${o.optString("title")}\n" +
                "Buyer: ${o.optString("buyerName")} (${o.optString("buyerEmail")})\n" +
                "Transfer status: $statusText")
        toast(Lang.t("pay_reply_saved"))
    }

    /** The «حالة التحويل» reply dialog — the buyer's three choices
     *  while his order is PAYMENT_REQUESTED. [onReply] receives the
     *  stored reply kind ("PAID" / "NOT_PAID" / "PROMISED"). */
    private fun showPayReplyDialog(o: JSONObject, onReply: (String) -> Unit) {
        val items = arrayOf(
            Lang.t("pay_reply_paid"), Lang.t("pay_reply_notpaid"), Lang.t("pay_reply_promised"))
        AlertDialog.Builder(this)
            .setTitle(Lang.t("pay_reply_btn"))
            .setItems(items) { _, which ->
                when (which) {
                    0 -> { setPayReply(o, "PAID", "", 0L); onReply("PAID") }
                    1 -> { setPayReply(o, "NOT_PAID", "", 0L); onReply("NOT_PAID") }
                    else -> showPromiseTimePicker(o, onReply)
                }
            }
            .setNegativeButton(Lang.t("btn_cancel"), null)
            .show()
    }

    /** «🕐 سيتم التحويل في الساعة…»: a 24-hour time picker for the
     *  promised transfer time; a time already past today rolls to
     *  tomorrow so the reminder can still fire. */
    private fun showPromiseTimePicker(o: JSONObject, onReply: (String) -> Unit) {
        val now = java.util.Calendar.getInstance()
        val picker = TimePicker(this).apply {
            setIs24HourView(true)
            hour = now.get(java.util.Calendar.HOUR_OF_DAY)
            minute = now.get(java.util.Calendar.MINUTE)
        }
        AlertDialog.Builder(this)
            .setTitle(Lang.t("pay_reply_pick_time"))
            .setView(picker)
            .setPositiveButton(Lang.t("btn_save")) { _, _ ->
                val cal = java.util.Calendar.getInstance().apply {
                    set(java.util.Calendar.HOUR_OF_DAY, picker.hour)
                    set(java.util.Calendar.MINUTE, picker.minute)
                    set(java.util.Calendar.SECOND, 0)
                    set(java.util.Calendar.MILLISECOND, 0)
                }
                if (cal.timeInMillis <= System.currentTimeMillis()) {
                    cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
                }
                val timeStr = String.format(java.util.Locale.US, "%02d:%02d", picker.hour, picker.minute)
                setPayReply(o, "PROMISED", timeStr, cal.timeInMillis)
                onReply("PROMISED")
            }
            .setNegativeButton(Lang.t("btn_cancel"), null)
            .show()
    }

    /**
     * Chat entry point on a RELEASED order card: opens this order's
     * buyer<->seller thread, with my unread count in the label. The
     * button is only ever added on released orders — before release
     * there is no thread and no contact channel at all.
     */
    private fun chatButton(o: JSONObject): View {
        val me = Store.sessionEmail
        val iAmBuyer = o.optString("buyerEmail") == me
        val unread = Store.chatUnreadCount(me, o.optString("id"))
        val b = goldBtn(Lang.t(if (iAmBuyer) "chat_with_seller" else "chat_with_buyer") +
            if (unread > 0) " ($unread)" else "")
        b.setOnClickListener { showRaw(chatView(o.optString("id"))) }
        return b
    }

    /**
     * PER-ORDER CHAT (v1.0.8): the buyer<->seller conversation attached
     * to ONE order. It unlocks ONLY when the order reaches RELEASED
     * (the admin confirmed the commission payment) — for any other
     * status, or for anyone who is not this order's buyer or seller,
     * this view refuses to build and falls back to the account tab, so
     * before release there is no thread, no contact channel and no
     * identity leak. Messages are plain text (enough to exchange phone
     * numbers, as the owner described), stored in the encrypted
     * "messages" collection. Opening the thread marks the other party's
     * messages read for me; sending stores the message, notifies the
     * other party in-app and attempts a system notification.
     */
    private fun chatView(orderId: String): View {
        val o = Store.find("orders", orderId) ?: return accountView()
        val me = Store.sessionEmail ?: return accountView()
        val iAmBuyer = o.optString("buyerEmail") == me
        val iAmSeller = o.optString("sellerEmail") == me
        if (o.optString("status") != "RELEASED" || (!iAmBuyer && !iAmSeller)) return accountView()
        val otherEmail = if (iAmBuyer) o.optString("sellerEmail") else o.optString("buyerEmail")
        val otherName = if (iAmBuyer) o.optString("sellerName") else o.optString("buyerName")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val head = card()
        head.addView(tv(Lang.t("chat_title") + " — " + o.optString("title"), 16f, true))
        head.addView(tv(
            (if (iAmBuyer) Lang.t("seller") else Lang.t("buyer")) + ": " + otherName, 13f))
        // CASH-ON-DELIVERY WARNING (v1.0.10) at the top of the chat:
        // the goods price is safest paid in cash on delivery — never
        // by bank transfer to the seller.
        head.addView(scamWarningView())
        root.addView(head)

        // ---- message bubbles: mine pushed to the END side, theirs to
        // the START side; sender name + time on every bubble. ----
        val msgsCol = column()
        val msgs = Store.messagesFor(orderId)
        if (msgs.isEmpty()) {
            msgsCol.addView(tv(Lang.t("chat_empty"), 13f, false, Color.parseColor("#F5D67B")))
        }
        val timeFmt = java.text.SimpleDateFormat("dd/MM HH:mm")
        for (m in msgs) {
            val own = m.optString("senderEmail") == me
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { setMargins(dp(10), dp(3), dp(10), dp(3)) }
            }
            val bubble = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (own) "#F5D67B" else "#FFF9EE"))
                    cornerRadius = dp(12).toFloat()
                }
                setPadding(dp(10), dp(6), dp(10), dp(6))
            }
            bubble.addView(tv(m.optString("senderName"), 11f, true, Color.parseColor("#8A6800")))
            bubble.addView(tv(m.optString("text"), 14f))
            bubble.addView(tv(timeFmt.format(java.util.Date(m.optLong("ts"))),
                10f, false, Color.parseColor("#8A7B63")))
            val bubbleLp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 3f)
            val spacerLp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (own) {
                row.addView(View(this), spacerLp)
                row.addView(bubble, bubbleLp)
            } else {
                row.addView(bubble, bubbleLp)
                row.addView(View(this), spacerLp)
            }
            msgsCol.addView(row)
        }
        val scroll = ScrollView(this).apply {
            addView(msgsCol)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(scroll)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }

        // ---- input row: message field + send button ----
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(10))
        }
        val msgIn = input(Lang.t("chat_hint"))
        msgIn.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .apply { setMargins(0, dp(4), dp(6), dp(4)) }
        inputRow.addView(msgIn)
        val send = goldBtn(Lang.t("btn_send_msg"))
        send.setOnClickListener {
            val text = msgIn.text.toString().trim()
            if (text.isEmpty()) return@setOnClickListener
            Store.add("messages", JSONObject()
                .put("orderId", orderId)
                .put("senderEmail", me)
                .put("senderName", Store.sessionName ?: "")
                .put("text", text))
            Store.notify(otherEmail, Lang.t("n_chat_message") + " " + o.optString("title"))
            // No system notification for the SENDER's own message
            // (v1.0.18, audit item D) — the in-app record above is for
            // the other party; the sender is already looking at the chat.
            showRaw(chatView(orderId))
        }
        inputRow.addView(send)
        root.addView(inputRow)

        // Opening the thread reads everything the other party sent me.
        Store.markChatRead(me, orderId)
        return root
    }

    // ---------------- admin (owner) panel ----------------
    private fun pmTypeLabel(type: String): String = when (type) {
        "bank" -> Lang.t("pm_type_bank")
        "transfer" -> Lang.t("pm_type_transfer")
        "paypal" -> Lang.t("pm_type_paypal")
        "cash" -> Lang.t("pm_type_cash")
        else -> ""
    }

    /**
     * ALL currently active payment methods as one text block (type —
     * name, details, instructions), read FRESH from the store through
     * the single Store.activePaymentMethods() helper. Used by the
     * stage-1 confirmation dialog and the payment-request notification,
     * so what the admin confirms is exactly what the buyer receives.
     */
    private fun payInfoText(): String {
        val methods = Store.activePaymentMethods()
        if (methods.isEmpty()) return Lang.t("no_payment_methods")
        return methods.joinToString("\n—\n") { m ->
            val typeLbl = pmTypeLabel(m.optString("type"))
            (if (typeLbl.isEmpty()) "" else typeLbl + " — ") + m.optString("name") +
                "\n" + m.optString("details") + "\n" + m.optString("instructions")
        }
    }

    /**
     * Single source of truth for ADMIN-ONLY UI and actions (v1.0.7
     * security fix + second-admin feature): a session is an admin session
     * when the signed-in email is in the ADMINS LIST (Store.adminEmails —
     * the primary owner Gmail plus any co-admins he added). This is
     * consulted LIVE at render/action time, so adding or removing a
     * co-admin takes effect immediately, and buyer/trader emails can
     * never satisfy it. Sign-in paths also promote listed emails to
     * sessionRole = "admin" (see attemptSignIn / gmailVerifyView).
     */
    private fun isAdminSession(): Boolean =
        Store.sessionEmail != null && Store.isAdminEmail(Store.sessionEmail)

    /**
     * PRIMARY-admin-only: changing THE admin password and the
     * sending-mailbox setup are reserved to the owner account
     * (palletpro.france@gmail.com) as account-takeover protections —
     * co-admins never get them, whatever other grants they hold. The
     * admins list itself follows its own rule (canManageAdminsSession).
     */
    private fun isPrimaryAdminSession(): Boolean =
        isAdminSession() &&
            Store.sessionEmail == ApiConfig.OWNER_NOTIFICATION_EMAIL

    /**
     * ADMINS-section access (owner's final model): the PRIMARY admin
     * always; a co-admin ONLY with the «يقدر يضيف أدمن» grant
     * (Store.canManageAdmins, default OFF). With the grant OFF, a
     * co-admin's panel shows no trace that any other admin exists.
     * Every other panel capability (deals/confirm, content, payment
     * methods, market prices, notifications) is an OPERATIONAL
     * permission open to all admins via isAdminSession().
     */
    private fun canManageAdminsSession(): Boolean =
        isAdminSession() && Store.canManageAdmins(Store.sessionEmail)

    private fun adminPanel(): View {
        // Hard gate: a non-admin session gets NOTHING from this panel —
        // no profits, no admin password change, no mail setup, no payment
        // methods, no deals, no content management.
        if (!isAdminSession()) return column()
        val col = column()
        col.addView(tv(Lang.t("admin_panel"), 19f, true, Color.parseColor("#E8B923")))
        // Read-only: the mailbox that receives owner notifications + sends
        // codes. Shown ONLY to the primary: the address is the primary's
        // own identity and belongs to the primary-only mail setup, so a
        // co-admin's panel carries no trace of it.
        if (isPrimaryAdminSession()) {
            col.addView(tv(Lang.t("admin_mailbox") + " " + ApiConfig.OWNER_NOTIFICATION_EMAIL, 12f))
        }

        // --- PROFITS — ADMIN SESSION (owner decision update,
        // v1.0.18, superseding the v1.0.17 primary-only rule): the
        // owner decided co-admins get EVERYTHING in the app, profit
        // totals included, so the block renders for any live admin
        // session — gated STRICTLY on isAdminSession(), exactly like
        // the Account owner card. Non-admins (including the seeded
        // seller) never reach this panel at all. ---
        if (isAdminSession()) {
            val allOrdersForProfit = Store.all("orders")
            val releasedForProfit = allOrdersForProfit.filter { it.optString("status") == "RELEASED" }
            val pendingForProfit = allOrdersForProfit.filter {
                it.optString("status") in listOf("PENDING_ADMIN", "PAYMENT_REQUESTED", "PROOF_SUBMITTED", "HELD", "AWAITING")
            }
            val profits = card()
            profits.addView(tv(Lang.t("profits_title"), 16f, true, Color.parseColor("#8A6800")))
            profits.addView(tv(
                Lang.t("owner_collected") + " " + money(releasedForProfit.sumOf { it.optDouble("commission") }),
                15f, true))
            profits.addView(tv(Lang.t("owner_deals") + " " + releasedForProfit.size, 13f))
            profits.addView(tv(
                Lang.t("profit_pending") + " " + money(pendingForProfit.sumOf { it.optDouble("commission") }),
                13f))
            col.addView(profits)
        }

        // --- CHANGE ADMIN PASSWORD — prominent section at the TOP of the
        // panel (first thing after the profits summary, impossible to miss):
        // current password + new password (both with eye toggles) and a gold
        // save button. The stored value stays a salted hash in the encrypted
        // store (Store.adminPwHash). ---
        // OWNER-ONLY section: co-admins never see the admin-password change.
        if (isPrimaryAdminSession()) {
        val pwTop = card()
        pwTop.addView(tv(Lang.t("change_pw"), 18f, true, Color.parseColor("#8A6800")))
        val curPwIn = input(Lang.t("field_old_pw")).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        pwTop.addView(passwordRow(curPwIn))
        val newPwInTop = input(Lang.t("field_new_pw")).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        pwTop.addView(passwordRow(newPwInTop))
        val savePwBtn = goldBtn(Lang.t("btn_save_new_pw"))
        savePwBtn.setOnClickListener {
            if (!isPrimaryAdminSession()) return@setOnClickListener
            if (!Store.checkAdminPassword(curPwIn.text.toString())) {
                toast(Lang.t("invalid_admin_pw")); return@setOnClickListener
            }
            val np = newPwInTop.text.toString()
            if (np.length < 6) return@setOnClickListener
            Store.adminPwHash = saltedHash(np)
            toast(Lang.t("pw_changed"))
            showTab("account")
        }
        pwTop.addView(savePwBtn)
        col.addView(pwTop)
        }

        // --- SENDING-MAILBOX SETUP (v1.0.6): the Gmail + App Password that
        // send ALL verification codes and owner notifications by REAL email.
        // Stored ONLY in the encrypted store (Store.mailUser /
        // Store.mailAppPassword) — never in code or plaintext. ---
        // OWNER-ONLY section: co-admins never see the mail setup.
        if (isPrimaryAdminSession()) {
        val mailCard = card()
        mailCard.addView(tv(Lang.t("mail_settings"), 18f, true, Color.parseColor("#8A6800")))
        mailCard.addView(tv(
            if (Mailer.isConfigured()) Lang.t("mail_status_on") else Lang.t("mail_status_off"),
            13f, true, Color.parseColor(if (Mailer.isConfigured()) "#1E8449" else "#C0392B")))
        val mailUserIn = input(Lang.t("mail_user")).apply {
            setText(Store.mailUser ?: "")
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        mailCard.addView(mailUserIn)
        val mailPwIn = input(
            if (Store.mailAppPassword.isNullOrEmpty()) Lang.t("mail_app_pw") else Lang.t("mail_app_pw_saved")
        ).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        mailCard.addView(passwordRow(mailPwIn))
        val saveMail = goldBtn(Lang.t("btn_save_mail"))
        saveMail.setOnClickListener {
            if (!isPrimaryAdminSession()) return@setOnClickListener
            val u = mailUserIn.text.toString().trim().lowercase()
            if (u.contains("@")) Store.mailUser = u
            val p = mailPwIn.text.toString().trim()
            if (p.isNotEmpty()) Store.mailAppPassword = p.replace(" ", "")
            toast(Lang.t("mail_saved"))
            showTab("account")
        }
        mailCard.addView(saveMail)
        val testMail = darkBtn(Lang.t("btn_test_mail"))
        testMail.setOnClickListener {
            if (!isPrimaryAdminSession()) return@setOnClickListener
            // Save first (same rules as the save button) so the test uses
            // exactly what the admin just typed.
            val u = mailUserIn.text.toString().trim().lowercase()
            if (u.contains("@")) Store.mailUser = u
            val p = mailPwIn.text.toString().trim()
            if (p.isNotEmpty()) Store.mailAppPassword = p.replace(" ", "")
            if (!Mailer.isConfigured()) {
                toast(Lang.t("mail_not_configured")); return@setOnClickListener
            }
            toast(Lang.t("mail_test_sending"))
            Thread {
                val (ok, err) = Mailer.sendTestEmail()
                runOnUiThread {
                    toast(if (ok) Lang.t("mail_test_ok")
                        else Lang.t("mail_test_failed") + " " + (err ?: ""))
                }
            }.start()
        }
        mailCard.addView(testMail)
        col.addView(mailCard)
        }

        // --- ADMINS: who else gets a full admin session. Access rule
        // (owner's FINAL model): the PRIMARY admin always; a co-admin
        // ONLY when the primary granted him «يقدر يضيف أدمن»
        // (canManageAdmins, default OFF — without it he sees NO trace
        // of this section, of the «المالك الأساسي» tag, or of any
        // fellow admin, exactly like a sole admin's panel). Even WITH
        // the grant: the primary's row is never rendered to a co-admin
        // (he manages OTHER co-admins only, never himself), and the
        // grant toggles are visible/changeable ONLY to the primary.
        // THE admin password and the mail setup above stay primary-only
        // regardless — account-takeover protections. ---
        if (canManageAdminsSession()) {
            val primaryViewer = isPrimaryAdminSession()
            val myEmail = Store.sessionEmail ?: ""
            val adminsCard = card()
            adminsCard.addView(tv(Lang.t("admins_title"), 18f, true, Color.parseColor("#8A6800")))
            for (a in Store.adminEmails) {
                val isPrimaryRow = a == ApiConfig.OWNER_NOTIFICATION_EMAIL
                if (isPrimaryRow && !primaryViewer) continue // primary is INVISIBLE to co-admins
                val rowBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                row.addView(tv(a, 13f, true).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                if (isPrimaryRow) {
                    row.addView(tv(Lang.t("admin_primary_tag"), 11f, true,
                        Color.parseColor("#8A6800")))
                } else if (a != myEmail) {
                    val rm = darkBtn("✕")
                    rm.setOnClickListener {
                        if (!canManageAdminsSession()) return@setOnClickListener
                        if (a == Store.sessionEmail) return@setOnClickListener
                        Store.removeAdminEmail(a)
                        toast(Lang.t("admin_removed"))
                        showTab("account")
                    }
                    row.addView(rm)
                }
                rowBox.addView(row)
                if (primaryViewer && !isPrimaryRow) {
                    // «يقدر يضيف أدمن» grant toggle — ONLY the primary
                    // ever sees or changes it.
                    val grant = CheckBox(this).apply {
                        text = Lang.t("admin_can_manage")
                        setTextColor(Color.parseColor("#1D1710"))
                        textSize = 13f
                        isChecked = Store.canManageAdmins(a)
                        setOnCheckedChangeListener { _, checked ->
                            if (!isPrimaryAdminSession()) return@setOnCheckedChangeListener
                            Store.setCanManageAdmins(a, checked)
                        }
                    }
                    rowBox.addView(grant)
                }
                adminsCard.addView(rowBox)
            }
            val newAdminIn = input(Lang.t("field_gmail")); adminsCard.addView(newAdminIn)
            val addAdminBtn = goldBtn(Lang.t("btn_add_admin"))
            addAdminBtn.setOnClickListener {
                if (!canManageAdminsSession()) return@setOnClickListener
                val e = newAdminIn.text.toString().trim().lowercase()
                if (!e.contains("@") || !e.contains(".")) {
                    toast(Lang.t("invalid_gmail")); return@setOnClickListener
                }
                if (Store.isAdminEmail(e)) {
                    toast(Lang.t("admin_exists")); return@setOnClickListener
                }
                Store.addAdminEmail(e)
                toast(Lang.t("admin_added"))
                showTab("account")
            }
            adminsCard.addView(addAdminBtn)
            col.addView(adminsCard)
        }

        // --- MARKET PRICES (any admin — an OPERATIONAL permission, so
        // co-admins included): the home screen's reference price table
        // is data-driven; each row's label + min € + max € is edited
        // here, rows can be added and deleted. Saving a seeded row
        // stores its label as the free text shown in the field (what
        // the admin sees is what gets saved). ---
        val mpCard = card()
        mpCard.addView(tv(Lang.t("market_prices_title"), 16f, true, Color.parseColor("#8A6800")))
        for (row in Store.marketPrices()) {
            val rid = row.optString("id")
            val curLabel = row.optString("labelKey").takeIf { it.isNotEmpty() }
                ?.let { Lang.t(it) } ?: row.optString("label")
            val labelIn = input(Lang.t("mp_label")).apply { setText(curLabel) }
            mpCard.addView(labelIn)
            val minIn = input(Lang.t("mp_min"), numeric = true).apply {
                setText(fmtPrice(row.optDouble("min"))) }
            mpCard.addView(minIn)
            val maxIn = input(Lang.t("mp_max"), numeric = true).apply {
                setText(fmtPrice(row.optDouble("max"))) }
            mpCard.addView(maxIn)
            val mpBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val mpSave = goldBtn(Lang.t("btn_save"))
            mpSave.setOnClickListener {
                if (!isAdminSession()) return@setOnClickListener
                val lb = labelIn.text.toString().trim()
                val mn = minIn.text.toString().toDoubleOrNull()
                val mx = maxIn.text.toString().toDoubleOrNull()
                if (lb.isEmpty() || mn == null || mx == null) {
                    toast(Lang.t("err_fields")); return@setOnClickListener
                }
                Store.update("market_prices", rid) {
                    it.put("label", lb).put("labelKey", "").put("min", mn).put("max", mx)
                }
                toast(Lang.t("saved_msg")); showTab("account")
            }
            mpBtns.addView(mpSave)
            val mpDel = darkBtn(Lang.t("btn_delete"))
            mpDel.setOnClickListener {
                if (!isAdminSession()) return@setOnClickListener
                Store.remove("market_prices", rid)
                toast(Lang.t("deleted_msg")); showTab("account")
            }
            mpBtns.addView(mpDel)
            mpCard.addView(mpBtns)
        }
        val mpNewLabel = input(Lang.t("mp_label")); mpCard.addView(mpNewLabel)
        val mpNewMin = input(Lang.t("mp_min"), numeric = true); mpCard.addView(mpNewMin)
        val mpNewMax = input(Lang.t("mp_max"), numeric = true); mpCard.addView(mpNewMax)
        val mpAdd = goldBtn(Lang.t("mp_add"))
        mpAdd.setOnClickListener {
            if (!isAdminSession()) return@setOnClickListener
            val lb = mpNewLabel.text.toString().trim()
            val mn = mpNewMin.text.toString().toDoubleOrNull()
            val mx = mpNewMax.text.toString().toDoubleOrNull()
            if (lb.isEmpty() || mn == null || mx == null) {
                toast(Lang.t("err_fields")); return@setOnClickListener
            }
            Store.add("market_prices", JSONObject()
                .put("label", lb).put("min", mn).put("max", mx))
            toast(Lang.t("saved_msg")); showTab("account")
        }
        mpCard.addView(mpAdd)
        col.addView(mpCard)

        // --- payment methods CRUD (stored encrypted; buyer sees active ones) ---
        val pm = card()
        pm.addView(tv(Lang.t("payment_methods"), 16f, true))
        for (m in Store.all("payment_methods")) {
            val active = m.optBoolean("active", true)
            val mType = pmTypeLabel(m.optString("type"))
            pm.addView(tv(
                (if (mType.isEmpty()) "" else mType + " — ") + m.optString("name") +
                    " — " + if (active) Lang.t("pm_active") else Lang.t("pm_inactive"),
                14f, true))
            pm.addView(tv(m.optString("details") + "\n" + m.optString("instructions"), 12f))
            val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val tog = darkBtn(if (active) Lang.t("pm_deactivate") else Lang.t("pm_activate"))
            tog.setOnClickListener {
                if (!isAdminSession()) return@setOnClickListener
                Store.update("payment_methods", m.optString("id")) { it.put("active", !active) }
                showTab("account")
            }
            val del = darkBtn(Lang.t("pm_delete"))
            del.setOnClickListener {
                if (!isAdminSession()) return@setOnClickListener
                Store.remove("payment_methods", m.optString("id"))
                showTab("account")
            }
            btns.addView(tog); btns.addView(del)
            pm.addView(btns)
        }
        // Payment-account TYPE: bank account / transfer number / PayPal / cash.
        pm.addView(tv(Lang.t("pm_type"), 14f, true))
        val pmTypeGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val pmRbBank = darkRadio(Lang.t("pm_type_bank"))
        val pmRbTransfer = darkRadio(Lang.t("pm_type_transfer"))
        val pmRbPaypal = darkRadio(Lang.t("pm_type_paypal"))
        val pmRbCash = darkRadio(Lang.t("pm_type_cash"))
        pmTypeGroup.addView(pmRbBank); pmTypeGroup.addView(pmRbTransfer)
        pmTypeGroup.addView(pmRbPaypal); pmTypeGroup.addView(pmRbCash)
        pmTypeGroup.check(pmRbBank.id)
        pm.addView(pmTypeGroup)
        val pmName = input(Lang.t("pm_name")); pm.addView(pmName)
        val pmDetails = input(Lang.t("pm_bank_details")); pm.addView(pmDetails)
        pmTypeGroup.setOnCheckedChangeListener { _, checkedId ->
            pmDetails.hint = when (checkedId) {
                pmRbTransfer.id -> Lang.t("pm_transfer_details")
                pmRbPaypal.id -> Lang.t("pm_paypal_details")
                pmRbCash.id -> Lang.t("pm_cash_details")
                else -> Lang.t("pm_bank_details")
            }
        }
        val pmInstr = input(Lang.t("pm_instructions")); pm.addView(pmInstr)
        val pmAdd = goldBtn(Lang.t("pm_add"))
        pmAdd.setOnClickListener {
            if (!isAdminSession()) return@setOnClickListener
            if (pmName.text.toString().trim().isEmpty()) return@setOnClickListener
            val type = when (pmTypeGroup.checkedRadioButtonId) {
                pmRbTransfer.id -> "transfer"
                pmRbPaypal.id -> "paypal"
                pmRbCash.id -> "cash"
                else -> "bank"
            }
            Store.add("payment_methods", JSONObject()
                .put("type", type)
                .put("name", pmName.text.toString().trim())
                .put("details", pmDetails.text.toString().trim())
                .put("instructions", pmInstr.text.toString().trim())
                .put("active", true))
            showTab("account")
        }
        pm.addView(pmAdd)
        col.addView(pm)

        // (The change-admin-password section lives at the TOP of this panel,
        // right after the profits summary — see above.)

        // --- ALL DEALS, split by the admin-first flow stages:
        // 1) PENDING_ADMIN — new orders awaiting MY acceptance (legacy HELD
        //    orders from the old flow land here too);
        // 2) PAYMENT_REQUESTED / PROOF_SUBMITTED — buyer must pay, or his
        //    proof awaits my review (legacy AWAITING = same review step);
        // 3) RELEASED / CANCELLED — finished deals. ---
        col.addView(tv(Lang.t("all_orders"), 17f, true, Color.parseColor("#E8B923")))
        val allOrders = Store.all("orders")
        val pendingDeals = allOrders.filter {
            it.optString("status") == "PENDING_ADMIN" || it.optString("status") == "HELD"
        }
        val paymentDeals = allOrders.filter {
            it.optString("status") in listOf("PAYMENT_REQUESTED", "PROOF_SUBMITTED", "AWAITING")
        }
        val completedDeals = allOrders.filter {
            it.optString("status") == "RELEASED" || it.optString("status") == "CANCELLED"
        }
        col.addView(tv(Lang.t("deals_pending") + " (" + pendingDeals.size + ")", 16f, true, Color.parseColor("#E8B923")))
        if (pendingDeals.isEmpty()) col.addView(tv(Lang.t("no_orders"), 13f, false, Color.WHITE))
        pendingDeals.reversed().forEach { col.addView(adminOrderCard(it)) }
        col.addView(tv(Lang.t("deals_payment") + " (" + paymentDeals.size + ")", 16f, true, Color.parseColor("#E8B923")))
        if (paymentDeals.isEmpty()) col.addView(tv(Lang.t("no_orders"), 13f, false, Color.WHITE))
        paymentDeals.reversed().forEach { col.addView(adminOrderCard(it)) }
        col.addView(tv(Lang.t("deals_completed") + " (" + completedDeals.size + ")", 16f, true, Color.parseColor("#E8B923")))
        if (completedDeals.isEmpty()) col.addView(tv(Lang.t("no_orders"), 13f, false, Color.WHITE))
        completedDeals.reversed().forEach { col.addView(adminOrderCard(it)) }

        // --- MODERATION: admin can edit or delete any listing / buy request ---
        col.addView(tv(Lang.t("moderation"), 17f, true, Color.parseColor("#E8B923")))
        val modListings = card()
        modListings.addView(tv(Lang.t("market_title"), 15f, true))
        // The admin can also ADD a new listing right here (full form:
        // photo, pricing tiers, country/city) — published under his name.
        val adminAdd = goldBtn(Lang.t("admin_add_listing"))
        adminAdd.setOnClickListener { if (isAdminSession()) showRaw(addListingView(), "account") }
        modListings.addView(adminAdd)
        val allListings = Store.all("listings")
        if (allListings.isEmpty()) modListings.addView(tv(Lang.t("no_listings"), 12f))
        for (l in allListings.reversed()) {
            modListings.addView(tv(l.optString("title"), 14f, true))
            modListings.addView(tv(
                Lang.t("seller") + ": " + l.optString("sellerName") + " · " +
                    money(l.optDouble("price")) + " · " + l.optString("city"), 12f))
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val editB = darkBtn(Lang.t("btn_edit"))
            editB.setOnClickListener { if (isAdminSession()) showRaw(adminEditListingView(l.optString("id")), "account") }
            val delB = darkBtn(Lang.t("btn_delete"))
            delB.setOnClickListener {
                if (!isAdminSession()) return@setOnClickListener
                // The listing's crop file goes with it (v1.0.18, item H).
                deleteCropTemp(l.optString("image"))
                Store.remove("listings", l.optString("id"))
                toast(Lang.t("deleted_msg")); showTab("account")
            }
            row.addView(editB); row.addView(delB)
            modListings.addView(row)
        }
        col.addView(modListings)
        val modRequests = card()
        modRequests.addView(tv(Lang.t("requests_title"), 15f, true))
        val allRequests = Store.all("requests")
        if (allRequests.isEmpty()) modRequests.addView(tv(Lang.t("no_requests"), 12f))
        for (r in allRequests.reversed()) {
            modRequests.addView(tv(
                typeLabel(r.optString("type")) + " · " + r.optInt("qty") + " · " + r.optString("city"), 14f, true))
            modRequests.addView(tv(
                Lang.t("buyer") + ": " + r.optString("ownerName") + " · " +
                    Lang.t("req_target") + " " + money(r.optDouble("targetPrice")), 12f))
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val editB = darkBtn(Lang.t("btn_edit"))
            editB.setOnClickListener { if (isAdminSession()) showRaw(adminEditRequestView(r.optString("id")), "account") }
            val delB = darkBtn(Lang.t("btn_delete"))
            delB.setOnClickListener {
                if (!isAdminSession()) return@setOnClickListener
                // The request's crop file goes with it (v1.0.18, item H).
                deleteCropTemp(r.optString("image"))
                Store.remove("requests", r.optString("id"))
                toast(Lang.t("deleted_msg")); showTab("account")
            }
            row.addView(editB); row.addView(delB)
            modRequests.addView(row)
        }
        col.addView(modRequests)
        return col
    }

    /**
     * Returns an order's RESERVED stock to its listing (v1.0.17, audit
     * fix #8): listing orders reserve (decrement) the listing quantity
     * at creation; when such an order is cancelled or permanently
     * deleted BEFORE release, the quantity goes back. A RELEASED order
     * keeps the stock consumed (the goods were sold). The flag is
     * cleared on the order itself, so deleting a CANCELLED order later
     * can never restore the same stock twice.
     */
    private fun restoreOrderStock(o: JSONObject) {
        if (!o.optBoolean("stockReserved")) return
        val listingId = o.optString("listingId")
        if (listingId.isEmpty()) return
        if (Store.find("listings", listingId) != null) {
            Store.update("listings", listingId) {
                it.put("qty", it.optInt("qty") + o.optInt("qty"))
            }
        }
        Store.update("orders", o.optString("id")) { it.put("stockReserved", false) }
    }

    private fun adminOrderCard(o: JSONObject): View {
        // Admin-only card (buyer/seller emails + commission): never built
        // for a non-admin session.
        if (!isAdminSession()) return column()
        val c = card()
        c.addView(tv(o.optString("title"), 15f, true))
        c.addView(tv(Lang.t("buyer") + ": " + o.optString("buyerName") + " (" + o.optString("buyerEmail") + ")", 12f))
        c.addView(tv(Lang.t("seller") + ": " + o.optString("sellerName") + " (" + o.optString("sellerEmail") + ")", 12f))
        // Commission amount is visible ONLY in this admin dashboard.
        c.addView(tv(
            o.optInt("qty").toString() + " × " + money(o.optDouble("unitPrice")) + " = " + money(o.optDouble("total")) +
                "\n" + Lang.t("commission") + " " + money(o.optDouble("commission")), 13f))
        // Full buyer details (the admin sees them BEFORE the seller does).
        val details = StringBuilder()
        if (o.optString("buyerPhone").isNotEmpty()) details.append("\n" + Lang.t("field_phone") + ": " + o.optString("buyerPhone"))
        val dm = o.optString("deliveryMethod")
        if (dm.isNotEmpty()) details.append("\n" + Lang.t("delivery_method") + " " +
            Lang.t(if (dm == "ship") "delivery_ship" else "delivery_pickup"))
        if (o.optString("buyerAddress").isNotEmpty()) details.append("\n" + Lang.t("field_address") + ": " + o.optString("buyerAddress"))
        if (details.isNotEmpty()) {
            c.addView(tv(Lang.t("buyer_details") + details.toString(), 12f))
        }
        // The buyer's transfer-status reply (v1.0.16 Part D): «المشتري:
        // سيتم التحويل 14:30» — visible here as soon as he answers,
        // alongside the ADMIN notification he triggers.
        if (o.optString("payReply").isNotEmpty()) {
            c.addView(tv(String.format(Lang.t("pay_reply_admin_label"), payReplyText(o)),
                13f, true, Color.parseColor("#1E8449")))
        }
        fun cancelBtn(): Button {
            val b = darkBtn(Lang.t("btn_cancel_order"))
            b.setOnClickListener {
                // CONFIRMATION FIRST (v1.0.17, audit fix #7): cancelling
                // used to fire on a single tap — irreversible, with no
                // reactivate path — and only the buyer was told. Now a
                // dialog confirms, the order's reserved stock is
                // restored (fix #8), and BOTH parties are notified.
                AlertDialog.Builder(this)
                    .setTitle(Lang.t("btn_cancel_order"))
                    .setMessage(Lang.t("confirm_cancel_msg"))
                    .setPositiveButton(Lang.t("btn_cancel_order")) { _, _ ->
                        // Live gate INSIDE the handler (v1.0.18, audit
                        // item A): the admin session is re-verified at
                        // action time, not only when the card was built.
                        if (!isAdminSession()) return@setPositiveButton
                        val fresh = Store.find("orders", o.optString("id")) ?: o
                        if (fresh.optString("status") != "CANCELLED") {
                            restoreOrderStock(fresh)
                            Store.update("orders", o.optString("id")) { it.put("status", "CANCELLED") }
                            Store.notify(o.optString("buyerEmail"),
                                Lang.t("n_order_cancelled") + " " + o.optString("title"),
                                o.optString("id"), "ORDER_CANCELLED")
                            Store.notify(o.optString("sellerEmail"),
                                Lang.t("n_order_cancelled") + " " + o.optString("title"),
                                o.optString("id"), "ORDER_CANCELLED")
                            // Every admin account sees the cancellation
                            // too (v1.0.18, owner request).
                            Store.notifyAdmins(
                                Lang.t("n_order_cancelled") + " " + o.optString("title"),
                                o.optString("id"), "ORDER_CANCELLED")
                        }
                        toast(Lang.t("order_cancelled_msg"))
                        showTab("account")
                    }
                    .setNegativeButton(Lang.t("btn_cancel"), null)
                    .show()
            }
            return b
        }
        fun deleteBtn(): Button {
            val b = darkBtn(Lang.t("btn_delete_order"))
            b.setOnClickListener {
                AlertDialog.Builder(this)
                    .setTitle(Lang.t("btn_delete_order"))
                    .setMessage(Lang.t("confirm_delete_order"))
                    .setPositiveButton(Lang.t("btn_delete")) { _, _ ->
                        // Live admin gate inside the handler (v1.0.18, item A).
                        if (!isAdminSession()) return@setPositiveButton
                        // FULL CLEANUP (v1.0.17, audit fix #12): the
                        // delete used to be silent and left orphans.
                        // Now BOTH parties are notified, the order's
                        // chat thread and its proof crop file are
                        // removed with it, and stock reserved by a
                        // not-yet-released order goes back to the
                        // listing (fix #8). A RELEASED order's stock
                        // stays consumed; a CANCELLED one already
                        // restored its stock at cancel time (flag).
                        val fresh = Store.find("orders", o.optString("id")) ?: o
                        val st = fresh.optString("status")
                        if (st != "RELEASED" && st != "CANCELLED") restoreOrderStock(fresh)
                        Store.notify(o.optString("buyerEmail"),
                            Lang.t("n_order_deleted") + " " + o.optString("title"))
                        Store.notify(o.optString("sellerEmail"),
                            Lang.t("n_order_deleted") + " " + o.optString("title"))
                        Store.removeMessagesFor(o.optString("id"))
                        deleteCropTemp(fresh.optString("proofImage"))
                        Store.remove("orders", o.optString("id"))
                        toast(Lang.t("deleted_msg"))
                        showTab("account")
                    }
                    .setNegativeButton(Lang.t("btn_cancel"), null)
                    .show()
            }
            return b
        }
        fun releaseOrder() {
            // ONLY this admin action releases the order to the seller and
            // unlocks contact for both sides. At this exact moment BOTH
            // parties are told the payment is confirmed and that they
            // can now contact each other (the per-order chat opens too).
            // releasedAt is stamped for the background release
            // notification's watermark (v1.0.17, audit fix #10).
            // Defense-in-depth (v1.0.18, audit item A): the release
            // itself re-verifies the live admin session AND the fresh
            // order status, whatever path reached it.
            if (!isAdminSession()) return
            val freshRel = Store.find("orders", o.optString("id")) ?: return
            val relStatus = freshRel.optString("status")
            if (relStatus != "PROOF_SUBMITTED" && relStatus != "AWAITING") return
            Store.update("orders", o.optString("id")) {
                it.put("status", "RELEASED")
                it.put("releasedAt", System.currentTimeMillis())
            }
            Store.notify(o.optString("sellerEmail"),
                Lang.t("n_payment_confirmed_seller") + " — " + o.optString("title"),
                o.optString("id"), "RELEASED")
            Store.notify(o.optString("buyerEmail"),
                Lang.t("n_payment_confirmed_buyer") + " — " + o.optString("title"),
                o.optString("id"), "RELEASED")
            // No system notification to the ADMIN himself for his own
            // action (v1.0.18, audit item D) — the parties' system
            // notifications come from the background job.
            toast(Lang.t("admin_confirmed_msg"))
            showTab("account")
        }
        when (o.optString("status")) {
            "PENDING_ADMIN", "HELD" -> {
                // Stage 1: MY acceptance comes first. On accept, the buyer
                // gets the payment notification (payment account + the
                // exact commission) — the seller still sees nothing.
                c.addView(tv(Lang.t("status_pending_admin"), 13f, true, Color.parseColor("#C0392B")))
                val accept = goldBtn(Lang.t("admin_accept"))
                accept.setOnClickListener {
                    // «📤 إرسال حساب الدفع للمشتري»: a confirmation FIRST
                    // summarizing EXACTLY what will be sent — the full
                    // payment instruction, ALL active payment accounts
                    // and the exact commission — so the admin sees the
                    // real content (including a "no payment methods"
                    // problem, if any) BEFORE the buyer ever does.
                    // Nothing is sent and the order does not move until
                    // he confirms.
                    val summary = Lang.t("send_pay_confirm_intro") + "\n" +
                        String.format(Lang.t("pay_instructions_full"), money(o.optDouble("commission"))) +
                        "\n" + payInfoText() + "\n" + Lang.t("pay_instructions_send")
                    AlertDialog.Builder(this)
                        .setTitle(Lang.t("admin_accept"))
                        .setMessage(summary)
                        .setPositiveButton(Lang.t("btn_send_msg")) { _, _ ->
                            // Live gates INSIDE the handler (v1.0.18,
                            // audit item A): admin session re-verified,
                            // and the order must STILL be awaiting the
                            // admin's first decision.
                            if (!isAdminSession()) return@setPositiveButton
                            val freshSend = Store.find("orders", o.optString("id"))
                            if (freshSend == null ||
                                (freshSend.optString("status") != "PENDING_ADMIN" &&
                                    freshSend.optString("status") != "HELD")) {
                                showTab("account")
                                return@setPositiveButton
                            }
                            // Recomputed at SEND time (never a stale
                            // snapshot): all currently active methods.
                            val payInfo = payInfoText()
                            // payReqAt stamps WHEN the payment was
                            // requested (v1.0.21): the background job's
                            // watermark keys off it to post the buyer's
                            // system notification for this exact event.
                            Store.update("orders", o.optString("id")) {
                                it.put("status", "PAYMENT_REQUESTED")
                                it.put("payReqAt", System.currentTimeMillis())
                            }
                            Store.notify(o.optString("buyerEmail"),
                                Lang.t("n_payment_request") + " " + o.optString("title") + "\n" +
                                    String.format(Lang.t("pay_instructions_full"), money(o.optDouble("commission"))) +
                                    "\n" + payInfo + "\n" + Lang.t("pay_instructions_send"),
                                o.optString("id"), "PAYMENT_REQUEST")
                            // No system notification to the admin for
                            // his own send (item D) — the buyer's is
                            // in-app above (+ background job).
                            toast(Lang.t("saved_msg"))
                            showTab("account")
                        }
                        .setNegativeButton(Lang.t("btn_cancel"), null)
                        .show()
                }
                c.addView(accept)
                c.addView(cancelBtn())
                c.addView(deleteBtn())
            }
            "PAYMENT_REQUESTED" -> {
                c.addView(tv(Lang.t("status_payment_requested"), 13f, true, Color.parseColor("#B9770E")))
                if (o.optString("adminComment").isNotEmpty()) {
                    c.addView(tv(Lang.t("admin_comment_lbl") + " " + o.optString("adminComment"), 12f))
                }
                c.addView(cancelBtn())
                c.addView(deleteBtn())
            }
            "PROOF_SUBMITTED", "AWAITING" -> {
                // Stage 3: review the buyer's payment proof (screenshot +
                // numbers). AWAITING is the legacy "transfer sent" state.
                c.addView(tv(Lang.t("status_proof_review"), 13f, true, Color.parseColor("#B9770E")))
                if (o.optString("proofTxn").isNotEmpty()) {
                    c.addView(tv(Lang.t("proof_details"), 13f, true))
                    c.addView(tv(Lang.t("proof_txn") + ": " + o.optString("proofTxn"), 12f))
                    c.addView(tv(Lang.t("proof_payer") + ": " + o.optString("proofPayer"), 12f))
                    c.addView(tv(Lang.t("proof_from") + ": " + o.optString("proofFrom"), 12f))
                }
                if (o.optString("proofImage").isNotEmpty()) {
                    val shot = ImageView(this).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(220))
                    }
                    loadInto(shot, o.optString("proofImage"))
                    makeSquare(shot) // square frame: the buyer's chosen crop shows exactly
                    c.addView(shot)
                }
                // DUPLICATE WARNINGS (v1.0.22): new submits are blocked
                // at the source, but LEGACY data can already hold one
                // transfer paying for two orders. Surface it HERE, on
                // the review card, before the release button — so the
                // admin never releases two orders on a single transfer
                // unknowingly.
                if (txnUsedByOtherOrder(normalizeTxn(o.optString("proofTxn")),
                        o.optString("id")) != null) {
                    c.addView(tv(Lang.t("txn_dup_warn"), 13f, true, Color.parseColor("#C0392B")))
                }
                if (proofImageUsedByOtherOrder(imageRefHash(o.optString("proofImage")),
                        o.optString("id")) != null) {
                    c.addView(tv(Lang.t("proof_img_dup_warn"), 13f, true, Color.parseColor("#C0392B")))
                }
                val confirm = goldBtn(Lang.t("admin_accept_release"))
                confirm.setOnClickListener {
                    // CONFIRM + RE-CHECK (v1.0.17, audit fix #6):
                    // releasing used to fire on ONE tap with no
                    // confirmation and no status re-check — a misclick
                    // irreversibly released the order and unlocked
                    // buyer↔seller contact (there is no un-release).
                    // Now a dialog summarizes the deal first, and the
                    // handler verifies the order is STILL awaiting
                    // proof review before releasing it.
                    AlertDialog.Builder(this)
                        .setTitle(Lang.t("admin_accept_release"))
                        .setMessage(String.format(Lang.t("confirm_release_msg"),
                            o.optString("title") + " · " + money(o.optDouble("total")) +
                                " · " + Lang.t("commission") + " " + money(o.optDouble("commission"))))
                        .setPositiveButton(Lang.t("admin_accept_release")) { _, _ ->
                            val fresh = Store.find("orders", o.optString("id"))
                            if (fresh == null ||
                                (fresh.optString("status") != "PROOF_SUBMITTED" &&
                                    fresh.optString("status") != "AWAITING")) {
                                // State moved on (cancelled/deleted/
                                // already released): refresh, don't act.
                                showTab("account")
                                return@setPositiveButton
                            }
                            releaseOrder()
                        }
                        .setNegativeButton(Lang.t("btn_cancel"), null)
                        .show()
                }
                c.addView(confirm)
                val reject = darkBtn(Lang.t("admin_reject_comment"))
                reject.setOnClickListener {
                    val commentIn = EditText(this).apply {
                        hint = Lang.t("reject_comment_hint")
                        setTextColor(Color.parseColor("#1D1710"))
                        setHintTextColor(Color.parseColor("#8A7B63"))
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                    }
                    // Manual positive-button wiring (v1.0.18, audit
                    // item O): the reject REQUIRES an explanation —
                    // an empty comment keeps the dialog OPEN with a
                    // hint instead of silently rejecting with no
                    // reason (the old auto-dismiss also accepted an
                    // empty comment). Item A: live admin + fresh
                    // status checks run before anything is applied.
                    val dlg = AlertDialog.Builder(this)
                        .setTitle(Lang.t("admin_reject_comment"))
                        .setView(commentIn)
                        .setPositiveButton(Lang.t("admin_reject_comment"), null)
                        .setNegativeButton(Lang.t("btn_cancel"), null)
                        .create()
                    dlg.setOnShowListener {
                        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                            if (!isAdminSession()) return@setOnClickListener
                            val comment = commentIn.text.toString().trim()
                            if (comment.isEmpty()) {
                                toast(Lang.t("comment_required"))
                                return@setOnClickListener
                            }
                            val fresh = Store.find("orders", o.optString("id"))
                            if (fresh == null ||
                                (fresh.optString("status") != "PROOF_SUBMITTED" &&
                                    fresh.optString("status") != "AWAITING")) {
                                dlg.dismiss()
                                showTab("account")
                                return@setOnClickListener
                            }
                            // Back to PAYMENT_REQUESTED: the buyer sees my
                            // comment and can re-submit a corrected proof.
                            Store.update("orders", o.optString("id")) {
                                it.put("status", "PAYMENT_REQUESTED")
                                it.put("adminComment", comment)
                            }
                            // Carries the order id (v1.0.21): the buyer
                            // can jump from this notification straight
                            // back to the order's proof form to re-send.
                            Store.notify(o.optString("buyerEmail"),
                                Lang.t("n_proof_rejected") + " " + comment + " · " +
                                    Lang.t("n_proof_rejected_retry") + " — " + o.optString("title"),
                                o.optString("id"), "PROOF_REJECTED")
                            toast(Lang.t("saved_msg"))
                            dlg.dismiss()
                            showTab("account")
                        }
                    }
                    dlg.show()
                }
                c.addView(reject)
                // Quick action «المبلغ ناقص»: the transfer arrived SHORT.
                // The admin enters the missing amount (€) + an optional
                // note; the buyer is notified «المبلغ ناقص — قم بتحويل
                // باقي المبلغ: €X» and the order returns to
                // PAYMENT_REQUESTED so he can top up and re-submit proof.
                val shortfall = darkBtn(Lang.t("admin_shortfall"))
                shortfall.setOnClickListener {
                    val box = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(16), dp(8), dp(16), 0)
                    }
                    val amountIn = EditText(this).apply {
                        hint = Lang.t("shortfall_amount_hint")
                        inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                            android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                        setTextColor(Color.parseColor("#1D1710"))
                        setHintTextColor(Color.parseColor("#8A7B63"))
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                    }
                    val noteIn = EditText(this).apply {
                        hint = Lang.t("shortfall_note_hint")
                        setTextColor(Color.parseColor("#1D1710"))
                        setHintTextColor(Color.parseColor("#8A7B63"))
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                    }
                    box.addView(amountIn); box.addView(noteIn)
                    // Manual positive-button wiring (v1.0.18, audit
                    // item O): validation happens BEFORE dismiss — an
                    // invalid amount keeps the dialog OPEN (the old
                    // auto-dismiss closed it and merely toasted, so the
                    // admin lost the note he had typed). Item A: live
                    // admin + fresh status checks before applying.
                    val dlg = AlertDialog.Builder(this)
                        .setTitle(Lang.t("admin_shortfall"))
                        .setView(box)
                        .setPositiveButton(Lang.t("btn_send_msg"), null)
                        .setNegativeButton(Lang.t("btn_cancel"), null)
                        .create()
                    dlg.setOnShowListener {
                        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                            if (!isAdminSession()) return@setOnClickListener
                            val missing = amountIn.text.toString().toDoubleOrNull() ?: 0.0
                            if (missing <= 0) {
                                toast(Lang.t("shortfall_required"))
                                return@setOnClickListener
                            }
                            val fresh = Store.find("orders", o.optString("id"))
                            if (fresh == null ||
                                (fresh.optString("status") != "PROOF_SUBMITTED" &&
                                    fresh.optString("status") != "AWAITING")) {
                                dlg.dismiss()
                                showTab("account")
                                return@setOnClickListener
                            }
                            val note = noteIn.text.toString().trim()
                            val msg = String.format(Lang.t("n_shortfall"), money(missing)) +
                                if (note.isNotEmpty()) " — " + note else ""
                            Store.update("orders", o.optString("id")) {
                                it.put("status", "PAYMENT_REQUESTED")
                                it.put("adminComment", msg)
                            }
                            Store.notify(o.optString("buyerEmail"),
                                msg + " — " + o.optString("title"),
                                o.optString("id"), "SHORTFALL")
                            toast(Lang.t("saved_msg"))
                            dlg.dismiss()
                            showTab("account")
                        }
                    }
                    dlg.show()
                }
                c.addView(shortfall)
                c.addView(cancelBtn())
                c.addView(deleteBtn())
            }
            "CANCELLED" -> {
                c.addView(tv(Lang.t("status_cancelled"), 13f, true, Color.parseColor("#C0392B")))
                c.addView(deleteBtn())
            }
            "RELEASED" -> {
                c.addView(tv(Lang.t("status_released"), 13f, true, Color.parseColor("#1E8449")))
                c.addView(deleteBtn())
            }
            else -> {
                // Unknown/future status (v1.0.18, audit item O): a
                // NEUTRAL label — the old catch-all else labeled every
                // unrecognized status as «RELEASED», which lies about
                // the deal state in the one place truth matters most.
                c.addView(tv(Lang.t("status_other"), 13f, true, Color.parseColor("#8A6800")))
                c.addView(deleteBtn())
            }
        }
        return c
    }

    // ---------------- admin edit screens (listings / buy requests) ----------------
    private fun adminEditListingView(id: String): View {
        if (!isAdminSession()) return accountView()
        val l = Store.find("listings", id) ?: return accountView()
        val col = column()
        val c = card()
        c.addView(tv(Lang.t("edit_listing"), 18f, true))
        val titleIn = input(Lang.t("field_title")).apply { setText(l.optString("title")) }; c.addView(titleIn)
        val priceIn = input(Lang.t("field_price"), numeric = true).apply { setText(l.optDouble("price").toString()) }; c.addView(priceIn)
        val qtyIn = input(Lang.t("field_qty"), numeric = true).apply { setText(l.optInt("qty").toString()) }; c.addView(qtyIn)
        // City via the same country→city cascade (v1.0.19), fed by
        // the listing's STORED country (empty = France, the app's
        // convention); the country itself stays as stored.
        val cityChoice = CityChoice(l.optString("city"))
        val citySlot = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        buildCityField(citySlot, l.optString("country").ifEmpty { "France" }, cityChoice)
        c.addView(tv(Lang.t("field_city"), 14f, true))
        c.addView(citySlot)
        // CHANGE PHOTO: camera / file picker, prefilled with the current
        // photo. Saving replaces the image when a new one was picked, and
        // removes it when the admin cleared it (editPhotoCleared, v1.0.14).
        c.addView(editPhotoRow(l.optString("image")))
        val save = goldBtn(Lang.t("btn_save"))
        save.setOnClickListener {
            // Live admin gate inside the handler (v1.0.18, audit item
            // A): the view-level gate ran when the form was built; the
            // session may have been demoted/signed out since.
            if (!isAdminSession()) return@setOnClickListener
            val newImage = editImageRef
            val oldImage = l.optString("image")
            Store.update("listings", id) {
                it.put("title", titleIn.text.toString().trim())
                it.put("price", priceIn.text.toString().toDoubleOrNull() ?: l.optDouble("price"))
                it.put("qty", qtyIn.text.toString().toIntOrNull() ?: l.optInt("qty"))
                it.put("city", cityChoice.name.trim())
                if (newImage.isNotEmpty()) it.put("image", newImage)
                else if (editPhotoCleared) it.put("image", "")
            }
            // Replaced or cleared: the old photo's crop file is orphaned.
            if (newImage.isNotEmpty() || editPhotoCleared) deleteCropTemp(oldImage)
            toast(Lang.t("saved_msg"))
            showTab("account")
        }
        c.addView(save)
        col.addView(c)
        return scrollOf(col)
    }

    private fun adminEditRequestView(id: String): View {
        if (!isAdminSession()) return accountView()
        val r = Store.find("requests", id) ?: return accountView()
        val col = column()
        val c = card()
        c.addView(tv(Lang.t("edit_request"), 18f, true))
        c.addView(tv(typeLabel(r.optString("type")), 14f, true))
        val qtyIn = input(Lang.t("order_qty"), numeric = true).apply { setText(r.optInt("qty").toString()) }; c.addView(qtyIn)
        // City via the same country→city cascade (v1.0.19), fed by
        // the request's STORED country (empty = France).
        val cityChoice = CityChoice(r.optString("city"))
        val citySlot = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        buildCityField(citySlot, r.optString("country").ifEmpty { "France" }, cityChoice)
        c.addView(tv(Lang.t("field_city"), 14f, true))
        c.addView(citySlot)
        val targetIn = input(Lang.t("req_target"), numeric = true).apply { setText(r.optDouble("targetPrice").toString()) }; c.addView(targetIn)
        val save = goldBtn(Lang.t("btn_save"))
        save.setOnClickListener {
            // Live admin gate inside the handler (v1.0.18, audit item A).
            if (!isAdminSession()) return@setOnClickListener
            Store.update("requests", id) {
                it.put("qty", qtyIn.text.toString().toIntOrNull() ?: r.optInt("qty"))
                it.put("city", cityChoice.name.trim())
                it.put("targetPrice", targetIn.text.toString().toDoubleOrNull() ?: r.optDouble("targetPrice"))
            }
            toast(Lang.t("saved_msg"))
            showTab("account")
        }
        c.addView(save)
        col.addView(c)
        return scrollOf(col)
    }

    // ---------------- in-app update (GitHub Releases) ----------------
    private fun currentVersionName(): String = UpdateChecker.installedVersion(this)

    /** Version whose update dialog was already shown in THIS process —
     *  stops the dialog re-appearing on every resume after «لاحقًا»; a
     *  newer version (or a manual check) prompts again. */
    private var updatePromptedVersion: String? = null
    private var updateCheckInFlight = false

    /**
     * Shows the update dialog when the store remembers a pending update
     * newer than the installed version — no matter which trigger found
     * it (cold start, resume, background job, notification tap). This is
     * what makes a background-found update impossible to lose.
     */
    private fun maybeShowPendingUpdate(force: Boolean = false) {
        val pending = Store.pendingUpdateVersion ?: return
        if (!UpdateChecker.isNewer(pending, currentVersionName())) {
            Store.pendingUpdateVersion = null
            return
        }
        if (!force && updatePromptedVersion == pending) return
        updatePromptedVersion = pending
        showUpdateDialog(pending, UpdateChecker.APK_URL)
    }

    /**
     * Automatic check (cold start + throttled resumes). Quiet on failure
     * BY DESIGN — but unlike the pre-v1.0.9 single-shot check it can no
     * longer strand the user: the resume throttle, the 15-minute
     * background job and the manual Account-tab button all retry.
     */
    private fun runAutoUpdateCheck() {
        if (updateCheckInFlight) return
        updateCheckInFlight = true
        // The throttle timestamp is NOT stamped here (v1.0.18, audit
        // item J): UpdateChecker.runCheck records it only after a
        // SUCCESSFUL check, so a failed attempt never suppresses the
        // next retry for the whole throttle window.
        Thread {
            try {
                val out = UpdateChecker.runCheck(this)
                if (out.status == UpdateChecker.Status.FOUND) {
                    runOnUiThread { maybeShowPendingUpdate() }
                }
            } catch (e: Exception) { /* the next trigger retries */ }
            updateCheckInFlight = false
        }.start()
    }

    /**
     * Manual «التحقق من التحديثات» (Account tab): runs a check NOW and
     * ALWAYS reports visibly — the update dialog when one is found, an
     * «أنت على أحدث نسخة» toast when current, or a failure toast.
     * No silent path.
     */
    private fun manualUpdateCheck(btn: Button) {
        // Never silent (v1.0.17, audit fix #13): while another check is
        // in flight (common right after a cold start), the button used
        // to just return — it looked dead, contradicting its
        // always-reports contract. Now it says so.
        if (updateCheckInFlight) {
            toast(Lang.t("update_checking"))
            return
        }
        updateCheckInFlight = true
        btn.isEnabled = false
        Thread {
            val out = try {
                UpdateChecker.runCheck(this)
            } catch (e: Exception) {
                UpdateChecker.Outcome(UpdateChecker.Status.FAILED, null)
            }
            updateCheckInFlight = false
            runOnUiThread {
                btn.isEnabled = true
                when (out.status) {
                    UpdateChecker.Status.FOUND -> maybeShowPendingUpdate(force = true)
                    UpdateChecker.Status.UP_TO_DATE ->
                        toast(String.format(Lang.t("update_up_to_date"), "v" + currentVersionName()))
                    UpdateChecker.Status.FAILED -> toast(Lang.t("update_check_failed"))
                }
            }
        }.start()
    }

    private fun showUpdateDialog(version: String, apkUrl: String) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle(Lang.t("update_title"))
            .setMessage(String.format(Lang.t("update_msg"), "v$version"))
            .setPositiveButton(Lang.t("update_now")) { _, _ -> downloadUpdate(apkUrl, version) }
            .setNegativeButton(Lang.t("update_later"), null)
            .show()
    }

    /** Downloads the APK INSIDE the app (cache dir, never public Downloads)
     *  with a visible 0% -> 100% progress bar, then opens the installer.
     *  The downloaded file is VERIFIED before the installer opens
     *  (v1.0.18, audit item J): its byte count must equal the response
     *  Content-Length (when the server sent one) and the APK's own
     *  parsed versionName must equal [expectedVersion] — a truncated
     *  download or a stale/mismatched asset is deleted and reported,
     *  never handed to the installer. */
    private fun downloadUpdate(apkUrl: String, expectedVersion: String) {
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progress = 0
        }
        val pct = tv("0%", 15f, true).apply { gravity = Gravity.CENTER }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(12), dp(22), dp(6))
            addView(bar); addView(pct)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(Lang.t("update_downloading"))
            .setView(box).setCancelable(false).create()
        dialog.show()
        Thread {
            try {
                val dir = File(cacheDir, "updates").apply { mkdirs() }
                val outFile = File(dir, "PalletPro-update.apk")
                val conn = URL(apkUrl).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 15000; conn.readTimeout = 30000
                conn.setRequestProperty("User-Agent", "PALLET PRO Android")
                conn.connect()
                if (conn.responseCode !in 200..299) throw Exception("HTTP " + conn.responseCode)
                val total = conn.contentLengthLong
                var downloaded = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(outFile).use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            downloaded += n
                            if (total > 0) {
                                val pcent = (downloaded * 100 / total).toInt()
                                runOnUiThread { bar.progress = pcent; pct.text = "$pcent%" }
                            } else {
                                runOnUiThread { pct.text = (downloaded / 1024).toString() + " KB" }
                            }
                        }
                    }
                }
                // VERIFY before installing (item J): exact byte count
                // when the length is known, and the APK's own version
                // must be the version the user confirmed.
                if (total > 0 && downloaded != total) {
                    outFile.delete()
                    throw Exception("truncated download: $downloaded of $total bytes")
                }
                val archiveVersion = try {
                    if (android.os.Build.VERSION.SDK_INT >= 33) {
                        packageManager.getPackageArchiveInfo(
                            outFile.absolutePath,
                            android.content.pm.PackageManager.PackageInfoFlags.of(0L)
                        )?.versionName
                    } else {
                        @Suppress("DEPRECATION")
                        packageManager.getPackageArchiveInfo(outFile.absolutePath, 0)?.versionName
                    }
                } catch (e: Exception) { null }
                if (archiveVersion == null || archiveVersion != expectedVersion) {
                    outFile.delete()
                    throw Exception("APK version mismatch: got $archiveVersion, expected $expectedVersion")
                }
                runOnUiThread { dialog.dismiss(); installUpdate(outFile) }
            } catch (e: Exception) {
                runOnUiThread { dialog.dismiss(); toast(Lang.t("update_failed")) }
            }
        }.start()
    }

    /** Launches the system package installer directly from the app via the
     *  FileProvider. If "install from this source" is off, the system
     *  installer itself prompts the user to allow it in Settings. */
    private fun installUpdate(file: File) {
        try {
            val uri = FileProvider.getUriForFile(this, packageName + ".fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            toast(Lang.t("update_failed"))
        }
    }

    // ---------------- notifications ----------------
    // Notification MANAGEMENT (v1.0.8): a «تحديد» (select) mode — each
    // row gets a checkbox, with «تحديد الكل», «حذف المحدد» and
    // «حذف الكل» (both deletions confirmed) and «إلغاء» to exit.
    // Deletion is PER-USER (Store.dismissNotifications): the records
    // are shared (broadcasts/admin), so they are dismissed for this
    // user only and stay visible to everyone else.
    private var notifSelectMode = false
    private val notifSelected = mutableSetOf<String>()
    private var notifDeleteSelBtn: Button? = null

    private fun deleteSelLabel(): String =
        Lang.t("delete_selected") +
            if (notifSelected.isNotEmpty()) " (${notifSelected.size})" else ""

    private fun notificationsView(): View {
        val col = column()
        val me = Store.sessionEmail
        val list = Store.notificationsFor(me)
        if (list.isEmpty()) {
            notifSelectMode = false
            notifSelected.clear()
        }
        // Header: title + «تحديد» button (enters select mode) whenever
        // there is anything to manage.
        val headRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headRow.addView(tv(Lang.t("notifs_title"), 20f, true, Color.parseColor("#E8B923")).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (list.isNotEmpty() && !notifSelectMode) {
            val selBtn = darkBtn(Lang.t("btn_select"))
            selBtn.setOnClickListener {
                notifSelectMode = true
                notifSelected.clear()
                showTab("notifs")
            }
            headRow.addView(selBtn)
        }
        col.addView(headRow)

        if (notifSelectMode && list.isNotEmpty()) {
            val bar = card()
            val selAll = darkBtn(Lang.t("select_all"))
            selAll.setOnClickListener {
                if (notifSelected.size >= list.size) notifSelected.clear()
                else list.forEach { notifSelected.add(it.optString("id")) }
                showTab("notifs")
            }
            bar.addView(selAll)
            val delSel = goldBtn(deleteSelLabel())
            notifDeleteSelBtn = delSel
            delSel.setOnClickListener {
                if (notifSelected.isEmpty()) {
                    toast(Lang.t("no_selection")); return@setOnClickListener
                }
                AlertDialog.Builder(this)
                    .setTitle(Lang.t("delete_selected"))
                    .setMessage(Lang.t("confirm_delete_selected"))
                    .setPositiveButton(Lang.t("btn_delete")) { _, _ ->
                        Store.dismissNotifications(me, notifSelected.toList())
                        notifSelected.clear()
                        notifSelectMode = false
                        toast(Lang.t("notifs_deleted"))
                        showTab("notifs")
                    }
                    .setNegativeButton(Lang.t("btn_cancel"), null)
                    .show()
            }
            bar.addView(delSel)
            val delAll = darkBtn(Lang.t("delete_all"))
            delAll.setOnClickListener {
                AlertDialog.Builder(this)
                    .setTitle(Lang.t("delete_all"))
                    .setMessage(Lang.t("confirm_delete_all"))
                    .setPositiveButton(Lang.t("btn_delete")) { _, _ ->
                        Store.dismissNotifications(me, list.map { it.optString("id") })
                        notifSelected.clear()
                        notifSelectMode = false
                        toast(Lang.t("notifs_deleted"))
                        showTab("notifs")
                    }
                    .setNegativeButton(Lang.t("btn_cancel"), null)
                    .show()
            }
            bar.addView(delAll)
            val cancelSel = darkBtn(Lang.t("btn_cancel"))
            cancelSel.setOnClickListener {
                notifSelectMode = false
                notifSelected.clear()
                showTab("notifs")
            }
            bar.addView(cancelSel)
            col.addView(bar)
        }

        if (list.isEmpty()) col.addView(tv(Lang.t("no_notifs"), 14f, false, Color.WHITE))
        val dateFmt = java.text.SimpleDateFormat("dd/MM HH:mm")
        list.forEach { n ->
            val c = card()
            val dateText = dateFmt.format(java.util.Date(n.optLong("ts")))
            if (notifSelectMode) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.TOP
                }
                val cb = CheckBox(this).apply {
                    isChecked = n.optString("id") in notifSelected
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) notifSelected.add(n.optString("id"))
                        else notifSelected.remove(n.optString("id"))
                        notifDeleteSelBtn?.text = deleteSelLabel()
                    }
                }
                row.addView(cb)
                val txtCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                txtCol.addView(tv(n.optString("text"), 14f))
                txtCol.addView(tv(dateText, 11f))
                row.addView(txtCol)
                c.addView(row)
                // Tapping anywhere on the row toggles its checkbox.
                c.isClickable = true
                c.setOnClickListener { cb.isChecked = !cb.isChecked }
            } else {
                c.addView(tv(n.optString("text"), 14f))
                c.addView(tv(dateText, 11f))
                // ORDER-CARRYING notifications (v1.0.21): every payment-
                // flow notification now carries its order id + kind, and
                // renders an «open the order» action that lands on the
                // transfer screen itself — before this, notifications
                // were dead text: the buyer could not reach the proof
                // form (transaction number…) from the payment-request
                // notification, and the admin could not reach the
                // proof-review card from the proof notification.
                val oid = n.optString("orderId")
                val kind = n.optString("kind")
                if (oid.isNotEmpty() && me != null) {
                    val ord = Store.find("orders", oid)
                    if (ord != null) {
                        val iAmBuyerN = ord.optString("buyerEmail") == me
                        val iAmSellerN = ord.optString("sellerEmail") == me
                        val adminKind = kind == "NEW_ORDER" || kind == "PROOF_SUBMITTED" ||
                            kind == "PAY_REPLY"
                        // PAYMENT-REQUEST notifications ALSO carry the
                        // «حالة التحويل» reply control on the
                        // notification itself (v1.0.16 Part D): while MY
                        // order is still PAYMENT_REQUESTED, the button
                        // opens the same reply dialog as my order card.
                        if (kind == "PAYMENT_REQUEST" &&
                            ord.optString("status") == "PAYMENT_REQUESTED" && iAmBuyerN) {
                            val rb = goldBtn(Lang.t("pay_reply_btn"))
                            rb.setOnClickListener {
                                // «✓ تم التحويل» now takes the buyer
                                // STRAIGHT to the order's proof form
                                // (v1.0.21) — it used to just refresh
                                // this tab, leaving him with no way to
                                // enter the transaction number.
                                showPayReplyDialog(ord) { reply ->
                                    if (reply == "PAID") openOrder(oid, asAdmin = false)
                                    else showTab("notifs")
                                }
                            }
                            c.addView(rb)
                        }
                        // Visibility mirrors openOrder's own routing
                        // (which re-verifies): a party, or any admin.
                        if (iAmBuyerN || iAmSellerN || isAdminSession()) {
                            val ob = goldBtn(Lang.t(
                                if (kind == "PAYMENT_REQUEST") "open_order_pay" else "open_order"))
                            ob.setOnClickListener { openOrder(oid, asAdmin = adminKind) }
                            c.addView(ob)
                        }
                    }
                }
            }
            col.addView(c)
        }
        val v = scrollOf(col)
        v.post { Store.markAllRead(Store.sessionEmail); refreshBadge() }
        return v
    }
}
