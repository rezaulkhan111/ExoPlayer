/*
 * Copyright (C) 2019 The Android Open Source Project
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
package com.google.android.exoplayer2.video

import android.os.Handler
import android.os.SystemClock
import android.view.Surface
import androidx.annotation.CallSuper
import com.google.android.exoplayer2.BaseRenderer
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.ExoPlaybackException
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.FormatHolder
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.Renderer
import com.google.android.exoplayer2.decoder.CryptoConfig
import com.google.android.exoplayer2.decoder.Decoder
import com.google.android.exoplayer2.decoder.DecoderCounters
import com.google.android.exoplayer2.decoder.DecoderException
import com.google.android.exoplayer2.decoder.DecoderInputBuffer
import com.google.android.exoplayer2.decoder.DecoderReuseEvaluation
import com.google.android.exoplayer2.decoder.DecoderReuseEvaluation.Companion.DISCARD_REASON_DRM_SESSION_CHANGED
import com.google.android.exoplayer2.decoder.DecoderReuseEvaluation.Companion.DISCARD_REASON_REUSE_NOT_IMPLEMENTED
import com.google.android.exoplayer2.decoder.DecoderReuseEvaluation.Companion.REUSE_RESULT_NO
import com.google.android.exoplayer2.decoder.VideoDecoderOutputBuffer
import com.google.android.exoplayer2.drm.DrmSession
import com.google.android.exoplayer2.source.SampleStream
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.TimedValueQueue
import com.google.android.exoplayer2.util.TraceUtil
import com.google.android.exoplayer2.util.Util
import com.google.android.exoplayer2.video.VideoRendererEventListener.EventDispatcher
import kotlin.math.max

/**
 * Decodes and renders video using a [Decoder].
 *
 * <p>This renderer accepts the following messages sent via [ ] on the playback thread:
 *
 * <ul>
 *   <li>Message with type [Renderer.MSG_SET_VIDEO_OUTPUT] to set the output surface. The message
 *       payload should be the target [Surface] or [VideoDecoderOutputBufferRenderer], or null.
 *       Other non-null payloads have the effect of clearing the output.
 *   <li>Message with type [Renderer.MSG_SET_VIDEO_FRAME_METADATA_LISTENER] to set a listener for
 *       metadata associated with frames being rendered. The message payload should be the [ ] or null.
 * </ul>
 */
