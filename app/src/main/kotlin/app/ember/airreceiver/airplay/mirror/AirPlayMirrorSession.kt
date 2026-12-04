// Modified for Ember AirReceiver (2026).
// Licensed under the Apache License, Version 2.0 — see LICENSE and NOTICE.
package app.ember.airreceiver.airplay.mirror

import android.view.Surface
import app.ember.airreceiver.airplay.StreamSupport
import app.ember.airreceiver.airplay.audio.AudioStreamServer
import app.ember.airreceiver.airplay.audio.BufferedAudioFormat
import app.ember.airreceiver.airplay.audio.BufferedAudioServer
import app.ember.airreceiver.airplay.nowplaying.NowPlayingState
import app.ember.airreceiver.airplay.timing.AirPlayNtpClient
import app.ember.airreceiver.service.ProtocolState
import app.ember.airreceiver.util.Logger
import java.net.ServerSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import app.ember.airreceiver.airplay.StreamStats

/**
 * AirPlayMirrorSession — Runs the AirPlay 2 mirroring streams of a session.
 *
 * WHAT: Owns the AirPlay 2 building blocks — the decrypted FairPlay/ECDH keys, the event
 * channel, the NTP client, the H.264 mirror data server, the mirror audio server and the
 * buffered audio-only server (type 103).
 *
 * WHY: AirPlay 2 mirroring is a protocol of its own: it needs its own keys, its own sockets
 * and its own lifecycle (a mirror session can add and drop single streams while it stays
 * alive). Bundling that in one object keeps the teardown of a mirroring session in one place.
 *
 * HOW: The owner hands over the scope, the Surface provider, the mirror resolution, the shared
 * now-playing state and the callbacks that report a session to the UI:
 *   val mirror = AirPlayMirrorSession(scope, videoSurfaceProvider, 1920, 1080, nowPlaying,
 *                                     onSenderNameChanged, onVideoSessionChanged, onStateChanged)
 *   mirror.startMirrorKeys(aesKey, ecdhSecret, aesIv, remoteAddress, timingPort)
 *
 * Example:
 *   val (eventPort, timingPort) = mirror.startMirrorKeys(key, secret, iv, addr, port)
 */
