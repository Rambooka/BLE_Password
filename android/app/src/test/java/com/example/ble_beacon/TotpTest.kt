package com.example.ble_beacon

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** RFC 4648 base32 and RFC 6238 TOTP vectors (same TOTP vectors as tests/host/totp_test.c). */
class TotpTest {
    @Test
    fun base32Rfc4648Vectors() {
        assertArrayEquals("f".toByteArray(), Totp.decodeBase32("MY======"))
        assertArrayEquals("fo".toByteArray(), Totp.decodeBase32("MZXQ===="))
        assertArrayEquals("foo".toByteArray(), Totp.decodeBase32("MZXW6==="))
        assertArrayEquals("foob".toByteArray(), Totp.decodeBase32("MZXW6YQ="))
        assertArrayEquals("fooba".toByteArray(), Totp.decodeBase32("MZXW6YTB"))
        assertArrayEquals("foobar".toByteArray(), Totp.decodeBase32("MZXW6YTBOI======"))
    }

    @Test
    fun base32IsForgiving() {
        // Lowercase, spaces, no padding: how sites typically show the secret.
        assertArrayEquals("foobar".toByteArray(), Totp.decodeBase32("mzxw 6ytb oi"))
        assertNull(Totp.decodeBase32(""))
        assertNull(Totp.decodeBase32("not base32!"))
    }

    @Test
    fun totpRfc6238Sha1() {
        val key = "12345678901234567890".toByteArray()
        assertEquals("94287082", Totp.code(key, 59, 8))
        assertEquals("07081804", Totp.code(key, 1111111109, 8))
        assertEquals("14050471", Totp.code(key, 1111111111, 8))
        assertEquals("89005924", Totp.code(key, 1234567890, 8))
        assertEquals("69279037", Totp.code(key, 2000000000, 8))
        assertEquals("287082", Totp.code(key, 59))
    }
}
