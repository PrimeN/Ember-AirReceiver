// Original file for Ember AirReceiver.
// Licensed under the Apache License, Version 2.0 — see LICENSE and NOTICE.
package app.ember.airreceiver.airplay.audio

internal class BufferedAudioFormat(
    val key: ByteArray,
    val sampleRate: Int,
    val channels: Int,
    val codec: Int,
    val samplesPerPacket: Int
) {
    companion object {
        fun fromSetup(stream: Map<*, *>): BufferedAudioFormat? {
            val key = (stream["shk"] as? ByteArray)?.takeIf { it.size == 32 } ?: return null
            val format = (stream["audioFormat"] as? Number)?.toLong()
            val defaultRate = when (format) {
                null, 0L, 0x40000L, 0x400000L -> 44100
                0x100000L, 0x800000L -> 48000
                else -> return null
            }
            val advertisedCodec = (stream["ct"] as? Number)?.toInt()
            val formatCodec = when (format) {
                0x40000L, 0x100000L -> AudioStreamServer.CT_ALAC
                0x400000L, 0x800000L -> AudioStreamServer.CT_AAC_LC
                else -> null
            }
            val codec = when (advertisedCodec) {
                null -> formatCodec ?: AudioStreamServer.CT_AAC_LC
                2 -> AudioStreamServer.CT_ALAC
                3, 4 -> AudioStreamServer.CT_AAC_LC
                else -> return null
            }
            if (formatCodec != null && codec != formatCodec) return null
            val rate = (stream["sr"] as? Number)?.toInt() ?: defaultRate
            if (rate !in setOf(44100, 48000) || (formatCodec != null && rate != defaultRate)) return null
            val channels = (stream["channels"] as? Number)?.toInt() ?: 2
            if (channels !in 1..2) return null
            val samples = (stream["spf"] as? Number)?.toInt() ?: if (codec == AudioStreamServer.CT_ALAC) 352 else 1024
            if (samples !in 1..4096) return null
            return BufferedAudioFormat(key.copyOf(), rate, channels, codec, samples)
        }
    }
}
