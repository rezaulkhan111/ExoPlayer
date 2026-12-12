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

import com.google.android.exoplayer2.source.MediaPeriod
import com.google.android.exoplayer2.source.MediaSource.MediaPeriodId
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Util

/** Stores the information required to load and play a [MediaPeriod]. */
internal class MediaPeriodInfo(
    /** The media period's identifier. */
    @JvmField val id: MediaPeriodId,
    /** The start position of the media to play within the media period, in microseconds. */
    @JvmField val startPositionUs: Long,
    /**
     * The requested next start position for the current timeline period, in microseconds, or [C.TIME_UNSET]
     * if the period was requested to start at its default position.
     *
     * <p>Note that if [id] refers to an ad, this is the requested start position for the
     * suspended content.
     */
    @JvmField val requestedContentPositionUs: Long,
    /**
     * The end position to which the media period's content is clipped in order to play a following ad
     * group or to terminate a server side ad inserted stream before a played postroll, in
     * microseconds, or [C.TIME_UNSET] if the content is not clipped or if this media period is
     * an ad. The value [C.TIME_END_OF_SOURCE] indicates that a postroll ad follows at the end
     * of this content media period.
     */
    @JvmField val endPositionUs: Long,
    /**
     * The duration of the media period, like [endPositionUs] but with [C.TIME_END_OF_SOURCE]
     * and [C.TIME_UNSET] resolved to the timeline period duration if known.
     */
    @JvmField val durationUs: Long,
    /**
     * Whether this media period is followed by a transition to another media period of the same
     * server-side inserted ad stream. If true, [isLastInTimelinePeriod], [isLastInTimelineWindow]
     * and [isFinal] will all be false.
     */
    @JvmField val isFollowedByTransitionToSameStream: Boolean,
    /**
     * Whether this is the last media period in its timeline period (e.g., a postroll ad, or a media
     * period corresponding to a timeline period without ads).
     */
    @JvmField val isLastInTimelinePeriod: Boolean,
    /** Whether this is the last media period in its timeline window. */
    @JvmField val isLastInTimelineWindow: Boolean,
    /**
     * Whether this is the last media period in the entire timeline. If true, [isLastInTimelinePeriod]
     * will also be true.
     */
    @JvmField val isFinal: Boolean
) {

  init {
    Assertions.checkArgument(!isFinal || isLastInTimelinePeriod)
    Assertions.checkArgument(!isLastInTimelineWindow || isLastInTimelinePeriod)
    Assertions.checkArgument(
        !isFollowedByTransitionToSameStream ||
            (!isLastInTimelinePeriod && !isLastInTimelineWindow && !isFinal))
  }

  /**
   * Returns a copy of this instance with the start position set to the specified value. May return
   * the same instance if nothing changed.
   */
  fun copyWithStartPositionUs(startPositionUs: Long): MediaPeriodInfo {
    return if (startPositionUs == this.startPositionUs) {
      this
    } else {
      MediaPeriodInfo(
          id,
          startPositionUs,
          requestedContentPositionUs,
          endPositionUs,
          durationUs,
          isFollowedByTransitionToSameStream,
          isLastInTimelinePeriod,
          isLastInTimelineWindow,
          isFinal)
    }
  }

  /**
   * Returns a copy of this instance with the requested content position set to the specified value.
   * May return the same instance if nothing changed.
   */
  fun copyWithRequestedContentPositionUs(requestedContentPositionUs: Long): MediaPeriodInfo {
    return if (requestedContentPositionUs == this.requestedContentPositionUs) {
      this
    } else {
      MediaPeriodInfo(
          id,
          startPositionUs,
          requestedContentPositionUs,
          endPositionUs,
          durationUs,
          isFollowedByTransitionToSameStream,
          isLastInTimelinePeriod,
          isLastInTimelineWindow,
          isFinal)
    }
  }

  override fun equals(other: Any?): Boolean {
    if (this === other) {
      return true
    }
    if (other == null || javaClass != other.javaClass) {
      return false
    }
    val that = other as MediaPeriodInfo
    return startPositionUs == that.startPositionUs &&
        requestedContentPositionUs == that.requestedContentPositionUs &&
        endPositionUs == that.endPositionUs &&
        durationUs == that.durationUs &&
        isFollowedByTransitionToSameStream == that.isFollowedByTransitionToSameStream &&
        isLastInTimelinePeriod == that.isLastInTimelinePeriod &&
        isLastInTimelineWindow == that.isLastInTimelineWindow &&
        isFinal == that.isFinal &&
        Util.areEqual(id, that.id)
  }

  override fun hashCode(): Int {
    var result = 17
    result = 31 * result + id.hashCode()
    result = 31 * result + startPositionUs.toInt()
    result = 31 * result + requestedContentPositionUs.toInt()
    result = 31 * result + endPositionUs.toInt()
    result = 31 * result + durationUs.toInt()
    result = 31 * result + if (isFollowedByTransitionToSameStream) 1 else 0
    result = 31 * result + if (isLastInTimelinePeriod) 1 else 0
    result = 31 * result + if (isLastInTimelineWindow) 1 else 0
    result = 31 * result + if (isFinal) 1 else 0
    return result
  }
}
