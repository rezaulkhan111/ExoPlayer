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
package com.google.android.exoplayer2

import com.google.android.exoplayer2.Renderer.Companion.STATE_DISABLED
import com.google.android.exoplayer2.Renderer.Companion.STATE_ENABLED
import com.google.android.exoplayer2.Renderer.Companion.STATE_STARTED
import com.google.android.exoplayer2.RendererCapabilities.Companion.ADAPTIVE_NOT_SUPPORTED
import com.google.android.exoplayer2.analytics.PlayerId
import com.google.android.exoplayer2.decoder.DecoderInputBuffer
import com.google.android.exoplayer2.decoder.DecoderInputBuffer.InsufficientCapacityException
import com.google.android.exoplayer2.source.SampleStream
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.MediaClock
import java.io.IOException
import kotlin.math.max

/** An abstract base class suitable for most [Renderer] implementations. */
abstract class BaseRenderer(@C.TrackType private val trackType: Int) : Renderer, RendererCapabilities {

  private val formatHolder: FormatHolder = FormatHolder()

  private var configuration: RendererConfiguration? = null
  private var index: Int = 0
  private var playerId: PlayerId? = null
  private var state: Int = STATE_DISABLED
  private var stream: SampleStream? = null
  private var streamFormats: Array<Format>? = null
  private var streamOffsetUs: Long = 0
  private var lastResetPositionUs: Long = 0
  private var readingPositionUs: Long = C.TIME_END_OF_SOURCE
  private var streamIsFinal: Boolean = false
  private var throwRendererExceptionIsExecuting: Boolean = false

  override fun getTrackType(): Int {
    return trackType
  }

  override fun getCapabilities(): RendererCapabilities {
    return this
  }

  override fun init(index: Int, playerId: PlayerId?) {
    this.index = index
    this.playerId = playerId
  }

  override fun getMediaClock(): MediaClock? {
    return null
  }

  override fun getState(): Int {
    return state
  }

  @Throws(ExoPlaybackException::class)
  override fun enable(
    configuration: RendererConfiguration?,
    formats: Array<Format?>?,
    stream: SampleStream?,
    positionUs: Long,
    joining: Boolean,
    mayRenderStartOfStream: Boolean,
    startPositionUs: Long,
    offsetUs: Long
  ) {
    Assertions.checkState(state == STATE_DISABLED)
    this.configuration = configuration
    state = STATE_ENABLED
    onEnabled(joining, mayRenderStartOfStream)
    replaceStream(formats, stream, startPositionUs, offsetUs)
    resetPosition(positionUs, joining)
  }

  @Throws(ExoPlaybackException::class)
  override fun start() {
    Assertions.checkState(state == STATE_ENABLED)
    state = STATE_STARTED
    onStarted()
  }

  @Throws(ExoPlaybackException::class)
  override fun replaceStream(
    formats: Array<Format?>?,
    stream: SampleStream?,
    startPositionUs: Long,
    offsetUs: Long
  ) {
    Assertions.checkState(!streamIsFinal)
    this.stream = stream
    if (readingPositionUs == C.TIME_END_OF_SOURCE) {
      readingPositionUs = startPositionUs
    }
    @Suppress("UNCHECKED_CAST")
    val nonNullFormats = formats as Array<Format>
    streamFormats = nonNullFormats
    streamOffsetUs = offsetUs
    onStreamChanged(nonNullFormats, startPositionUs, offsetUs)
  }

  override fun getStream(): SampleStream? {
    return stream
  }

  override fun hasReadStreamToEnd(): Boolean {
    return readingPositionUs == C.TIME_END_OF_SOURCE
  }

  override fun getReadingPositionUs(): Long {
    return readingPositionUs
  }

  override fun setCurrentStreamFinal() {
    streamIsFinal = true
  }

  override fun isCurrentStreamFinal(): Boolean {
    return streamIsFinal
  }

  @Throws(IOException::class)
  override fun maybeThrowStreamError() {
    Assertions.checkNotNull(stream)!!.maybeThrowError()
  }

  @Throws(ExoPlaybackException::class)
  override fun resetPosition(positionUs: Long) {
    resetPosition(positionUs, /* joining= */ false)
  }

  @Throws(ExoPlaybackException::class)
  private fun resetPosition(positionUs: Long, joining: Boolean) {
    streamIsFinal = false
    lastResetPositionUs = positionUs
    readingPositionUs = positionUs
    onPositionReset(positionUs, joining)
  }

  override fun stop() {
    Assertions.checkState(state == STATE_STARTED)
    state = STATE_ENABLED
    onStopped()
  }

  override fun disable() {
    Assertions.checkState(state == STATE_ENABLED)
    formatHolder.clear()
    state = STATE_DISABLED
    stream = null
    streamFormats = null
    streamIsFinal = false
    onDisabled()
  }

  override fun reset() {
    Assertions.checkState(state == STATE_DISABLED)
    formatHolder.clear()
    onReset()
  }

