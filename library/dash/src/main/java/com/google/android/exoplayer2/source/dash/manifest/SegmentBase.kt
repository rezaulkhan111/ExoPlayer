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
package com.google.android.exoplayer2.source.dash.manifest

import androidx.annotation.VisibleForTesting
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.source.dash.DashSegmentIndex
import com.google.android.exoplayer2.source.dash.DashSegmentIndex.Companion.INDEX_UNBOUNDED
import com.google.android.exoplayer2.util.Util
import com.google.common.math.BigIntegerMath
import java.math.BigInteger
import java.math.RoundingMode
import kotlin.math.max
import kotlin.math.min

/** An approximate representation of a SegmentBase manifest element. */
abstract class SegmentBase(
    @JvmField internal val initialization: RangedUri?,
    @JvmField internal val timescale: Long,
    @JvmField internal val presentationTimeOffset: Long
) {

  /**
   * Returns the [RangedUri] defining the location of initialization data for a given
   * representation, or null if no initialization data exists.
   *
   * @param representation The [Representation] for which initialization data is required.
   * @return A [RangedUri] defining the location of the initialization data, or null.
   */
  open fun getInitialization(representation: Representation): RangedUri? {
    return initialization
  }

  /** Returns the presentation time offset, in microseconds. */
  fun getPresentationTimeOffsetUs(): Long {
    return Util.scaleLargeTimestamp(presentationTimeOffset, C.MICROS_PER_SECOND, timescale)
  }

  /** A [SegmentBase] that defines a single segment. */
  open class SingleSegmentBase @JvmOverloads constructor(
      initialization: RangedUri? = null,
      timescale: Long = 1,
      presentationTimeOffset: Long = 0,
      @JvmField internal val indexStart: Long = 0,
      @JvmField internal val indexLength: Long = 0
  ) : SegmentBase(initialization, timescale, presentationTimeOffset) {

    open fun getIndex(): RangedUri? {
      return if (indexLength <= 0) {
        null
      } else {
        RangedUri(/* referenceUri= */ null, indexStart, indexLength)
      }
    }
  }

  /** A [SegmentBase] that consists of multiple segments. */
  abstract class MultiSegmentBase(
      initialization: RangedUri?,
      timescale: Long,
      presentationTimeOffset: Long,
      @JvmField internal val startNumber: Long,
      @JvmField internal val duration: Long,
      @JvmField internal val segmentTimeline: List<SegmentTimelineElement>?,
      @JvmField @VisibleForTesting val availabilityTimeOffsetUs: Long,
      private val timeShiftBufferDepthUs: Long,
      private val periodStartUnixTimeUs: Long
  ) : SegmentBase(initialization, timescale, presentationTimeOffset) {

    /** See [DashSegmentIndex.getSegmentNum]. */
    open fun getSegmentNum(timeUs: Long, periodDurationUs: Long): Long {
      val firstSegmentNum = getFirstSegmentNum()
      val segmentCount = getSegmentCount(periodDurationUs)
      if (segmentCount == 0L) {
        return firstSegmentNum
      }
      if (segmentTimeline == null) {
        val durationUs = duration * C.MICROS_PER_SECOND / timescale
        val segmentNum = startNumber + timeUs / durationUs
        return if (segmentNum < firstSegmentNum) {
          firstSegmentNum
        } else if (segmentCount == INDEX_UNBOUNDED.toLong()) {
          segmentNum
        } else {
          min(segmentNum, firstSegmentNum + segmentCount - 1)
        }
      } else {
        var lowIndex = firstSegmentNum
        var highIndex = firstSegmentNum + segmentCount - 1
        while (lowIndex <= highIndex) {
          val midIndex = lowIndex + (highIndex - lowIndex) / 2
          val midTimeUs = getSegmentTimeUs(midIndex)
          if (midTimeUs < timeUs) {
            lowIndex = midIndex + 1
          } else if (midTimeUs > timeUs) {
            highIndex = midIndex - 1
          } else {
            return midIndex
          }
        }
        return if (lowIndex == firstSegmentNum) lowIndex else highIndex
      }
    }

    /** See [DashSegmentIndex.getDurationUs]. */
    fun getSegmentDurationUs(sequenceNumber: Long, periodDurationUs: Long): Long {
      return if (segmentTimeline != null) {
        val segmentDuration = segmentTimeline[(sequenceNumber - startNumber).toInt()].duration
        segmentDuration * C.MICROS_PER_SECOND / timescale
      } else {
        val segmentCount = getSegmentCount(periodDurationUs)
        if (segmentCount != INDEX_UNBOUNDED.toLong() && sequenceNumber == (getFirstSegmentNum() + segmentCount - 1)) {
          periodDurationUs - getSegmentTimeUs(sequenceNumber)
        } else {
          duration * C.MICROS_PER_SECOND / timescale
        }
      }
    }

    /** See [DashSegmentIndex.getTimeUs]. */
    fun getSegmentTimeUs(sequenceNumber: Long): Long {
      val unscaledSegmentTime: Long =
          if (segmentTimeline != null) {
            segmentTimeline[(sequenceNumber - startNumber).toInt()].startTime - presentationTimeOffset
          } else {
            (sequenceNumber - startNumber) * duration
          }
      return Util.scaleLargeTimestamp(unscaledSegmentTime, C.MICROS_PER_SECOND, timescale)
    }

    /**
     * Returns a [RangedUri] defining the location of a segment for the given index in the
     * given representation.
     *
     * <p>See [DashSegmentIndex.getSegmentUrl].
     */
    abstract fun getSegmentUrl(representation: Representation, index: Long): RangedUri

    /** See [DashSegmentIndex.getFirstSegmentNum]. */
    open fun getFirstSegmentNum(): Long {
      return startNumber
    }

    /** See [DashSegmentIndex.getFirstAvailableSegmentNum]. */
    open fun getFirstAvailableSegmentNum(periodDurationUs: Long, nowUnixTimeUs: Long): Long {
      val segmentCount = getSegmentCount(periodDurationUs)
      if (segmentCount != INDEX_UNBOUNDED.toLong() || timeShiftBufferDepthUs == C.TIME_UNSET) {
        return getFirstSegmentNum()
      }
      val liveEdgeTimeInPeriodUs = nowUnixTimeUs - periodStartUnixTimeUs
      val timeShiftBufferStartInPeriodUs = liveEdgeTimeInPeriodUs - timeShiftBufferDepthUs
      val timeShiftBufferStartSegmentNum =
          getSegmentNum(timeShiftBufferStartInPeriodUs, periodDurationUs)
      return max(getFirstSegmentNum(), timeShiftBufferStartSegmentNum)
    }

    /** See [DashSegmentIndex.getAvailableSegmentCount]. */
    open fun getAvailableSegmentCount(periodDurationUs: Long, nowUnixTimeUs: Long): Long {
      val segmentCount = getSegmentCount(periodDurationUs)
      if (segmentCount != INDEX_UNBOUNDED.toLong()) {
        return segmentCount
      }
      val liveEdgeTimeInPeriodUs = nowUnixTimeUs - periodStartUnixTimeUs
      val availabilityTimeOffsetUs = liveEdgeTimeInPeriodUs + this.availabilityTimeOffsetUs
      val firstIncompleteSegmentNum = getSegmentNum(availabilityTimeOffsetUs, periodDurationUs)
      val firstAvailableSegmentNum = getFirstAvailableSegmentNum(periodDurationUs, nowUnixTimeUs)
      return (firstIncompleteSegmentNum - firstAvailableSegmentNum)
    }

    /** See [DashSegmentIndex.getNextSegmentAvailableTimeUs]. */
    open fun getNextSegmentAvailableTimeUs(periodDurationUs: Long, nowUnixTimeUs: Long): Long {
      if (segmentTimeline != null) {
        return C.TIME_UNSET
      }
      val firstIncompleteSegmentNum =
          getFirstAvailableSegmentNum(periodDurationUs, nowUnixTimeUs) +
              getAvailableSegmentCount(periodDurationUs, nowUnixTimeUs)
      return getSegmentTimeUs(firstIncompleteSegmentNum) +
          getSegmentDurationUs(firstIncompleteSegmentNum, periodDurationUs) -
          availabilityTimeOffsetUs
    }

    /** See [DashSegmentIndex.isExplicit] */
    open fun isExplicit(): Boolean {
      return segmentTimeline != null
    }

    /** See [DashSegmentIndex.getSegmentCount]. */
    abstract fun getSegmentCount(periodDurationUs: Long): Long
  }

  /** A [MultiSegmentBase] that uses a SegmentList to define its segments. */
  class SegmentList(
      initialization: RangedUri?,
      timescale: Long,
      presentationTimeOffset: Long,
      startNumber: Long,
      duration: Long,
      segmentTimeline: List<SegmentTimelineElement>?,
      availabilityTimeOffsetUs: Long,
      @JvmField internal val mediaSegments: List<RangedUri>?,
      timeShiftBufferDepthUs: Long,
      periodStartUnixTimeUs: Long
  ) : MultiSegmentBase(
      initialization,
      timescale,
      presentationTimeOffset,
      startNumber,
      duration,
      segmentTimeline,
      availabilityTimeOffsetUs,
      timeShiftBufferDepthUs,
      periodStartUnixTimeUs
  ) {

    override fun getSegmentUrl(representation: Representation, sequenceNumber: Long): RangedUri {
      return mediaSegments!![(sequenceNumber - startNumber).toInt()]
    }

    override fun getSegmentCount(periodDurationUs: Long): Long {
      return mediaSegments!!.size.toLong()
    }

    override fun isExplicit(): Boolean {
      return true
    }
  }

  /** A [MultiSegmentBase] that uses a SegmentTemplate to define its segments. */
  class SegmentTemplate(
      initialization: RangedUri?,
      timescale: Long,
      presentationTimeOffset: Long,
      startNumber: Long,
      @JvmField internal val endNumber: Long,
      duration: Long,
      segmentTimeline: List<SegmentTimelineElement>?,
      availabilityTimeOffsetUs: Long,
      @JvmField internal val initializationTemplate: UrlTemplate?,
      @JvmField internal val mediaTemplate: UrlTemplate?,
      timeShiftBufferDepthUs: Long,
      periodStartUnixTimeUs: Long
  ) : MultiSegmentBase(
      initialization,
      timescale,
      presentationTimeOffset,
      startNumber,
      duration,
      segmentTimeline,
      availabilityTimeOffsetUs,
      timeShiftBufferDepthUs,
      periodStartUnixTimeUs
  ) {

    override fun getInitialization(representation: Representation): RangedUri? {
      return if (initializationTemplate != null) {
        val urlString =
            initializationTemplate.buildUri(
                representation.format.id, 0, representation.format.bitrate, 0)
        RangedUri(urlString, 0, C.LENGTH_UNSET.toLong())
      } else {
        super.getInitialization(representation)
      }
    }

    override fun getSegmentUrl(representation: Representation, sequenceNumber: Long): RangedUri {
      val time: Long =
          if (segmentTimeline != null) {
            segmentTimeline[(sequenceNumber - startNumber).toInt()].startTime
          } else {
            (sequenceNumber - startNumber) * duration
          }
      val uriString =
          mediaTemplate!!.buildUri(
              representation.format.id, sequenceNumber, representation.format.bitrate, time)
      return RangedUri(uriString, 0, C.LENGTH_UNSET.toLong())
    }

    override fun getSegmentCount(periodDurationUs: Long): Long {
      if (segmentTimeline != null) {
        return segmentTimeline.size.toLong()
      } else if (endNumber != C.INDEX_UNSET.toLong()) {
        return endNumber - startNumber + 1
      } else if (periodDurationUs != C.TIME_UNSET) {
        val numerator =
            BigInteger.valueOf(periodDurationUs).multiply(BigInteger.valueOf(timescale))
        val denominator =
            BigInteger.valueOf(duration).multiply(BigInteger.valueOf(C.MICROS_PER_SECOND))
        return BigIntegerMath.divide(numerator, denominator, RoundingMode.CEILING).toLong()
      } else {
        return INDEX_UNBOUNDED.toLong()
      }
    }
  }

  /** Represents a timeline segment from the MPD's SegmentTimeline list. */
  class SegmentTimelineElement(
      @JvmField val startTime: Long,
      @JvmField val duration: Long
  ) {

    override fun equals(other: Any?): Boolean {
      if (this === other) {
        return true
      }
      if (other == null || javaClass != other.javaClass) {
        return false
      }
      val that = other as SegmentTimelineElement
      return startTime == that.startTime && duration == that.duration
    }

    override fun hashCode(): Int {
      return 31 * startTime.toInt() + duration.toInt()
    }
  }
}