internal class AirPlayMirrorSession(
    /** Scope of the owning receiver — the event channel and the servers run in it. */
    private val scope: CoroutineScope,
    /** Lazy Surface provider — used by the mirror data server to render onto the Surface. */
    private val videoSurfaceProvider: () -> Surface?,
    /** Advertised mirroring width (from the "high resolution" setting). */
    private val mirrorWidth: Int,
    /** Advertised mirroring height (from the "high resolution" setting). */
    private val mirrorHeight: Int,
    /** Shared now-playing state — the mirror streams report their kind into it. */
    private val nowPlaying: NowPlayingState,
    /** Reports the sender name to the UI (called before the state change). */
    private val onSenderNameChanged: (String) -> Unit,
    /** Reports whether the session carries video (an audio-only session must not steal the screen). */
    private val onVideoSessionChanged: (hasVideo: Boolean) -> Unit,
    /** Publishes the protocol state of the session. */
    private val onStateChanged: (ProtocolState) -> Unit,
    private val onVideoFailure: (stage: String, mediaSubmitted: Boolean) -> Unit = { _, _ -> },
    private val hevcEnabled: Boolean = false,
    private val advertisedFps: Int = 60,
    private val onStreamSetup: (Int) -> Unit = {},
    private val mirrorFormat: () -> app.ember.airreceiver.settings.MirrorFormat = {
        app.ember.airreceiver.settings.MirrorFormat(mirrorWidth, mirrorHeight, advertisedFps, hevcEnabled)
    }
) {

    // AirPlay 2 mirroring: data stream server + event channel + keys (set during SETUP).
    private var videoGeneration = 0L
    private var firstFrameTimeout: Job? = null
    @Volatile private var mirrorServer: MirrorStreamServer? = null
    @Volatile private var audioServer: AudioStreamServer? = null
    @Volatile private var bufferedAudioServer: BufferedAudioServer? = null
    @Volatile private var ntpClient: AirPlayNtpClient? = null
    @Volatile private var eventSocket: ServerSocket? = null
    @Volatile private var eventClientSocket: java.net.Socket? = null
    @Volatile private var mirrorAesKey: ByteArray? = null
    @Volatile private var mirrorEcdhSecret: ByteArray? = null
    @Volatile private var mirrorPeer: java.net.InetAddress? = null
    @Volatile private var mirrorAesIv: ByteArray? = null

    /**
     * Mirror SETUP msg 1: stash the decrypted AES key + pairing secret, open the event
     * channel (macOS connects to it), and switch the UI to the streaming surface.
     * @return the event channel's TCP port.
     */
    internal fun startMirrorKeys(
        aesKey: ByteArray,
        ecdhSecret: ByteArray,
        aesIv: ByteArray,
        remoteAddress: java.net.InetAddress,
        senderTimingPort: Int,
    ): Pair<Int, Int> {
        releaseSession()
        mirrorPeer = remoteAddress
        mirrorAesKey = aesKey
        mirrorEcdhSecret = ecdhSecret
        mirrorAesIv = aesIv
        val port = startEventChannel()
        val ntp = AirPlayNtpClient(remoteAddress, senderTimingPort).also { ntpClient = it; it.start(scope) }
        Logger.i("Mirror keys set; eventPort=$port timingPort=${ntp.localPort} (sender timing $senderTimingPort)")
        return port to ntp.localPort
    }

    internal fun startBufferedEvents(peer: java.net.InetAddress): Int {
        releaseSession()
        mirrorPeer = peer
        return startEventChannel()
    }

    private fun startEventChannel(): Int {
        // Explicit IPv4 wildcard — see RtspHandler.bindRtspSocket() for why.
        val event = ServerSocket(0, 50, java.net.InetAddress.getByName("0.0.0.0"))
        eventSocket = event
        // Accept + drain the event connection. We don't act on events yet, but macOS expects
        // the advertised event port to be connectable, so keep it open and readable.
        scope.launch(Dispatchers.IO) {
            try {
                event.accept().use { s ->
                    eventClientSocket = s
                    Logger.i("Event channel: macOS connected from ${s.inetAddress.hostAddress}")
                    val buf = ByteArray(4096)
                    val input = s.getInputStream()
                    while (isActive && input.read(buf) != -1) { /* drain */ }
                }
            } catch (e: Exception) {
                if (eventSocket != null) Logger.d("Event channel closed")
            } finally {
                eventClientSocket = null
            }
        }
        return event.localPort
    }

    /**
     * Mirror SETUP msg 2: start the data-stream server for the requested stream.
     * @return the data server's TCP port (macOS connects here to send H.264).
     */
    @Synchronized
    internal fun startMirrorStream(streamConnectionId: Long): Int {
        val aesKey = mirrorAesKey ?: return 0
        val ecdhSecret = mirrorEcdhSecret ?: return 0
        onSenderNameChanged("AirPlay")
        mirrorServer?.stop()
        firstFrameTimeout?.cancel()
        val generation = ++videoGeneration
        val format = mirrorFormat()
        val server = MirrorStreamServer(
            aesKey, ecdhSecret, streamConnectionId, videoSurfaceProvider, format.width, format.height,
            hevcEnabled = format.hevc, onFrameRendered = { reportFirstFrame(generation) }, timingClient = ntpClient
        )
        mirrorServer = server
        onStreamSetup(110)
        nowPlaying.videoPlaying = true
        nowPlaying.emitNowPlaying()
        onVideoSessionChanged(true)
        onStateChanged(ProtocolState.NEGOTIATING)
        firstFrameTimeout = scope.launch {
            delay(15_000)
            reportVideoTimeout(generation)
        }
        server.start(scope)
        StreamStats.videoAdvertised = "${format.width}x${format.height} @ ${format.fps}"
        return server.dataPort
    }

    @Synchronized
    private fun reportFirstFrame(generation: Long) {
        if (generation != videoGeneration || firstFrameTimeout == null) return
        firstFrameTimeout?.cancel()
        firstFrameTimeout = null
        onStateChanged(ProtocolState.CONNECTED)
    }

    @Synchronized
    private fun reportVideoTimeout(generation: Long) {
        if (generation != videoGeneration || firstFrameTimeout == null) return
        firstFrameTimeout = null
        val stage = StreamStats.videoStage
        val mediaSubmitted = StreamStats.videoSubmitted.get() > 0
        mirrorServer?.stop()
        mirrorServer = null
        nowPlaying.videoPlaying = false
        nowPlaying.emitNowPlaying()
        onVideoFailure(stage, mediaSubmitted)
        onStateChanged(ProtocolState.ERROR)
    }

    @Synchronized
    private fun releaseVideo() {
        ++videoGeneration
        firstFrameTimeout?.cancel()
        firstFrameTimeout = null
        mirrorServer?.stop()
        mirrorServer = null
    }

    /** Mirror SETUP audio stream (type 96): start the AAC-ELD / AAC-LC / ALAC audio server. @return (dataPort, controlPort). */
    internal fun startMirrorAudio(sampleRate: Int, channels: Int, codecType: Int, framesPerPacket: Int): Pair<Int, Int> {
        onSenderNameChanged("AirPlay")
        onStreamSetup(96)
        val aesKey = mirrorAesKey ?: run { Logger.e("audio start before keys set"); return 0 to 0 }
        val ecdhSecret = mirrorEcdhSecret ?: return 0 to 0
        val aesIv = mirrorAesIv ?: return 0 to 0
        val server = AudioStreamServer(aesKey, ecdhSecret, aesIv, sampleRate, channels, codecType, framesPerPacket, ntpClient, mirrorPeer)
            .also { audioServer = it; it.setVolume(volume); it.start(scope) }
        nowPlaying.audioPlaying = true
        nowPlaying.emitNowPlaying()
        if (mirrorServer == null) {
            onVideoSessionChanged(false)
            onStateChanged(ProtocolState.CONNECTED)
        }
        Logger.i("Mirror audio server started: dataPort=${server.dataPort} controlPort=${server.controlPort}")
        return server.dataPort to server.controlPort
    }

    internal fun flushAudio(firstSequence: Int?) {
        audioServer?.flush(firstSequence)
    }

    /** Stops ONLY the mirror audio stream (macOS dynamic-stream TEARDOWN) — video keeps running. */
    internal fun stopMirrorAudio() {
        audioServer?.stop()
        audioServer = null
        nowPlaying.audioPlaying = bufferedAudioServer != null
        if (!nowPlaying.audioPlaying) nowPlaying.clearNowPlayingMetadata()
        nowPlaying.emitNowPlaying()
        Logger.i("Mirror audio stream stopped (video mirroring continues)")
    }

    /** Stops ONLY the mirror video stream (macOS dynamic-stream TEARDOWN) — audio keeps playing. */
    internal fun stopMirrorVideo() {
        releaseVideo()
        nowPlaying.videoPlaying = false
        nowPlaying.emitNowPlaying()   // audio may still be playing → now-playing card can take over
        Logger.i("Mirror video stream stopped (audio playback continues)")
    }

    @Synchronized
    internal fun startBufferedAudio(format: BufferedAudioFormat, peer: java.net.InetAddress): Int {
        bufferedAudioServer?.stop()
        lateinit var server: BufferedAudioServer
        server = BufferedAudioServer(
            format, peer,
            onFinished = { finishBufferedAudio(server, failed = false) },
            onPlaybackFailed = { finishBufferedAudio(server, failed = true) }
        )
        bufferedAudioServer = server
        onSenderNameChanged("AirPlay")
        onStreamSetup(StreamSupport.TYPE_BUFFERED_AUDIO)
        nowPlaying.audioPlaying = true
        nowPlaying.npNotice = null
        nowPlaying.emitNowPlaying()
        if (mirrorServer == null) {
            onVideoSessionChanged(false)
            onStateChanged(ProtocolState.CONNECTED)
        }
        server.setVolume(volume)
        server.start(scope)
        return server.dataPort
    }

    @Synchronized
    private fun finishBufferedAudio(server: BufferedAudioServer, failed: Boolean) {
        if (bufferedAudioServer !== server) return
        if (failed && audioServer == null && mirrorServer == null) {
            bufferedAudioServer = null
            nowPlaying.npNotice = StreamSupport.Notice.BUFFERED_AUDIO_UNSUPPORTED
            nowPlaying.emitNowPlaying()
        } else {
            stopBufferedAudio()
            if (audioServer == null && mirrorServer == null) onStateChanged(ProtocolState.ERROR)
        }
    }

    @Synchronized
    internal fun stopBufferedAudio() {
        bufferedAudioServer?.stop()
        bufferedAudioServer = null
        nowPlaying.audioPlaying = audioServer != null
        if (!nowPlaying.audioPlaying) nowPlaying.clearNowPlayingMetadata()
        nowPlaying.emitNowPlaying()
    }

    internal fun setBufferedRate(rate: Int, timestamp: Int?) {
        bufferedAudioServer?.setRate(rate, timestamp)
    }

    internal fun flushBuffered(fromTime: Int?, fromSequence: Int?, untilTime: Int?, untilSequence: Int?) {
        bufferedAudioServer?.flush(fromTime, fromSequence, untilTime, untilSequence)
    }

    /** Applies the volume the sender set (AirPlay dB) to the mirror audio server. */
    @Volatile private var volume = 0f

    internal fun setVolume(volume: Float) {
        this.volume = volume
        audioServer?.setVolume(volume)
        bufferedAudioServer?.setVolume(volume)
    }

    // ─── Teardown ────────────────────────────────────────────────────────────

    /** Stops the mirror data server, the mirror audio server and the buffered audio server. */
    internal fun releaseStreams() {
        releaseVideo()
        audioServer?.stop()
        audioServer = null
        bufferedAudioServer?.stop()
        bufferedAudioServer = null
    }

    /**
     * Releases the session-wide mirror resources: the NTP client, the event channel and the
     * FairPlay/ECDH keys.
     *
     * Clear the FairPlay/ECDH keys on FULL teardown only. This method runs on a genuine session
     * end (last-stream / session TEARDOWN, or control-connection close) — NOT on a per-stream
     * teardown, which goes through stopMirrorAudio/stopMirrorVideo and leaves the keys intact so
     * macOS can re-add a dynamic stream on the same live session without re-sending keys (that
     * dynamic-readd path is why the keys must survive a stream stop). Clearing here prevents a
     * brand-new control connection from reusing a previous session's stale keys.
     */
    internal fun releaseSession() {
        ntpClient?.stop()
        ntpClient = null
        try { eventClientSocket?.close() } catch (e: Exception) { /* non-fatal */ }
        eventClientSocket = null
        try { eventSocket?.close() } catch (e: Exception) { /* non-fatal */ }
        eventSocket = null
        mirrorAesKey = null
        mirrorEcdhSecret = null
        mirrorAesIv = null
        mirrorPeer = null
    }
}