  // RendererCapabilities implementation.

  @Throws(ExoPlaybackException::class)
  override fun supportsMixedMimeTypeAdaptation(): Int {
    return ADAPTIVE_NOT_SUPPORTED
  }

  // PlayerMessage.Target implementation.

  @Throws(ExoPlaybackException::class)
  override fun handleMessage(messageType: Int, message: Any?) {
    // Do nothing.
  }

  // Methods to be overridden by subclasses.

  /**
   * Called when the renderer is enabled.
   *
   * <p>The default implementation is a no-op.
   *
   * @param joining Whether this renderer is being enabled to join an ongoing playback.
   * @param mayRenderStartOfStream Whether this renderer is allowed to render the start of the
   *     stream even if the state is not [STATE_STARTED] yet.
   * @throws ExoPlaybackException If an error occurs.
   */
  @Throws(ExoPlaybackException::class)
  protected open fun onEnabled(joining: Boolean, mayRenderStartOfStream: Boolean) {
    // Do nothing.
  }

  /**
   * Called when the renderer's stream has changed. This occurs when the renderer is enabled after
   * [onEnabled] has been called, and also when the stream has been
   * replaced whilst the renderer is enabled or started.
   *
   * <p>The default implementation is a no-op.
   *
   * @param formats The enabled formats.
   * @param startPositionUs The start position of the new stream in renderer time (microseconds).
   * @param offsetUs The offset that will be added to the timestamps of buffers read via [readSource] so that decoder input buffers have monotonically increasing timestamps.
   * @throws ExoPlaybackException If an error occurs.
   */
  @Throws(ExoPlaybackException::class)
  protected open fun onStreamChanged(formats: Array<Format>, startPositionUs: Long, offsetUs: Long) {
    // Do nothing.
  }

  /**
   * Called when the position is reset. This occurs when the renderer is enabled after [onStreamChanged] has been called, and also when a position discontinuity
   * is encountered.
   *
   * <p>After a position reset, the renderer's [SampleStream] is guaranteed to provide samples
   * starting from a key frame.
   *
   * <p>The default implementation is a no-op.
   *
   * @param positionUs The new playback position in microseconds.
   * @param joining Whether this renderer is being enabled to join an ongoing playback.
   * @throws ExoPlaybackException If an error occurs.
   */
  @Throws(ExoPlaybackException::class)
  protected open fun onPositionReset(positionUs: Long, joining: Boolean) {
    // Do nothing.
  }

  /**
   * Called when the renderer is started.
   *
   * <p>The default implementation is a no-op.
   *
   * @throws ExoPlaybackException If an error occurs.
   */
  @Throws(ExoPlaybackException::class)
  protected open fun onStarted() {
    // Do nothing.
  }

  /**
   * Called when the renderer is stopped.
   *
   * <p>The default implementation is a no-op.
   */
  protected open fun onStopped() {
    // Do nothing.
  }

  /**
   * Called when the renderer is disabled.
   *
   * <p>The default implementation is a no-op.
   */
  protected open fun onDisabled() {
    // Do nothing.
  }

  /**
   * Called when the renderer is reset.
   *
   * <p>The default implementation is a no-op.
   */
  protected open fun onReset() {
    // Do nothing.
  }

  // Methods to be called by subclasses.

  /**
   * Returns the position passed to the most recent call to [enable] or [resetPosition].
   */
  protected fun getLastResetPositionUs(): Long {
    return lastResetPositionUs
  }

  /** Returns a clear [FormatHolder]. */
  protected fun getFormatHolder(): FormatHolder {
    formatHolder.clear()
    return formatHolder
  }

  /**
   * Returns the formats of the currently enabled stream.
   *
   * <p>This method may be called when the renderer is in the following states: [STATE_ENABLED], [STATE_STARTED].
   */
  protected fun getStreamFormats(): Array<Format> {
    return Assertions.checkNotNull(streamFormats)!!
  }

  /**
   * Returns the configuration set when the renderer was most recently enabled.
   *
   * <p>This method may be called when the renderer is in the following states: [STATE_ENABLED], [STATE_STARTED].
   */
  protected fun getConfiguration(): RendererConfiguration {
    return Assertions.checkNotNull(configuration)!!
  }

  /**
   * Returns the index of the renderer within the player.
   *
   * <p>Must only be used after the renderer has been initialized by the player.
   */
  protected fun getIndex(): Int {
    return index
  }

  /**
   * Returns the [PlayerId] of the player using this renderer.
   *
   * <p>Must only be used after the renderer has been initialized by the player.
   */
  protected fun getPlayerId(): PlayerId {
    return checkNotNull(playerId)!!
  }

