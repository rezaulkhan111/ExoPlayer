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

import android.util.Pair
import com.google.android.exoplayer2.source.ShuffleOrder
import com.google.android.exoplayer2.util.Assertions

/** Abstract base class for the concatenation of one or more [Timeline]s. */
abstract class AbstractConcatenatedTimeline(
  private val isAtomic: Boolean,
  private val shuffleOrder: ShuffleOrder,
) : Timeline() {

  private val childCount: Int = shuffleOrder.getLength()

  override fun getNextWindowIndex(
    windowIndex: Int,
    @Player.RepeatMode repeatMode: Int,
    shuffleModeEnabled: Boolean,
  ): Int {
    var mode = repeatMode
    var shuffleEnabled = shuffleModeEnabled
    if (isAtomic) {
      // Adapt repeat and shuffle mode to atomic concatenation.
      mode = if (mode == Player.REPEAT_MODE_ONE) Player.REPEAT_MODE_ALL else mode
      shuffleEnabled = false
    }
    // Find next window within current child.
    val childIndex = getChildIndexByWindowIndex(windowIndex)
    val firstWindowIndexInChild = getFirstWindowIndexByChildIndex(childIndex)
    val nextWindowIndexInChild =
      getTimelineByChildIndex(childIndex)
        .getNextWindowIndex(
          windowIndex - firstWindowIndexInChild,
          if (mode == Player.REPEAT_MODE_ALL) Player.REPEAT_MODE_OFF else mode,
          shuffleEnabled,
        )
    if (nextWindowIndexInChild != C.INDEX_UNSET) {
      return firstWindowIndexInChild + nextWindowIndexInChild
    }
    // If not found, find first window of next non-empty child.
    var nextChildIndex = getNextChildIndex(childIndex, shuffleEnabled)
    while (nextChildIndex != C.INDEX_UNSET && getTimelineByChildIndex(nextChildIndex).isEmpty) {
      nextChildIndex = getNextChildIndex(nextChildIndex, shuffleEnabled)
    }
    if (nextChildIndex != C.INDEX_UNSET) {
      return getFirstWindowIndexByChildIndex(nextChildIndex) +
        getTimelineByChildIndex(nextChildIndex).getFirstWindowIndex(shuffleEnabled)
    }
    // If not found, this is the last window.
    if (mode == Player.REPEAT_MODE_ALL) {
      return getFirstWindowIndex(shuffleEnabled)
    }
    return C.INDEX_UNSET
  }

  override fun getPreviousWindowIndex(
    windowIndex: Int,
    @Player.RepeatMode repeatMode: Int,
    shuffleModeEnabled: Boolean,
  ): Int {
    var mode = repeatMode
    var shuffleEnabled = shuffleModeEnabled
    if (isAtomic) {
      // Adapt repeat and shuffle mode to atomic concatenation.
      mode = if (mode == Player.REPEAT_MODE_ONE) Player.REPEAT_MODE_ALL else mode
      shuffleEnabled = false
    }
    // Find previous window within current child.
    val childIndex = getChildIndexByWindowIndex(windowIndex)
    val firstWindowIndexInChild = getFirstWindowIndexByChildIndex(childIndex)
    val previousWindowIndexInChild =
      getTimelineByChildIndex(childIndex)
        .getPreviousWindowIndex(
          windowIndex - firstWindowIndexInChild,
          if (mode == Player.REPEAT_MODE_ALL) Player.REPEAT_MODE_OFF else mode,
          shuffleEnabled,
        )
    if (previousWindowIndexInChild != C.INDEX_UNSET) {
      return firstWindowIndexInChild + previousWindowIndexInChild
    }
    // If not found, find last window of previous non-empty child.
    var previousChildIndex = getPreviousChildIndex(childIndex, shuffleEnabled)
    while (previousChildIndex != C.INDEX_UNSET &&
      getTimelineByChildIndex(previousChildIndex).isEmpty) {
      previousChildIndex = getPreviousChildIndex(previousChildIndex, shuffleEnabled)
    }
    if (previousChildIndex != C.INDEX_UNSET) {
      return getFirstWindowIndexByChildIndex(previousChildIndex) +
        getTimelineByChildIndex(previousChildIndex).getLastWindowIndex(shuffleEnabled)
    }
    // If not found, this is the first window.
    if (mode == Player.REPEAT_MODE_ALL) {
      return getLastWindowIndex(shuffleEnabled)
    }
    return C.INDEX_UNSET
  }

  override fun getLastWindowIndex(shuffleModeEnabled: Boolean): Int {
    if (childCount == 0) {
      return C.INDEX_UNSET
    }
    var shuffleEnabled = shuffleModeEnabled
    if (isAtomic) {
      shuffleEnabled = false
    }
    // Find last non-empty child.
    var lastChildIndex = if (shuffleEnabled) shuffleOrder.getLastIndex() else childCount - 1
    while (getTimelineByChildIndex(lastChildIndex).isEmpty) {
      lastChildIndex = getPreviousChildIndex(lastChildIndex, shuffleEnabled)
      if (lastChildIndex == C.INDEX_UNSET) {
        // All children are empty.
        return C.INDEX_UNSET
      }
    }
    return getFirstWindowIndexByChildIndex(lastChildIndex) +
      getTimelineByChildIndex(lastChildIndex).getLastWindowIndex(shuffleEnabled)
  }

  override fun getFirstWindowIndex(shuffleModeEnabled: Boolean): Int {
    if (childCount == 0) {
      return C.INDEX_UNSET
    }
    var shuffleEnabled = shuffleModeEnabled
    if (isAtomic) {
      shuffleEnabled = false
    }
    // Find first non-empty child.
    var firstChildIndex = if (shuffleEnabled) shuffleOrder.getFirstIndex() else 0
    while (getTimelineByChildIndex(firstChildIndex).isEmpty) {
      firstChildIndex = getNextChildIndex(firstChildIndex, shuffleEnabled)
      if (firstChildIndex == C.INDEX_UNSET) {
        // All children are empty.
        return C.INDEX_UNSET
      }
    }
    return getFirstWindowIndexByChildIndex(firstChildIndex) +
      getTimelineByChildIndex(firstChildIndex).getFirstWindowIndex(shuffleEnabled)
  }

  override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window {
    val childIndex = getChildIndexByWindowIndex(windowIndex)
    val firstWindowIndexInChild = getFirstWindowIndexByChildIndex(childIndex)
    val firstPeriodIndexInChild = getFirstPeriodIndexByChildIndex(childIndex)
    getTimelineByChildIndex(childIndex)
      .getWindow(windowIndex - firstWindowIndexInChild, window, defaultPositionProjectionUs)
    val childUid = getChildUidByChildIndex(childIndex)
    // Don't create new objects if the child is using SINGLE_WINDOW_UID.
    window.uid =
      if (Window.SINGLE_WINDOW_UID == window.uid) {
        childUid
      } else {
        getConcatenatedUid(childUid, window.uid)
      }
    window.firstPeriodIndex += firstPeriodIndexInChild
    window.lastPeriodIndex += firstPeriodIndexInChild
    return window
  }

  override fun getPeriodByUid(periodUid: Any?, period: Period): Period {
    val childUid = getChildTimelineUidFromConcatenatedUid(periodUid!!)
    val childPeriodUid = getChildPeriodUidFromConcatenatedUid(periodUid)
    val childIndex = getChildIndexByChildUid(childUid)
    val firstWindowIndexInChild = getFirstWindowIndexByChildIndex(childIndex)
    getTimelineByChildIndex(childIndex).getPeriodByUid(childPeriodUid, period)
    period.windowIndex += firstWindowIndexInChild
    period.uid = periodUid
    return period
  }

  override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
    val childIndex = getChildIndexByPeriodIndex(periodIndex)
    val firstWindowIndexInChild = getFirstWindowIndexByChildIndex(childIndex)
    val firstPeriodIndexInChild = getFirstPeriodIndexByChildIndex(childIndex)
    getTimelineByChildIndex(childIndex)
      .getPeriod(periodIndex - firstPeriodIndexInChild, period, setIds)
    period.windowIndex += firstWindowIndexInChild
    if (setIds) {
      period.uid =
        getConcatenatedUid(
          getChildUidByChildIndex(childIndex), Assertions.checkNotNull(period.uid)!!
        )
    }
    return period
  }

  override fun getIndexOfPeriod(uid: Any?): Int {
    if (uid !is Pair<*, *>) {
      return C.INDEX_UNSET
    }
    val childUid = getChildTimelineUidFromConcatenatedUid(uid)
    val childPeriodUid = getChildPeriodUidFromConcatenatedUid(uid)
    val childIndex = getChildIndexByChildUid(childUid)
    if (childIndex == C.INDEX_UNSET) {
      return C.INDEX_UNSET
    }
    val periodIndexInChild = getTimelineByChildIndex(childIndex).getIndexOfPeriod(childPeriodUid)
    return if (periodIndexInChild == C.INDEX_UNSET) {
      C.INDEX_UNSET
    } else {
      getFirstPeriodIndexByChildIndex(childIndex) + periodIndexInChild
    }
  }

  override fun getUidOfPeriod(periodIndex: Int): Any {
    val childIndex = getChildIndexByPeriodIndex(periodIndex)
    val firstPeriodIndexInChild = getFirstPeriodIndexByChildIndex(childIndex)
    val periodUidInChild =
      getTimelineByChildIndex(childIndex).getUidOfPeriod(periodIndex - firstPeriodIndexInChild)!!
    return getConcatenatedUid(getChildUidByChildIndex(childIndex), periodUidInChild)
  }

  /**
   * Returns the index of the child timeline containing the given period index.
   *
   * @param periodIndex A valid period index within the bounds of the timeline.
   */
  protected abstract fun getChildIndexByPeriodIndex(periodIndex: Int): Int

  /**
   * Returns the index of the child timeline containing the given window index.
   *
   * @param windowIndex A valid window index within the bounds of the timeline.
   */
  protected abstract fun getChildIndexByWindowIndex(windowIndex: Int): Int

  /**
   * Returns the index of the child timeline with the given UID or [C.INDEX_UNSET] if not
   * found.
   *
   * @param childUid A child UID.
   * @return Index of child timeline or [C.INDEX_UNSET] if UID was not found.
   */
  protected abstract fun getChildIndexByChildUid(childUid: Any?): Int

  /**
   * Returns the child timeline for the child with the given index.
   *
   * @param childIndex A valid child index within the bounds of the timeline.
   */
  protected abstract fun getTimelineByChildIndex(childIndex: Int): Timeline

  /**
   * Returns the first period index belonging to the child timeline with the given index.
   *
   * @param childIndex A valid child index within the bounds of the timeline.
   */
  protected abstract fun getFirstPeriodIndexByChildIndex(childIndex: Int): Int

  /**
   * Returns the first window index belonging to the child timeline with the given index.
   *
   * @param childIndex A valid child index within the bounds of the timeline.
   */
  protected abstract fun getFirstWindowIndexByChildIndex(childIndex: Int): Int

  /**
   * Returns the UID of the child timeline with the given index.
   *
   * @param childIndex A valid child index within the bounds of the timeline.
   */
  protected abstract fun getChildUidByChildIndex(childIndex: Int): Any

  private fun getNextChildIndex(childIndex: Int, shuffleModeEnabled: Boolean): Int {
    return if (shuffleModeEnabled) {
      shuffleOrder.getNextIndex(childIndex)
    } else if (childIndex < childCount - 1) {
      childIndex + 1
    } else {
      C.INDEX_UNSET
    }
  }

  private fun getPreviousChildIndex(childIndex: Int, shuffleModeEnabled: Boolean): Int {
    return if (shuffleModeEnabled) {
      shuffleOrder.getPreviousIndex(childIndex)
    } else if (childIndex > 0) {
      childIndex - 1
    } else {
      C.INDEX_UNSET
    }
  }

  companion object {
    /**
     * Returns UID of child timeline from a concatenated period UID.
     *
     * @param concatenatedUid UID of a period in a concatenated timeline.
     * @return UID of the child timeline this period belongs to.
     */
    @JvmStatic
    fun getChildTimelineUidFromConcatenatedUid(concatenatedUid: Any): Any {
      return (concatenatedUid as Pair<*, *>).first!!
    }

    /**
     * Returns UID of the period in the child timeline from a concatenated period UID.
     *
     * @param concatenatedUid UID of a period in a concatenated timeline.
     * @return UID of the period in the child timeline.
     */
    @JvmStatic
    fun getChildPeriodUidFromConcatenatedUid(concatenatedUid: Any): Any {
      return (concatenatedUid as Pair<*, *>).second!!
    }

    /**
     * Returns a concatenated UID for a period or window in a child timeline.
     *
     * @param childTimelineUid UID of the child timeline this period or window belongs to.
     * @param childPeriodOrWindowUid UID of the period or window in the child timeline.
     * @return UID of the period or window in the concatenated timeline.
     */
    @JvmStatic
    fun getConcatenatedUid(childTimelineUid: Any, childPeriodOrWindowUid: Any): Any {
      return Pair.create(childTimelineUid, childPeriodOrWindowUid)
    }
  }
}
