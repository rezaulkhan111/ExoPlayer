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

import android.annotation.SuppressLint
import android.os.Looper
import android.widget.TextView
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.decoder.DecoderCounters
import java.util.Locale

/**
 * A helper class for periodically updating a [TextView] with debug information obtained from
 * an [ExoPlayer].
 */
open class DebugTextViewHelper(
    private val player: ExoPlayer,
    private val textView: TextView,
) {

    private val updater: Updater
    private var started: Boolean = false

    /**
     * @param player The [ExoPlayer] from which debug information should be obtained. Only
     *     players which are accessed on the main thread are supported (`player.getApplicationLooper() == Looper.getMainLooper()`).
     * @param textView The [TextView] that should be updated to display the information.
     */
    init {
        Assertions.checkArgument(player.getApplicationLooper() == Looper.getMainLooper())
        this.updater = Updater()
    }

    /**
     * Starts periodic updates of the [TextView]. Must be called from the application's main
     * thread.
     */
    fun start() {
        if (started) {
            return
        }
        started = true
        player.addListener(updater)
        updateAndPost()
    }

    /**
     * Stops periodic updates of the [TextView]. Must be called from the application's main
     * thread.
     */
    fun stop() {
        if (!started) {
            return
        }
        started = false
        player.removeListener(updater)
        textView.removeCallbacks(updater)
    }

    // Protected methods.

    @SuppressLint("SetTextI18n")
    protected fun updateAndPost() {
        textView.text = getDebugString()
        textView.removeCallbacks(updater)
        textView.postDelayed(updater, REFRESH_INTERVAL_MS.toLong())
    }

    /** Returns the debugging information string to be shown by the target [TextView]. */
    protected open fun getDebugString(): String {
        return getPlayerStateString() + getVideoString() + getAudioString()
    }

    /** Returns a string containing player state debugging information. */
    protected open fun getPlayerStateString(): String {
        val playbackStateString = when (player.getPlaybackState()) {
            Player.STATE_BUFFERING -> "buffering"
            Player.STATE_ENDED -> "ended"
            Player.STATE_IDLE -> "idle"
            Player.STATE_READY -> "ready"
            else -> "unknown"
        }
        return String.format(
            "playWhenReady:%s playbackState:%s item:%s",
            player.getPlayWhenReady(), playbackStateString, player.getCurrentMediaItemIndex(),
        )
    }

    /** Returns a string containing video debugging information. */
    protected open fun getVideoString(): String {
        val format = player.videoFormat
        val decoderCounters = player.videoDecoderCounters
        if ((format == null) || (decoderCounters == null)) {
            return ""
        }
        return ("\n" +
            format.sampleMimeType +
            "(id:" +
            format.id +
            " r:" +
            format.width +
            "x" +
            format.height +
            getPixelAspectRatioString(format.pixelWidthHeightRatio) +
            getDecoderCountersBufferCountString(decoderCounters) +
            " vfpo: " +
            getVideoFrameProcessingOffsetAverageString(
                decoderCounters.totalVideoFrameProcessingOffsetUs,
                decoderCounters.videoFrameProcessingOffsetCount,
            ) +
            ")")
    }

    /** Returns a string containing audio debugging information. */
    protected open fun getAudioString(): String {
        val format = player.audioFormat
        val decoderCounters = player.audioDecoderCounters
        if ((format == null) || (decoderCounters == null)) {
            return ""
        }
        return ("\n" +
            format.sampleMimeType +
            "(id:" +
            format.id +
            " hz:" +
            format.sampleRate +
            " ch:" +
            format.channelCount +
            getDecoderCountersBufferCountString(decoderCounters) +
            ")")
    }

    private inner class Updater : Player.Listener, Runnable {

        // Player.Listener implementation.

        override fun onPlaybackStateChanged(@Player.State playbackState: Int) {
            updateAndPost()
        }

        override fun onPlayWhenReadyChanged(
            playWhenReady: Boolean,
            @Player.PlayWhenReadyChangeReason reason: Int,
        ) {
            updateAndPost()
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo?,
            newPosition: Player.PositionInfo?,
            @Player.DiscontinuityReason reason: Int,
        ) {
            updateAndPost()
        }

        // Runnable implementation.

        override fun run() {
            updateAndPost()
        }
    }

    companion object {
        private const val REFRESH_INTERVAL_MS = 1000

        private fun getDecoderCountersBufferCountString(counters: DecoderCounters?): String {
            if (counters == null) {
                return ""
            }
            counters.ensureUpdated()
            return (" sib:" +
                counters.skippedInputBufferCount +
                " sb:" +
                counters.skippedOutputBufferCount +
                " rb:" +
                counters.renderedOutputBufferCount +
                " db:" +
                counters.droppedBufferCount +
                " mcdb:" +
                counters.maxConsecutiveDroppedBufferCount +
                " dk:" +
                counters.droppedToKeyframeCount)
        }

        private fun getPixelAspectRatioString(pixelAspectRatio: Float): String {
            return if ((pixelAspectRatio == Format.NO_VALUE.toFloat()) || (pixelAspectRatio == 1f)) {
                ""
            } else {
                " par:" + String.format(Locale.US, "%.02f", pixelAspectRatio)
            }
        }

        private fun getVideoFrameProcessingOffsetAverageString(
            totalOffsetUs: Long,
            frameCount: Int,
        ): String {
            return if (frameCount == 0) {
                "N/A"
            } else {
                val averageUs = (totalOffsetUs.toDouble() / frameCount).toLong()
                averageUs.toString()
            }
        }
    }
}
