package com.example.ble_beacon

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * TOTP helpers (fw 1.6.0+: 2 taps on the dongle types the current code).
 *
 * Sites show the 2FA secret as base32 text (the same string the QR code
 * carries); the app decodes it here and sends the raw bytes, sealed, to the
 * dongle, which computes RFC 6238 codes itself (HMAC-SHA1, 30 s, 6 digits).
 * [code] mirrors the firmware so the app can show what the dongle will type.
 */
object Totp {
    const val KEY_MAX_LEN = 64
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    /**
     * Decode a base32 secret (RFC 4648). Case, spaces, dashes and '=' padding
     * are ignored, since sites format it in different ways. Returns null if
     * it isn't valid base32 or decodes to nothing.
     */
    fun decodeBase32(text: String): ByteArray? {
        val clean = text.uppercase().filter { it != ' ' && it != '-' && it != '=' }
        if (clean.isEmpty()) return null
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (c in clean) {
            val v = ALPHABET.indexOf(c)
            if (v < 0) return null
            buffer = (buffer shl 5) or v
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out.write((buffer shr bits) and 0xFF)
            }
        }
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }

    /** RFC 6238 code for [unixSeconds] (HMAC-SHA1, 30 s steps). */
    fun code(key: ByteArray, unixSeconds: Long, digits: Int = 6): String {
        val counter = unixSeconds / 30
        val msg = ByteArray(8) { i -> (counter shr (56 - 8 * i)).toByte() }
        val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(key, "HmacSHA1")) }
            .doFinal(msg)
        val off = mac[mac.size - 1].toInt() and 0x0F
        val bin = ((mac[off].toInt() and 0x7F) shl 24) or
            ((mac[off + 1].toInt() and 0xFF) shl 16) or
            ((mac[off + 2].toInt() and 0xFF) shl 8) or
            (mac[off + 3].toInt() and 0xFF)
        var mod = 1
        repeat(digits) { mod *= 10 }
        return (bin % mod).toString().padStart(digits, '0')
    }
}
