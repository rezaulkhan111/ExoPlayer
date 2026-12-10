/*
 * Copyright (C) 2020 The Android Open Source Project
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

import androidx.annotation.VisibleForTesting
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import java.util.Arrays
import kotlin.math.abs

/**
 * Attempts to detect and refine a fixed frame rate estimate based on frame presentation timestamps.
 */
internal class FixedFrameRateEstimator {

  private var currentMatcher: Matcher = Matcher()
  private var candidateMatcher: Matcher = Matcher()
  private var candidateMatcherActive: Boolean = false
  private var switchToCandidateMatcherWhenSynced: Boolean = false
  private var lastFramePresentationTimeNs: Long = C.TIME_UNSET
  private var framesWithoutSyncCount: Int = 0

  /** Resets the estimator. */
  fun reset() {
    currentMatcher.reset()
    candidateMatcher.reset()
    candidateMatcherActive = false
    lastFramePresentationTimeNs = C.TIME_UNSET
    framesWithoutSyncCount = 0
  }

  /**
   * Called with each frame presentation timestamp.
   *
   * @param framePresentationTimeNs The frame presentation timestamp, in nanoseconds.
   */
  fun onNextFrame(framePresentationTimeNs: Long) {
    currentMatcher.onNextFrame(framePresentationTimeNs)
    if (currentMatcher.isSynced() && !switchToCandidateMatcherWhenSynced) {
      candidateMatcherActive = false
    } else if (lastFramePresentationTimeNs != C.TIME_UNSET) {
      if (!candidateMatcherActive || candidateMatcher.isLastFrameOutlier()) {
        // Reset the candidate with the last and current frame presentation timestamps, so that it
        // will try and match against the duration of the previous frame.
        candidateMatcher.reset()
        candidateMatcher.onNextFrame(lastFramePresentationTimeNs)
      }
      candidateMatcherActive = true
      candidateMatcher.onNextFrame(framePresentationTimeNs)
    }
    if (candidateMatcherActive && candidateMatcher.isSynced()) {
      // The candidate matcher should be promoted to be the current matcher. The current matcher
      // can be re-used as the next candidate matcher.
      val previousMatcher = currentMatcher
      currentMatcher = candidateMatcher
      candidateMatcher = previousMatcher
      candidateMatcherActive = false
      switchToCandidateMatcherWhenSynced = false
    }
    lastFramePresentationTimeNs = framePresentationTimeNs
    framesWithoutSyncCount = if (currentMatcher.isSynced()) 0 else framesWithoutSyncCount + 1
  }

  /** Returns whether the estimator has detected a fixed frame rate. */
  fun isSynced(): Boolean {
    return currentMatcher.isSynced()
  }

  /** Returns the number of frames since the estimator last detected a fixed frame rate. */
  fun getFramesWithoutSyncCount(): Int {
    return framesWithoutSyncCount
  }

  /**
   * Returns the sum of all frame durations used to calculate the current fixed frame rate estimate,
   * or [C.TIME_UNSET] if [isSynced] is `false`.
   */
  fun getMatchingFrameDurationSumNs(): Long {
    return if (isSynced()) currentMatcher.getMatchingFrameDurationSumNs() else C.TIME_UNSET
  }

  /**
   * The currently detected fixed frame duration estimate in nanoseconds, or [C.TIME_UNSET] if
   * [isSynced] is `false`. Whilst synced, the estimate is refined each time [onNextFrame] is
   * called with a new frame presentation timestamp.
   */
  fun getFrameDurationNs(): Long {
    return if (isSynced()) currentMatcher.getFrameDurationNs() else C.TIME_UNSET
  }

  /**
   * The currently detected fixed frame rate estimate, or [Format.NO_VALUE] if [isSynced] is
   * `false`. Whilst synced, the estimate is refined each time [onNextFrame] is called with a
   * new frame presentation timestamp.
   */
  fun getFrameRate(): Float {
    return if (isSynced()) {
      (C.NANOS_PER_SECOND.toDouble() / currentMatcher.getFrameDurationNs()).toFloat()
    } else {
      Format.NO_VALUE.toFloat()
    }
  }

  /** Tries to match frame durations against the duration of the first frame it receives. */
  private class Matcher {

