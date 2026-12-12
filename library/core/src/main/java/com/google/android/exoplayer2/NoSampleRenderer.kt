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

import com.google.android.exoplayer2.C.TrackType
import com.google.android.exoplayer2.analytics.PlayerId
import com.google.android.exoplayer2.source.SampleStream
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.MediaClock
import java.io.IOException

/**
 * A [Renderer] implementation whose track type is [C.TRACK_TYPE_NONE] and does not
 * consume data from its [SampleStream].
 */
abstract class NoSampleRenderer : Renderer, RendererCapabilities {

  private var configuration: RendererConfiguration? = null
  private var index: Int = 0
  private var state: Int = Renderer.STATE_DISABLED
  private var stream: SampleStream? = null
  private var streamIsFinal: Boolean = false

  override fun getTrackType(): @TrackType Int {
    return C.TRACK_TYPE_NONE
  }

  override fun getCapabilities(): RendererCapabilities {
    return this
  }

  override fun init(index: Int, playerId: PlayerId?) {
    this.index = index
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
    Assertions.checkState(state == Renderer.STATE_DISABLED)
    this.configuration = configuration
    state = Renderer.STATE_ENABLED
    onEnabled(joining)
    replaceStream(formats, stream, startPositionUs, offsetUs)
    onPositionReset(positionUs, joining)
  }

  @Throws(ExoPlaybackException::class)
  override fun start() {
    Assertions.checkState(state == Renderer.STATE_ENABLED)
    state = Renderer.STATE_STARTED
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
    onRendererOffsetChanged(offsetUs)
  }

  override fun getStream(): SampleStream? {
    return stream
  }

  override fun hasReadStreamToEnd(): Boolean {
    return true
  }

  override fun getReadingPositionUs(): Long {
    return C.TIME_END_OF_SOURCE
  }

  override fun setCurrentStreamFinal() {
    streamIsFinal = true
  }

  override fun isCurrentStreamFinal(): Boolean {
    return streamIsFinal
  }

  @Throws(IOException::class)
  override fun maybeThrowStreamError() {
    // Do nothing.
  }

  @Throws(ExoPlaybackException::class)
  override fun resetPosition(positionUs: Long) {
    streamIsFinal = false
    onPositionReset(positionUs, false)
  }

  override fun stop() {
    Assertions.checkState(state == Renderer.STATE_STARTED)
    state = Renderer.STATE_ENABLED
    onStopped()
  }

  override fun disable() {
    Assertions.checkState(state == Renderer.STATE_ENABLED)
    state = Renderer.STATE_DISABLED
    stream = null
    streamIsFinal = false
    onDisabled()
  }

  override fun reset() {
    Assertions.checkState(state == Renderer.STATE_DISABLED)
    onReset()
  }

  override fun isReady(): Boolean {
    return true
  }

  override fun isEnded(): Boolean {
    return true
  }

  // RendererCapabilities implementation.

  @Throws(ExoPlaybackException::class)
  override fun supportsFormat(format: Format?): Int {
    return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
  }

  @Throws(ExoPlaybackException::class)
  override fun supportsMixedMimeTypeAdaptation(): Int {
    return RendererCapabilities.ADAPTIVE_NOT_SUPPORTED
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
   * @throws ExoPlaybackException If an error occurs.
   */
  @Throws(ExoPlaybackException::class)
  protected open fun onEnabled(joining: Boolean) {
    // Do nothing.
  }

  /**
   * Called when the renderer's offset has been changed.
   *
   * <p>The default implementation is a no-op.
   *
   * @param offsetUs The offset that should be subtracted from `positionUs` in [render] to get the playback position with respect to the media.
   * @throws ExoPlaybackException If an error occurs.
   */
  @Throws(ExoPlaybackException::class)
  protected open fun onRendererOffsetChanged(offsetUs: Long) {
    // Do nothing.
  }

  /**
   * Called when the position is reset. This occurs when the renderer is enabled after [onRendererOffsetChanged] has been called, and also when a position discontinuity is
   * encountered.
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
   * Returns the configuration set when the renderer was most recently enabled, or `null` if
   * the renderer has never been enabled.
   */
  protected fun getConfiguration(): RendererConfiguration? {
    return configuration
  }

  /** Returns the index of the renderer within the player. */
  protected fun getIndex(): Int {
    return index
  }
}
