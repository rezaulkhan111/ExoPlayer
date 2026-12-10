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

import android.os.SystemClock
import android.text.TextUtils
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.PlaybackParameters
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.Tracks
import com.google.android.exoplayer2.analytics.AnalyticsListener
import com.google.android.exoplayer2.analytics.AnalyticsListener.EventTime
import com.google.android.exoplayer2.audio.AudioAttributes
import com.google.android.exoplayer2.decoder.DecoderCounters
import com.google.android.exoplayer2.decoder.DecoderReuseEvaluation
import com.google.android.exoplayer2.drm.DrmSession
import com.google.android.exoplayer2.metadata.Metadata
import com.google.android.exoplayer2.source.LoadEventInfo
import com.google.android.exoplayer2.source.MediaLoadData
import com.google.android.exoplayer2.trackselection.MappingTrackSelector
import com.google.android.exoplayer2.video.VideoSize
import java.io.IOException
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.min

/** Logs events from [Player] and other core components using [Log]. */
@Suppress("UngroupedOverloads", "DEPRECATION")
open class EventLogger @JvmOverloads constructor(
    private val tag: String = DEFAULT_TAG,
) : AnalyticsListener {

    private val window: Timeline.Window = Timeline.Window()
    private val period: Timeline.Period = Timeline.Period()
    private val startTimeMs: Long = SystemClock.elapsedRealtime()

    /**
     * Creates an instance.
     *
     * @param trackSelector This parameter is ignored.
     * @deprecated Use [EventLogger]
     */
    @Deprecated("Use EventLogger()")
    constructor(trackSelector: MappingTrackSelector?) : this(DEFAULT_TAG)

    /**
     * Creates an instance.
     *
     * @param trackSelector This parameter is ignored.
     * @param tag The tag used for logging.
     * @deprecated Use [EventLogger(String)]
     */
    @Deprecated("Use EventLogger(String)")
    constructor(trackSelector: MappingTrackSelector?, tag: String) : this(tag)

    // AnalyticsListener

    override fun onIsLoadingChanged(eventTime: EventTime?, isLoading: Boolean) {
        logd(eventTime, "loading", isLoading.toString())
    }

    override fun onPlaybackStateChanged(eventTime: EventTime?, @Player.State state: Int) {
        logd(eventTime, "state", getStateString(state))
    }

    override fun onPlayWhenReadyChanged(
        eventTime: EventTime?,
        playWhenReady: Boolean,
        @Player.PlayWhenReadyChangeReason reason: Int,
    ) {
        logd(
            eventTime,
            "playWhenReady",
            "$playWhenReady, ${getPlayWhenReadyChangeReasonString(reason)}",
        )
    }

    override fun onPlaybackSuppressionReasonChanged(
        eventTime: EventTime?,
        @Player.PlaybackSuppressionReason playbackSuppressionReason: Int,
    ) {
        logd(
            eventTime,
            "playbackSuppressionReason",
            getPlaybackSuppressionReasonString(playbackSuppressionReason),
        )
    }

    override fun onIsPlayingChanged(eventTime: EventTime?, isPlaying: Boolean) {
        logd(eventTime, "isPlaying", isPlaying.toString())
    }

    override fun onRepeatModeChanged(eventTime: EventTime?, @Player.RepeatMode repeatMode: Int) {
        logd(eventTime, "repeatMode", getRepeatModeString(repeatMode))
    }

    override fun onShuffleModeChanged(eventTime: EventTime?, shuffleModeEnabled: Boolean) {
        logd(eventTime, "shuffleModeEnabled", shuffleModeEnabled.toString())
    }

    override fun onPositionDiscontinuity(
        eventTime: EventTime?,
        oldPosition: Player.PositionInfo?,
        newPosition: Player.PositionInfo?,
        @Player.DiscontinuityReason reason: Int,
    ) {
        val builder = StringBuilder()
        builder
            .append("reason=")
            .append(getDiscontinuityReasonString(reason))
        if (oldPosition != null) {
            builder
                .append(", PositionInfo:old [")
                .append("mediaItem=")
                .append(oldPosition.mediaItemIndex)
                .append(", period=")
                .append(oldPosition.periodIndex)
                .append(", pos=")
                .append(oldPosition.positionMs)
            if (oldPosition.adGroupIndex != C.INDEX_UNSET) {
                builder
                    .append(", contentPos=")
                    .append(oldPosition.contentPositionMs)
                    .append(", adGroup=")
                    .append(oldPosition.adGroupIndex)
                    .append(", ad=")
                    .append(oldPosition.adIndexInAdGroup)
            }
            builder.append("]")
        }
        if (newPosition != null) {
            builder
                .append(", PositionInfo:new [")
                .append("mediaItem=")
                .append(newPosition.mediaItemIndex)
                .append(", period=")
                .append(newPosition.periodIndex)
                .append(", pos=")
                .append(newPosition.positionMs)
            if (newPosition.adGroupIndex != C.INDEX_UNSET) {
                builder
                    .append(", contentPos=")
                    .append(newPosition.contentPositionMs)
                    .append(", adGroup=")
                    .append(newPosition.adGroupIndex)
                    .append(", ad=")
                    .append(newPosition.adIndexInAdGroup)
            }
            builder.append("]")
        }
        logd(eventTime, "positionDiscontinuity", builder.toString())
    }

    override fun onPlaybackParametersChanged(
        eventTime: EventTime?,
        playbackParameters: PlaybackParameters?,
    ) {
        logd(eventTime, "playbackParameters", playbackParameters.toString())
    }

    override fun onTimelineChanged(eventTime: EventTime?, @Player.TimelineChangeReason reason: Int) {
        val timeline = eventTime?.timeline ?: return
        val periodCount = timeline.periodCount
        val windowCount = timeline.windowCount
        logd(
            "timeline [" +
                getEventTimeString(eventTime) +
                ", periodCount=" +
                periodCount +
                ", windowCount=" +
                windowCount +
                ", reason=" +
                getTimelineChangeReasonString(reason),
        )
        for (i in 0 until min(periodCount, MAX_TIMELINE_ITEM_LINES)) {
            timeline.getPeriod(i, period)
            logd("  period [" + getTimeString(period.durationMs) + "]")
        }
        if (periodCount > MAX_TIMELINE_ITEM_LINES) {
            logd("  ...")
        }
        for (i in 0 until min(windowCount, MAX_TIMELINE_ITEM_LINES)) {
            timeline.getWindow(i, window)
            logd(
                "  window [" +
                    getTimeString(window.durationMs) +
                    ", seekable=" +
                    window.isSeekable +
                    ", dynamic=" +
                    window.isDynamic +
                    "]",
            )
        }
        if (windowCount > MAX_TIMELINE_ITEM_LINES) {
            logd("  ...")
        }
        logd("]")
    }

    override fun onMediaItemTransition(
        eventTime: EventTime?,
        mediaItem: MediaItem?,
        reason: Int,
    ) {
        logd(
            "mediaItem [" +
                getEventTimeString(eventTime) +
                ", reason=" +
                getMediaItemTransitionReasonString(reason) +
                "]",
        )
    }

    override fun onPlayerError(eventTime: EventTime?, error: PlaybackException?) {
        loge(eventTime, "playerFailed", error)
    }

    override fun onTracksChanged(eventTime: EventTime?, tracks: Tracks?) {
        if ((eventTime == null) || (tracks == null)) return
        logd("tracks [" + getEventTimeString(eventTime))
        // Log tracks associated to renderers.
        val trackGroups = tracks.groups
        for (groupIndex in trackGroups.indices) {
            val trackGroup = trackGroups[groupIndex]
            logd("  group [")
            for (trackIndex in 0 until trackGroup.length) {
                val status = getTrackStatusString(trackGroup.isTrackSelected(trackIndex))
                val formatSupport = Util.getFormatSupportString(trackGroup.getTrackSupport(trackIndex))
                logd(
                    "    " +
                        status +
                        " Track:" +
                        trackIndex +
                        ", " +
                        Format.toLogString(trackGroup.getTrackFormat(trackIndex)) +
                        ", supported=" +
                        formatSupport,
                )
            }
            logd("  ]")
        }
        // Log metadata for at most one of the selected tracks.
        var loggedMetadata = false
        for (groupIndex in trackGroups.indices) {
            if (loggedMetadata) break
            val trackGroup = trackGroups[groupIndex]
            for (trackIndex in 0 until trackGroup.length) {
                if (loggedMetadata) break
                if (trackGroup.isTrackSelected(trackIndex)) {
                    val trackFormat = trackGroup.getTrackFormat(trackIndex)
                    val metadata = trackFormat?.metadata
                    if (metadata != null && (metadata.length() > 0)) {
                        logd("  Metadata [")
                        printMetadata(metadata, "    ")
                        logd("  ]")
                        loggedMetadata = true
                    }
                }
            }
        }
        logd("]")
    }

    override fun onMetadata(eventTime: EventTime?, metadata: Metadata?) {
        if (metadata != null) {
            logd("metadata [" + getEventTimeString(eventTime))
            printMetadata(metadata, "  ")
            logd("]")
        }
    }

    override fun onAudioEnabled(eventTime: EventTime?, decoderCounters: DecoderCounters?) {
        logd(eventTime, "audioEnabled")
    }

    override fun onAudioDecoderInitialized(
        eventTime: EventTime?,
        decoderName: String?,
        initializationDurationMs: Long,
    ) {
        logd(eventTime, "audioDecoderInitialized", decoderName)
    }

    override fun onAudioInputFormatChanged(
        eventTime: EventTime?,
        format: Format?,
        decoderReuseEvaluation: DecoderReuseEvaluation?,
    ) {
        logd(eventTime, "audioInputFormat", Format.toLogString(format))
    }

    override fun onAudioUnderrun(
        eventTime: EventTime?,
        bufferSize: Int,
        bufferSizeMs: Long,
        elapsedSinceLastFeedMs: Long,
    ) {
        loge(
            eventTime,
            "audioTrackUnderrun",
            "$bufferSize, $bufferSizeMs, $elapsedSinceLastFeedMs",
            /* throwable= */ null,
        )
    }

    override fun onAudioDecoderReleased(eventTime: EventTime?, decoderName: String?) {
        logd(eventTime, "audioDecoderReleased", decoderName)
    }

    override fun onAudioDisabled(eventTime: EventTime?, decoderCounters: DecoderCounters?) {
        logd(eventTime, "audioDisabled")
    }

    override fun onAudioSessionIdChanged(eventTime: EventTime?, audioSessionId: Int) {
        logd(eventTime, "audioSessionId", audioSessionId.toString())
    }

    override fun onAudioAttributesChanged(eventTime: EventTime?, audioAttributes: AudioAttributes?) {
        if (audioAttributes != null) {
            logd(
                eventTime,
                "audioAttributes",
                "${audioAttributes.contentType},${audioAttributes.flags},${audioAttributes.usage},${audioAttributes.allowedCapturePolicy}",
            )
        }
    }

    override fun onSkipSilenceEnabledChanged(eventTime: EventTime?, skipSilenceEnabled: Boolean) {
        logd(eventTime, "skipSilenceEnabled", skipSilenceEnabled.toString())
    }

    override fun onVolumeChanged(eventTime: EventTime?, volume: Float) {
        logd(eventTime, "volume", volume.toString())
    }

    override fun onVideoEnabled(eventTime: EventTime?, decoderCounters: DecoderCounters?) {
        logd(eventTime, "videoEnabled")
    }

    override fun onVideoDecoderInitialized(
        eventTime: EventTime?,
        decoderName: String?,
        initializationDurationMs: Long,
    ) {
        logd(eventTime, "videoDecoderInitialized", decoderName)
    }

    override fun onVideoInputFormatChanged(
        eventTime: EventTime?,
        format: Format?,
        decoderReuseEvaluation: DecoderReuseEvaluation?,
    ) {
        logd(eventTime, "videoInputFormat", Format.toLogString(format))
    }

    override fun onDroppedVideoFrames(eventTime: EventTime?, droppedFrames: Int, elapsedMs: Long) {
        logd(eventTime, "droppedFrames", droppedFrames.toString())
    }

    override fun onVideoDecoderReleased(eventTime: EventTime?, decoderName: String?) {
        logd(eventTime, "videoDecoderReleased", decoderName)
    }

    override fun onVideoDisabled(eventTime: EventTime?, decoderCounters: DecoderCounters?) {
        logd(eventTime, "videoDisabled")
    }

    override fun onRenderedFirstFrame(eventTime: EventTime?, output: Any?, renderTimeMs: Long) {
        logd(eventTime, "renderedFirstFrame", output.toString())
    }

    override fun onVideoSizeChanged(eventTime: EventTime?, videoSize: VideoSize?) {
        if (videoSize != null) {
            logd(eventTime, "videoSize", "${videoSize.width}, ${videoSize.height}")
        }
    }

    override fun onLoadStarted(
        eventTime: EventTime?,
        loadEventInfo: LoadEventInfo?,
        mediaLoadData: MediaLoadData?,
    ) {
        // Do nothing.
    }

    override fun onLoadError(
        eventTime: EventTime?,
        loadEventInfo: LoadEventInfo?,
        mediaLoadData: MediaLoadData?,
        error: IOException?,
        wasCanceled: Boolean,
    ) {
        printInternalError(eventTime, "loadError", error)
    }

    override fun onLoadCanceled(
        eventTime: EventTime?,
        loadEventInfo: LoadEventInfo?,
        mediaLoadData: MediaLoadData?,
    ) {
        // Do nothing.
    }

    override fun onLoadCompleted(
        eventTime: EventTime?,
        loadEventInfo: LoadEventInfo?,
        mediaLoadData: MediaLoadData?,
    ) {
        // Do nothing.
    }

    override fun onBandwidthEstimate(
        eventTime: EventTime?,
        totalLoadTimeMs: Int,
        totalBytesLoaded: Long,
        bitrateEstimate: Long,
    ) {
        // Do nothing.
    }

    override fun onSurfaceSizeChanged(eventTime: EventTime?, width: Int, height: Int) {
        logd(eventTime, "surfaceSize", "$width, $height")
    }

    override fun onUpstreamDiscarded(eventTime: EventTime?, mediaLoadData: MediaLoadData?) {
        if (mediaLoadData != null) {
            logd(eventTime, "upstreamDiscarded", Format.toLogString(mediaLoadData.trackFormat))
        }
    }

    override fun onDownstreamFormatChanged(eventTime: EventTime?, mediaLoadData: MediaLoadData?) {
        if (mediaLoadData != null) {
            logd(eventTime, "downstreamFormat", Format.toLogString(mediaLoadData.trackFormat))
        }
    }

    override fun onDrmSessionAcquired(eventTime: EventTime?, @DrmSession.State state: Int) {
        logd(eventTime, "drmSessionAcquired", "state=$state")
    }

    override fun onDrmSessionManagerError(eventTime: EventTime?, error: Exception?) {
        printInternalError(eventTime, "drmSessionManagerError", error)
    }

    override fun onDrmKeysRestored(eventTime: EventTime?) {
        logd(eventTime, "drmKeysRestored")
    }

    override fun onDrmKeysRemoved(eventTime: EventTime?) {
        logd(eventTime, "drmKeysRemoved")
    }

    override fun onDrmKeysLoaded(eventTime: EventTime?) {
        logd(eventTime, "drmKeysLoaded")
    }

    override fun onDrmSessionReleased(eventTime: EventTime?) {
        logd(eventTime, "drmSessionReleased")
    }

    /**
     * Logs a debug message.
     *
     * @param msg The message to log.
     */
    protected open fun logd(msg: String) {
        Log.d(tag, msg)
    }

    /**
     * Logs an error message.
     *
     * @param msg The message to log.
     */
    protected open fun loge(msg: String) {
        Log.e(tag, msg)
    }

    // Internal methods

    private fun logd(eventTime: EventTime?, eventName: String) {
        logd(getEventString(eventTime, eventName, /* eventDescription= */ null, /* throwable= */ null))
    }

    private fun logd(eventTime: EventTime?, eventName: String, eventDescription: String?) {
        logd(getEventString(eventTime, eventName, eventDescription, /* throwable= */ null))
    }

    private fun loge(eventTime: EventTime?, eventName: String, throwable: Throwable?) {
        loge(getEventString(eventTime, eventName, /* eventDescription= */ null, throwable))
    }

    private fun loge(
        eventTime: EventTime?,
        eventName: String,
        eventDescription: String?,
        throwable: Throwable?,
    ) {
        loge(getEventString(eventTime, eventName, eventDescription, throwable))
    }

    private fun printInternalError(eventTime: EventTime?, type: String, e: Exception?) {
        loge(eventTime, "internalError", type, e)
    }

    private fun printMetadata(metadata: Metadata, prefix: String) {
        for (i in 0 until metadata.length()) {
            logd(prefix + metadata.get(i))
        }
    }

    private fun getEventString(
        eventTime: EventTime?,
        eventName: String,
        eventDescription: String?,
        throwable: Throwable?,
    ): String {
        var eventString = "$eventName [${getEventTimeString(eventTime)}"
        if (throwable is PlaybackException) {
            eventString += ", errorCode=${throwable.errorCodeName}"
        }
        if (eventDescription != null) {
            eventString += ", $eventDescription"
        }
        val throwableString = Log.getThrowableString(throwable)
        if (!TextUtils.isEmpty(throwableString)) {
            eventString += "\n  " + throwableString!!.replace("\n", "\n  ") + '\n'
        }
        eventString += "]"
        return eventString
    }

    private fun getEventTimeString(eventTime: EventTime?): String {
        if (eventTime == null) {
            return "eventTime=?"
        }
        var windowPeriodString = "window=${eventTime.windowIndex}"
        val mediaPeriodId = eventTime.mediaPeriodId
        if (mediaPeriodId != null) {
            val timeline = eventTime.timeline
            val periodIndex = timeline?.getIndexOfPeriod(mediaPeriodId.periodUid) ?: C.INDEX_UNSET
            windowPeriodString += ", period=$periodIndex"
            if (mediaPeriodId.isAd) {
                windowPeriodString += ", adGroup=${mediaPeriodId.adGroupIndex}"
                windowPeriodString += ", ad=${mediaPeriodId.adIndexInAdGroup}"
            }
        }
        return ("eventTime=" +
            getTimeString(eventTime.realtimeMs - startTimeMs) +
            ", mediaPos=" +
            getTimeString(eventTime.eventPlaybackPositionMs) +
            ", " +
            windowPeriodString)
    }

    companion object {
        private const val DEFAULT_TAG = "EventLogger"
        private const val MAX_TIMELINE_ITEM_LINES = 3

        private val TIME_FORMAT: NumberFormat = NumberFormat.getInstance(Locale.US).apply {
            minimumFractionDigits = 2
            maximumFractionDigits = 2
            isGroupingUsed = false
        }

        private fun getTimeString(timeMs: Long): String {
            return if (timeMs == C.TIME_UNSET) "?" else TIME_FORMAT.format((timeMs) / 1000f)
        }

        private fun getStateString(state: Int): String {
            return when (state) {
                Player.STATE_BUFFERING -> "BUFFERING"
                Player.STATE_ENDED -> "ENDED"
                Player.STATE_IDLE -> "IDLE"
                Player.STATE_READY -> "READY"
                else -> "?"
            }
        }

        private fun getTrackStatusString(selected: Boolean): String {
            return if (selected) "[X]" else "[ ]"
        }

        private fun getRepeatModeString(@Player.RepeatMode repeatMode: Int): String {
            return when (repeatMode) {
                Player.REPEAT_MODE_OFF -> "OFF"
                Player.REPEAT_MODE_ONE -> "ONE"
                Player.REPEAT_MODE_ALL -> "ALL"
                else -> "?"
            }
        }

        private fun getDiscontinuityReasonString(@Player.DiscontinuityReason reason: Int): String {
            return when (reason) {
                Player.DISCONTINUITY_REASON_AUTO_TRANSITION -> "AUTO_TRANSITION"
                Player.DISCONTINUITY_REASON_SEEK -> "SEEK"
                Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT -> "SEEK_ADJUSTMENT"
                Player.DISCONTINUITY_REASON_REMOVE -> "REMOVE"
                Player.DISCONTINUITY_REASON_SKIP -> "SKIP"
                Player.DISCONTINUITY_REASON_INTERNAL -> "INTERNAL"
                else -> "?"
            }
        }

        private fun getTimelineChangeReasonString(@Player.TimelineChangeReason reason: Int): String {
            return when (reason) {
                Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE -> "SOURCE_UPDATE"
                Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED -> "PLAYLIST_CHANGED"
                else -> "?"
            }
        }

        private fun getMediaItemTransitionReasonString(
            reason: Int,
        ): String {
            return when (reason) {
                Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> "AUTO"
                Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED -> "PLAYLIST_CHANGED"
                Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> "REPEAT"
                Player.MEDIA_ITEM_TRANSITION_REASON_SEEK -> "SEEK"
                else -> "?"
            }
        }

        private fun getPlaybackSuppressionReasonString(
            playbackSuppressionReason: Int,
        ): String {
            return when (playbackSuppressionReason) {
                Player.PLAYBACK_SUPPRESSION_REASON_NONE -> "NONE"
                Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS -> "TRANSIENT_AUDIO_FOCUS_LOSS"
                else -> "?"
            }
        }

        private fun getPlayWhenReadyChangeReasonString(
            reason: Int,
        ): String {
            return when (reason) {
                Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "AUDIO_BECOMING_NOISY"
                Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "AUDIO_FOCUS_LOSS"
                Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "REMOTE"
                Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "USER_REQUEST"
                Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "END_OF_MEDIA_ITEM"
                else -> "?"
            }
        }
    }
}
