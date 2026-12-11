/*
 * Copyright (C) 2018 The Android Open Source Project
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

import com.google.android.exoplayer2.source.ClippingMediaPeriod
import com.google.android.exoplayer2.source.EmptySampleStream
import com.google.android.exoplayer2.source.MediaPeriod
import com.google.android.exoplayer2.source.MediaSource.MediaPeriodId
import com.google.android.exoplayer2.source.SampleStream
import com.google.android.exoplayer2.source.TrackGroupArray
import com.google.android.exoplayer2.trackselection.ExoTrackSelection
import com.google.android.exoplayer2.trackselection.TrackSelector
import com.google.android.exoplayer2.trackselection.TrackSelectorResult
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Log
import kotlin.math.max

/** Holds a [MediaPeriod] with information required to play it as part of a timeline. */
internal class MediaPeriodHolder(
    rendererCapabilities: Array<RendererCapabilities>,
    private var rendererPositionOffsetUs: Long,
    private val trackSelector: TrackSelector,
    allocator: Allocator,
    private val mediaSourceList: MediaSourceList,
    @JvmField var info: MediaPeriodInfo,
    emptyTrackSelectorResult: TrackSelectorResult
) {

  /** The [MediaPeriod] wrapped by this class. */
  @JvmField val mediaPeriod: MediaPeriod

  /** The unique timeline period identifier the media period belongs to. */
  @JvmField val uid: Any = info.id.periodUid

  /**
   * The sample streams for each renderer associated with this period. May contain null elements.
   */
  @JvmField val sampleStreams: Array<SampleStream?> = arrayOfNulls(rendererCapabilities.size)

  /** Whether the media period has finished preparing. */
  @JvmField var prepared: Boolean = false

  /** Whether any of the tracks of this media period are enabled. */
  @JvmField var hasEnabledTracks: Boolean = false

  /**
   * Whether all renderers are in the correct state for this [mediaPeriod].
   *
   * <p>Renderers that are needed must have been enabled with the [sampleStreams] for this
   * [mediaPeriod]. This means either [Renderer.enable] or [Renderer.replaceStream] has been called.
   *
   * <p>Renderers that are not needed must have been [disabled][Renderer.disable].
   */
  @JvmField var allRenderersInCorrectState: Boolean = false

  private val mayRetainStreamFlags: BooleanArray = BooleanArray(rendererCapabilities.size)
  private val rendererCapabilities: Array<RendererCapabilities> = rendererCapabilities

  var next: MediaPeriodHolder? = null
    private set

  var trackGroups: TrackGroupArray = TrackGroupArray.EMPTY
    private set

  var trackSelectorResult: TrackSelectorResult = emptyTrackSelectorResult
    private set

  init {
    this.mediaPeriod =
        createMediaPeriod(
            info.id, mediaSourceList, allocator, info.startPositionUs, info.endPositionUs)
  }

  /**
   * Converts time relative to the start of the period to the respective renderer time using [rendererOffset], in microseconds.
   */
  fun toRendererTime(periodTimeUs: Long): Long {
    return periodTimeUs + rendererOffset
  }

  /**
   * Converts renderer time to the respective time relative to the start of the period using [rendererOffset], in microseconds.
   */
  fun toPeriodTime(rendererTimeUs: Long): Long {
    return rendererTimeUs - rendererOffset
  }

  /** Returns the renderer time of the start of the period, in microseconds. */
  val rendererOffset: Long
    get() = rendererPositionOffsetUs

  /**
   * Sets the renderer time of the start of the period, in microseconds.
   *
   * @param rendererPositionOffsetUs The new renderer position offset, in microseconds.
   */
  fun setRendererOffset(rendererPositionOffsetUs: Long) {
    this.rendererPositionOffsetUs = rendererPositionOffsetUs
  }

  /** Returns start position of period in renderer time. */
  val startPositionRendererTime: Long
    get() = info.startPositionUs + rendererPositionOffsetUs

  /** Returns whether the period is fully buffered. */
  val isFullyBuffered: Boolean
    get() = prepared && (!hasEnabledTracks || mediaPeriod.getBufferedPositionUs() == C.TIME_END_OF_SOURCE)

  /**
   * Returns the buffered position in microseconds. If the period is buffered to the end, then the
   * period duration is returned.
   *
   * @return The buffered position in microseconds.
   */
  val bufferedPositionUs: Long
    get() {
      if (!prepared) {
        return info.startPositionUs
      }
      val bufferedPositionUs =
          if (hasEnabledTracks) mediaPeriod.getBufferedPositionUs() else C.TIME_END_OF_SOURCE
      return if (bufferedPositionUs == C.TIME_END_OF_SOURCE) info.durationUs else bufferedPositionUs
    }

  /**
   * Returns the next load time relative to the start of the period, or [C.TIME_END_OF_SOURCE]
   * if loading has finished.
   */
  val nextLoadPositionUs: Long
    get() = if (!prepared) 0 else mediaPeriod.getNextLoadPositionUs()

  /**
   * Handles period preparation.
   *
   * @param playbackSpeed The current factor by which playback is sped up.
   * @param timeline The current [Timeline].
   * @throws ExoPlaybackException If an error occurs during track selection.
   */
  @Throws(ExoPlaybackException::class)
  fun handlePrepared(playbackSpeed: Float, timeline: Timeline) {
    prepared = true
    trackGroups = mediaPeriod.getTrackGroups() ?: TrackGroupArray.EMPTY
    val selectorResult = selectTracks(playbackSpeed, timeline)
    var requestedStartPositionUs = info.startPositionUs
    if (info.durationUs != C.TIME_UNSET && requestedStartPositionUs >= info.durationUs) {
      // Make sure start position doesn't exceed period duration.
      requestedStartPositionUs = max(0L, info.durationUs - 1)
    }
    val newStartPositionUs =
        applyTrackSelection(
            selectorResult, requestedStartPositionUs, /* forceRecreateStreams= */ false)
    rendererPositionOffsetUs += info.startPositionUs - newStartPositionUs
    info = info.copyWithStartPositionUs(newStartPositionUs)
  }

  /**
   * Reevaluates the buffer of the media period at the given renderer position. Should only be
   * called if this is the loading media period.
   *
   * @param rendererPositionUs The playing position in renderer time, in microseconds.
   */
  fun reevaluateBuffer(rendererPositionUs: Long) {
    Assertions.checkState(isLoadingMediaPeriod)
    if (prepared) {
      mediaPeriod.reevaluateBuffer(toPeriodTime(rendererPositionUs))
    }
  }

  /**
   * Continues loading the media period at the given renderer position. Should only be called if
   * this is the loading media period.
   *
   * @param rendererPositionUs The load position in renderer time, in microseconds.
   */
  fun continueLoading(rendererPositionUs: Long) {
    Assertions.checkState(isLoadingMediaPeriod)
    val loadingPeriodPositionUs = toPeriodTime(rendererPositionUs)
    mediaPeriod.continueLoading(loadingPeriodPositionUs)
  }

  /**
   * Selects tracks for the period. Must only be called if [prepared] is `true`.
   *
   * <p>The new track selection needs to be applied with [applyTrackSelection] before taking effect.
   *
   * @param playbackSpeed The current factor by which playback is sped up.
   * @param timeline The current [Timeline].
   * @return The [TrackSelectorResult].
   * @throws ExoPlaybackException If an error occurs during track selection.
   */
  @Throws(ExoPlaybackException::class)
  fun selectTracks(playbackSpeed: Float, timeline: Timeline): TrackSelectorResult {
    val selectorResult =
        trackSelector.selectTracks(rendererCapabilities, trackGroups, info.id, timeline)
    for (trackSelection in selectorResult.selections) {
      trackSelection?.onPlaybackSpeed(playbackSpeed)
    }
    return selectorResult
  }

  /**
   * Applies a [TrackSelectorResult] to the period.
   *
   * @param trackSelectorResult The [TrackSelectorResult] to apply.
   * @param positionUs The position relative to the start of the period at which to apply the new
   *     track selections, in microseconds.
   * @param forceRecreateStreams Whether all streams are forced to be recreated.
   * @return The actual position relative to the start of the period at which the new track
   *     selections are applied.
   */
  fun applyTrackSelection(
      trackSelectorResult: TrackSelectorResult,
      positionUs: Long,
      forceRecreateStreams: Boolean
  ): Long {
    return applyTrackSelection(
        trackSelectorResult,
        positionUs,
        forceRecreateStreams,
        BooleanArray(rendererCapabilities.size))
  }

  /**
   * Applies a [TrackSelectorResult] to the period.
   *
   * @param newTrackSelectorResult The [TrackSelectorResult] to apply.
   * @param positionUs The position relative to the start of the period at which to apply the new
   *     track selections, in microseconds.
   * @param forceRecreateStreams Whether all streams are forced to be recreated.
   * @param streamResetFlags Will be populated to indicate which streams have been reset or were
   *     newly created.
   * @return The actual position relative to the start of the period at which the new track
   *     selections are applied.
   */
  fun applyTrackSelection(
      newTrackSelectorResult: TrackSelectorResult,
      positionUs: Long,
      forceRecreateStreams: Boolean,
      streamResetFlags: BooleanArray
  ): Long {
    for (i in 0 until newTrackSelectorResult.length) {
      mayRetainStreamFlags[i] =
          !forceRecreateStreams && newTrackSelectorResult.isEquivalent(trackSelectorResult, i)
    }

    // Undo the effect of previous call to associate no-sample renderers with empty tracks
    // so the mediaPeriod receives back whatever it sent us before.
    disassociateNoSampleRenderersWithEmptySampleStream(sampleStreams)
    disableTrackSelectionsInResult()
    trackSelectorResult = newTrackSelectorResult
    enableTrackSelectionsInResult()
    // Disable streams on the period and get new streams for updated/newly-enabled tracks.
    val actualPositionUs =
        mediaPeriod.selectTracks(
            newTrackSelectorResult.selections,
            mayRetainStreamFlags,
            sampleStreams,
            streamResetFlags,
            positionUs)
    associateNoSampleRenderersWithEmptySampleStream(sampleStreams)

    // Update whether we have enabled tracks and check that the expected streams are non-null.
    hasEnabledTracks = false
    for (i in sampleStreams.indices) {
      if (sampleStreams[i] != null) {
        Assertions.checkState(newTrackSelectorResult.isRendererEnabled(i))
        // hasEnabledTracks should be true only when non-empty streams exists.
        if (rendererCapabilities[i].getTrackType() != C.TRACK_TYPE_NONE) {
          hasEnabledTracks = true
        }
      } else {
        Assertions.checkState(newTrackSelectorResult.selections[i] == null)
      }
    }
    return actualPositionUs
  }

  /** Releases the media period. No other method should be called after the release. */
  fun release() {
    disableTrackSelectionsInResult()
    releaseMediaPeriod(mediaSourceList, mediaPeriod)
  }

  /**
   * Sets the next media period holder in the queue.
   *
   * @param nextMediaPeriodHolder The next holder, or null if this will be the new loading media
   *     period holder at the end of the queue.
   */
  fun setNext(nextMediaPeriodHolder: MediaPeriodHolder?) {
    if (nextMediaPeriodHolder == next) {
      return
    }
    disableTrackSelectionsInResult()
    next = nextMediaPeriodHolder
    enableTrackSelectionsInResult()
  }

  /** Updates the clipping to [MediaPeriodInfo.endPositionUs] if required. */
  fun updateClipping() {
    if (mediaPeriod is ClippingMediaPeriod) {
      val endPositionUs =
          if (info.endPositionUs == C.TIME_UNSET) C.TIME_END_OF_SOURCE else info.endPositionUs
      mediaPeriod.updateClipping(/* startUs= */ 0, endPositionUs)
    }
  }

  private fun enableTrackSelectionsInResult() {
    if (!isLoadingMediaPeriod) {
      return
    }
    for (i in 0 until trackSelectorResult.length) {
      val rendererEnabled = trackSelectorResult.isRendererEnabled(i)
      val trackSelection = trackSelectorResult.selections[i]
      if (rendererEnabled && trackSelection != null) {
        trackSelection.enable()
      }
    }
  }

  private fun disableTrackSelectionsInResult() {
    if (!isLoadingMediaPeriod) {
      return
    }
    for (i in 0 until trackSelectorResult.length) {
      val rendererEnabled = trackSelectorResult.isRendererEnabled(i)
      val trackSelection = trackSelectorResult.selections[i]
      if (rendererEnabled && trackSelection != null) {
        trackSelection.disable()
      }
    }
  }

  /**
   * For each renderer of type [C.TRACK_TYPE_NONE], we will remove the [EmptySampleStream] that was associated with it.
   */
  private fun disassociateNoSampleRenderersWithEmptySampleStream(
      sampleStreams: Array<SampleStream?>
  ) {
    for (i in rendererCapabilities.indices) {
      if (rendererCapabilities[i].getTrackType() == C.TRACK_TYPE_NONE) {
        sampleStreams[i] = null
      }
    }
  }

  /**
   * For each renderer of type [C.TRACK_TYPE_NONE] that was enabled, we will associate it with
   * an [EmptySampleStream].
   */
  private fun associateNoSampleRenderersWithEmptySampleStream(
      sampleStreams: Array<SampleStream?>
  ) {
    for (i in rendererCapabilities.indices) {
      if (rendererCapabilities[i].getTrackType() == C.TRACK_TYPE_NONE &&
          trackSelectorResult.isRendererEnabled(i)) {
        sampleStreams[i] = EmptySampleStream()
      }
    }
  }

  private val isLoadingMediaPeriod: Boolean
    get() = next == null

  companion object {
    private const val TAG = "MediaPeriodHolder"

    /** Returns a media period corresponding to the given `id`. */
    private fun createMediaPeriod(
        id: MediaPeriodId,
        mediaSourceList: MediaSourceList,
        allocator: Allocator,
        startPositionUs: Long,
        endPositionUs: Long
    ): MediaPeriod {
      var mediaPeriod = mediaSourceList.createPeriod(id, allocator, startPositionUs)
      if (endPositionUs != C.TIME_UNSET) {
        mediaPeriod =
            ClippingMediaPeriod(
                mediaPeriod, /* enableInitialDiscontinuity= */ true, /* startUs= */ 0, endPositionUs)
      }
      return mediaPeriod
    }

    /** Releases the given `mediaPeriod`, logging and suppressing any errors. */
    private fun releaseMediaPeriod(
        mediaSourceList: MediaSourceList,
        mediaPeriod: MediaPeriod
    ) {
      try {
        if (mediaPeriod is ClippingMediaPeriod) {
          mediaSourceList.releasePeriod(mediaPeriod.mediaPeriod)
        } else {
          mediaSourceList.releasePeriod(mediaPeriod)
        }
      } catch (e: RuntimeException) {
        // There's nothing we can do.
        Log.e(TAG, "Period release failed.", e)
      }
    }
  }
}
