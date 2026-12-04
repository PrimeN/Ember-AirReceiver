// Original file for Ember AirReceiver.
// Licensed under the Apache License, Version 2.0 — see LICENSE and NOTICE.
package app.ember.airreceiver.airplay.rtsp

import app.ember.airreceiver.airplay.audio.AudioStreamServer
import app.ember.airreceiver.airplay.pairing.PlistCodec
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class BufferedAudioSetupTest {
    @Test
    fun `negotiates buffered audio from its stream key and routes rate and flush controls`() {
        val state = RtspSessionState().apply { currentRemoteAddress = InetAddress.getLoopbackAddress() }
        var codec = 0
        var rate: Pair<Int, Int?>? = null
        var flush: List<Int?>? = null
        val control = RtspMirrorHandler(
            sessionState = state,
            audioEnabled = true,
            onMirrorSetupKeys = { _, _, _, _, _ -> error("Buffered audio uses a separate stream key") },
            onMirrorStreamStart = { 0 },
            onMirrorAudioStart = { _, _, _, _ -> 0 to 0 },
            onBufferedAudioStart = { format, _ -> codec = format.codec; 5000 },
            onBufferedRate = { newRate, timestamp -> rate = newRate to timestamp },
            onBufferedFlush = { fromTime, fromSeq, untilTime, untilSeq ->
                flush = listOf(fromTime, fromSeq, untilTime, untilSeq)
            }
        )
        val stream = mapOf("type" to 103, "ct" to 3, "audioFormat" to 0x400000L)
        assertEquals(461, control.handleMirrorSetup(request("SETUP", mapOf("streams" to listOf(stream)))).statusCode)
        val setup = control.handleMirrorSetup(
            request("SETUP", mapOf("streams" to listOf(stream + ("shk" to ByteArray(32)))))
        )
        assertEquals(200, setup.statusCode)
        assertEquals(AudioStreamServer.CT_AAC_LC, codec)
        assertFalse(state.mirrorKeysReady)
        val accepted = (PlistCodec.decode(requireNotNull(setup.bodyBytes))["streams"] as List<*>).single() as Map<*, *>
        assertEquals(5000L, accepted["dataPort"])

        assertEquals(200, control.handleBufferedControl(request("SETRATEANCHORTIME", mapOf("rate" to 1, "rtpTime" to 60)), false).statusCode)
        assertEquals(1 to 60, rate)
        assertEquals(200, control.handleBufferedControl(request("FLUSHBUFFERED", mapOf("flushUntilTS" to 80, "flushUntilSeq" to 9)), true).statusCode)
        assertEquals(listOf(null, null, 80, 9), flush)
    }

    private fun request(method: String, fields: Map<String, Any?>) =
        RtspRequest(method, "/", emptyMap(), "", PlistCodec.encode(fields))
}