    private var firstFramePresentationTimeNs: Long = 0
    private var firstFrameDurationNs: Long = 0
    private var lastFramePresentationTimeNs: Long = 0
    private var frameCount: Long = 0

    /** The total number of frames that have matched the frame duration being tracked. */
    private var matchingFrameCount: Long = 0

    /** The sum of the frame durations of all matching frames. */
    private var matchingFrameDurationSumNs: Long = 0

    /** Cyclic buffer of flags indicating whether the most recent frame durations were outliers. */
    private val recentFrameOutlierFlags: BooleanArray =
      BooleanArray(CONSECUTIVE_MATCHING_FRAME_DURATIONS_FOR_SYNC)

    /**
     * The number of recent frame durations that were outliers. Equal to the number of `true`
     * values in [recentFrameOutlierFlags].
     */
    private var recentFrameOutlierCount: Int = 0

    fun reset() {
      frameCount = 0
      matchingFrameCount = 0
      matchingFrameDurationSumNs = 0
      recentFrameOutlierCount = 0
      Arrays.fill(recentFrameOutlierFlags, false)
    }

    fun isSynced(): Boolean {
      return frameCount > CONSECUTIVE_MATCHING_FRAME_DURATIONS_FOR_SYNC &&
        recentFrameOutlierCount == 0
    }

    fun isLastFrameOutlier(): Boolean {
      if (frameCount == 0L) {
        return false
      }
      return recentFrameOutlierFlags[getRecentFrameOutlierIndex(frameCount - 1)]
    }

    fun getMatchingFrameDurationSumNs(): Long {
      return matchingFrameDurationSumNs
    }

    fun getFrameDurationNs(): Long {
      return if (matchingFrameCount == 0L) 0 else matchingFrameDurationSumNs / matchingFrameCount
    }

    fun onNextFrame(framePresentationTimeNs: Long) {
      if (frameCount == 0L) {
        firstFramePresentationTimeNs = framePresentationTimeNs
      } else if (frameCount == 1L) {
        // This is the frame duration that the tracker will match against.
        firstFrameDurationNs = framePresentationTimeNs - firstFramePresentationTimeNs
        matchingFrameDurationSumNs = firstFrameDurationNs
        matchingFrameCount = 1
      } else {
        val lastFrameDurationNs = framePresentationTimeNs - lastFramePresentationTimeNs
        val recentFrameOutlierIndex = getRecentFrameOutlierIndex(frameCount)
        if (abs(lastFrameDurationNs - firstFrameDurationNs) <= MAX_MATCHING_FRAME_DIFFERENCE_NS) {
          matchingFrameCount++
          matchingFrameDurationSumNs += lastFrameDurationNs
          if (recentFrameOutlierFlags[recentFrameOutlierIndex]) {
            recentFrameOutlierFlags[recentFrameOutlierIndex] = false
            recentFrameOutlierCount--
          }
        } else {
          if (!recentFrameOutlierFlags[recentFrameOutlierIndex]) {
            recentFrameOutlierFlags[recentFrameOutlierIndex] = true
            recentFrameOutlierCount++
          }
        }
      }

      frameCount++
      lastFramePresentationTimeNs = framePresentationTimeNs
    }

    private companion object {
      private fun getRecentFrameOutlierIndex(frameCount: Long): Int {
        return (frameCount % CONSECUTIVE_MATCHING_FRAME_DURATIONS_FOR_SYNC).toInt()
      }
    }
  }

  companion object {
    /** The number of consecutive matching frame durations required to detect a fixed frame rate. */
    const val CONSECUTIVE_MATCHING_FRAME_DURATIONS_FOR_SYNC: Int = 15

    /**
     * The maximum amount frame durations can differ for them to be considered matching, in
     * nanoseconds.
     *
     * <p>This constant is set to 1ms to account for container formats that only represent frame
     * presentation timestamps to the nearest millisecond. In such cases, frame durations need to
     * switch between values that are 1ms apart to achieve common fixed frame rates (e.g., 30fps
     * content will need frames that are 33ms and 34ms).
     */
    @VisibleForTesting
    const val MAX_MATCHING_FRAME_DIFFERENCE_NS: Long = 1_000_000
  }
}
