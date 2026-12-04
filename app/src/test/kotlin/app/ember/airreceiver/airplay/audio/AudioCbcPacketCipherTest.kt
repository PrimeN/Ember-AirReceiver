// Modified for Ember AirReceiver (2026).
// Licensed under the Apache License, Version 2.0 — see LICENSE and NOTICE.
package app.ember.airreceiver.airplay.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class AudioCbcPacketCipherTest {
    @Test
    fun `decrypts NIST CBC blocks and restarts the IV for each packet`() {
        // NIST SP 800-38A F.2.2, AES-128 CBC.
        val cipher = AudioCbcPacketCipher(hex("2b7e151628aed2a6abf7158809cf4f3c"), hex("000102030405060708090a0b0c0d0e0f"))
        val first = hex("7649abac8119b246cee98e9b12e9197d")
        val second = hex("5086cb9b507219ee95db113a917678b2")
        val plainFirst = hex("6bc1bee22e409f96e93d7e117393172a")
        val plainSecond = hex("ae2d8a571e03ac9c9eb76fac45af8e51")
        val tail = hex("102030")
        assertArrayEquals(plainFirst + plainSecond + tail, cipher.decrypt(first + second + tail))
        assertArrayEquals(plainFirst, cipher.decrypt(first))
        assertArrayEquals(tail, cipher.decrypt(tail))
    }

    private fun hex(value: String): ByteArray =
        value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
