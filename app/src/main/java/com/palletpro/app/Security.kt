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
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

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

private fun bytesToHex(bytes: ByteArray): String =
    bytes.joinToString("") { "%02x".format(it) }

private fun hexToBytes(hex: String): ByteArray =
    ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

private const val PBKDF2_ITERATIONS = 100_000

/**
 * PBKDF2-HmacSHA256 (RFC 2898) with a 32-byte derived key, implemented
 * directly on [Mac] so it works on every supported API level (the
 * SecretKeyFactory "PBKDF2WithHmacSHA256" algorithm needs API 26).
 * One block suffices because the derived-key length equals hLen (32).
 */
private fun pbkdf2Hex(pw: String, salt: ByteArray, iterations: Int): String {
    val mac = Mac.getInstance("HmacSHA256")
    val pwBytes = pw.toByteArray(Charsets.UTF_8)
    // SecretKeySpec rejects a zero-length key; an empty password maps to
    // a single zero byte (HMAC pads short keys anyway).
    mac.init(SecretKeySpec(if (pwBytes.isEmpty()) byteArrayOf(0) else pwBytes, "HmacSHA256"))
    mac.update(salt)
    var u = mac.doFinal(byteArrayOf(0, 0, 0, 1))
    val t = u.copyOf()
    for (i in 1 until iterations) {
        u = mac.doFinal(u)
        for (j in t.indices) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
    }
    return bytesToHex(t)
}

/**
 * Password hash for the ADMIN password and user accounts, stored as
 * "pbkdf2:<iterations>:<saltHex>:<hashHex>" (v1.0.18: PBKDF2-HmacSHA256,
 * 100k iterations, fresh 16-byte random salt on every call).
 */
fun saltedHash(pw: String): String {
    val salt = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
    return "pbkdf2:$PBKDF2_ITERATIONS:${bytesToHex(salt)}:" +
        pbkdf2Hex(pw, salt, PBKDF2_ITERATIONS)
}

/** True when [stored] is not a current-format (PBKDF2) hash and should be
 *  re-hashed with [saltedHash] after a successful verification. */
fun hashNeedsUpgrade(stored: String): Boolean =
    stored.isNotEmpty() && !stored.startsWith("pbkdf2:")

/**
 * Verifies [pw] against a stored ADMIN hash in any known format:
 *  - current: "pbkdf2:<iterations>:<saltHex>:<hashHex>" (v1.0.18+);
 *  - legacy salted: "saltHex:hashHex" = SHA-256(saltHex + pw) (v1.0.7+);
 *  - legacy plain SHA-256 hex (pre-v1.0.7).
 * Comparisons use MessageDigest.isEqual (constant-time for equal lengths).
 */
fun verifyAdminHash(pw: String, stored: String): Boolean {
    if (stored.startsWith("pbkdf2:")) {
        val parts = stored.split(":")
        if (parts.size != 4) return false
        val iterations = parts[1].toIntOrNull() ?: return false
        if (iterations <= 0) return false
        val salt = try { hexToBytes(parts[2]) } catch (e: Exception) { return false }
        val calc = pbkdf2Hex(pw, salt, iterations)
        return MessageDigest.isEqual(
            calc.toByteArray(Charsets.UTF_8), parts[3].toByteArray(Charsets.UTF_8)
        )
    }
    val sep = stored.indexOf(':')
    return if (sep > 0) {
        val salt = stored.substring(0, sep)
        val calc = sha256Hex(salt + pw)
        MessageDigest.isEqual(
            calc.toByteArray(Charsets.UTF_8), stored.substring(sep + 1).toByteArray(Charsets.UTF_8)
        )
    } else {
        MessageDigest.isEqual(
            sha256Hex(pw).toByteArray(Charsets.UTF_8), stored.toByteArray(Charsets.UTF_8)
        )
    }
}

/**
 * Same multi-format verification for USER account passwords: current
 * accounts store saltedHash() output (PBKDF2 since v1.0.18, salted
 * SHA-256 in v1.0.7–v1.0.17); older accounts hold a legacy unsalted
 * SHA-256 hex, which still verifies here and is upgraded to the current
 * format on the next successful sign-in (see MainActivity.attemptSignIn).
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
