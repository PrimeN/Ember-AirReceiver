// Modified for Ember AirReceiver (2026).
// Licensed under the Apache License, Version 2.0 — see LICENSE and NOTICE.
package app.ember.airreceiver.airplay.audio

import app.ember.airreceiver.util.Logger
import java.io.DataInputStream
import java.io.EOFException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Receives authenticated AirPlay buffered audio and schedules it against a local playout clock. */
internal class BufferedAudioServer(
    private val format: BufferedAudioFormat,
    private val peer: InetAddress,
    private val onFinished: () -> Unit,
    private val onPlaybackFailed: () -> Unit
) {
    private val serverSocket = ServerSocket(0, 8, InetAddress.getByName("0.0.0.0"))
    private val queue = ArrayBlockingQueue<BufferedAudioPacket.Frame>(BUFFER_FRAMES)
    private val packetReader = BufferedAudioPacket(format.key)
    private val lock = Any()
    @Volatile private var running = false
    @Volatile private var playing = false
    @Volatile private var flushOutput = false
    private var client: Socket? = null
    private var anchor: Anchor? = null
    private var minimumTimestamp: Int? = null
    private var minimumSequence: Int? = null
    private var flushFromTimestamp: Int? = null
    private var flushFromSequence: Int? = null
    private var flushGeneration = 0L
    private var inputEnded = false

    val dataPort: Int get() = serverSocket.localPort

    private val playback = AudioPlaybackEngine(
        format.sampleRate, format.channels, format.codec, format.samplesPerPacket,
        nextFrame = ::nextFrame,
        hasPendingFlush = { flushOutput || !playing },
        presentationNanos = ::presentationNanos,
        onPlaybackFailed = {
            stop()
            onPlaybackFailed()
        },
        isRunning = { running }
    )

    fun start(scope: CoroutineScope) {
        running = true
        scope.launch(Dispatchers.IO) { playback.runPlayback() }
        scope.launch(Dispatchers.IO) { receive() }
    }

    fun setVolume(volume: Float) = playback.setVolume(volume)

    fun setRate(rate: Int, rtpTime: Int?) = synchronized(lock) {
        if (rate == 0) {
            playing = false
            anchor = null
            flushOutput = true
        } else {
            playing = true
            if (rtpTime != null) {
                val current = anchor
                val localTime = current?.map(rtpTime, format.sampleRate)
                    ?.takeIf { it - System.nanoTime() in -2_000_000_000L..2_000_000_000L }
                    ?: (System.nanoTime() + PREROLL_NANOS)
                anchor = Anchor(rtpTime, localTime)
                queue.removeIf { it.audio.rtpTime - rtpTime < 0 }
            }
        }
    }

    fun flush(fromTimestamp: Int?, fromSequence: Int?, untilTimestamp: Int?, untilSequence: Int?) = synchronized(lock) {
        minimumTimestamp = untilTimestamp
        minimumSequence = untilSequence
        flushFromTimestamp = fromTimestamp
        flushFromSequence = fromSequence
        queue.removeIf { frame ->
            (fromTimestamp != null || fromSequence != null) && inFlushWindow(frame)
        }
        if (fromTimestamp == null && fromSequence == null) {
            queue.clear()
            playing = false
            anchor = null
            flushOutput = true
            flushGeneration++
        }
    }

    private fun inFlushWindow(frame: BufferedAudioPacket.Frame): Boolean {
        val fromTimestamp = flushFromTimestamp
        val fromSequence = flushFromSequence
        if (fromTimestamp != null && frame.audio.rtpTime - fromTimestamp < 0) return false
        if (fromSequence != null && BufferedAudioPacket.sequenceDistance(frame.sequence, fromSequence) < 0) return false
        val untilTimestamp = minimumTimestamp
        val untilSequence = minimumSequence
        return (untilTimestamp != null && frame.audio.rtpTime - untilTimestamp < 0) ||
            (untilSequence != null && BufferedAudioPacket.sequenceDistance(frame.sequence, untilSequence) < 0)
    }

    private fun receive() {
        try {
            while (running) {
                val socket = serverSocket.accept()
                val accepted = synchronized(lock) {
                    (running && socket.inetAddress == peer).also { if (it) client = socket }
                }
                socket.use {
                    if (!accepted) return@use
                    val input = DataInputStream(socket.getInputStream().buffered())
                    while (running) {
                        val generation = synchronized(lock) { flushGeneration }
                        val frame = packetReader.read(input) ?: continue
                        while (running) {
                            val done = synchronized(lock) {
                                generation != flushGeneration || inFlushWindow(frame) || queue.offer(frame)
                            }
                            if (done) break
                            Thread.sleep(10)
                        }
                    }
                }
            }
        } catch (_: EOFException) {
            // Allow authenticated frames already buffered to finish after the data socket closes.
            synchronized(lock) { inputEnded = true }
        } catch (failure: Exception) {
            if (running) {
                Logger.w("Buffered audio connection stopped: ${failure.javaClass.simpleName}")
                stop()
                onFinished()
            }
        } finally {
            runCatching { serverSocket.close() }
        }
    }

    private fun nextFrame(): RealtimeAudioFrame? {
        val frame = synchronized(lock) {
            if (flushOutput) {
                flushOutput = false
                return AudioReorderBuffer.FLUSH
            }
            if (playing) queue.poll()?.audio else null
        }
        if (frame == null) {
            if (synchronized(lock) { running && inputEnded && queue.isEmpty() }) {
                stop()
                onFinished()
            } else {
                TimeUnit.MILLISECONDS.sleep(10)
            }
        }
        return frame
    }

    private fun presentationNanos(rtpTime: Int): Long = synchronized(lock) {
        val clock = anchor ?: Anchor(rtpTime, System.nanoTime() + PREROLL_NANOS).also { anchor = it }
        clock.map(rtpTime, format.sampleRate)
    }

    fun stop() = synchronized(lock) {
        running = false
        queue.clear()
        runCatching { client?.close() }
        runCatching { serverSocket.close() }
        Unit
    }

    private data class Anchor(val rtpTime: Int, val localNanos: Long) {
        fun map(timestamp: Int, sampleRate: Int): Long =
            localNanos + (timestamp - rtpTime).toLong() * 1_000_000_000L / sampleRate
    }

    companion object {
        private const val BUFFER_FRAMES = 256
        const val BUFFER_BYTES = BUFFER_FRAMES * BufferedAudioPacket.MAX_PACKET_BYTES
        private const val PREROLL_NANOS = 180_000_000L
    }
}
