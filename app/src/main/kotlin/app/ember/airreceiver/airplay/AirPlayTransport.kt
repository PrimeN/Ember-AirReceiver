// Modified for Ember AirReceiver (2026).
// Licensed under the Apache License, Version 2.0 — see LICENSE and NOTICE.
package app.ember.airreceiver.airplay

import app.ember.airreceiver.airplay.discovery.MdnsService
import app.ember.airreceiver.airplay.rtsp.RtspHandler
import app.ember.airreceiver.airplay.timing.TimingHandler
import app.ember.airreceiver.service.ProtocolState
import app.ember.airreceiver.util.Logger
import app.ember.airreceiver.util.releaseQuietly
import app.ember.airreceiver.util.rethrowIfCancellation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Owns the receiver's network listeners and discovery registration. */
internal class AirPlayTransport(
    private val scope: CoroutineScope,
    private val displayName: String,
    private val createRtsp: () -> RtspHandler,
    private val createDiscovery: () -> MdnsService,
    private val onState: (ProtocolState) -> Unit,
    private val onSummary: (String) -> Unit
) {
    @Volatile var rtsp: RtspHandler? = null
        private set
    @Volatile private var discovery: MdnsService? = null
    private var timing: TimingHandler? = null
    private var closed = false

    val hasDiscovery: Boolean get() = discovery != null

    fun start() {
        scope.launch { startListeners() }
    }

    @Synchronized
    private fun startListeners() {
        if (closed || !scope.isActive || rtsp != null) return
        try {
            timing = TimingHandler().also { it.start(scope) }
            rtsp = createRtsp().also {
                it.start(scope, onListening = ::advertise, onFailure = ::listenerFailed)
            }
        } catch (failure: Exception) {
            failure.rethrowIfCancellation()
            listenerFailed(failure)
        }
    }

    @Synchronized
    private fun advertise() {
        if (closed || !scope.isActive) return
        discovery = createDiscovery().also { it.start(displayName.ifBlank { null }) }
    }

    fun readvertise() {
        scope.launch {
            synchronized(this@AirPlayTransport) {
                if (closed || !isActive) return@launch
                try {
                    discovery?.restart(displayName.ifBlank { null })
                } catch (failure: Exception) {
                    failure.rethrowIfCancellation()
                    Logger.e("Failed to re-advertise AirPlay discovery", failure)
                    onState(ProtocolState.ERROR)
                }
            }
        }
    }

    @Synchronized
    fun stop() {
        closed = true
        closeListeners()
    }

    @Synchronized
    private fun listenerFailed(failure: Exception) {
        if (closed || !scope.isActive) return
        closeListeners()
        onSummary("AirPlay TCP listener could not start on port 7000")
        Logger.e("AirPlay listener unavailable; tap AirPlay to retry", failure)
        onState(ProtocolState.ERROR)
    }

    private fun closeListeners() {
        val registration = discovery
        discovery = null
        releaseQuietly("RTSP handler") { rtsp?.stop() }
        rtsp = null
        releaseQuietly("Timing handler") { timing?.stop() }
        timing = null
        releaseQuietly("mDNS service") { registration?.stop() }
    }
}
