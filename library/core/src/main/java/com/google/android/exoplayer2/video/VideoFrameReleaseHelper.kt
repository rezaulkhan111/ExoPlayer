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
package com.google.android.exoplayer2.video

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Message
import android.view.Choreographer
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.annotation.DoNotInline
import androidx.annotation.RequiresApi
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.Util
import kotlin.math.abs

/**
 * Helps a video [com.google.android.exoplayer2.Renderer] release frames to a [Surface]. The helper:
 *
 * <ul>
 *   <li>Adjusts frame release timestamps to achieve a smoother visual result. The release
 *       timestamps are smoothed, and aligned with the default display's vsync signal.
 *   <li>Adjusts the [Surface] frame rate to inform the underlying platform of a fixed frame
 *       rate, when there is one.
 * </ul>
 */
class VideoFrameReleaseHelper(context: Context?) {

  private val frameRateEstimator: FixedFrameRateEstimator = FixedFrameRateEstimator()
  private val displayHelper: DisplayHelper? = maybeBuildDisplayHelper(context)
  private val vsyncSampler: VSyncSampler? = if (displayHelper != null) VSyncSampler.instance else null

  private var started: Boolean = false
  private var surface: Surface? = null

  /** The media frame rate specified in the [Format]. */
  private var formatFrameRate: Float = Format.NO_VALUE.toFloat()

  /**
   * The media frame rate used to calculate the playback frame rate of the [Surface]. This may
   * be different to [formatFrameRate] if [formatFrameRate] is unspecified or
   * inaccurate.
   */
  private var surfaceMediaFrameRate: Float = 0f

  /** The playback frame rate set on the [Surface]. */
  private var surfacePlaybackFrameRate: Float = 0f

  private var playbackSpeed: Float = 1f
  @C.VideoChangeFrameRateStrategy private var changeFrameRateStrategy: Int =
    C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS

  private var vsyncDurationNs: Long = C.TIME_UNSET
  private var vsyncOffsetNs: Long = C.TIME_UNSET

  private var frameIndex: Long = 0
  private var pendingLastAdjustedFrameIndex: Long = C.INDEX_UNSET.toLong()
  private var pendingLastAdjustedReleaseTimeNs: Long = 0
  private var lastAdjustedFrameIndex: Long = C.INDEX_UNSET.toLong()
  private var lastAdjustedReleaseTimeNs: Long = 0

  /**
   * Change the [C.VideoChangeFrameRateStrategy] used when calling [Surface.setFrameRate].
   */
  fun setChangeFrameRateStrategy(
    @C.VideoChangeFrameRateStrategy changeFrameRateStrategy: Int,
  ) {
    if (this.changeFrameRateStrategy == changeFrameRateStrategy) {
      return
    }
    this.changeFrameRateStrategy = changeFrameRateStrategy
    updateSurfacePlaybackFrameRate(/* forceUpdate= */ true)
  }

  /** Called when the renderer is started. */
  fun onStarted() {
    started = true
    resetAdjustment()
    if (displayHelper != null) {
      checkNotNull(vsyncSampler)!!.addObserver()
      displayHelper.register { defaultDisplay -> updateDefaultDisplayRefreshRateParams(defaultDisplay) }
    }
    updateSurfacePlaybackFrameRate(/* forceUpdate= */ false)
  }

  /**
   * Called when the renderer changes which [Surface] it's rendering to renders to.
   *
   * @param surface The new [Surface], or `null` if the renderer does not have one.
   */
  fun onSurfaceChanged(surface: Surface?) {
    var newSurface = surface
    if (newSurface is PlaceholderSurface) {
      // We don't care about dummy surfaces for release timing, since they're not visible.
      newSurface = null
    }
    if (this.surface === newSurface) {
      return
    }
    clearSurfaceFrameRate()
    this.surface = newSurface
    updateSurfacePlaybackFrameRate(/* forceUpdate= */ true)
  }

  /** Called when the renderer's position is reset. */
  fun onPositionReset() {
    resetAdjustment()
  }

  /**
   * Called when the renderer's playback speed changes.
   *
   * @param playbackSpeed The factor by which playback is sped up.
   */
  fun onPlaybackSpeed(playbackSpeed: Float) {
    this.playbackSpeed = playbackSpeed
    resetAdjustment()
    updateSurfacePlaybackFrameRate(/* forceUpdate= */ false)
  }

  /**
   * Called when the renderer's output format changes.
   *
   * @param formatFrameRate The format's frame rate, or [Format.NO_VALUE] if unknown.
   */
  fun onFormatChanged(formatFrameRate: Float) {
    this.formatFrameRate = formatFrameRate
    frameRateEstimator.reset()
    updateSurfaceMediaFrameRate()
  }