  /**
   * Creates an [ExoPlaybackException] of type [ExoPlaybackException.TYPE_RENDERER] for
   * this renderer.
   *
   * @param cause The cause of the exception.
   * @param format The current format used by the renderer. May be null.
   * @param errorCode A [PlaybackException.ErrorCode] to identify the cause of the playback
   *     failure.
   * @return The created instance, in which [ExoPlaybackException.isRecoverable] is `false`.
   */
  protected fun createRendererException(
    cause: Throwable,
    format: Format?,
    @PlaybackException.ErrorCode errorCode: Int
  ): ExoPlaybackException {
    return createRendererException(cause, format, /* isRecoverable= */ false, errorCode)
  }

  /**
   * Creates an [ExoPlaybackException] of type [ExoPlaybackException.TYPE_RENDERER] for
   * this renderer.
   *
   * @param cause The cause of the exception.
   * @param format The current format used by the renderer. May be null.
   * @param isRecoverable If the error is recoverable by disabling and re-enabling the renderer.
   * @param errorCode A [PlaybackException.ErrorCode] to identify the cause of the playback
   *     failure.
   * @return The created instance.
   */
  protected fun createRendererException(
    cause: Throwable,
    format: Format?,
    isRecoverable: Boolean,
    @PlaybackException.ErrorCode errorCode: Int
  ): ExoPlaybackException {
    var formatSupport = C.FORMAT_HANDLED
    if (format != null && !throwRendererExceptionIsExecuting) {
      // Prevent recursive re-entry from subclass supportsFormat implementations.
      throwRendererExceptionIsExecuting = true
      try {
        formatSupport = RendererCapabilities.getFormatSupport(supportsFormat(format))
      } catch (e: ExoPlaybackException) {
        // Ignore, we are already failing.
      } finally {
        throwRendererExceptionIsExecuting = false
      }
    }
    return ExoPlaybackException.createForRenderer(
      cause, getName()!!, getIndex(), format, formatSupport, isRecoverable, errorCode
    )
  }

  /**
   * Reads from the enabled upstream source. If the upstream source has been read to the end then
   * [C.RESULT_BUFFER_READ] is only returned if [setCurrentStreamFinal] has been
   * called. [C.RESULT_NOTHING_READ] is returned otherwise.
   *
   * <p>This method may be called when the renderer is in the following states: [STATE_ENABLED], [STATE_STARTED].
   *
   * @param formatHolder A [FormatHolder] to populate in the case of reading a format.
   * @param buffer A [DecoderInputBuffer] to populate in the case of reading a sample or the
   *     end of the stream. If the end of the stream has been reached, the [C.BUFFER_FLAG_END_OF_STREAM] flag will be set on the buffer.
   * @param readFlags Flags controlling the behavior of this read operation.
   * @return The [SampleStream.ReadDataResult] of the read operation.
   * @throws InsufficientCapacityException If the `buffer` has insufficient capacity to hold
   *     the data of a sample being read. The buffer [DecoderInputBuffer.timeUs] timestamp and
   *     flags are populated if this exception is thrown, but the read position is not advanced.
   */
  @Throws(InsufficientCapacityException::class)
  protected fun readSource(
    formatHolder: FormatHolder,
    buffer: DecoderInputBuffer,
    readFlags: Int
  ): Int {
    val result = Assertions.checkNotNull(stream)!!.readData(formatHolder, buffer, readFlags)
    if (result == C.RESULT_BUFFER_READ) {
      if (buffer.isEndOfStream) {
        readingPositionUs = C.TIME_END_OF_SOURCE
        return if (streamIsFinal) C.RESULT_BUFFER_READ else C.RESULT_NOTHING_READ
      }
      buffer.timeUs += streamOffsetUs
      readingPositionUs = max(readingPositionUs, buffer.timeUs)
    } else if (result == C.RESULT_FORMAT_READ) {
      var format = Assertions.checkNotNull(formatHolder.format)!!
      if (format.subsampleOffsetUs != Format.OFFSET_SAMPLE_RELATIVE) {
        format =
          format
            .buildUpon()
            .setSubsampleOffsetUs(format.subsampleOffsetUs + streamOffsetUs)
            .build()
        formatHolder.format = format
      }
    }
    return result
  }

  /**
   * Attempts to skip to the keyframe before the specified position, or to the end of the stream if
   * `positionUs` is beyond it.
   *
   * <p>This method may be called when the renderer is in the following states: [STATE_ENABLED], [STATE_STARTED].
   *
   * @param positionUs The position in microseconds.
   * @return The number of samples that were skipped.
   */
  protected fun skipSource(positionUs: Long): Int {
    return Assertions.checkNotNull(stream)!!.skipData(positionUs - streamOffsetUs)
  }

  /**
   * Returns whether the upstream source is ready.
   *
   * <p>This method me be called when the renderer is in the following states: [STATE_ENABLED], [STATE_STARTED].
   */
  protected fun isSourceReady(): Boolean {
    return if (hasReadStreamToEnd()) streamIsFinal else Assertions.checkNotNull(stream)!!.isReady()
  }
}
