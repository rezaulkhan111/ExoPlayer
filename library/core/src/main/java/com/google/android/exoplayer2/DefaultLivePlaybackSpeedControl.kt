/*
 * Copyright 2020 The Android Open Source Project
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

import android.os.SystemClock
import com.google.android.exoplayer2.MediaItem.LiveConfiguration
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Util
import com.google.errorprone.annotations.CanIgnoreReturnValue
import kotlin.math.abs
import kotlin.math.max

/**
 * A [LivePlaybackSpeedControl] that adjusts the playback speed using a proportional
 * controller.
 *
 * <p>The control mechanism calculates the adjusted speed as `1.0 + proportionalControlFactor
 * x (currentLiveOffsetSec - targetLiveOffsetSec)`. Unit speed (1.0f) is used, if the `currentLiveOffsetSec` is closer to `targetLiveOffsetSec` than the value set with [ ][Builder.setMaxLiveOffsetErrorMsForUnitSpeed].
 *
 * <p>The resulting speed is clamped to a minimum and maximum speed defined by the media, the
 * fallback values set with [Builder.setFallbackMinPlaybackSpeed] and [ ][Builder.setFallbackMaxPlaybackSpeed] or the [minimum][DEFAULT_FALLBACK_MIN_PLAYBACK_SPEED] and [maximum][DEFAULT_FALLBACK_MAX_PLAYBACK_SPEED] fallback default values.
 *
 * <p>When the player rebuffers, the target live offset [is increased][Builder.setTargetLiveOffsetIncrementOnRebufferMs] to adjust to the reduced
 * network capabilities. The live playback speed control also [keeps track][Builder.setMinPossibleLiveOffsetSmoothingFactor] of the minimum possible live
 * offset to decrease the target live offset again if conditions improve. The minimum possible live
 * offset is derived from the current offset and the duration of buffered media.
 */
