// Original file for Ember AirReceiver.
// Licensed under the Apache License, Version 2.0 — see LICENSE and NOTICE.
package app.ember.airreceiver.airplay.audio

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.io.DataInputStream
import java.nio.ByteBuffer

internal class BufferedAudioPacket(key: ByteArray) {
    private val key = KeyParameter(key)
    private val cipher = ChaCha20Poly1305()

    fun read(input: DataInputStream): Frame? {
        val length = input.readUnsignedShort() - 2
        require(length in 37..MAX_PACKET_BYTES) { "Invalid buffered audio packet size" }
        val packet = ByteArray(length)
        input.readFully(packet)
        val nonceStart = length - 8
        val nonce = ByteArray(12)
        packet.copyInto(nonce, 4, nonceStart)
        val aad = packet.copyOfRange(4, 12)
        cipher.init(false, AEADParameters(key, 128, nonce, aad))
        val audio = ByteArray(nonceStart - 12 - 16)
        try {
            val written = cipher.processBytes(packet, 12, nonceStart - 12, audio, 0)
            cipher.doFinal(audio, written)
        } catch (_: InvalidCipherTextException) {
            return null
        }
        val header = ByteBuffer.wrap(packet)
        return Frame(header.int and SEQUENCE_MASK, RealtimeAudioFrame(audio, header.int))
    }

    data class Frame(val sequence: Int, val audio: RealtimeAudioFrame)

    companion object {
        const val MAX_PACKET_BYTES = 8192
        const val SEQUENCE_MASK = 0x7fffff

        fun sequenceDistance(value: Int, reference: Int): Int =
            ((value - reference + 0x400000) and SEQUENCE_MASK) - 0x400000
    }
}