  /**
   * Called by the renderer for each frame, prior to it being skipped, dropped or rendered.
   *
   * @param framePresentationTimeUs The frame presentation timestamp, in microseconds.
   */
  fun onNextFrame(framePresentationTimeUs: Long) {
    if (pendingLastAdjustedFrameIndex != C.INDEX_UNSET.toLong()) {
      lastAdjustedFrameIndex = pendingLastAdjustedFrameIndex
      lastAdjustedReleaseTimeNs = pendingLastAdjustedReleaseTimeNs
    }
    frameIndex++
    frameRateEstimator.onNextFrame(framePresentationTimeUs * 1000)
    updateSurfaceMediaFrameRate()
  }

  /** Called when the renderer is stopped. */
  fun onStopped() {
    started = false
    if (displayHelper != null) {
      displayHelper.unregister()
      checkNotNull(vsyncSampler)!!.removeObserver()
    }
    clearSurfaceFrameRate()
  }

  // Frame release time adjustment.

  /**
   * Adjusts the release timestamp for the next frame. This is the frame whose presentation
   * timestamp was most recently passed to [onNextFrame].
   *
   * <p>This method may be called any number of times for each frame, including zero times (for
   * skipped frames, or when rendering the first frame prior to playback starting), or more than
   * once (if the caller wishes to give the helper the opportunity to refine a release time closer
   * to when the frame needs to be released).
   *
   * @param releaseTimeNs The frame's unadjusted release time, in nanoseconds and in the same time
   *     base as [System.nanoTime].
   * @return The adjusted frame release timestamp, in nanoseconds and in the same time base as
   *     [System.nanoTime].
   */
  fun adjustReleaseTime(releaseTimeNs: Long): Long {
    // Until we know better, the adjustment will be a no-op.
    var adjustedReleaseTimeNs = releaseTimeNs

    if (lastAdjustedFrameIndex != C.INDEX_UNSET.toLong() && frameRateEstimator.isSynced()) {
      val frameDurationNs = frameRateEstimator.getFrameDurationNs()
      val candidateAdjustedReleaseTimeNs =
        lastAdjustedReleaseTimeNs +
          ((frameDurationNs * (frameIndex - lastAdjustedFrameIndex)) / playbackSpeed).toLong()
      if (adjustmentAllowed(releaseTimeNs, candidateAdjustedReleaseTimeNs)) {
        adjustedReleaseTimeNs = candidateAdjustedReleaseTimeNs
      } else {
        resetAdjustment()
      }
    }
    pendingLastAdjustedFrameIndex = frameIndex
    pendingLastAdjustedReleaseTimeNs = adjustedReleaseTimeNs

    if (vsyncSampler == null || vsyncDurationNs == C.TIME_UNSET) {
      return adjustedReleaseTimeNs
    }
    val sampledVsyncTimeNs = vsyncSampler.sampledVsyncTimeNs
    if (sampledVsyncTimeNs == C.TIME_UNSET) {
      return adjustedReleaseTimeNs
    }
    // Find the timestamp of the closest vsync. This is the vsync that we're targeting.
    val snappedTimeNs = closestVsync(adjustedReleaseTimeNs, sampledVsyncTimeNs, vsyncDurationNs)
    // Apply an offset so that we release before the target vsync, but after the previous one.
    return snappedTimeNs - vsyncOffsetNs
  }

  private fun resetAdjustment() {
    frameIndex = 0
    lastAdjustedFrameIndex = C.INDEX_UNSET.toLong()
    pendingLastAdjustedFrameIndex = C.INDEX_UNSET.toLong()
  }

  // Surface frame rate adjustment.

