// Modified for Ember AirReceiver (2026).
// Licensed under the Apache License, Version 2.0 — see LICENSE and NOTICE.
package app.ember.airreceiver.airplay.rtsp

import app.ember.airreceiver.airplay.audio.BufferedAudioFormat
import app.ember.airreceiver.airplay.audio.BufferedAudioServer
import app.ember.airreceiver.airplay.StreamSupport
import app.ember.airreceiver.airplay.pairing.FairPlay
import app.ember.airreceiver.airplay.pairing.PlistCodec
import app.ember.airreceiver.util.Logger

/**
 * RtspMirrorHandler — handles the AirPlay 2 mirroring handshake (SETUP + FairPlay fp-setup).
 *
 * WHAT: Answers the binary-plist `SETUP` of an AirPlay 2 mirror session (it decrypts the AES
 * stream key, starts the video/audio data servers and replies with the allocated ports) and the
 * FairPlay `fp-setup` key exchange.
 *
 * WHY: Mirroring is the most protocol-heavy part of AirPlay: it mixes a binary plist, FairPlay
 * key material and three different stream types. Keeping it in its own class means the classic
 * RTSP verbs stay free of FairPlay details.
 *
 * Example:
 *   val mirror = RtspMirrorHandler(sessionState, audioEnabled = true, ...)
 *   val response = mirror.handleMirrorSetup(request)   // 200 OK with the stream ports
 */
