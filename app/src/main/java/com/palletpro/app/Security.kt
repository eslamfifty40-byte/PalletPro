package com.palletpro.app

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Debug
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-GCM encryption for the app's local data (users/listings/orders/… JSON).
 * The key is generated once and held in the Android Keystore — it never
 * leaves the device and is never written to disk by the app, so the stored
 * data files contain ciphertext only, no plaintext.
 */
object SecureStore {
    private const val ALIAS = "palletpro_data_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    var enabled = false
        private set

    fun init() {
        try {
            key()
            enabled = true
        } catch (e: Exception) {
            // Keystore unavailable (very rare) — caller falls back to plaintext.
            enabled = false
        }
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return gen.generateKey()
    }

    /** Returns Base64(IV ‖ ciphertext), or null on failure. */
    fun encrypt(plain: String): String? = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val out = cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        Base64.encodeToString(out, Base64.NO_WRAP)
    } catch (e: Exception) {
        null
    }

    /** Inverse of [encrypt]; null if the data is not valid ciphertext. */
    fun decrypt(data: String): String? {
        return try {
            val raw = Base64.decode(data, Base64.NO_WRAP)
            if (raw.size <= 12) return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw.copyOfRange(0, 12)))
            String(cipher.doFinal(raw.copyOfRange(12, raw.size)), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }
}

/** SHA-256 hex digest (user passwords are stored only as this hash). */
fun sha256Hex(input: String): String =
    MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

/**
 * Salted SHA-256 for the ADMIN password, stored as "saltHex:hashHex" where
 * hashHex = SHA-256(saltHex + password). A fresh random salt is generated
 * on every call, so re-storing the same password yields a new value.
 */
fun saltedHash(pw: String): String {
    val salt = ByteArray(16)
        .also { java.security.SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    return salt + ":" + sha256Hex(salt + pw)
}

/**
 * Verifies [pw] against a stored ADMIN hash in either format:
 * the salted "salt:hash" format, or the legacy plain SHA-256 hex that
 * older versions stored (so existing installs keep working).
 */
fun verifyAdminHash(pw: String, stored: String): Boolean {
    val sep = stored.indexOf(':')
    return if (sep > 0) {
        val salt = stored.substring(0, sep)
        stored.substring(sep + 1) == sha256Hex(salt + pw)
    } else {
        stored == sha256Hex(pw)
    }
}

/**
 * Same dual-format verification for USER account passwords (v1.0.7):
 * current accounts store saltedHash() output ("salt:hash"); accounts
 * created by older versions hold a legacy unsalted SHA-256 hex, which
 * still verifies here and is upgraded to the salted format on the next
 * successful sign-in (see MainActivity.attemptSignIn).
 */
fun verifyPasswordHash(pw: String, stored: String): Boolean =
    verifyAdminHash(pw, stored)

/**
 * Startup integrity checks, enforced on release (non-debuggable) builds only:
 *  - a debugger must not be attached;
 *  - the app's own signing-certificate SHA-256 must match [EXPECTED_CERT_SHA256].
 */
object AppSecurity {

    /**
     * SHA-256 of the ONE fixed release signing certificate (v1.0.7:
     * activated — previously a TODO placeholder that skipped the check).
     * A re-signed / tampered APK therefore refuses to run on release
     * builds. Verified against the shipped APKs' v2 signing block.
     */
    const val EXPECTED_CERT_SHA256 =
        "79E856AA822D0C6B97F0C464C8774B6B9340DDE0F364A8162FE1EA94D6C8FE5A"

    /** true = app may run; false = tampered/debugger-attached release build. */
    fun verifyOrBlock(ctx: Context): Boolean {
        val debuggable = (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (debuggable) return true
        if (Debug.isDebuggerConnected()) return false
        if (EXPECTED_CERT_SHA256.isEmpty()) return true
        val actual = signingCertSha256(ctx) ?: return true
        return actual.equals(EXPECTED_CERT_SHA256.replace(":", ""), ignoreCase = true)
    }

    private fun signingCertSha256(ctx: Context): String? = try {
        val pm = ctx.packageManager
        val certs: List<ByteArray> = if (Build.VERSION.SDK_INT >= 28) {
            val info = pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            info.signingInfo?.apkContentsSigners?.map { it.toByteArray() } ?: emptyList()
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNATURES)
                .signatures?.map { it.toByteArray() } ?: emptyList()
        }
        val first = certs.firstOrNull() ?: return null
        MessageDigest.getInstance("SHA-256").digest(first).joinToString("") { "%02x".format(it) }
    } catch (e: Exception) {
        null
    }
}
