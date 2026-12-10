/*
 * Copyright (C) 2016 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.android.exoplayer2.util

import com.google.android.exoplayer2.PlaybackParameters

/**
 * A [MediaClock] whose position advances with real time based on the playback parameters when
 * started.
 *
 * @param clock A [Clock].
 */
class StandaloneMediaClock(private val clock: Clock) : MediaClock {

    private var started: Boolean = false
    private var baseUs: Long = 0
    private var baseElapsedMs: Long = 0
    private var playbackParameters: PlaybackParameters = PlaybackParameters.DEFAULT

    /** Starts the clock. Does nothing if the clock is already started. */
    fun start() {
        if (!started) {
            baseElapsedMs = clock.elapsedRealtime()
            started = true
        }
    }

    /** Stops the clock. Does nothing if the clock is already stopped. */
    fun stop() {
        if (started) {
            resetPosition(getPositionUs())
            started = false
        }
    }

    /**
     * Resets the clock's position.
     *
     * @param positionUs The position to set in microseconds.
     */
    fun resetPosition(positionUs: Long) {
        baseUs = positionUs
        if (started) {
            baseElapsedMs = clock.elapsedRealtime()
        }
    }

    override fun getPositionUs(): Long {
        var positionUs = baseUs
        if (started) {
            val elapsedSinceBaseMs = clock.elapsedRealtime() - baseElapsedMs
            if (playbackParameters.speed == 1f) {
                positionUs += Util.msToUs(elapsedSinceBaseMs)
            } else {
                // Add the media time in microseconds that will elapse in elapsedSinceBaseMs milliseconds of
                // wallclock time
                positionUs += playbackParameters.getMediaTimeUsForPlayoutTimeMs(elapsedSinceBaseMs)
            }
        }
        return positionUs
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters?) {
        // Store the current position as the new base, in case the playback speed has changed.
        if (started) {
            resetPosition(getPositionUs())
        }
        this.playbackParameters = playbackParameters ?: PlaybackParameters.DEFAULT
    }

    override fun getPlaybackParameters(): PlaybackParameters {
        return playbackParameters
    }
}
