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

import androidx.annotation.CheckResult
import com.google.android.exoplayer2.Player.PlaybackSuppressionReason
import com.google.android.exoplayer2.metadata.Metadata
import com.google.android.exoplayer2.source.MediaSource.MediaPeriodId
import com.google.android.exoplayer2.source.TrackGroupArray
import com.google.android.exoplayer2.trackselection.TrackSelectorResult
import com.google.common.collect.ImmutableList

/** Information about an ongoing playback. */
internal class PlaybackInfo(
    /** The current [Timeline]. */
    @JvmField val timeline: Timeline,
    /** The [MediaPeriodId] of the currently playing media period in the [timeline]. */
    @JvmField val periodId: MediaPeriodId,
    /**
     * The requested next start position for the current period in the [timeline], in
     * microseconds, or [C.TIME_UNSET] if the period was requested to start at its default
     * position.
     *
     * <p>Note that if [periodId] refers to an ad, this is the requested start position for the
     * suspended content.
     */
    @JvmField val requestedContentPositionUs: Long,
    /** The start position after a reported position discontinuity, in microseconds. */
    @JvmField val discontinuityStartPositionUs: Long,
    /** The current playback state. One of the [Player].STATE_ constants. */
    @JvmField @Player.State val playbackState: Int,
    /** The current playback error, or null if this is not an error state. */
    @JvmField val playbackError: ExoPlaybackException?,
    /** Whether the player is currently loading. */
    @JvmField val isLoading: Boolean,
    /** The currently available track groups. */
    @JvmField val trackGroups: TrackGroupArray,
    /** The result of the current track selection. */
    @JvmField val trackSelectorResult: TrackSelectorResult,
    /** The current static metadata of the track selections. */
    @JvmField val staticMetadata: List<Metadata>,
    /** The [MediaPeriodId] of the currently loading media period in the [timeline]. */
    @JvmField val loadingMediaPeriodId: MediaPeriodId,
    /** Whether playback should proceed when [playbackState] == [Player.STATE_READY]. */
    @JvmField val playWhenReady: Boolean,
    /** Reason why playback is suppressed even though [playWhenReady] is `true`. */
    @JvmField @PlaybackSuppressionReason val playbackSuppressionReason: Int,
    /** The playback parameters. */
    @JvmField val playbackParameters: PlaybackParameters,
    /**
     * Position up to which media is buffered in [loadingMediaPeriodId] relative to the start
     * of the associated period in the [timeline], in microseconds.
     */
    @Volatile @JvmField var bufferedPositionUs: Long,
    /**
     * Total duration of buffered media from [positionUs] to [bufferedPositionUs]
     * including all ads.
     */
    @Volatile @JvmField var totalBufferedDurationUs: Long,
    /**
     * Current playback position in [periodId] relative to the start of the associated period
     * in the [timeline], in microseconds.
     */
    @Volatile @JvmField var positionUs: Long,
    /** Whether the main player loop is sleeping, while using offload scheduling. */
    @JvmField val sleepingForOffload: Boolean
) {

  companion object {
    /**
     * Placeholder media period id used while the timeline is empty and no period id is specified.
     * This id is used when playback infos are created with [createDummy].
     */
    private val PLACEHOLDER_MEDIA_PERIOD_ID = MediaPeriodId(Any())

    /**
     * Creates an empty placeholder playback info which can be used for masking as long as no real
     * playback info is available.
     *
     * @param emptyTrackSelectorResult An empty track selector result with null entries for each
     *     renderer.
     * @return A placeholder playback info.
     */
    @JvmStatic
    fun createDummy(emptyTrackSelectorResult: TrackSelectorResult): PlaybackInfo {
      return PlaybackInfo(
          Timeline.EMPTY,
          PLACEHOLDER_MEDIA_PERIOD_ID,
          /* requestedContentPositionUs= */ C.TIME_UNSET,
          /* discontinuityStartPositionUs= */ 0,
          Player.STATE_IDLE,
          /* playbackError= */ null,
          /* isLoading= */ false,
          TrackGroupArray.EMPTY,
          emptyTrackSelectorResult,
          /* staticMetadata= */ ImmutableList.of(),
          PLACEHOLDER_MEDIA_PERIOD_ID,
          /* playWhenReady= */ false,
          Player.PLAYBACK_SUPPRESSION_REASON_NONE,
          PlaybackParameters.DEFAULT,
          /* bufferedPositionUs= */ 0,
          /* totalBufferedDurationUs= */ 0,
          /* positionUs= */ 0,
          /* sleepingForOffload= */ false)
    }

    /** Returns a placeholder period id for an empty timeline. */
    @JvmStatic
    fun getDummyPeriodForEmptyTimeline(): MediaPeriodId {
      return PLACEHOLDER_MEDIA_PERIOD_ID
    }
  }

  /**
   * Copies playback info with new playing position.
   *
   * @param periodId New playing media period. See [periodId].
   * @param positionUs New position. See [positionUs].
   * @param requestedContentPositionUs New requested content position. See [
   *     requestedContentPositionUs].
   * @param totalBufferedDurationUs New buffered duration. See [totalBufferedDurationUs].
   * @param trackGroups The track groups for the new position. See [trackGroups].
   * @param trackSelectorResult The track selector result for the new position. See [
   *     trackSelectorResult].
   * @param staticMetadata The static metadata for the track selections. See [
   *     staticMetadata].
   * @return Copied playback info with new playing position.
   */
  @CheckResult
  fun copyWithNewPosition(
      periodId: MediaPeriodId,
      positionUs: Long,
      requestedContentPositionUs: Long,
      discontinuityStartPositionUs: Long,
      totalBufferedDurationUs: Long,
      trackGroups: TrackGroupArray,
      trackSelectorResult: TrackSelectorResult,
      staticMetadata: List<Metadata>
  ): PlaybackInfo {
    return PlaybackInfo(
        timeline,
        periodId,
        requestedContentPositionUs,
        discontinuityStartPositionUs,
        playbackState,
        playbackError,
        isLoading,
        trackGroups,
        trackSelectorResult,
        staticMetadata,
        loadingMediaPeriodId,
        playWhenReady,
        playbackSuppressionReason,
        playbackParameters,
        bufferedPositionUs,
        totalBufferedDurationUs,
        positionUs,
        sleepingForOffload)
  }

  /**
   * Copies playback info with the new timeline.
   *
   * @param timeline New timeline. See [timeline].
   * @return Copied playback info with the new timeline.
   */
  @CheckResult
  fun copyWithTimeline(timeline: Timeline): PlaybackInfo {
    return PlaybackInfo(
        timeline,
        periodId,
        requestedContentPositionUs,
        discontinuityStartPositionUs,
        playbackState,
        playbackError,
        isLoading,
        trackGroups,
        trackSelectorResult,
        staticMetadata,
        loadingMediaPeriodId,
        playWhenReady,
        playbackSuppressionReason,
        playbackParameters,
        bufferedPositionUs,
        totalBufferedDurationUs,
        positionUs,
        sleepingForOffload)
  }

  /**
   * Copies playback info with new playback state.
   *
   * @param playbackState New playback state. See [playbackState].
   * @return Copied playback info with new playback state.
   */
  @CheckResult
  fun copyWithPlaybackState(playbackState: Int): PlaybackInfo {
    return PlaybackInfo(
        timeline,
        periodId,
        requestedContentPositionUs,
        discontinuityStartPositionUs,
        playbackState,
        playbackError,
        isLoading,
        trackGroups,
        trackSelectorResult,
        staticMetadata,
        loadingMediaPeriodId,
        playWhenReady,
        playbackSuppressionReason,
        playbackParameters,
        bufferedPositionUs,
        totalBufferedDurationUs,
        positionUs,
        sleepingForOffload)
  }

  /**
   * Copies playback info with a playback error.
   *
   * @param playbackError The error. See [playbackError].
   * @return Copied playback info with the playback error.
   */
  @CheckResult
  fun copyWithPlaybackError(playbackError: ExoPlaybackException?): PlaybackInfo {
    return PlaybackInfo(
        timeline,
        periodId,
        requestedContentPositionUs,
        discontinuityStartPositionUs,
        playbackState,
        playbackError,
        isLoading,
        trackGroups,
        trackSelectorResult,
        staticMetadata,
        loadingMediaPeriodId,
        playWhenReady,
        playbackSuppressionReason,
        playbackParameters,
        bufferedPositionUs,
        totalBufferedDurationUs,
        positionUs,
        sleepingForOffload)
  }

  /**
   * Copies playback info with new loading state.
   *
   * @param isLoading New loading state. See [isLoading].
   * @return Copied playback info with new loading state.
   */
  @CheckResult
  fun copyWithIsLoading(isLoading: Boolean): PlaybackInfo {
    return PlaybackInfo(
        timeline,
        periodId,
        requestedContentPositionUs,
        discontinuityStartPositionUs,
        playbackState,
        playbackError,
        isLoading,
        trackGroups,
        trackSelectorResult,
        staticMetadata,
        loadingMediaPeriodId,
        playWhenReady,
        playbackSuppressionReason,
        playbackParameters,
        bufferedPositionUs,
        totalBufferedDurationUs,
        positionUs,
        sleepingForOffload)
  }

  /**
   * Copies playback info with new loading media period.
   *
   * @param loadingMediaPeriodId New loading media period id. See [loadingMediaPeriodId].
   * @return Copied playback info with new loading media period.
   */
  @CheckResult
  fun copyWithLoadingMediaPeriodId(loadingMediaPeriodId: MediaPeriodId): PlaybackInfo {
    return PlaybackInfo(
        timeline,
        periodId,
        requestedContentPositionUs,
        discontinuityStartPositionUs,
        playbackState,
        playbackError,
        isLoading,
        trackGroups,
        trackSelectorResult,
        staticMetadata,
        loadingMediaPeriodId,
        playWhenReady,
        playbackSuppressionReason,
        playbackParameters,
        bufferedPositionUs,
        totalBufferedDurationUs,
        positionUs,
        sleepingForOffload)
  }

  /**
   * Copies playback info with new information about whether playback should proceed when ready.
   *
   * @param playWhenReady Whether playback should proceed when [playbackState] == [Player.STATE_READY].
   * @param playbackSuppressionReason Reason why playback is suppressed even though [playWhenReady] is `true`.
   * @return Copied playback info with new information.
   */
  @CheckResult
  fun copyWithPlayWhenReady(
      playWhenReady: Boolean,
      @PlaybackSuppressionReason playbackSuppressionReason: Int
  ): PlaybackInfo {
    return PlaybackInfo(
        timeline,
        periodId,
        requestedContentPositionUs,
        discontinuityStartPositionUs,
        playbackState,
        playbackError,
        isLoading,
        trackGroups,
        trackSelectorResult,
        staticMetadata,
        loadingMediaPeriodId,
        playWhenReady,
        playbackSuppressionReason,
        playbackParameters,
        bufferedPositionUs,
        totalBufferedDurationUs,
        positionUs,
        sleepingForOffload)
  }

  /**
   * Copies playback info with new playback parameters.
   *
   * @param playbackParameters New playback parameters. See [playbackParameters].
   * @return Copied playback info with new playback parameters.
   */
  @CheckResult
  fun copyWithPlaybackParameters(playbackParameters: PlaybackParameters): PlaybackInfo {
    return PlaybackInfo(
        timeline,
        periodId,
        requestedContentPositionUs,
        discontinuityStartPositionUs,
        playbackState,
        playbackError,
        isLoading,
        trackGroups,
        trackSelectorResult,
        staticMetadata,
        loadingMediaPeriodId,
        playWhenReady,
        playbackSuppressionReason,
        playbackParameters,
        bufferedPositionUs,
        totalBufferedDurationUs,
        positionUs,
        sleepingForOffload)
  }

  /**
   * Copies playback info with new sleepingForOffload.
   *
   * @param sleepingForOffload New main player loop sleeping state. See [sleepingForOffload].
   * @return Copied playback info with new main player loop sleeping state.
   */
  @CheckResult
  fun copyWithSleepingForOffload(sleepingForOffload: Boolean): PlaybackInfo {
    return PlaybackInfo(
        timeline,
        periodId,
        requestedContentPositionUs,
        discontinuityStartPositionUs,
        playbackState,
        playbackError,
        isLoading,
        trackGroups,
        trackSelectorResult,
        staticMetadata,
        loadingMediaPeriodId,
        playWhenReady,
        playbackSuppressionReason,
        playbackParameters,
        bufferedPositionUs,
        totalBufferedDurationUs,
        positionUs,
        sleepingForOffload)
  }
}
