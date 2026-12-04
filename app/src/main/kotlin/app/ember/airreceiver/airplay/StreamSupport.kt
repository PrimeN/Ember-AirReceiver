// Original file for Ember AirReceiver.
// Licensed under the Apache License, Version 2.0 — see LICENSE and NOTICE.
package app.ember.airreceiver.airplay

/** Stream types handled by Ember's AirPlay receiver. */
object StreamSupport {
    const val TYPE_MIRROR_VIDEO = 110
    const val TYPE_REALTIME_AUDIO = 96
    const val TYPE_BUFFERED_AUDIO = 103

    enum class Notice {
        BUFFERED_AUDIO_UNSUPPORTED
    }
}
