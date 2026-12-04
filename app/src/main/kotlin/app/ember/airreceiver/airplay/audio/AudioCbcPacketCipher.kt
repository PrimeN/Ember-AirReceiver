// Modified for Ember AirReceiver (2026).
// Licensed under the Apache License, Version 2.0 — see LICENSE and NOTICE.
package app.ember.airreceiver.airplay.audio

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Decrypts the whole-block portion of an audio packet with a fresh IV. */
internal class AudioCbcPacketCipher(key: ByteArray, iv: ByteArray) {
    private val cipher = Cipher.getInstance("AES/CBC/NoPadding")
    private val keySpec = SecretKeySpec(key, "AES")
    private val ivSpec = IvParameterSpec(iv)

    fun decrypt(packet: ByteArray): ByteArray {
        val encryptedLength = packet.size - packet.size % 16
        if (encryptedLength == 0) return packet
        cipher.init(Cipher.DECRYPT_MODE, keySpec, ivSpec)
        val output = packet.copyOf()
        cipher.doFinal(packet, 0, encryptedLength, output, 0)
        return output
    }
}