  /**
   * Updates the media frame rate that's used to calculate the playback frame rate of the current
   * [surface]. If the frame rate is updated then [updateSurfacePlaybackFrameRate] is
   * called to update the surface.
   */
  private fun updateSurfaceMediaFrameRate() {
    if (Util.SDK_INT < 30 || surface == null) {
      return
    }

    val candidateFrameRate =
      if (frameRateEstimator.isSynced()) frameRateEstimator.getFrameRate() else formatFrameRate
    if (candidateFrameRate == surfaceMediaFrameRate) {
      return
    }

    // The candidate is different to the current surface media frame rate. Decide whether to update
    // the surface media frame rate.
    val shouldUpdate: Boolean
    if (candidateFrameRate != Format.NO_VALUE.toFloat() && surfaceMediaFrameRate != Format.NO_VALUE.toFloat()) {
      val candidateIsHighConfidence =
        frameRateEstimator.isSynced() &&
          frameRateEstimator.getMatchingFrameDurationSumNs() >=
            MINIMUM_MATCHING_FRAME_DURATION_FOR_HIGH_CONFIDENCE_NS
      val minimumChangeForUpdate =
        if (candidateIsHighConfidence) {
          MINIMUM_MEDIA_FRAME_RATE_CHANGE_FOR_UPDATE_HIGH_CONFIDENCE
        } else {
          MINIMUM_MEDIA_FRAME_RATE_CHANGE_FOR_UPDATE_LOW_CONFIDENCE
        }
      shouldUpdate = abs(candidateFrameRate - surfaceMediaFrameRate) >= minimumChangeForUpdate
    } else if (candidateFrameRate != Format.NO_VALUE.toFloat()) {
      shouldUpdate = true
    } else {
      shouldUpdate =
        frameRateEstimator.getFramesWithoutSyncCount() >=
          MINIMUM_FRAMES_WITHOUT_SYNC_TO_CLEAR_SURFACE_FRAME_RATE
    }

    if (shouldUpdate) {
      surfaceMediaFrameRate = candidateFrameRate
      updateSurfacePlaybackFrameRate(/* forceUpdate= */ false)
    }
  }

  /**
   * Updates the playback frame rate of the current [surface] based on the playback speed,
   * frame rate of the content, and whether the renderer is started.
   *
   * <p>Does nothing if [changeFrameRateStrategy] is [C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF].
   *
   * @param forceUpdate Whether to call [Surface.setFrameRate] even if the frame rate is
   *     unchanged.
   */
  private fun updateSurfacePlaybackFrameRate(forceUpdate: Boolean) {
    if (Util.SDK_INT < 30 ||
      surface == null ||
      changeFrameRateStrategy == C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
    ) {
      return
    }

    var surfacePlaybackFrameRate = 0f
    if (started && surfaceMediaFrameRate != Format.NO_VALUE.toFloat()) {
      surfacePlaybackFrameRate = surfaceMediaFrameRate * playbackSpeed
    }
    // We always set the frame-rate if we have a new surface, since we have no way of knowing what
    // it might have been set to previously.
    if (!forceUpdate && this.surfacePlaybackFrameRate == surfacePlaybackFrameRate) {
      return
    }
    this.surfacePlaybackFrameRate = surfacePlaybackFrameRate
    Api30.setSurfaceFrameRate(surface!!, surfacePlaybackFrameRate)
  }

  /**
   * Clears the frame-rate of the current [surface].
   *
   * <p>Does nothing if [changeFrameRateStrategy] is [C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF].
   */
  private fun clearSurfaceFrameRate() {
    if (Util.SDK_INT < 30 ||
      surface == null ||
      changeFrameRateStrategy == C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF ||
      surfacePlaybackFrameRate == 0f
    ) {
      return
    }
    surfacePlaybackFrameRate = 0f
    Api30.setSurfaceFrameRate(surface!!, /* frameRate= */ 0f)
  }

  // Display refresh rate and vsync logic.

  private fun updateDefaultDisplayRefreshRateParams(defaultDisplay: Display?) {
    if (defaultDisplay != null) {
      val defaultDisplayRefreshRate = defaultDisplay.refreshRate.toDouble()
      vsyncDurationNs = (C.NANOS_PER_SECOND / defaultDisplayRefreshRate).toLong()
      vsyncOffsetNs = (vsyncDurationNs * VSYNC_OFFSET_PERCENTAGE) / 100
    } else {
      Log.w(TAG, "Unable to query display refresh rate")
      vsyncDurationNs = C.TIME_UNSET
      vsyncOffsetNs = C.TIME_UNSET
    }
  }

  @RequiresApi(30)
  private object Api30 {
    @DoNotInline
    fun setSurfaceFrameRate(surface: Surface, frameRate: Float) {
      val compatibility =
        if (frameRate == 0f) {
          Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
        } else {
          Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
        }
      try {
        surface.setFrameRate(frameRate, compatibility)
      } catch (e: IllegalStateException) {
        Log.e(TAG, "Failed to call Surface.setFrameRate", e)
      }
    }
  }

  /** Helper for listening to changes to the default display. */
  private interface DisplayHelper {

    /** Listener for changes to the default display. */
    fun interface Listener {

      /**
       * Called when the default display changes.
       *
       * @param defaultDisplay The default display, or `null` if a corresponding [Display] object could not be obtained.
       */
      fun onDefaultDisplayChanged(defaultDisplay: Display?)
    }