abstract class DecoderVideoRenderer protected constructor(
  private val allowedJoiningTimeMs: Long,
  eventHandler: Handler?,
  eventListener: VideoRendererEventListener?,
  private val maxDroppedFramesToNotify: Int,
) : BaseRenderer(C.TRACK_TYPE_VIDEO) {

  private val eventDispatcher: EventDispatcher = EventDispatcher(eventHandler, eventListener)
  private val formatQueue: TimedValueQueue<Format> = TimedValueQueue()
  private val flagsOnlyBuffer: DecoderInputBuffer = DecoderInputBuffer.newNoDataInstance()

  private var inputFormat: Format? = null
  private var outputFormat: Format? = null

  private var decoder:
    Decoder<
      DecoderInputBuffer,
      out VideoDecoderOutputBuffer,
      out DecoderException,
    >? = null

  private var inputBuffer: DecoderInputBuffer? = null
  private var outputBuffer: VideoDecoderOutputBuffer? = null
  private var outputMode: Int = C.VIDEO_OUTPUT_MODE_NONE
  private var output: Any? = null
  private var outputSurface: Surface? = null
  private var outputBufferRenderer: VideoDecoderOutputBufferRenderer? = null
  private var frameMetadataListener: VideoFrameMetadataListener? = null

  private var decoderDrmSession: DrmSession? = null
  private var sourceDrmSession: DrmSession? = null

  private var decoderReinitializationState: Int = REINITIALIZATION_STATE_NONE
  private var decoderReceivedBuffers: Boolean = false

  private var renderedFirstFrameAfterReset: Boolean = false
  private var mayRenderFirstFrameAfterEnableIfNotStarted: Boolean = false
  private var renderedFirstFrameAfterEnable: Boolean = false
  private var initialPositionUs: Long = 0
  private var joiningDeadlineMs: Long = C.TIME_UNSET
  private var waitingForFirstSampleInFormat: Boolean = false

  private var inputStreamEnded: Boolean = false
  private var outputStreamEnded: Boolean = false
  private var reportedVideoSize: VideoSize? = null

  private var droppedFrameAccumulationStartTimeMs: Long = 0
  private var droppedFrames: Int = 0
  private var consecutiveDroppedFrameCount: Int = 0
  private var buffersInCodecCount: Int = 0
  private var lastRenderTimeUs: Long = 0
  private var outputStreamOffsetUs: Long = 0

  /** Decoder event counters used for debugging purposes. */
  protected var decoderCounters: DecoderCounters? = null

  // BaseRenderer implementation.

  @Throws(ExoPlaybackException::class)
  override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
    if (outputStreamEnded) {
      return
    }

    if (inputFormat == null) {
      // We don't have a format yet, so try and read one.
      val formatHolder = getFormatHolder()
      flagsOnlyBuffer.clear()
      val result = readSource(formatHolder, flagsOnlyBuffer, SampleStream.FLAG_REQUIRE_FORMAT)
      if (result == C.RESULT_FORMAT_READ) {
        onInputFormatChanged(formatHolder)
      } else if (result == C.RESULT_BUFFER_READ) {
        // End of stream read having not read a format.
        Assertions.checkState(flagsOnlyBuffer.isEndOfStream)
        inputStreamEnded = true
        outputStreamEnded = true
        return
      } else {
        // We still don't have a format and can't make progress without one.
        return
      }
    }

    // If we don't have a decoder yet, we need to instantiate one.
    maybeInitDecoder()

    val currentDecoder = decoder
    if (currentDecoder != null) {
      try {
        // Rendering loop.
        TraceUtil.beginSection("drainAndFeed")
        while (drainOutputBuffer(positionUs, elapsedRealtimeUs)) {
          // Do nothing.
        }
        while (feedInputBuffer()) {
          // Do nothing.
        }
        TraceUtil.endSection()
      } catch (e: DecoderException) {
        Log.e(TAG, "Video codec error", e)
        eventDispatcher.videoCodecError(e)
        throw createRendererException(e, inputFormat, PlaybackException.ERROR_CODE_DECODING_FAILED)
      }
      decoderCounters?.ensureUpdated()
    }
  }

  override fun isEnded(): Boolean {
    return outputStreamEnded
  }

  override fun isReady(): Boolean {
    if (inputFormat != null &&
      (isSourceReady() || outputBuffer != null) &&
      (renderedFirstFrameAfterReset || !hasOutput())
    ) {
      // Ready. If we were joining then we've now joined, so clear the joining deadline.
      joiningDeadlineMs = C.TIME_UNSET
      return true
    } else if (joiningDeadlineMs == C.TIME_UNSET) {
      // Not joining.
      return false
    } else if (SystemClock.elapsedRealtime() < joiningDeadlineMs) {
      // Joining and still within the joining deadline.
      return true
    } else {
      // The joining deadline has been exceeded. Give up and clear the deadline.
      joiningDeadlineMs = C.TIME_UNSET
      return false
    }
  }

  // PlayerMessage.Target implementation.

  @Throws(ExoPlaybackException::class)
  override fun handleMessage(messageType: Int, message: Any?) {
    if (messageType == Renderer.MSG_SET_VIDEO_OUTPUT) {
      setOutput(message)
    } else if (messageType == Renderer.MSG_SET_VIDEO_FRAME_METADATA_LISTENER) {
      frameMetadataListener = message as VideoFrameMetadataListener?
    } else {
      super.handleMessage(messageType, message)
    }
  }

  // Protected methods.

  @Throws(ExoPlaybackException::class)
  override fun onEnabled(joining: Boolean, mayRenderStartOfStream: Boolean) {
    val counters = DecoderCounters()
    decoderCounters = counters
    eventDispatcher.enabled(counters)
    mayRenderFirstFrameAfterEnableIfNotStarted = mayRenderStartOfStream
    renderedFirstFrameAfterEnable = false
  }

  @Throws(ExoPlaybackException::class)
  override fun onPositionReset(positionUs: Long, joining: Boolean) {
    inputStreamEnded = false
    outputStreamEnded = false
    clearRenderedFirstFrame()
    initialPositionUs = C.TIME_UNSET
    consecutiveDroppedFrameCount = 0
    if (decoder != null) {
      flushDecoder()
    }
    if (joining) {
      setJoiningDeadlineMs()
    } else {
      joiningDeadlineMs = C.TIME_UNSET
    }
    formatQueue.clear()
  }

  override fun onStarted() {
    droppedFrames = 0
    droppedFrameAccumulationStartTimeMs = SystemClock.elapsedRealtime()
    lastRenderTimeUs = SystemClock.elapsedRealtime() * 1000
  }

  override fun onStopped() {
    joiningDeadlineMs = C.TIME_UNSET
    maybeNotifyDroppedFrames()
  }

  override fun onDisabled() {
    inputFormat = null
    clearReportedVideoSize()
    clearRenderedFirstFrame()
    try {
      setSourceDrmSession(null)
      releaseDecoder()
    } finally {
      eventDispatcher.disabled(decoderCounters!!)
    }
  }

  @Throws(ExoPlaybackException::class)
  override fun onStreamChanged(formats: Array<Format>, startPositionUs: Long, offsetUs: Long) {
    // TODO: This shouldn't just update the output stream offset as long as there are still buffers
    // of the previous stream in the decoder. It should also make sure to render the first frame of
    // the next stream if the playback position reached the new stream.
    outputStreamOffsetUs = offsetUs
    super.onStreamChanged(formats, startPositionUs, offsetUs)
  }

  /**
   * Flushes the decoder.
   *
   * @throws ExoPlaybackException If an error occurs reinitializing a decoder.
   */
  @CallSuper
  @Throws(ExoPlaybackException::class)
  protected open fun flushDecoder() {
    buffersInCodecCount = 0
    if (decoderReinitializationState != REINITIALIZATION_STATE_NONE) {
      releaseDecoder()
      maybeInitDecoder()
    } else {
      inputBuffer = null
      val currentOutputBuffer = outputBuffer
      if (currentOutputBuffer != null) {
        currentOutputBuffer.release()
        outputBuffer = null
      }
      decoder!!.flush()
      decoderReceivedBuffers = false
    }
  }

  /** Releases the decoder. */
  @CallSuper
  protected open fun releaseDecoder() {
    inputBuffer = null
    outputBuffer = null
    decoderReinitializationState = REINITIALIZATION_STATE_NONE
    decoderReceivedBuffers = false
    buffersInCodecCount = 0
    val currentDecoder = decoder
    if (currentDecoder != null) {
      decoderCounters?.let { it.decoderReleaseCount++ }
      currentDecoder.release()
      eventDispatcher.decoderReleased(currentDecoder.getName()!!)
      decoder = null
    }
    setDecoderDrmSession(null)
  }

  /**
   * Called when a new format is read from the upstream source.
   *
   * @param formatHolder A [FormatHolder] that holds the new [Format].
   * @throws ExoPlaybackException If an error occurs (re-)initializing the decoder.
   */
  @CallSuper
  @Throws(ExoPlaybackException::class)
  protected open fun onInputFormatChanged(formatHolder: FormatHolder) {
    waitingForFirstSampleInFormat = true
    val newFormat = Assertions.checkNotNull(formatHolder.format)!!
    setSourceDrmSession(formatHolder.drmSession)
    val oldFormat = inputFormat
    inputFormat = newFormat

    val currentDecoder = decoder
    if (currentDecoder == null) {
      maybeInitDecoder()
      eventDispatcher.inputFormatChanged(inputFormat!!, /* decoderReuseEvaluation= */ null)
      return
    }

    val evaluation: DecoderReuseEvaluation = if (sourceDrmSession != decoderDrmSession) {
      DecoderReuseEvaluation(
        currentDecoder.getName()!!,
        oldFormat!!,
        newFormat,
        REUSE_RESULT_NO,
        DISCARD_REASON_DRM_SESSION_CHANGED,
      )
    } else {
      canReuseDecoder(currentDecoder.getName()!!, oldFormat!!, newFormat)
    }

    if (evaluation.result == REUSE_RESULT_NO) {
      if (decoderReceivedBuffers) {
        // Signal end of stream and wait for any final output buffers before re-initialization.
        decoderReinitializationState = REINITIALIZATION_STATE_SIGNAL_END_OF_STREAM
      } else {
        // There aren't any final output buffers, so release the decoder immediately.
        releaseDecoder()
        maybeInitDecoder()
      }
    }
    eventDispatcher.inputFormatChanged(inputFormat!!, evaluation)
  }

  /**
   * Called immediately before an input buffer is queued into the decoder.
   *
   * <p>The default implementation is a no-op.
   *
   * @param buffer The buffer that will be queued.
   */
  protected open fun onQueueInputBuffer(buffer: DecoderInputBuffer) {
    // Do nothing.
  }

  /**
   * Called when an output buffer is successfully processed.
   *
   * @param presentationTimeUs The timestamp associated with the output buffer.
   */
  @CallSuper
  protected open fun onProcessedOutputBuffer(presentationTimeUs: Long) {
    buffersInCodecCount--
  }

  /**
   * Returns whether the buffer being processed should be dropped.
   *
   * @param earlyUs The time until the buffer should be presented in microseconds. A negative value
   *     indicates that the buffer is late.
   * @param elapsedRealtimeUs [android.os.SystemClock.elapsedRealtime] in microseconds,
   *     measured at the start of the current iteration of the rendering loop.
   */
  protected open fun shouldDropOutputBuffer(earlyUs: Long, elapsedRealtimeUs: Long): Boolean {
    return isBufferLate(earlyUs)
  }

  /**
   * Returns whether to drop all buffers from the buffer being processed to the keyframe at or after
   * the current playback position, if possible.
   *
   * @param earlyUs The time until the current buffer should be presented in microseconds. A
   *     negative value indicates that the buffer is late.
   * @param elapsedRealtimeUs [android.os.SystemClock.elapsedRealtime] in microseconds,
   *     measured at the start of the current iteration of the rendering loop.
   */
  protected open fun shouldDropBuffersToKeyframe(earlyUs: Long, elapsedRealtimeUs: Long): Boolean {
    return isBufferVeryLate(earlyUs)
  }

  /**
   * Returns whether to force rendering an output buffer.
   *
   * @param earlyUs The time until the current buffer should be presented in microseconds. A
   *     negative value indicates that the buffer is late.
   * @param elapsedSinceLastRenderUs The elapsed time since the last output buffer was rendered, in
   *     microseconds.
   * @return Returns whether to force rendering an output buffer.
   */
  protected open fun shouldForceRenderOutputBuffer(earlyUs: Long, elapsedSinceLastRenderUs: Long): Boolean {
    return isBufferLate(earlyUs) && elapsedSinceLastRenderUs > 100000
  }

  /**
   * Skips the specified output buffer and releases it.
   *
   * @param outputBuffer The output buffer to skip.
   */
  protected open fun skipOutputBuffer(outputBuffer: VideoDecoderOutputBuffer) {
    decoderCounters?.let { it.skippedOutputBufferCount++ }
    outputBuffer.release()
  }

  /**
   * Drops the specified output buffer and releases it.
   *
   * @param outputBuffer The output buffer to drop.
   */
  protected open fun dropOutputBuffer(outputBuffer: VideoDecoderOutputBuffer) {
    updateDroppedBufferCounters(
      /* droppedInputBufferCount= */ 0, /* droppedDecoderBufferCount= */ 1
    )
    outputBuffer.release()
  }

  /**
   * Drops frames from the current output buffer to the next keyframe at or before the playback
   * position. If no such keyframe exists, as the playback position is inside the same group of
   * pictures as the buffer being processed, returns `false`. Returns `true` otherwise.
   *
   * @param positionUs The current playback position, in microseconds.
   * @return Whether any buffers were dropped.
   * @throws ExoPlaybackException If an error occurs flushing the decoder.
   */
  @Throws(ExoPlaybackException::class)
  protected open fun maybeDropBuffersToKeyframe(positionUs: Long): Boolean {
    val droppedSourceBufferCount = skipSource(positionUs)
    if (droppedSourceBufferCount == 0) {
      return false
    }
    decoderCounters?.let { it.droppedToKeyframeCount++ }
    // We dropped some buffers to catch up, so update the decoder counters and flush the decoder,
    // which releases all pending buffers buffers including the current output buffer.
    updateDroppedBufferCounters(
      droppedSourceBufferCount, /* droppedDecoderBufferCount= */ buffersInCodecCount
    )
    flushDecoder()
    return true
  }

  /**
   * Updates local counters and [decoderCounters] to reflect that buffers were dropped.
   *
   * @param droppedInputBufferCount The number of buffers dropped from the source before being
   *     passed to the decoder.
   * @param droppedDecoderBufferCount The number of buffers dropped after being passed to the
   *     decoder.
   */
  protected open fun updateDroppedBufferCounters(
    droppedInputBufferCount: Int,
    droppedDecoderBufferCount: Int,
  ) {
    val counters = decoderCounters
    if (counters != null) {
      counters.droppedInputBufferCount += droppedInputBufferCount
      val totalDroppedBufferCount = droppedInputBufferCount + droppedDecoderBufferCount
      counters.droppedBufferCount += totalDroppedBufferCount
      droppedFrames += totalDroppedBufferCount
      consecutiveDroppedFrameCount += totalDroppedBufferCount
      counters.maxConsecutiveDroppedBufferCount =
        max(consecutiveDroppedFrameCount, counters.maxConsecutiveDroppedBufferCount)
      if (maxDroppedFramesToNotify > 0 && droppedFrames >= maxDroppedFramesToNotify) {
        maybeNotifyDroppedFrames()
      }
    }
  }

  /**
   * Creates a decoder for the given format.
   *
   * @param format The format for which a decoder is required.
   * @param cryptoConfig The [CryptoConfig] object required for decoding encrypted content.
   *     May be null and can be ignored if decoder does not handle encrypted content.
   * @return The decoder.
   * @throws DecoderException If an error occurred creating a suitable decoder.
   */
  @Throws(DecoderException::class)
  protected abstract fun createDecoder(
    format: Format,
    cryptoConfig: CryptoConfig?,
  ): Decoder<DecoderInputBuffer, out VideoDecoderOutputBuffer, out DecoderException>

  /**
   * Renders the specified output buffer.
   *
   * <p>The implementation of this method takes ownership of the output buffer and is responsible
   * for calling [VideoDecoderOutputBuffer.release] either immediately or in the future.
   *
   * @param outputBuffer [VideoDecoderOutputBuffer] to render.
   * @param presentationTimeUs Presentation time in microseconds.
   * @param outputFormat Output [Format].
   * @throws DecoderException If an error occurs when rendering the output buffer.
   */
  @Throws(DecoderException::class)
  protected open fun renderOutputBuffer(
    outputBuffer: VideoDecoderOutputBuffer,
    presentationTimeUs: Long,
    outputFormat: Format,
  ) {
    frameMetadataListener?.onVideoFrameAboutToBeRendered(
      presentationTimeUs, System.nanoTime(), outputFormat, /* mediaFormat= */ null
    )
    lastRenderTimeUs = Util.msToUs(SystemClock.elapsedRealtime() * 1000)
    val bufferMode = outputBuffer.mode
    val renderSurface = bufferMode == C.VIDEO_OUTPUT_MODE_SURFACE_YUV && outputSurface != null
    val renderYuv = bufferMode == C.VIDEO_OUTPUT_MODE_YUV && outputBufferRenderer != null
    if (!renderYuv && !renderSurface) {
      dropOutputBuffer(outputBuffer)
    } else {
      maybeNotifyVideoSizeChanged(outputBuffer.width, outputBuffer.height)
      if (renderYuv) {
        outputBufferRenderer!!.setOutputBuffer(outputBuffer)
      } else {
        renderOutputBufferToSurface(outputBuffer, outputSurface!!)
      }
      consecutiveDroppedFrameCount = 0
      decoderCounters?.let { it.renderedOutputBufferCount++ }
      maybeNotifyRenderedFirstFrame()
    }
  }

  /**
   * Renders the specified output buffer to the passed surface.
   *
   * <p>The implementation of this method takes ownership of the output buffer and is responsible
   * for calling [VideoDecoderOutputBuffer.release] either immediately or in the future.
   *
   * @param outputBuffer [VideoDecoderOutputBuffer] to render.
   * @param surface Output [Surface].
   * @throws DecoderException If an error occurs when rendering the output buffer.
   */
  @Throws(DecoderException::class)
  protected abstract fun renderOutputBufferToSurface(
    outputBuffer: VideoDecoderOutputBuffer,
    surface: Surface,
  )

  /** Sets the video output. */
  protected fun setOutput(output: Any?) {
    var newOutput = output
    if (newOutput is Surface) {
      outputSurface = newOutput
      outputBufferRenderer = null
      outputMode = C.VIDEO_OUTPUT_MODE_SURFACE_YUV
    } else if (newOutput is VideoDecoderOutputBufferRenderer) {
      outputSurface = null
      outputBufferRenderer = newOutput
      outputMode = C.VIDEO_OUTPUT_MODE_YUV
    } else {
      // Handle unsupported outputs by clearing the output.
      newOutput = null
      outputSurface = null
      outputBufferRenderer = null
      outputMode = C.VIDEO_OUTPUT_MODE_NONE
    }
    if (this.output != newOutput) {
      this.output = newOutput
      if (newOutput != null) {
        if (decoder != null) {
          setDecoderOutputMode(outputMode)
        }
        onOutputChanged()
      } else {
        // The output has been removed. We leave the outputMode of the underlying decoder unchanged
        // in anticipation that a subsequent output will likely be of the same type.
        onOutputRemoved()
      }
    } else if (newOutput != null) {
      // The output is unchanged and non-null.
      onOutputReset()
    }
  }

  /**
   * Sets output mode of the decoder.
   *
   * @param outputMode Output mode.
   */
  protected abstract fun setDecoderOutputMode(outputMode: Int)

  /**
   * Evaluates whether the existing decoder can be reused for a new [Format].
   *
   * <p>The default implementation does not allow decoder reuse.
   *
   * @param oldFormat The previous format.
   * @param newFormat The new format.
   * @return The result of the evaluation.
   */
  protected open fun canReuseDecoder(
    decoderName: String,
    oldFormat: Format,
    newFormat: Format,
  ): DecoderReuseEvaluation {
    return DecoderReuseEvaluation(
      decoderName, oldFormat, newFormat, REUSE_RESULT_NO, DISCARD_REASON_REUSE_NOT_IMPLEMENTED
    )
  }

  // Internal methods.

  private fun setSourceDrmSession(session: DrmSession?) {
    DrmSession.replaceSession(sourceDrmSession, session)
    sourceDrmSession = session
  }

  private fun setDecoderDrmSession(session: DrmSession?) {
    DrmSession.replaceSession(decoderDrmSession, session)
    decoderDrmSession = session
  }

  @Throws(ExoPlaybackException::class)
  private fun maybeInitDecoder() {
    if (decoder != null) {
      return
    }

    setDecoderDrmSession(sourceDrmSession)

    var cryptoConfig: CryptoConfig? = null
    val drmSession = decoderDrmSession
    if (drmSession != null) {
      cryptoConfig = drmSession.getCryptoConfig()
      if (cryptoConfig == null) {
        val drmError = drmSession.getError()
        if (drmError != null) {
          // Continue for now. We may be able to avoid failure if a new input format causes the
          // session to be replaced without it having been used.
        } else {
          // The drm session isn't open yet.
          return
        }
      }
    }

    try {
      val decoderInitializingTimestamp = SystemClock.elapsedRealtime()
      val newDecoder = createDecoder(inputFormat!!, cryptoConfig)
      decoder = newDecoder
      setDecoderOutputMode(outputMode)
      val decoderInitializedTimestamp = SystemClock.elapsedRealtime()
      eventDispatcher.decoderInitialized(
        newDecoder.getName()!!,
        decoderInitializedTimestamp,
        decoderInitializedTimestamp - decoderInitializingTimestamp
      )
      decoderCounters?.let { it.decoderInitCount++ }
    } catch (e: DecoderException) {
      Log.e(TAG, "Video codec error", e)
      eventDispatcher.videoCodecError(e)
      throw createRendererException(
        e, inputFormat, PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
      )
    } catch (e: OutOfMemoryError) {
      throw createRendererException(
        e, inputFormat, PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
      )
    }
  }

  @Throws(DecoderException::class, ExoPlaybackException::class)
  private fun feedInputBuffer(): Boolean {
    val currentDecoder = decoder
    if (currentDecoder == null ||
      decoderReinitializationState == REINITIALIZATION_STATE_WAIT_END_OF_STREAM ||
      inputStreamEnded
    ) {
      // We need to reinitialize the decoder or the input stream has ended.
      return false
    }

    if (inputBuffer == null) {
      val buffer = currentDecoder.dequeueInputBuffer()
      inputBuffer = buffer
      if (buffer == null) {
        return false
      }
    }
    val currentInputBuffer = inputBuffer!!

    if (decoderReinitializationState == REINITIALIZATION_STATE_SIGNAL_END_OF_STREAM) {
      currentInputBuffer.setFlags(C.BUFFER_FLAG_END_OF_STREAM)
      currentDecoder.queueInputBuffer(currentInputBuffer)
      inputBuffer = null
      decoderReinitializationState = REINITIALIZATION_STATE_WAIT_END_OF_STREAM
      return false
    }

    val formatHolder = getFormatHolder()
    return when (readSource(formatHolder, currentInputBuffer, /* readFlags= */ 0)) {
      C.RESULT_NOTHING_READ -> false
      C.RESULT_FORMAT_READ -> {
        onInputFormatChanged(formatHolder)
        true
      }
      C.RESULT_BUFFER_READ -> {
        if (currentInputBuffer.isEndOfStream) {
          inputStreamEnded = true
          currentDecoder.queueInputBuffer(currentInputBuffer)
          inputBuffer = null
          return false
        }
        if (waitingForFirstSampleInFormat) {
          formatQueue.add(currentInputBuffer.timeUs, inputFormat!!)
          waitingForFirstSampleInFormat = false
        }
        currentInputBuffer.flip()
        currentInputBuffer.format = inputFormat
        onQueueInputBuffer(currentInputBuffer)
        currentDecoder.queueInputBuffer(currentInputBuffer)
        buffersInCodecCount++
        decoderReceivedBuffers = true
        decoderCounters?.let { it.queuedInputBufferCount++ }
        inputBuffer = null
        true
      }
      else -> throw IllegalStateException()
    }
  }

  @Throws(ExoPlaybackException::class, DecoderException::class)
  private fun drainOutputBuffer(positionUs: Long, elapsedRealtimeUs: Long): Boolean {
    val currentDecoder = decoder
    if (outputBuffer == null) {
      val buffer = currentDecoder!!.dequeueOutputBuffer()
      outputBuffer = buffer
      if (buffer == null) {
        return false
      }
      decoderCounters?.let { it.skippedOutputBufferCount += buffer.skippedOutputBufferCount }
      buffersInCodecCount -= buffer.skippedOutputBufferCount
    }

    val currentOutputBuffer = outputBuffer!!
    if (currentOutputBuffer.isEndOfStream) {
      if (decoderReinitializationState == REINITIALIZATION_STATE_WAIT_END_OF_STREAM) {
        // We're waiting to re-initialize the decoder, and have now processed all final buffers.
        releaseDecoder()
        maybeInitDecoder()
      } else {
        currentOutputBuffer.release()
        outputBuffer = null
        outputStreamEnded = true
      }
      return false
    }

    val processedOutputBuffer = processOutputBuffer(positionUs, elapsedRealtimeUs)
    if (processedOutputBuffer) {
      onProcessedOutputBuffer(currentOutputBuffer.timeUs)
      outputBuffer = null
    }
    return processedOutputBuffer
  }

  @Throws(ExoPlaybackException::class, DecoderException::class)
  private fun processOutputBuffer(positionUs: Long, elapsedRealtimeUs: Long): Boolean {
    if (initialPositionUs == C.TIME_UNSET) {
      initialPositionUs = positionUs
    }

    val currentOutputBuffer = outputBuffer!!
    val earlyUs = currentOutputBuffer.timeUs - positionUs
    if (!hasOutput()) {
      // Skip frames in sync with playback, so we'll be at the right frame if the mode changes.
      if (isBufferLate(earlyUs)) {
        skipOutputBuffer(currentOutputBuffer)
        return true
      }
      return false
    }

    val presentationTimeUs = currentOutputBuffer.timeUs - outputStreamOffsetUs
    val format = formatQueue.pollFloor(presentationTimeUs)
    if (format != null) {
      outputFormat = format
    }

    val elapsedRealtimeNowUs = SystemClock.elapsedRealtime() * 1000
    val elapsedSinceLastRenderUs = elapsedRealtimeNowUs - lastRenderTimeUs
    val isStarted = getState() == Renderer.STATE_STARTED
    val shouldRenderFirstFrame =
      if (!renderedFirstFrameAfterEnable) {
        isStarted || mayRenderFirstFrameAfterEnableIfNotStarted
      } else {
        !renderedFirstFrameAfterReset
      }
    // TODO: We shouldn't force render while we are joining an ongoing playback.
    if (shouldRenderFirstFrame ||
      (isStarted && shouldForceRenderOutputBuffer(earlyUs, elapsedSinceLastRenderUs))
    ) {
      renderOutputBuffer(currentOutputBuffer, presentationTimeUs, outputFormat!!)
      return true
    }

    if (!isStarted || positionUs == initialPositionUs) {
      return false
    }

    // TODO: Treat dropped buffers as skipped while we are joining an ongoing playback.
    if (shouldDropBuffersToKeyframe(earlyUs, elapsedRealtimeUs) &&
      maybeDropBuffersToKeyframe(positionUs)
    ) {
      return false
    } else if (shouldDropOutputBuffer(earlyUs, elapsedRealtimeUs)) {
      dropOutputBuffer(currentOutputBuffer)
      return true
    }

    if (earlyUs < 30000) {
      renderOutputBuffer(currentOutputBuffer, presentationTimeUs, outputFormat!!)
      return true
    }

    return false
  }

  private fun hasOutput(): Boolean {
    return outputMode != C.VIDEO_OUTPUT_MODE_NONE
  }

  private fun onOutputChanged() {
    // If we know the video size, report it again immediately.
    maybeRenotifyVideoSizeChanged()
    // We haven't rendered to the new output yet.
    clearRenderedFirstFrame()
    if (getState() == Renderer.STATE_STARTED) {
      setJoiningDeadlineMs()
    }
  }

  private fun onOutputRemoved() {
    clearReportedVideoSize()
    clearRenderedFirstFrame()
  }

  private fun onOutputReset() {
    // The output is unchanged and non-null. If we know the video size and/or have already
    // rendered to the output, report these again immediately.
    maybeRenotifyVideoSizeChanged()
    maybeRenotifyRenderedFirstFrame()
  }

  private fun setJoiningDeadlineMs() {
    joiningDeadlineMs =
      if (allowedJoiningTimeMs > 0) {
        SystemClock.elapsedRealtime() + allowedJoiningTimeMs
      } else {
        C.TIME_UNSET
      }
  }

  private fun clearRenderedFirstFrame() {
    renderedFirstFrameAfterReset = false
  }

  private fun maybeNotifyRenderedFirstFrame() {
    renderedFirstFrameAfterEnable = true
    if (!renderedFirstFrameAfterReset) {
      renderedFirstFrameAfterReset = true
      eventDispatcher.renderedFirstFrame(output)
    }
  }

  private fun maybeRenotifyRenderedFirstFrame() {
    if (renderedFirstFrameAfterReset) {
      eventDispatcher.renderedFirstFrame(output)
    }
  }

  private fun clearReportedVideoSize() {
    reportedVideoSize = null
  }

  private fun maybeNotifyVideoSizeChanged(width: Int, height: Int) {
    val currentReportedVideoSize = reportedVideoSize
    if (currentReportedVideoSize == null ||
      currentReportedVideoSize.width != width ||
      currentReportedVideoSize.height != height
    ) {
      val newVideoSize = VideoSize(width, height)
      reportedVideoSize = newVideoSize
      eventDispatcher.videoSizeChanged(newVideoSize)
    }
  }

  private fun maybeRenotifyVideoSizeChanged() {
    val currentReportedVideoSize = reportedVideoSize
    if (currentReportedVideoSize != null) {
      eventDispatcher.videoSizeChanged(currentReportedVideoSize)
    }
  }

  private fun maybeNotifyDroppedFrames() {
    if (droppedFrames > 0) {
      val now = SystemClock.elapsedRealtime()
      val elapsedMs = now - droppedFrameAccumulationStartTimeMs
      eventDispatcher.droppedFrames(droppedFrames, elapsedMs)
      droppedFrames = 0
      droppedFrameAccumulationStartTimeMs = now
    }
  }

  private companion object {
    private const val TAG = "DecoderVideoRenderer"

    private const val REINITIALIZATION_STATE_NONE = 0
    private const val REINITIALIZATION_STATE_SIGNAL_END_OF_STREAM = 1
    private const val REINITIALIZATION_STATE_WAIT_END_OF_STREAM = 2

    private fun isBufferLate(earlyUs: Long): Boolean {
      // Class a buffer as late if it should have been presented more than 30 ms ago.
      return earlyUs < -30000
    }

    private fun isBufferVeryLate(earlyUs: Long): Boolean {
      // Class a buffer as very late if it should have been presented more than 500 ms ago.
      return earlyUs < -500000
    }
  }
}