internal class RtspMirrorHandler(
    private val sessionState: RtspSessionState,
    private val audioOnlyMode: Boolean = false,
    private val audioEnabled: Boolean,
    private val onMirrorSetupKeys: (
        aesKey: ByteArray, ecdhSecret: ByteArray, aesIv: ByteArray,
        remoteAddress: java.net.InetAddress, senderTimingPort: Int
    ) -> Pair<Int, Int>,
    private val onMirrorStreamStart: (streamConnectionId: Long) -> Int,
    private val onMirrorAudioStart: (sampleRate: Int, channels: Int, codecType: Int, framesPerPacket: Int) -> Pair<Int, Int>,
    private val admitPlayback: () -> Boolean = { true },
    private val approveAudioOnly: (String) -> Boolean = { true },
    private val onBufferedAudioStart: (BufferedAudioFormat, java.net.InetAddress) -> Int,
    private val onBufferedEventsStart: (java.net.InetAddress) -> Int = { 0 },
    private val onBufferedRate: (Int, Int?) -> Unit = { _, _ -> },
    private val onBufferedFlush: (Int?, Int?, Int?, Int?) -> Unit = { _, _, _, _ -> }
) {

    // ─── Shared session state (see [RtspSessionState]) ──────────────────────

    /** True once an AirPlay 2 mirroring SETUP has run on this connection. */
    private var isMirrorSession: Boolean
        get() = sessionState.isMirrorSession
        set(value) { sessionState.isMirrorSession = value }

    /** The FairPlay context of this connection (fp-setup + key decrypt). */
    private val fairPlay: FairPlay?
        get() = sessionState.fairPlay

    /** The pairing context of this connection — provides the ECDH secret for the stream key. */
    private val pairingSession: app.ember.airreceiver.airplay.pairing.PairingSession?
        get() = sessionState.pairingSession

    /** The sender's address — needed for AirPlay 2 NTP. */
    private val currentRemoteAddress: java.net.InetAddress?
        get() = sessionState.currentRemoteAddress

    /** The mirror streams that are currently running (96 = audio, 110 = video). */
    private val activeStreamTypes: MutableSet<Int>
        get() = sessionState.activeStreamTypes

    /** POST /fp-setup — FairPlay: 16-byte phase 1 → 142-byte reply; 164-byte phase 2 → 32-byte reply. */
    internal fun handleFpSetup(request: RtspRequest): RtspResponse = try {
        val fp = fairPlay!!
        val b = request.bodyBytes
        // Diagnostics: byte 4 is the FairPlay version (0x03 mirroring/browser video, 0x02 audio-only);
        // for phase 1, byte 14 is the mode (0..3). Confirms which path a given sender uses.
        val verMode = if (b.size >= 16) " v=0x%02x mode=%d".format(b[4].toInt() and 0xFF, b[14].toInt() and 0xFF)
                      else if (b.size >= 5) " v=0x%02x".format(b[4].toInt() and 0xFF) else ""
        val body = when (b.size) {
            16 -> fp.setup(b)
            164 -> fp.handshake(b)
            else -> throw IllegalArgumentException("unexpected fp-setup size ${b.size}")
        }
        Logger.i("fp-setup phase (${b.size}B in → ${body.size}B out)$verMode OK")
        RtspResponse(200, "OK", bodyBytes = body, contentType = OCTET_STREAM, protocol = request.responseProtocol())
    } catch (e: Exception) {
        Logger.e("fp-setup failed", e)
        RtspResponse(400, "Bad Request", protocol = request.responseProtocol())
    }

    /**
     * AirPlay 2 mirroring SETUP (binary plist). Two messages arrive on one connection:
     *  - msg 1 carries `ekey`+`eiv`+`timingPort` → FairPlay-decrypt the AES key, hand it
     *    (with the pairing secret) to the receiver, reply with event/timing ports.
     *  - msg 2 carries `streams`[type 110] → start the mirror data server, reply with its port.
     */
    internal fun handleMirrorSetup(request: RtspRequest): RtspResponse {
        return try {
            val req = PlistCodec.decode(request.bodyBytes)
            Logger.i("mirror SETUP plist: " + req.entries.joinToString { (k, v) ->
                "$k=" + when (v) {
                    is ByteArray -> "${v.size}B"
                    is List<*> -> "list[${v.size}]"
                    else -> v.toString()
                }
            })
            val response = mutableMapOf<String, Any?>()

            isMirrorSession = true
            val ekey = req["ekey"] as? ByteArray
            if (ekey != null) {
                val aesKey = fairPlay!!.decrypt(ekey)
                val ecdhSecret = pairingSession?.sharedSecret ?: error("mirror SETUP before pair-verify")
                val aesIv = (req["eiv"] as? ByteArray) ?: ByteArray(16)
                val senderTimingPort = (req["timingPort"] as? Long)?.toInt() ?: 0
                val remoteAddr = currentRemoteAddress ?: error("mirror SETUP without remote address")
                val (eventPort, timingPort) = onMirrorSetupKeys(aesKey, ecdhSecret, aesIv, remoteAddr, senderTimingPort)
                sessionState.mirrorKeysReady = true
                response["eventPort"] = eventPort.toLong()
                response["timingPort"] = timingPort.toLong()
                Logger.i("mirror SETUP keys OK — eventPort=$eventPort timingPort=$timingPort (sender timing $senderTimingPort)")
            }

            val streams = req["streams"] as? List<*>
            if (ekey == null && streams == null && req["timingProtocol"] == "PTP") {
                val peer = currentRemoteAddress ?: error("SETUP without remote address")
                val eventPort = onBufferedEventsStart(peer)
                if (eventPort > 0) {
                    response["eventPort"] = eventPort.toLong()
                    response["timingPort"] = 0L
                }
            }
            if (audioOnlyMode && streams?.any { ((it as? Map<*, *>)?.get("type") as? Number)?.toInt() == 110 } == true) {
                return RtspResponse(461, "Unsupported Transport", protocol = request.responseProtocol())
            }
            if (streams != null) {
                val types = streams.mapNotNull { ((it as? Map<*, *>)?.get("type") as? Number)?.toInt() }
                val video = 110 in types
                val audio = audioEnabled && (96 in types || StreamSupport.TYPE_BUFFERED_AUDIO in types)
                val audioOnly = audio && !video && 110 !in activeStreamTypes &&
                    (audioOnlyMode || StreamSupport.TYPE_BUFFERED_AUDIO in types ||
                        streams.any { stream ->
                            val codec = ((stream as? Map<*, *>)?.get("ct") as? Number)?.toInt()
                            codec == 2 || codec == 4
                        })
                if ((video || (audioEnabled && 96 in types)) && !sessionState.mirrorKeysReady) {
                    return RtspResponse(455, "Session unavailable", protocol = request.responseProtocol())
                }
                if (audioEnabled && StreamSupport.TYPE_BUFFERED_AUDIO in types && !video && 96 !in types &&
                    streams.none { item ->
                        val stream = item as? Map<*, *> ?: return@none false
                        (stream["type"] as? Number)?.toInt() == StreamSupport.TYPE_BUFFERED_AUDIO &&
                            BufferedAudioFormat.fromSetup(stream) != null
                    }) {
                    return RtspResponse(461, "Unsupported Audio Format", protocol = request.responseProtocol())
                }
                if (audioOnly && !sessionState.audioModeApproved) {
                    val sender = request.headers["User-Agent"]?.substringBefore("/") ?: ""
                    if (!approveAudioOnly(sender)) {
                        return RtspResponse(403, "Audio Playback Declined", protocol = request.responseProtocol())
                    }
                    sessionState.audioModeApproved = true
                }
                if ((video || audio) && !admitPlayback()) {
                    return RtspResponse(503, "Receiver Busy", protocol = request.responseProtocol())
                }
                val resStreams = streams.mapNotNull { s ->
                    val stream = s as? Map<*, *> ?: return@mapNotNull null
                    when ((stream["type"] as? Long)?.toInt()) {
                        110 -> {
                            val scid = (stream["streamConnectionID"] as? Long) ?: 0L
                            val dataPort = onMirrorStreamStart(scid)
                            activeStreamTypes.add(110)
                            Logger.i("mirror stream type=110 streamConnectionID=$scid dataPort=$dataPort")
                            mapOf("type" to 110L, "dataPort" to dataPort.toLong())
                        }
                        96 -> {
                            // Realtime-audio stream fields (codec type ct, samples-per-frame spf, latencies, …).
                            Logger.d("mirror stream type=96 dict: " + stream.entries.joinToString { (k, v) ->
                                "$k=" + when (v) { is ByteArray -> "${v.size}B"; is List<*> -> "list[${v.size}]"; else -> v.toString() }
                            })
                            if (!audioEnabled) {
                                Logger.i("mirror stream type=96 ignored (audio disabled in settings)")
                                return@mapNotNull null
                            }
                            val sr = (stream["sr"] as? Long)?.toInt() ?: 44100
                            val ch = (stream["channels"] as? Long)?.toInt() ?: 2
                            val ct = (stream["ct"] as? Long)?.toInt() ?: 8   // 8 = AAC-ELD (mirror), 4 = AAC-LC, 2 = ALAC
                            val spf = (stream["spf"] as? Long)?.toInt() ?: 352   // ALAC frameLength (samples/frame)
                            val (dataPort, controlPort) = onMirrorAudioStart(sr, ch, ct, spf)
                            activeStreamTypes.add(96)
                            Logger.i("audio stream type=96 (ct=$ct ${sr}Hz x$ch spf=$spf) dataPort=$dataPort controlPort=$controlPort")
                            mapOf("type" to 96L, "dataPort" to dataPort.toLong(), "controlPort" to controlPort.toLong())
                        }
                        StreamSupport.TYPE_BUFFERED_AUDIO -> {
                            if (!audioEnabled) return@mapNotNull null
                            val format = BufferedAudioFormat.fromSetup(stream) ?: return@mapNotNull null
                            val peer = currentRemoteAddress ?: return@mapNotNull null
                            val dataPort = onBufferedAudioStart(format, peer)
                            if (dataPort <= 0) return@mapNotNull null
                            activeStreamTypes.add(StreamSupport.TYPE_BUFFERED_AUDIO)
                            mapOf(
                                "type" to 103L, "dataPort" to dataPort.toLong(),
                                "audioBufferSize" to BufferedAudioServer.BUFFER_BYTES.toLong()
                            )
                        }
                        else -> {
                            Logger.i("mirror SETUP stream dict: " + stream.entries.joinToString { (k, v) ->
                                "$k=" + when (v) { is ByteArray -> "${v.size}B"; else -> v.toString() }
                            })
                            null
                        }
                    }
                }
                response["streams"] = resStreams
            }

            RtspResponse(
                200, "OK",
                bodyBytes = PlistCodec.encode(response),
                contentType = "application/x-apple-binary-plist",
                protocol = request.responseProtocol()
            )
        } catch (e: Exception) {
            Logger.e("mirror SETUP failed", e)
            RtspResponse(400, "Bad Request", protocol = request.responseProtocol())
        }
    }
    internal fun handleBufferedControl(request: RtspRequest, flush: Boolean): RtspResponse {
        if (StreamSupport.TYPE_BUFFERED_AUDIO !in activeStreamTypes) {
            return RtspResponse(200, "OK", protocol = request.responseProtocol())
        }
        return try {
            val fields = PlistCodec.decode(request.bodyBytes)
            fun int(name: String): Int? = (fields[name] as? Number)?.toInt()
            if (flush) {
                onBufferedFlush(int("flushFromTS"), int("flushFromSeq"), int("flushUntilTS"), int("flushUntilSeq"))
            } else {
                val rate = requireNotNull(int("rate"))
                require(rate == 0 || rate == 1)
                onBufferedRate(rate, int("rtpTime"))
            }
            RtspResponse(200, "OK", protocol = request.responseProtocol())
        } catch (_: IllegalArgumentException) {
            RtspResponse(400, "Bad Request", protocol = request.responseProtocol())
        }
    }

}
