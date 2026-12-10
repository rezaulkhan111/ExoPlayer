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
package com.google.android.exoplayer2.text

import android.os.Handler
import android.os.Looper
import android.os.Message
import androidx.annotation.IntDef
import com.google.android.exoplayer2.BaseRenderer
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.FormatHolder
import com.google.android.exoplayer2.Renderer
import com.google.android.exoplayer2.RendererCapabilities
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Assertions.checkState
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.Util
import com.google.common.collect.ImmutableList

/**
 * A renderer for text.
 *
 * <p>[Subtitle]s are decoded from sample data using [SubtitleDecoder] instances
 * obtained from a [SubtitleDecoderFactory]. The actual rendering of the subtitle [Cue]s
 * is delegated to a [TextOutput].
 */
class TextRenderer @JvmOverloads constructor(
    output: TextOutput,
    outputLooper: Looper?,
    private val decoderFactory: SubtitleDecoderFactory = SubtitleDecoderFactory.DEFAULT,
) : BaseRenderer(C.TRACK_TYPE_TEXT), Handler.Callback {

    @Target(AnnotationTarget.TYPE, AnnotationTarget.PROPERTY, AnnotationTarget.VALUE_PARAMETER)
    @Retention(AnnotationRetention.SOURCE)
    @IntDef(REPLACEMENT_STATE_NONE, REPLACEMENT_STATE_SIGNAL_END_OF_STREAM, REPLACEMENT_STATE_WAIT_END_OF_STREAM)
    private annotation class ReplacementState

    private companion object {
        private const val TAG = "TextRenderer"

        /** The decoder does not need to be replaced. */
        private const val REPLACEMENT_STATE_NONE = 0

        /**
         * The decoder needs to be replaced, but we haven't yet signaled an end of stream to the existing
         * decoder. We need to do so in order to ensure that it outputs any remaining buffers before we
         * release it.
         */
        private const val REPLACEMENT_STATE_SIGNAL_END_OF_STREAM = 1

        /**
         * The decoder needs to be replaced, and we've signaled an end of stream to the existing decoder.
         * We're waiting for the decoder to output an end of stream signal to indicate that it has output
         * any remaining buffers before we release it.
         */
        private const val REPLACEMENT_STATE_WAIT_END_OF_STREAM = 2

        private const val MSG_UPDATE_OUTPUT = 0
    }

    private val output: TextOutput = checkNotNull(output)!!
    private val outputHandler: Handler? =
        if (outputLooper == null) null else Util.createHandler(outputLooper, /* callback= */ this)
    private val formatHolder: FormatHolder = FormatHolder()

    private var inputStreamEnded: Boolean = false
    private var outputStreamEnded: Boolean = false
    private var waitingForKeyFrame: Boolean = false
    @ReplacementState private var decoderReplacementState: Int = REPLACEMENT_STATE_NONE
    private var streamFormat: Format? = null
    private var decoder: SubtitleDecoder? = null
    private var nextInputBuffer: SubtitleInputBuffer? = null
    private var subtitle: SubtitleOutputBuffer? = null
    private var nextSubtitle: SubtitleOutputBuffer? = null
    private var nextSubtitleEventIndex: Int = C.INDEX_UNSET
    private var finalStreamEndPositionUs: Long = C.TIME_UNSET
    private var outputStreamOffsetUs: Long = C.TIME_UNSET
    private var lastRendererPositionUs: Long = C.TIME_UNSET

    override fun getName(): String {
        return TAG
    }

    override fun supportsFormat(format: Format?): Int {
        if (format == null) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        }
        return if (decoderFactory.supportsFormat(format)) {
            RendererCapabilities.create(
                if (format.cryptoType == C.CRYPTO_TYPE_NONE) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_DRM
            )
        } else if (MimeTypes.isText(format.sampleMimeType)) {
            RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        } else {
            RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        }
    }

    /**
     * Sets the position at which to stop rendering the current stream.
     *
     * <p>Must be called after [setCurrentStreamFinal].
     *
     * @param streamEndPositionUs The position to stop rendering at or [C.LENGTH_UNSET] to
     *     render until the end of the current stream.
     */
    // TODO(internal b/181312195): Remove this when it's no longer needed once subtitles are decoded
    // on the loading side of SampleQueue.
    fun setFinalStreamEndPositionUs(streamEndPositionUs: Long) {
        checkState(isCurrentStreamFinal())
        this.finalStreamEndPositionUs = streamEndPositionUs
    }

    override fun onStreamChanged(formats: Array<Format>, startPositionUs: Long, offsetUs: Long) {
        outputStreamOffsetUs = offsetUs
        streamFormat = formats[0]
        if (decoder != null) {
            decoderReplacementState = REPLACEMENT_STATE_SIGNAL_END_OF_STREAM
        } else {
            initDecoder()
        }
    }

    override fun onPositionReset(positionUs: Long, joining: Boolean) {
        lastRendererPositionUs = positionUs
        clearOutput()
        inputStreamEnded = false
        outputStreamEnded = false
        finalStreamEndPositionUs = C.TIME_UNSET
        if (decoderReplacementState != REPLACEMENT_STATE_NONE) {
            replaceDecoder()
        } else {
            releaseBuffers()
            checkNotNull(decoder)!!.flush()
        }
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        lastRendererPositionUs = positionUs
        if (isCurrentStreamFinal() &&
            finalStreamEndPositionUs != C.TIME_UNSET &&
            positionUs >= finalStreamEndPositionUs
        ) {
            releaseBuffers()
            outputStreamEnded = true
        }

        if (outputStreamEnded) {
            return
        }

        if (nextSubtitle == null) {
            checkNotNull(decoder)!!.setPositionUs(positionUs)
            try {
                nextSubtitle = checkNotNull(decoder)!!.dequeueOutputBuffer()
            } catch (e: SubtitleDecoderException) {
                handleDecoderError(e)
                return
            }
        }

        if (getState() != Renderer.STATE_STARTED) {
            return
        }

        var textRendererNeedsUpdate = false
        if (subtitle != null) {
            // We're iterating through the events in a subtitle. Set textRendererNeedsUpdate if we
            // advance to the next event.
            var subtitleNextEventTimeUs = getNextEventTime()
            while (subtitleNextEventTimeUs <= positionUs) {
                nextSubtitleEventIndex++
                subtitleNextEventTimeUs = getNextEventTime()
                textRendererNeedsUpdate = true
            }
        }

        val nextSubtitle = this.nextSubtitle
        if (nextSubtitle != null) {
            if (nextSubtitle.isEndOfStream) {
                if (!textRendererNeedsUpdate && getNextEventTime() == Long.MAX_VALUE) {
                    if (decoderReplacementState == REPLACEMENT_STATE_WAIT_END_OF_STREAM) {
                        replaceDecoder()
                    } else {
                        releaseBuffers()
                        outputStreamEnded = true
                    }
                }
            } else if (nextSubtitle.timeUs <= positionUs) {
                // Advance to the next subtitle. Sync the next event index and trigger an update.
                subtitle?.release()
                nextSubtitleEventIndex = nextSubtitle.getNextEventTimeIndex(positionUs)
                subtitle = nextSubtitle
                this.nextSubtitle = null
                textRendererNeedsUpdate = true
            }
        }

        if (textRendererNeedsUpdate) {
            // If textRendererNeedsUpdate then subtitle must be non-null.
            val subtitle = checkNotNull(subtitle)!!
            // textRendererNeedsUpdate is set and we're playing. Update the renderer.
            val presentationTimeUs = getPresentationTimeUs(getCurrentEventTimeUs(positionUs))
            @Suppress("UNCHECKED_CAST")
            val cueGroup = CueGroup(subtitle.getCues(positionUs) as List<Cue>, presentationTimeUs)
            updateOutput(cueGroup)
        }

        if (decoderReplacementState == REPLACEMENT_STATE_WAIT_END_OF_STREAM) {
            return
        }

        try {
            while (!inputStreamEnded) {
                var nextInputBuffer = this.nextInputBuffer
                if (nextInputBuffer == null) {
                    nextInputBuffer = checkNotNull(decoder)!!.dequeueInputBuffer()
                    if (nextInputBuffer == null) {
                        return
                    }
                    this.nextInputBuffer = nextInputBuffer
                }
                if (decoderReplacementState == REPLACEMENT_STATE_SIGNAL_END_OF_STREAM) {
                    nextInputBuffer.setFlags(C.BUFFER_FLAG_END_OF_STREAM)
                    checkNotNull(decoder)!!.queueInputBuffer(nextInputBuffer)
                    this.nextInputBuffer = null
                    decoderReplacementState = REPLACEMENT_STATE_WAIT_END_OF_STREAM
                    return
                }
                // Try and read the next subtitle from the source.
                val result = readSource(formatHolder, nextInputBuffer, /* readFlags= */ 0)
                if (result == C.RESULT_BUFFER_READ) {
                    if (nextInputBuffer.isEndOfStream) {
                        inputStreamEnded = true
                        waitingForKeyFrame = false
                    } else {
                        val format = formatHolder.format ?: return
                        nextInputBuffer.subsampleOffsetUs = format.subsampleOffsetUs
                        nextInputBuffer.flip()
                        waitingForKeyFrame = waitingForKeyFrame and !nextInputBuffer.isKeyFrame
                    }
                    if (!waitingForKeyFrame) {
                        checkNotNull(decoder)!!.queueInputBuffer(nextInputBuffer)
                        this.nextInputBuffer = null
                    }
                } else if (result == C.RESULT_NOTHING_READ) {
                    return
                }
            }
        } catch (e: SubtitleDecoderException) {
            handleDecoderError(e)
        }
    }

    override fun onDisabled() {
        streamFormat = null
        finalStreamEndPositionUs = C.TIME_UNSET
        clearOutput()
        outputStreamOffsetUs = C.TIME_UNSET
        lastRendererPositionUs = C.TIME_UNSET
        releaseDecoder()
    }

    override fun isEnded(): Boolean {
        return outputStreamEnded
    }

    override fun isReady(): Boolean {
        // Don't block playback whilst subtitles are loading.
        // Note: To change this behavior, it will be necessary to consider [Internal: b/12949941].
        return true
    }

    private fun releaseBuffers() {
        nextInputBuffer = null
        nextSubtitleEventIndex = C.INDEX_UNSET
        subtitle?.release()
        subtitle = null
        nextSubtitle?.release()
        nextSubtitle = null
    }

    private fun releaseDecoder() {
        releaseBuffers()
        checkNotNull(decoder)!!.release()
        decoder = null
        decoderReplacementState = REPLACEMENT_STATE_NONE
    }

    private fun initDecoder() {
        waitingForKeyFrame = true
        decoder = decoderFactory.createDecoder(checkNotNull(streamFormat)!!)
    }

    private fun replaceDecoder() {
        releaseDecoder()
        initDecoder()
    }

    private fun getNextEventTime(): Long {
        if (nextSubtitleEventIndex == C.INDEX_UNSET) {
            return Long.MAX_VALUE
        }
        val subtitle = checkNotNull(subtitle)!!
        return if (nextSubtitleEventIndex >= subtitle.eventTimeCount) {
            Long.MAX_VALUE
        } else {
            subtitle.getEventTime(nextSubtitleEventIndex)
        }
    }

    private fun updateOutput(cueGroup: CueGroup) {
        if (outputHandler != null) {
            outputHandler.obtainMessage(MSG_UPDATE_OUTPUT, cueGroup).sendToTarget()
        } else {
            invokeUpdateOutputInternal(cueGroup)
        }
    }

    private fun clearOutput() {
        updateOutput(CueGroup(ImmutableList.of(), getPresentationTimeUs(lastRendererPositionUs)))
    }

    override fun handleMessage(msg: Message): Boolean {
        return when (msg.what) {
            MSG_UPDATE_OUTPUT -> {
                invokeUpdateOutputInternal(msg.obj as CueGroup)
                true
            }
            else -> throw IllegalStateException()
        }
    }

    @Suppress("deprecation") // We need to call both onCues method for backward compatibility.
    private fun invokeUpdateOutputInternal(cueGroup: CueGroup) {
        output.onCues(cueGroup.cues)
        output.onCues(cueGroup)
    }

    /**
     * Called when [decoder] throws an exception, so it can be logged and playback can
     * continue.
     *
     * <p>Logs [e] and resets state to allow decoding the next sample.
     */
    private fun handleDecoderError(e: SubtitleDecoderException) {
        Log.e(TAG, "Subtitle decoding failed. streamFormat=$streamFormat", e)
        clearOutput()
        replaceDecoder()
    }

    private fun getCurrentEventTimeUs(positionUs: Long): Long {
        val subtitle = checkNotNull(subtitle)!!
        val nextEventTimeIndex = subtitle.getNextEventTimeIndex(positionUs)
        if (nextEventTimeIndex == 0) {
            return subtitle.timeUs
        }

        return if (nextEventTimeIndex == C.INDEX_UNSET) {
            subtitle.getEventTime(subtitle.eventTimeCount - 1)
        } else {
            subtitle.getEventTime(nextEventTimeIndex - 1)
        }
    }

    private fun getPresentationTimeUs(positionUs: Long): Long {
        checkState(positionUs != C.TIME_UNSET)
        checkState(outputStreamOffsetUs != C.TIME_UNSET)

        return positionUs - outputStreamOffsetUs
    }
}