    /**
     * Enables the helper, invoking [Listener.onDefaultDisplayChanged] to pass the initial default display.
     */
    fun register(listener: Listener)

    /** Disables the helper. */
    fun unregister()
  }

  private class DisplayHelperV16 private constructor(
    private val windowManager: WindowManager
  ) : DisplayHelper {

    @Suppress("DEPRECATION")
    override fun register(listener: DisplayHelper.Listener) {
      listener.onDefaultDisplayChanged(windowManager.defaultDisplay)
    }

    override fun unregister() {
      // Do nothing.
    }

    companion object {
      fun maybeBuildNewInstance(context: Context): DisplayHelperV16? {
        val windowManager =
          context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        return if (windowManager != null) DisplayHelperV16(windowManager) else null
      }
    }
  }

  @RequiresApi(17)
  private class DisplayHelperV17 private constructor(
    private val displayManager: DisplayManager
  ) : DisplayHelper, DisplayManager.DisplayListener {

    private var listener: DisplayHelper.Listener? = null

    override fun register(listener: DisplayHelper.Listener) {
      this.listener = listener
      displayManager.registerDisplayListener(this, Util.createHandlerForCurrentLooper())
      listener.onDefaultDisplayChanged(defaultDisplay)
    }

    override fun unregister() {
      displayManager.unregisterDisplayListener(this)
      listener = null
    }

    override fun onDisplayChanged(displayId: Int) {
      if (listener != null && displayId == Display.DEFAULT_DISPLAY) {
        listener!!.onDefaultDisplayChanged(defaultDisplay)
      }
    }

    override fun onDisplayAdded(displayId: Int) {
      // Do nothing.
    }

    override fun onDisplayRemoved(displayId: Int) {
      // Do nothing.
    }

    private val defaultDisplay: Display?
      get() = displayManager.getDisplay(Display.DEFAULT_DISPLAY)

    companion object {
      @DoNotInline
      fun maybeBuildNewInstance(context: Context): DisplayHelperV17? {
        val displayManager =
          context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        return if (displayManager != null) DisplayHelperV17(displayManager) else null
      }
    }
  }

  /**
   * Samples display vsync timestamps. A single instance using a single [Choreographer] is
   * shared by all [VideoFrameReleaseHelper] instances. This is done to avoid a resource leak
   * in the platform on API levels prior to 23. See [Internal: b/12455729].
   */
  private class VSyncSampler private constructor() : Choreographer.FrameCallback, Handler.Callback {

    @Volatile
    var sampledVsyncTimeNs: Long = C.TIME_UNSET

    private val handler: Handler
    private val choreographerOwnerThread: HandlerThread =
      HandlerThread("ExoPlayer:FrameReleaseChoreographer")
    private var choreographer: Choreographer? = null
    private var observerCount: Int = 0

    init {
      choreographerOwnerThread.start()
      handler = Util.createHandler(choreographerOwnerThread.looper, /* callback= */ this)
      handler.sendEmptyMessage(CREATE_CHOREOGRAPHER)
    }

    /**
     * Notifies the sampler that a [VideoFrameReleaseHelper] is observing [sampledVsyncTimeNs], and hence that the value should be periodically updated.
     */
    fun addObserver() {
      handler.sendEmptyMessage(MSG_ADD_OBSERVER)
    }

    /**
     * Notifies the sampler that a [VideoFrameReleaseHelper] is no longer observing [sampledVsyncTimeNs].
     */
    fun removeObserver() {
      handler.sendEmptyMessage(MSG_REMOVE_OBSERVER)
    }

    override fun doFrame(vsyncTimeNs: Long) {
      sampledVsyncTimeNs = vsyncTimeNs
      checkNotNull(choreographer)!!.postFrameCallbackDelayed(this, VSYNC_SAMPLE_UPDATE_PERIOD_MS)
    }

    override fun handleMessage(message: Message): Boolean {
      return when (message.what) {
        CREATE_CHOREOGRAPHER -> {
          createChoreographerInstanceInternal()
          true
        }
        MSG_ADD_OBSERVER -> {
          addObserverInternal()
          true
        }
        MSG_REMOVE_OBSERVER -> {
          removeObserverInternal()
          true
        }
        else -> false
      }
    }

    private fun createChoreographerInstanceInternal() {
      try {
        choreographer = Choreographer.getInstance()
      } catch (e: RuntimeException) {
        // See [Internal: b/213926330].
        Log.w(TAG, "Vsync sampling disabled due to platform error", e)
      }
    }

