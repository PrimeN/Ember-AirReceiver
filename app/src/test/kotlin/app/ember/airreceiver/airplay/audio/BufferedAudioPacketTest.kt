// Original file for Ember AirReceiver.
// Licensed under the Apache License, Version 2.0 — see LICENSE and NOTICE.
package app.ember.airreceiver.airplay.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.DataInputStream

class BufferedAudioPacketTest {
    private val key = ByteArray(32) { it.toByte() }
    private val wirePacket = hex("002d80670001ffffff0012000000fec496bcf0eadf63c4ef9c05f3cd47958870d5d7dcbdaa0102030405060708")

    @Test
    fun `reads consecutive authenticated frames with independent packet boundaries`() {
        val parser = BufferedAudioPacket(key)
        val input = DataInputStream((wirePacket + wirePacket).inputStream())
        repeat(2) {
            val frame = requireNotNull(parser.read(input))
            assertEquals(0x670001, frame.sequence)
            assertEquals(-256, frame.audio.rtpTime)
            assertArrayEquals(hex("11223344556677"), frame.audio.payload)
        }
    }

    @Test
    fun `rejects modified payload and maintains framing for the next packet`() {
        val corrupt = wirePacket.copyOf().also { it[14] = 0 }
        val parser = BufferedAudioPacket(key)
        val input = DataInputStream((corrupt + wirePacket).inputStream())
        assertNull(parser.read(input))
        assertNotNull(parser.read(input))
    }

    @Test
    fun `sequence comparisons cross the 23 bit boundary`() {
        assertEquals(1, BufferedAudioPacket.sequenceDistance(0, 0x7fffff))
        assertEquals(-1, BufferedAudioPacket.sequenceDistance(0x7fffff, 0))
    }

    @Test
    fun `setup requires a negotiated key and a supported stereo format`() {
        val setup = mapOf("shk" to key, "audioFormat" to 0x40000L, "spf" to 352)
        val format = requireNotNull(BufferedAudioFormat.fromSetup(setup))
        assertEquals(2, format.codec)
        assertEquals(44100, format.sampleRate)
        assertNull(BufferedAudioFormat.fromSetup(setup - "shk"))
        assertNull(BufferedAudioFormat.fromSetup(setup + ("channels" to 6)))
    }

    private fun hex(value: String): ByteArray =
        value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
