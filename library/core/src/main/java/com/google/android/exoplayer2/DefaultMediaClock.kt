/*
 * Copyright (C) 2017 The Android Open Source Project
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

import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Clock
import com.google.android.exoplayer2.util.MediaClock
import com.google.android.exoplayer2.util.StandaloneMediaClock

/**
 * Default [MediaClock] which uses a renderer media clock and falls back to a [StandaloneMediaClock] if necessary.
 */
internal class DefaultMediaClock(
  private val listener: PlaybackParametersListener,
  clock: Clock,
) : MediaClock {

  /** Listener interface to be notified of changes to the active playback parameters. */
  fun interface PlaybackParametersListener {

    /**
     * Called when the active playback parameters changed. Will not be called for [setPlaybackParameters].
     *
     * @param newPlaybackParameters The newly active playback parameters.
     */
    fun onPlaybackParametersChanged(newPlaybackParameters: PlaybackParameters)
  }

  private val standaloneClock: StandaloneMediaClock = StandaloneMediaClock(clock)

  private var rendererClockSource: Renderer? = null
  private var rendererClock: MediaClock? = null
  private var isUsingStandaloneClock: Boolean = true
  private var standaloneClockIsStarted: Boolean = false

  /** Starts the standalone fallback clock. */
  fun start() {
    standaloneClockIsStarted = true
    standaloneClock.start()
  }

  /** Stops the standalone fallback clock. */
  fun stop() {
    standaloneClockIsStarted = false
    standaloneClock.stop()
  }

  /**
   * Resets the position of the standalone fallback clock.
   *
   * @param positionUs The position to set in microseconds.
   */
  fun resetPosition(positionUs: Long) {
    standaloneClock.resetPosition(positionUs)
  }

  /**
   * Notifies the media clock that a renderer has been enabled. Starts using the media clock of the
   * provided renderer if available.
   *
   * @param renderer The renderer which has been enabled.
   * @throws ExoPlaybackException If the renderer provides a media clock and another renderer media
   *     clock is already provided.
   */
  @Throws(ExoPlaybackException::class)
  fun onRendererEnabled(renderer: Renderer) {
    val rendererMediaClock = renderer.getMediaClock()
    if (rendererMediaClock != null && rendererMediaClock != rendererClock) {
      if (rendererClock != null) {
        throw ExoPlaybackException.createForUnexpected(
          IllegalStateException("Multiple renderer media clocks enabled.")
        )
      }
      this.rendererClock = rendererMediaClock
      this.rendererClockSource = renderer
      rendererClock!!.setPlaybackParameters(standaloneClock.getPlaybackParameters())
    }
  }

  /**
   * Notifies the media clock that a renderer has been disabled. Stops using the media clock of this
   * renderer if used.
   *
   * @param renderer The renderer which has been disabled.
   */
  fun onRendererDisabled(renderer: Renderer) {
    if (renderer === rendererClockSource) {
      this.rendererClock = null
      this.rendererClockSource = null
      isUsingStandaloneClock = true
    }
  }

  /**
   * Syncs internal clock if needed and returns current clock position in microseconds.
   *
   * @param isReadingAhead Whether the renderers are reading ahead.
   */
  fun syncAndGetPositionUs(isReadingAhead: Boolean): Long {
    syncClocks(isReadingAhead)
    return getPositionUs()
  }

  // MediaClock implementation.

  override fun getPositionUs(): Long {
    return if (isUsingStandaloneClock) {
      standaloneClock.getPositionUs()
    } else {
      Assertions.checkNotNull(rendererClock)!!.getPositionUs()
    }
  }

  override fun setPlaybackParameters(playbackParameters: PlaybackParameters?) {
    var parameters = playbackParameters
    if (rendererClock != null) {
      rendererClock!!.setPlaybackParameters(parameters)
      parameters = rendererClock!!.getPlaybackParameters()
    }
    standaloneClock.setPlaybackParameters(parameters)
  }

  override fun getPlaybackParameters(): PlaybackParameters? {
    return if (rendererClock != null) {
      rendererClock!!.getPlaybackParameters()
    } else {
      standaloneClock.getPlaybackParameters()
    }
  }

  private fun syncClocks(isReadingAhead: Boolean) {
    if (shouldUseStandaloneClock(isReadingAhead)) {
      isUsingStandaloneClock = true
      if (standaloneClockIsStarted) {
        standaloneClock.start()
      }
      return
    }
    // We are either already using the renderer clock or switching from the standalone to the
    // renderer clock, so it must be non-null.
    val rendererClock = Assertions.checkNotNull(this.rendererClock)!!
    val rendererClockPositionUs = rendererClock.getPositionUs()
    if (isUsingStandaloneClock) {
      // Ensure enabling the renderer clock doesn't jump backwards in time.
      if (rendererClockPositionUs < standaloneClock.getPositionUs()) {
        standaloneClock.stop()
        return
      }
      isUsingStandaloneClock = false
      if (standaloneClockIsStarted) {
        standaloneClock.start()
      }
    }
    // Continuously sync stand-alone clock to renderer clock so that it can take over if needed.
    standaloneClock.resetPosition(rendererClockPositionUs)
    val playbackParameters = rendererClock.getPlaybackParameters()
    if (playbackParameters != standaloneClock.getPlaybackParameters()) {
      standaloneClock.setPlaybackParameters(playbackParameters)
      if (playbackParameters != null) {
        listener.onPlaybackParametersChanged(playbackParameters)
      }
    }
  }

  private fun shouldUseStandaloneClock(isReadingAhead: Boolean): Boolean {
    // Use the standalone clock if the clock providing renderer is not set or has ended. Also use
    // the standalone clock if the renderer is not ready and we have finished reading the stream or
    // are reading ahead to avoid getting stuck if tracks in the current period have uneven
    // durations. See: https://github.com/google/ExoPlayer/issues/1874.
    val source = rendererClockSource
    return source == null ||
      source.isEnded() ||
      (!source.isReady() && (isReadingAhead || source.hasReadStreamToEnd()))
  }
}