    private fun addObserverInternal() {
      if (choreographer != null) {
        observerCount++
        if (observerCount == 1) {
          choreographer!!.postFrameCallback(this)
        }
      }
    }

    private fun removeObserverInternal() {
      if (choreographer != null) {
        observerCount--
        if (observerCount == 0) {
          choreographer!!.removeFrameCallback(this)
          sampledVsyncTimeNs = C.TIME_UNSET
        }
      }
    }

    companion object {
      private const val CREATE_CHOREOGRAPHER = 0
      private const val MSG_ADD_OBSERVER = 1
      private const val MSG_REMOVE_OBSERVER = 2

      val instance: VSyncSampler = VSyncSampler()
    }
  }

  companion object {
    private const val TAG = "VideoFrameReleaseHelper"

    /**
     * The minimum sum of frame durations used to calculate the current fixed frame rate estimate, for
     * the estimate to be treated as a high confidence estimate.
     */
    private const val MINIMUM_MATCHING_FRAME_DURATION_FOR_HIGH_CONFIDENCE_NS = 5_000_000_000L

    /**
     * The minimum change in media frame rate that will trigger a change in surface frame rate, given
     * a high confidence estimate.
     */
    private const val MINIMUM_MEDIA_FRAME_RATE_CHANGE_FOR_UPDATE_HIGH_CONFIDENCE = 0.02f

    /**
     * The minimum change in media frame rate that will trigger a change in surface frame rate, given
     * a low confidence estimate.
     */
    private const val MINIMUM_MEDIA_FRAME_RATE_CHANGE_FOR_UPDATE_LOW_CONFIDENCE = 1f

    /**
     * The minimum number of frames without a frame rate estimate, for the surface frame rate to be
     * cleared.
     */
    private const val MINIMUM_FRAMES_WITHOUT_SYNC_TO_CLEAR_SURFACE_FRAME_RATE =
      2 * FixedFrameRateEstimator.CONSECUTIVE_MATCHING_FRAME_DURATIONS_FOR_SYNC

    /** The period between sampling display VSYNC timestamps, in milliseconds. */
    private const val VSYNC_SAMPLE_UPDATE_PERIOD_MS = 500L

    /**
     * The maximum adjustment that can be made to a frame release timestamp, in nanoseconds, excluding
     * the part of the adjustment that aligns frame release timestamps with the display VSYNC.
     */
    private const val MAX_ALLOWED_ADJUSTMENT_NS = 20_000_000L

    /**
     * If a frame is targeted to a display VSYNC with timestamp `vsyncTime`, the adjusted frame
     * release timestamp will be calculated as `releaseTime = vsyncTime - ((vsyncDuration * VSYNC_OFFSET_PERCENTAGE) / 100)`.
     */
    private const val VSYNC_OFFSET_PERCENTAGE = 80L

    private fun adjustmentAllowed(
      unadjustedReleaseTimeNs: Long,
      adjustedReleaseTimeNs: Long
    ): Boolean {
      return abs(unadjustedReleaseTimeNs - adjustedReleaseTimeNs) <= MAX_ALLOWED_ADJUSTMENT_NS
    }

    private fun closestVsync(
      releaseTime: Long,
      sampledVsyncTime: Long,
      vsyncDuration: Long
    ): Long {
      val vsyncCount = (releaseTime - sampledVsyncTime) / vsyncDuration
      val snappedTimeNs = sampledVsyncTime + (vsyncDuration * vsyncCount)
      val snappedBeforeNs: Long
      val snappedAfterNs: Long
      if (releaseTime <= snappedTimeNs) {
        snappedBeforeNs = snappedTimeNs - vsyncDuration
        snappedAfterNs = snappedTimeNs
      } else {
        snappedBeforeNs = snappedTimeNs
        snappedAfterNs = snappedTimeNs + vsyncDuration
      }
      val snappedAfterDiff = snappedAfterNs - releaseTime
      val snappedBeforeDiff = releaseTime - snappedBeforeNs
      return if (snappedAfterDiff < snappedBeforeDiff) snappedAfterNs else snappedBeforeNs
    }

    private fun maybeBuildDisplayHelper(context: Context?): DisplayHelper? {
      var displayHelper: DisplayHelper? = null
      if (context != null) {
        val appContext = context.applicationContext
        if (Util.SDK_INT >= 17) {
          displayHelper = DisplayHelperV17.maybeBuildNewInstance(appContext)
        }
        if (displayHelper == null) {
          displayHelper = DisplayHelperV16.maybeBuildNewInstance(appContext)
        }
      }
      return displayHelper
    }
  }
}