class DefaultLivePlaybackSpeedControl private constructor(
  private val fallbackMinPlaybackSpeed: Float,
  private val fallbackMaxPlaybackSpeed: Float,
  private val minUpdateIntervalMs: Long,
  private val proportionalControlFactor: Float,
  private val maxLiveOffsetErrorUsForUnitSpeed: Long,
  private val targetLiveOffsetRebufferDeltaUs: Long,
  private val minPossibleLiveOffsetSmoothingFactor: Float,
) : LivePlaybackSpeedControl {

  /** Builder for a [DefaultLivePlaybackSpeedControl]. */
  class Builder {

    private var fallbackMinPlaybackSpeed: Float = DEFAULT_FALLBACK_MIN_PLAYBACK_SPEED
    private var fallbackMaxPlaybackSpeed: Float = DEFAULT_FALLBACK_MAX_PLAYBACK_SPEED
    private var minUpdateIntervalMs: Long = DEFAULT_MIN_UPDATE_INTERVAL_MS
    private var proportionalControlFactorUs: Float =
      DEFAULT_PROPORTIONAL_CONTROL_FACTOR / C.MICROS_PER_SECOND
    private var maxLiveOffsetErrorUsForUnitSpeed: Long =
      Util.msToUs(DEFAULT_MAX_LIVE_OFFSET_ERROR_MS_FOR_UNIT_SPEED)
    private var targetLiveOffsetIncrementOnRebufferUs: Long =
      Util.msToUs(DEFAULT_TARGET_LIVE_OFFSET_INCREMENT_ON_REBUFFER_MS)
    private var minPossibleLiveOffsetSmoothingFactor: Float =
      DEFAULT_MIN_POSSIBLE_LIVE_OFFSET_SMOOTHING_FACTOR

    /**
     * Sets the minimum playback speed that should be used if no minimum playback speed is defined
     * by the media.
     *
     * <p>The default is [DEFAULT_FALLBACK_MIN_PLAYBACK_SPEED].
     *
     * @param fallbackMinPlaybackSpeed The fallback minimum factor by which playback can be sped up.
     * @return This builder, for convenience.
     */
    @CanIgnoreReturnValue
    fun setFallbackMinPlaybackSpeed(fallbackMinPlaybackSpeed: Float): Builder {
      Assertions.checkArgument(0 < fallbackMinPlaybackSpeed && fallbackMinPlaybackSpeed <= 1f)
      this.fallbackMinPlaybackSpeed = fallbackMinPlaybackSpeed
      return this
    }

    /**
     * Sets the maximum playback speed that should be used if no maximum playback speed is defined
     * by the media.
     *
     * <p>The default is [DEFAULT_FALLBACK_MAX_PLAYBACK_SPEED].
     *
     * @param fallbackMaxPlaybackSpeed The fallback maximum factor by which playback can be sped up.
     * @return This builder, for convenience.
     */
    @CanIgnoreReturnValue
    fun setFallbackMaxPlaybackSpeed(fallbackMaxPlaybackSpeed: Float): Builder {
      Assertions.checkArgument(fallbackMaxPlaybackSpeed >= 1f)
      this.fallbackMaxPlaybackSpeed = fallbackMaxPlaybackSpeed
      return this
    }

    /**
     * Sets the minimum interval between playback speed changes, in milliseconds.
     *
     * <p>The default is [DEFAULT_MIN_UPDATE_INTERVAL_MS].
     *
     * @param minUpdateIntervalMs The minimum interval between playback speed changes, in
     *     milliseconds.
     * @return This builder, for convenience.
     */
    @CanIgnoreReturnValue
    fun setMinUpdateIntervalMs(minUpdateIntervalMs: Long): Builder {
      Assertions.checkArgument(minUpdateIntervalMs > 0)
      this.minUpdateIntervalMs = minUpdateIntervalMs
      return this
    }

    /**
     * Sets the proportional control factor used to adjust the playback speed.
     *
     * <p>The factor by which playback will be sped up is calculated as `1.0 + proportionalControlFactor x (currentLiveOffsetSec - targetLiveOffsetSec)`.
     *
     * <p>The default is [DEFAULT_PROPORTIONAL_CONTROL_FACTOR].
     *
     * @param proportionalControlFactor The proportional control factor used to adjust the playback
     *     speed.
     * @return This builder, for convenience.
     */
    @CanIgnoreReturnValue
    fun setProportionalControlFactor(proportionalControlFactor: Float): Builder {
      Assertions.checkArgument(proportionalControlFactor > 0)
      this.proportionalControlFactorUs = proportionalControlFactor / C.MICROS_PER_SECOND
      return this
    }

    /**
     * Sets the maximum difference between the current live offset and the target live offset, in
     * milliseconds, for which unit speed (1.0f) is used.
     *
     * <p>The default is [DEFAULT_MAX_LIVE_OFFSET_ERROR_MS_FOR_UNIT_SPEED].
     *
     * @param maxLiveOffsetErrorMsForUnitSpeed The maximum live offset error for which unit speed is
     *     used, in milliseconds.
     * @return This builder, for convenience.
     */
    @CanIgnoreReturnValue
    fun setMaxLiveOffsetErrorMsForUnitSpeed(maxLiveOffsetErrorMsForUnitSpeed: Long): Builder {
      Assertions.checkArgument(maxLiveOffsetErrorMsForUnitSpeed > 0)
      this.maxLiveOffsetErrorUsForUnitSpeed = Util.msToUs(maxLiveOffsetErrorMsForUnitSpeed)
      return this
    }

    /**
     * Sets the increment applied to the target live offset each time the player is rebuffering, in
     * milliseconds.
     *
     * @param targetLiveOffsetIncrementOnRebufferMs The increment applied to the target live offset
     *     when the player is rebuffering, in milliseconds
     * @return This builder, for convenience.
     */
    @CanIgnoreReturnValue
    fun setTargetLiveOffsetIncrementOnRebufferMs(
      targetLiveOffsetIncrementOnRebufferMs: Long,
    ): Builder {
      Assertions.checkArgument(targetLiveOffsetIncrementOnRebufferMs >= 0)
      this.targetLiveOffsetIncrementOnRebufferUs =
        Util.msToUs(targetLiveOffsetIncrementOnRebufferMs)
      return this
    }

    /**
     * Sets the smoothing factor when smoothing the minimum possible live offset that can be
     * achieved during playback.
     *
     * <p>The live playback speed control keeps track of the minimum possible live offset achievable
     * during playback to know whether it can reduce the current target live offset. The minimum
     * possible live offset is defined as `currentLiveOffset - bufferedDuration`. As the
     * minimum possible live offset is constantly changing, it is smoothed over recent samples by
     * applying exponential smoothing: `smoothedMinPossibleOffset = smoothingFactor x smoothedMinPossibleOffset + (1-smoothingFactor) x currentMinPossibleOffset`.
     *
     * @param minPossibleLiveOffsetSmoothingFactor The smoothing factor. Must be &ge; 0 and &lt; 1.
     * @return This builder, for convenience.
     */
    @CanIgnoreReturnValue
    fun setMinPossibleLiveOffsetSmoothingFactor(
      minPossibleLiveOffsetSmoothingFactor: Float,
    ): Builder {
      Assertions.checkArgument(
        minPossibleLiveOffsetSmoothingFactor >= 0 && minPossibleLiveOffsetSmoothingFactor < 1f
      )
      this.minPossibleLiveOffsetSmoothingFactor = minPossibleLiveOffsetSmoothingFactor
      return this
    }

    /** Builds an instance. */
    fun build(): DefaultLivePlaybackSpeedControl {
      return DefaultLivePlaybackSpeedControl(
        fallbackMinPlaybackSpeed,
        fallbackMaxPlaybackSpeed,
        minUpdateIntervalMs,
        proportionalControlFactorUs,
        maxLiveOffsetErrorUsForUnitSpeed,
        targetLiveOffsetIncrementOnRebufferUs,
        minPossibleLiveOffsetSmoothingFactor
      )
    }
  }

  private var mediaConfigurationTargetLiveOffsetUs: Long = C.TIME_UNSET
  private var targetLiveOffsetOverrideUs: Long = C.TIME_UNSET
  private var idealTargetLiveOffsetUs: Long = C.TIME_UNSET
  private var minTargetLiveOffsetUs: Long = C.TIME_UNSET
  private var maxTargetLiveOffsetUs: Long = C.TIME_UNSET
  private var currentTargetLiveOffsetUs: Long = C.TIME_UNSET

  private var maxPlaybackSpeed: Float = fallbackMaxPlaybackSpeed
  private var minPlaybackSpeed: Float = fallbackMinPlaybackSpeed
  private var adjustedPlaybackSpeed: Float = 1.0f
  private var lastPlaybackSpeedUpdateMs: Long = C.TIME_UNSET

  private var smoothedMinPossibleLiveOffsetUs: Long = C.TIME_UNSET
  private var smoothedMinPossibleLiveOffsetDeviationUs: Long = C.TIME_UNSET

  override fun setLiveConfiguration(liveConfiguration: LiveConfiguration?) {
    if (liveConfiguration == null) {
      return
    }
    mediaConfigurationTargetLiveOffsetUs = Util.msToUs(liveConfiguration.targetOffsetMs)
    minTargetLiveOffsetUs = Util.msToUs(liveConfiguration.minOffsetMs)
    maxTargetLiveOffsetUs = Util.msToUs(liveConfiguration.maxOffsetMs)
    minPlaybackSpeed =
      if (liveConfiguration.minPlaybackSpeed != C.RATE_UNSET) {
        liveConfiguration.minPlaybackSpeed
      } else {
        fallbackMinPlaybackSpeed
      }
    maxPlaybackSpeed =
      if (liveConfiguration.maxPlaybackSpeed != C.RATE_UNSET) {
        liveConfiguration.maxPlaybackSpeed
      } else {
        fallbackMaxPlaybackSpeed
      }
    if (minPlaybackSpeed == 1f && maxPlaybackSpeed == 1f) {
      // Don't bother calculating adjustments if it's not possible to change the speed.
      mediaConfigurationTargetLiveOffsetUs = C.TIME_UNSET
    }
    maybeResetTargetLiveOffsetUs()
  }

  override fun setTargetLiveOffsetOverrideUs(liveOffsetUs: Long) {
    targetLiveOffsetOverrideUs = liveOffsetUs
    maybeResetTargetLiveOffsetUs()
  }

  override fun notifyRebuffer() {
    if (currentTargetLiveOffsetUs == C.TIME_UNSET) {
      return
    }
    currentTargetLiveOffsetUs += targetLiveOffsetRebufferDeltaUs
    if (maxTargetLiveOffsetUs != C.TIME_UNSET && currentTargetLiveOffsetUs > maxTargetLiveOffsetUs) {
      currentTargetLiveOffsetUs = maxTargetLiveOffsetUs
    }
    lastPlaybackSpeedUpdateMs = C.TIME_UNSET
  }

  override fun getAdjustedPlaybackSpeed(liveOffsetUs: Long, bufferedDurationUs: Long): Float {
    if (mediaConfigurationTargetLiveOffsetUs == C.TIME_UNSET) {
      return 1f
    }

    updateSmoothedMinPossibleLiveOffsetUs(liveOffsetUs, bufferedDurationUs)

    if (lastPlaybackSpeedUpdateMs != C.TIME_UNSET &&
      SystemClock.elapsedRealtime() - lastPlaybackSpeedUpdateMs < minUpdateIntervalMs
    ) {
      return adjustedPlaybackSpeed
    }
    lastPlaybackSpeedUpdateMs = SystemClock.elapsedRealtime()

    adjustTargetLiveOffsetUs(liveOffsetUs)
    val liveOffsetErrorUs = liveOffsetUs - currentTargetLiveOffsetUs
    if (abs(liveOffsetErrorUs) < maxLiveOffsetErrorUsForUnitSpeed) {
      adjustedPlaybackSpeed = 1f
    } else {
      val calculatedSpeed = 1f + proportionalControlFactor * liveOffsetErrorUs
      adjustedPlaybackSpeed =
        Util.constrainValue(calculatedSpeed, minPlaybackSpeed, maxPlaybackSpeed)
    }
    return adjustedPlaybackSpeed
  }

  override fun getTargetLiveOffsetUs(): Long {
    return currentTargetLiveOffsetUs
  }

  private fun maybeResetTargetLiveOffsetUs() {
    var idealOffsetUs = C.TIME_UNSET
    if (mediaConfigurationTargetLiveOffsetUs != C.TIME_UNSET) {
      idealOffsetUs =
        if (targetLiveOffsetOverrideUs != C.TIME_UNSET) {
          targetLiveOffsetOverrideUs
        } else {
          mediaConfigurationTargetLiveOffsetUs
        }
      if (minTargetLiveOffsetUs != C.TIME_UNSET && idealOffsetUs < minTargetLiveOffsetUs) {
        idealOffsetUs = minTargetLiveOffsetUs
      }
      if (maxTargetLiveOffsetUs != C.TIME_UNSET && idealOffsetUs > maxTargetLiveOffsetUs) {
        idealOffsetUs = maxTargetLiveOffsetUs
      }
    }
    if (idealTargetLiveOffsetUs == idealOffsetUs) {
      return
    }
    idealTargetLiveOffsetUs = idealOffsetUs
    currentTargetLiveOffsetUs = idealOffsetUs
    smoothedMinPossibleLiveOffsetUs = C.TIME_UNSET
    smoothedMinPossibleLiveOffsetDeviationUs = C.TIME_UNSET
    lastPlaybackSpeedUpdateMs = C.TIME_UNSET
  }

  private fun updateSmoothedMinPossibleLiveOffsetUs(liveOffsetUs: Long, bufferedDurationUs: Long) {
    val minPossibleLiveOffsetUs = liveOffsetUs - bufferedDurationUs
    if (smoothedMinPossibleLiveOffsetUs == C.TIME_UNSET) {
      smoothedMinPossibleLiveOffsetUs = minPossibleLiveOffsetUs
      smoothedMinPossibleLiveOffsetDeviationUs = 0
    } else {
      // Use the maximum here to ensure we keep track of the upper bound of what is safely possible,
      // not the average.
      smoothedMinPossibleLiveOffsetUs =
        max(
          minPossibleLiveOffsetUs,
          smooth(
            smoothedMinPossibleLiveOffsetUs,
            minPossibleLiveOffsetUs,
            minPossibleLiveOffsetSmoothingFactor
          )
        )
      val minPossibleLiveOffsetDeviationUs =
        abs(minPossibleLiveOffsetUs - smoothedMinPossibleLiveOffsetUs)
      smoothedMinPossibleLiveOffsetDeviationUs =
        smooth(
          smoothedMinPossibleLiveOffsetDeviationUs,
          minPossibleLiveOffsetDeviationUs,
          minPossibleLiveOffsetSmoothingFactor
        )
    }
  }

  private fun adjustTargetLiveOffsetUs(liveOffsetUs: Long) {
    // Stay in a safe distance (3 standard deviations = >99%) to the minimum possible live offset.
    val safeOffsetUs =
      smoothedMinPossibleLiveOffsetUs + 3 * smoothedMinPossibleLiveOffsetDeviationUs
    if (currentTargetLiveOffsetUs > safeOffsetUs) {
      // There is room for decreasing the target offset towards the ideal or safe offset (whichever
      // is larger). We want to limit the decrease so that the playback speed delta we achieve is
      // the same as the maximum delta when slowing down towards the target.
      val minUpdateIntervalUs = Util.msToUs(minUpdateIntervalMs)
      val decrementToOffsetCurrentSpeedUs =
        ((adjustedPlaybackSpeed - 1f) * minUpdateIntervalUs).toLong()
      val decrementToIncreaseSpeedUs = ((maxPlaybackSpeed - 1f) * minUpdateIntervalUs).toLong()
      val maxDecrementUs = decrementToOffsetCurrentSpeedUs + decrementToIncreaseSpeedUs
      currentTargetLiveOffsetUs =
        max(safeOffsetUs, max(idealTargetLiveOffsetUs, currentTargetLiveOffsetUs - maxDecrementUs))
    } else {
      // We'd like to reach a stable condition where the current live offset stays just below the
      // safe offset. But don't increase the target offset to more than what would allow us to slow
      // down gradually from the current offset.
      val offsetWhenSlowingDownNowUs =
        liveOffsetUs - (max(0f, adjustedPlaybackSpeed - 1f) / proportionalControlFactor).toLong()
      currentTargetLiveOffsetUs =
        Util.constrainValue(offsetWhenSlowingDownNowUs, currentTargetLiveOffsetUs, safeOffsetUs)
      if (maxTargetLiveOffsetUs != C.TIME_UNSET &&
        currentTargetLiveOffsetUs > maxTargetLiveOffsetUs
      ) {
        currentTargetLiveOffsetUs = maxTargetLiveOffsetUs
      }
    }
  }

  companion object {
    /**
     * The default minimum factor by which playback can be sped up that should be used if no minimum
     * playback speed is defined by the media.
     */
    const val DEFAULT_FALLBACK_MIN_PLAYBACK_SPEED: Float = 0.97f

    /**
     * The default maximum factor by which playback can be sped up that should be used if no maximum
     * playback speed is defined by the media.
     */
    const val DEFAULT_FALLBACK_MAX_PLAYBACK_SPEED: Float = 1.03f

    /**
     * The default [Builder.setMinUpdateIntervalMs] minimum interval between playback
     * speed changes, in milliseconds.
     */
    const val DEFAULT_MIN_UPDATE_INTERVAL_MS: Long = 1_000L

    /**
     * The default [Builder.setProportionalControlFactor] proportional control factor
     * used to adjust the playback speed.
     */
    const val DEFAULT_PROPORTIONAL_CONTROL_FACTOR: Float = 0.1f

    /**
     * The default increment applied to the target live offset each time the player is rebuffering, in
     * milliseconds
     */
    const val DEFAULT_TARGET_LIVE_OFFSET_INCREMENT_ON_REBUFFER_MS: Long = 500L

    /**
     * The default smoothing factor when smoothing the minimum possible live offset that can be
     * achieved during playback.
     */
    const val DEFAULT_MIN_POSSIBLE_LIVE_OFFSET_SMOOTHING_FACTOR: Float = 0.999f

    /**
     * The default maximum difference between the current live offset and the target live offset, in
     * milliseconds, for which unit speed (1.0f) is used.
     */
    const val DEFAULT_MAX_LIVE_OFFSET_ERROR_MS_FOR_UNIT_SPEED: Long = 20L

    private fun smooth(smoothedValue: Long, newValue: Long, smoothingFactor: Float): Long {
      return (smoothingFactor * smoothedValue + (1f - smoothingFactor) * newValue).toLong()
    }
  }
}
