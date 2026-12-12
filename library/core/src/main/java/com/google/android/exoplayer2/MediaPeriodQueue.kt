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

import android.os.Handler
import android.util.Pair
import com.google.android.exoplayer2.Player.RepeatMode
import com.google.android.exoplayer2.analytics.AnalyticsCollector
import com.google.android.exoplayer2.source.MediaPeriod
import com.google.android.exoplayer2.source.MediaSource.MediaPeriodId
import com.google.android.exoplayer2.source.ads.AdPlaybackState
import com.google.android.exoplayer2.trackselection.TrackSelector
import com.google.android.exoplayer2.trackselection.TrackSelectorResult
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.util.Assertions
import com.google.common.collect.ImmutableList
import kotlin.math.max

/**
 * Holds a queue of media periods, from the currently playing media period at the front to the
 * loading media period at the end of the queue, with methods for controlling loading and updating
 * the queue. Also has a reference to the media period currently being read.
 */
internal class MediaPeriodQueue(
    private val analyticsCollector: AnalyticsCollector,
    private val analyticsCollectorHandler: Handler
) {

  private val period: Timeline.Period = Timeline.Period()
  private val window: Timeline.Window = Timeline.Window()

  private var nextWindowSequenceNumber: Long = 0
  @RepeatMode private var repeatMode: Int = Player.REPEAT_MODE_OFF
  private var shuffleModeEnabled: Boolean = false

  /** Returns the playing period holder which is at the front of the queue, or null if the queue is empty. */
  var playing: MediaPeriodHolder? = null
    private set

  /** Returns the reading period holder, or null if the queue is empty. */
  var reading: MediaPeriodHolder? = null
    private set

  /** Returns the loading period holder which is at the end of the queue, or null if the queue is empty. */
  var loading: MediaPeriodHolder? = null
    private set

  private var length: Int = 0
  private var oldFrontPeriodUid: Any? = null
  private var oldFrontPeriodWindowSequenceNumber: Long = 0

  /**
   * Sets the [RepeatMode] and returns whether the repeat mode change has been fully handled.
   * If not, it is necessary to seek to the current playback position.
   *
   * @param timeline The current timeline.
   * @param repeatMode The new repeat mode.
   * @return Whether the repeat mode change has been fully handled.
   */
  fun updateRepeatMode(timeline: Timeline, @RepeatMode repeatMode: Int): Boolean {
    this.repeatMode = repeatMode
    return updateForPlaybackModeChange(timeline)
  }

  /**
   * Sets whether shuffling is enabled and returns whether the shuffle mode change has been fully
   * handled. If not, it is necessary to seek to the current playback position.
   *
   * @param timeline The current timeline.
   * @param shuffleModeEnabled Whether shuffling mode is enabled.
   * @return Whether the shuffle mode change has been fully handled.
   */
  fun updateShuffleModeEnabled(timeline: Timeline, shuffleModeEnabled: Boolean): Boolean {
    this.shuffleModeEnabled = shuffleModeEnabled
    return updateForPlaybackModeChange(timeline)
  }

  /** Returns whether `mediaPeriod` is the current loading media period. */
  fun isLoadingMediaPeriod(mediaPeriod: MediaPeriod): Boolean {
    return loading != null && loading!!.mediaPeriod === mediaPeriod
  }

  /**
   * If there is a loading period, reevaluates its buffer.
   *
   * @param rendererPositionUs The current renderer position.
   */
  fun reevaluateBuffer(rendererPositionUs: Long) {
    loading?.reevaluateBuffer(rendererPositionUs)
  }

  /** Returns whether a new loading media period should be enqueued, if available. */
  fun shouldLoadNextMediaPeriod(): Boolean {
    val currentLoading = loading
    return currentLoading == null ||
        (!currentLoading.info.isFinal &&
            currentLoading.isFullyBuffered &&
            currentLoading.info.durationUs != C.TIME_UNSET &&
            length < MAXIMUM_BUFFER_AHEAD_PERIODS)
  }

  /**
   * Returns the [MediaPeriodInfo] for the next media period to load.
   *
   * @param rendererPositionUs The current renderer position.
   * @param playbackInfo The current playback information.
   * @return The [MediaPeriodInfo] for the next media period to load, or `null` if not
   *     yet known.
   */
  fun getNextMediaPeriodInfo(
      rendererPositionUs: Long,
      playbackInfo: PlaybackInfo
  ): MediaPeriodInfo? {
    val currentLoading = loading
    return if (currentLoading == null) {
      getFirstMediaPeriodInfo(playbackInfo)
    } else {
      getFollowingMediaPeriodInfo(playbackInfo.timeline, currentLoading, rendererPositionUs)
    }
  }

  /**
   * Enqueues a new media period holder based on the specified information as the new loading media
   * period, and returns it.
   *
   * @param rendererCapabilities The renderer capabilities.
   * @param trackSelector The track selector.
   * @param allocator The allocator.
   * @param mediaSourceList The list of media sources.
   * @param info Information used to identify this media period in its timeline period.
   * @param emptyTrackSelectorResult A [TrackSelectorResult] with empty selections for each
   *     renderer.
   */
  fun enqueueNextMediaPeriodHolder(
      rendererCapabilities: Array<RendererCapabilities>,
      trackSelector: TrackSelector,
      allocator: Allocator,
      mediaSourceList: MediaSourceList,
      info: MediaPeriodInfo,
      emptyTrackSelectorResult: TrackSelectorResult
  ): MediaPeriodHolder {
    val currentLoading = loading
    val rendererPositionOffsetUs =
        if (currentLoading == null) {
          INITIAL_RENDERER_POSITION_OFFSET_US
        } else {
          currentLoading.rendererOffset + currentLoading.info.durationUs - info.startPositionUs
        }
    val newPeriodHolder =
        MediaPeriodHolder(
            rendererCapabilities,
            rendererPositionOffsetUs,
            trackSelector,
            allocator,
            mediaSourceList,
            info,
            emptyTrackSelectorResult)
    if (currentLoading != null) {
      currentLoading.setNext(newPeriodHolder)
    } else {
      playing = newPeriodHolder
      reading = newPeriodHolder
    }
    oldFrontPeriodUid = null
    loading = newPeriodHolder
    length++
    notifyQueueUpdate()
    return newPeriodHolder
  }

  /**
   * Continues reading from the next period holder in the queue.
   *
   * @return The updated reading period holder.
   */
  fun advanceReadingPeriod(): MediaPeriodHolder {
    Assertions.checkState(reading != null && reading!!.next != null)
    reading = reading!!.next
    notifyQueueUpdate()
    return reading!!
  }

  /**
   * Dequeues the playing period holder from the front of the queue and advances the playing period
   * holder to be the next item in the queue.
   *
   * @return The updated playing period holder, or null if the queue is or becomes empty.
   */
  fun advancePlayingPeriod(): MediaPeriodHolder? {
    val currentPlaying = playing ?: return null
    if (currentPlaying === reading) {
      reading = currentPlaying.next
    }
    currentPlaying.release()
    length--
    if (length == 0) {
      loading = null
      oldFrontPeriodUid = currentPlaying.uid
      oldFrontPeriodWindowSequenceNumber = currentPlaying.info.id.windowSequenceNumber
    }
    playing = currentPlaying.next
    notifyQueueUpdate()
    return playing
  }

  /**
   * Removes all period holders after the given period holder. This process may also remove the
   * currently reading period holder. If that is the case, the reading period holder is set to be
   * the same as the playing period holder at the front of the queue.
   *
   * @param mediaPeriodHolder The media period holder that shall be the new end of the queue.
   * @return Whether the reading period has been removed.
   */
  fun removeAfter(mediaPeriodHolder: MediaPeriodHolder): Boolean {
    var holder = mediaPeriodHolder
    Assertions.checkState(holder != null)
    if (holder == loading) {
      return false
    }
    var removedReading = false
    loading = holder
    while (holder.next != null) {
      holder = holder.next!!
      if (holder === reading) {
        reading = playing
        removedReading = true
      }
      holder.release()
      length--
    }
    loading!!.setNext(null)
    notifyQueueUpdate()
    return removedReading
  }

  /** Clears the queue. */
  fun clear() {
    if (length == 0) {
      return
    }
    val frontHolder = Assertions.checkStateNotNull(playing)!!
    oldFrontPeriodUid = frontHolder.uid
    oldFrontPeriodWindowSequenceNumber = frontHolder.info.id.windowSequenceNumber
    var front: MediaPeriodHolder? = frontHolder
    while (front != null) {
      front.release()
      front = front.next
    }
    playing = null
    loading = null
    reading = null
    length = 0
    notifyQueueUpdate()
  }

  /**
   * Updates media periods in the queue to take into account the latest timeline, and returns
   * whether the timeline change has been fully handled. If not, it is necessary to seek to the
   * current playback position. The method assumes that the first media period in the queue is still
   * consistent with the new timeline.
   *
   * @param timeline The new timeline.
   * @param rendererPositionUs The current renderer position in microseconds.
   * @param maxRendererReadPositionUs The maximum renderer position up to which renderers have read
   *     the current reading media period in microseconds, or [C.TIME_END_OF_SOURCE] if they
   *     have read to the end.
   * @return Whether the timeline change has been handled completely.
   */
  fun updateQueuedPeriods(
      timeline: Timeline,
      rendererPositionUs: Long,
      maxRendererReadPositionUs: Long
  ): Boolean {
    var previousPeriodHolder: MediaPeriodHolder? = null
    var periodHolder = playing
    while (periodHolder != null) {
      val oldPeriodInfo = periodHolder.info

      val newPeriodInfo =
          if (previousPeriodHolder == null) {
            getUpdatedMediaPeriodInfo(timeline, oldPeriodInfo)
          } else {
            val following = getFollowingMediaPeriodInfo(timeline, previousPeriodHolder, rendererPositionUs)
                ?: return !removeAfter(previousPeriodHolder)
            if (!canKeepMediaPeriodHolder(oldPeriodInfo, following)) {
              return !removeAfter(previousPeriodHolder)
            }
            following
          }

      periodHolder.info =
          newPeriodInfo.copyWithRequestedContentPositionUs(
              oldPeriodInfo.requestedContentPositionUs)

      if (!areDurationsCompatible(oldPeriodInfo.durationUs, newPeriodInfo.durationUs)) {
        periodHolder.updateClipping()
        val newDurationInRendererTime =
            if (newPeriodInfo.durationUs == C.TIME_UNSET) {
              Long.MAX_VALUE
            } else {
              periodHolder.toRendererTime(newPeriodInfo.durationUs)
            }
        val isReadingAndReadBeyondNewDuration =
            periodHolder === reading &&
                !periodHolder.info.isFollowedByTransitionToSameStream &&
                (maxRendererReadPositionUs == C.TIME_END_OF_SOURCE ||
                    maxRendererReadPositionUs >= newDurationInRendererTime)
        val readingPeriodRemoved = removeAfter(periodHolder)
        return !readingPeriodRemoved && !isReadingAndReadBeyondNewDuration
      }

      previousPeriodHolder = periodHolder
      periodHolder = periodHolder.next
    }
    return true
  }

  /**
   * Returns new media period info based on specified `mediaPeriodInfo` but taking into
   * account the current timeline. This method must only be called if the period is still part of
   * the current timeline.
   *
   * @param timeline The current timeline used to update the media period.
   * @param info Media period info for a media period based on an old timeline.
   * @return The updated media period info for the current timeline.
   */
  fun getUpdatedMediaPeriodInfo(timeline: Timeline, info: MediaPeriodInfo): MediaPeriodInfo {
    val id = info.id
    val isLastInPeriod = isLastInPeriod(id)
    val isLastInWindow = isLastInWindow(timeline, id)
    val isLastInTimeline = isLastInTimeline(timeline, id, isLastInPeriod)
    timeline.getPeriodByUid(info.id.periodUid, period)
    val endPositionUs =
        if (id.isAd || id.nextAdGroupIndex == C.INDEX_UNSET) {
          C.TIME_UNSET
        } else {
          period.getAdGroupTimeUs(id.nextAdGroupIndex)
        }
    val durationUs =
        if (id.isAd) {
          period.getAdDurationUs(id.adGroupIndex, id.adIndexInAdGroup)
        } else if (endPositionUs == C.TIME_UNSET || endPositionUs == C.TIME_END_OF_SOURCE) {
          period.durationUs
        } else {
          endPositionUs
        }
    val isFollowedByTransitionToSameStream =
        if (id.isAd) {
          period.isServerSideInsertedAdGroup(id.adGroupIndex)
        } else {
          id.nextAdGroupIndex != C.INDEX_UNSET &&
              period.isServerSideInsertedAdGroup(id.nextAdGroupIndex)
        }
    return MediaPeriodInfo(
        id,
        info.startPositionUs,
        info.requestedContentPositionUs,
        endPositionUs,
        durationUs,
        isFollowedByTransitionToSameStream,
        isLastInPeriod,
        isLastInWindow,
        isLastInTimeline)
  }

  /**
   * Resolves the specified timeline period and position to a [MediaPeriodId] that should be
   * played, returning an identifier for an ad group if one needs to be played before the specified
   * position, or an identifier for a content media period if not.
   *
   * @param timeline The timeline the period is part of.
   * @param periodUid The uid of the timeline period to play.
   * @param positionUs The next content position in the period to play.
   * @return The identifier for the first media period to play, taking into account unplayed ads.
   */
  fun resolveMediaPeriodIdForAds(
      timeline: Timeline,
      periodUid: Any,
      positionUs: Long
  ): MediaPeriodId {
    val windowSequenceNumber = resolvePeriodIndexToWindowSequenceNumber(timeline, periodUid)
    return resolveMediaPeriodIdForAds(
        timeline, periodUid, positionUs, windowSequenceNumber, window, period)
  }

  /**
   * Resolves the specified timeline period and position to a [MediaPeriodId] that should be
   * played after a period position change, returning an identifier for an ad group if one needs to
   * be played before the specified position, or an identifier for a content media period if not.
   *
   * @param timeline The timeline the period is part of.
   * @param periodUid The uid of the timeline period to play.
   * @param positionUs The next content position in the period to play.
   * @return The identifier for the first media period to play, taking into account unplayed ads.
   */
  fun resolveMediaPeriodIdForAdsAfterPeriodPositionChange(
      timeline: Timeline,
      periodUid: Any,
      positionUs: Long
  ): MediaPeriodId {
    val windowSequenceNumber = resolvePeriodIndexToWindowSequenceNumber(timeline, periodUid)
    timeline.getPeriodByUid(periodUid, period)
    timeline.getWindow(period.windowIndex, window)
    var periodUidToPlay = periodUid
    var seenAdPeriod = false
    for (i in timeline.getIndexOfPeriod(periodUid) downTo window.firstPeriodIndex) {
      timeline.getPeriod(i, period, /* setIds= */ true)
      val isAdPeriod = period.adGroupCount > 0
      seenAdPeriod = seenAdPeriod || isAdPeriod
      if (period.getAdGroupIndexForPositionUs(period.durationUs) != C.INDEX_UNSET) {
        periodUidToPlay = Assertions.checkNotNull(period.uid)!!
      }
      if (seenAdPeriod && (!isAdPeriod || period.durationUs != 0L)) {
        break
      }
    }
    return resolveMediaPeriodIdForAds(
        timeline, periodUidToPlay, positionUs, windowSequenceNumber, window, period)
  }

  private fun notifyQueueUpdate() {
    val builder = ImmutableList.builder<MediaPeriodId>()
    var p = playing
    while (p != null) {
      builder.add(p.info.id)
      p = p.next
    }
    val readingPeriodId = reading?.info?.id
    analyticsCollectorHandler.post {
      analyticsCollector.updateMediaPeriodQueueInfo(builder.build(), readingPeriodId)
    }
  }

  private fun resolvePeriodIndexToWindowSequenceNumber(timeline: Timeline, periodUid: Any): Long {
    val windowIndex = timeline.getPeriodByUid(periodUid, period)!!.windowIndex
    if (oldFrontPeriodUid != null) {
      val oldFrontPeriodIndex = timeline.getIndexOfPeriod(oldFrontPeriodUid!!)
      if (oldFrontPeriodIndex != C.INDEX_UNSET) {
        val oldFrontWindowIndex = timeline.getPeriod(oldFrontPeriodIndex, period).windowIndex
        if (oldFrontWindowIndex == windowIndex) {
          return oldFrontPeriodWindowSequenceNumber
        }
      }
    }
    var mediaPeriodHolder = playing
    while (mediaPeriodHolder != null) {
      if (mediaPeriodHolder.uid == periodUid) {
        return mediaPeriodHolder.info.id.windowSequenceNumber
      }
      mediaPeriodHolder = mediaPeriodHolder.next
    }
    mediaPeriodHolder = playing
    while (mediaPeriodHolder != null) {
      val indexOfHolderInTimeline = timeline.getIndexOfPeriod(mediaPeriodHolder.uid)
      if (indexOfHolderInTimeline != C.INDEX_UNSET) {
        val holderWindowIndex = timeline.getPeriod(indexOfHolderInTimeline, period).windowIndex
        if (holderWindowIndex == windowIndex) {
          return mediaPeriodHolder.info.id.windowSequenceNumber
        }
      }
      mediaPeriodHolder = mediaPeriodHolder.next
    }
    val windowSequenceNumber = nextWindowSequenceNumber++
    if (playing == null) {
      oldFrontPeriodUid = periodUid
      oldFrontPeriodWindowSequenceNumber = windowSequenceNumber
    }
    return windowSequenceNumber
  }

  private fun canKeepMediaPeriodHolder(oldInfo: MediaPeriodInfo, newInfo: MediaPeriodInfo): Boolean {
    return oldInfo.startPositionUs == newInfo.startPositionUs && oldInfo.id == newInfo.id
  }

  private fun areDurationsCompatible(previousDurationUs: Long, newDurationUs: Long): Boolean {
    return previousDurationUs == C.TIME_UNSET || previousDurationUs == newDurationUs
  }

  private fun updateForPlaybackModeChange(timeline: Timeline): Boolean {
    var lastValidPeriodHolder = playing ?: return true
    var currentPeriodIndex = timeline.getIndexOfPeriod(lastValidPeriodHolder.uid)
    while (true) {
      val nextPeriodIndex =
          timeline.getNextPeriodIndex(
              currentPeriodIndex, period, window, repeatMode, shuffleModeEnabled)
      while (lastValidPeriodHolder.next != null &&
          !lastValidPeriodHolder.info.isLastInTimelinePeriod) {
        lastValidPeriodHolder = lastValidPeriodHolder.next!!
      }

      val nextMediaPeriodHolder = lastValidPeriodHolder.next ?: break
      if (nextPeriodIndex == C.INDEX_UNSET) {
        break
      }
      val nextPeriodHolderPeriodIndex = timeline.getIndexOfPeriod(nextMediaPeriodHolder.uid)
      if (nextPeriodHolderPeriodIndex != nextPeriodIndex) {
        break
      }
      lastValidPeriodHolder = nextMediaPeriodHolder
      currentPeriodIndex = nextPeriodIndex
    }

    val readingPeriodRemoved = removeAfter(lastValidPeriodHolder)
    lastValidPeriodHolder.info = getUpdatedMediaPeriodInfo(timeline, lastValidPeriodHolder.info)
    return !readingPeriodRemoved
  }

  private fun getFirstMediaPeriodInfo(playbackInfo: PlaybackInfo): MediaPeriodInfo? {
    return getMediaPeriodInfo(
        playbackInfo.timeline,
        playbackInfo.periodId,
        playbackInfo.requestedContentPositionUs,
        playbackInfo.positionUs)
  }

  private fun getFollowingMediaPeriodInfo(
      timeline: Timeline,
      mediaPeriodHolder: MediaPeriodHolder,
      rendererPositionUs: Long
  ): MediaPeriodInfo? {
    val mediaPeriodInfo = mediaPeriodHolder.info
    val bufferedDurationUs =
        mediaPeriodHolder.rendererOffset + mediaPeriodInfo.durationUs - rendererPositionUs
    if (mediaPeriodInfo.isLastInTimelinePeriod) {
      val currentPeriodIndex = timeline.getIndexOfPeriod(mediaPeriodInfo.id.periodUid)
      val nextPeriodIndex =
          timeline.getNextPeriodIndex(
              currentPeriodIndex, period, window, repeatMode, shuffleModeEnabled)
      if (nextPeriodIndex == C.INDEX_UNSET) {
        return null
      }
      var startPositionUs: Long = 0
      var contentPositionUs: Long = 0
      val nextWindowIndex =
          timeline.getPeriod(nextPeriodIndex, period, /* setIds= */ true).windowIndex
      var nextPeriodUid: Any = Assertions.checkNotNull(period.uid)!!
      var windowSequenceNumber = mediaPeriodInfo.id.windowSequenceNumber
      if (timeline.getWindow(nextWindowIndex, window).firstPeriodIndex == nextPeriodIndex) {
        contentPositionUs = C.TIME_UNSET
        val defaultPositionUs =
            timeline.getPeriodPositionUs(
                window,
                period,
                nextWindowIndex,
                /* windowPositionUs= */ C.TIME_UNSET,
                /* defaultPositionProjectionUs= */ max(0L, bufferedDurationUs))
                ?: return null
        nextPeriodUid = defaultPositionUs.first!!
        startPositionUs = defaultPositionUs.second
        val nextMediaPeriodHolder = mediaPeriodHolder.next
        windowSequenceNumber = if (nextMediaPeriodHolder != null && nextMediaPeriodHolder.uid == nextPeriodUid) {
          nextMediaPeriodHolder.info.id.windowSequenceNumber
        } else {
          nextWindowSequenceNumber++
        }
      }

      val periodId =
          resolveMediaPeriodIdForAds(
              timeline, nextPeriodUid, startPositionUs, windowSequenceNumber, window, period)
      if (contentPositionUs != C.TIME_UNSET && mediaPeriodInfo.requestedContentPositionUs != C.TIME_UNSET) {
        val isPrecedingPeriodAnAd =
            timeline.getPeriodByUid(mediaPeriodInfo.id.periodUid, period)!!.adGroupCount > 0 &&
                period.isServerSideInsertedAdGroup(period.removedAdGroupCount)
        if (periodId.isAd && isPrecedingPeriodAnAd) {
          contentPositionUs = mediaPeriodInfo.requestedContentPositionUs
        } else if (isPrecedingPeriodAnAd) {
          startPositionUs = mediaPeriodInfo.requestedContentPositionUs
        }
      }
      return getMediaPeriodInfo(timeline, periodId, contentPositionUs, startPositionUs)
    }

    val currentPeriodId = mediaPeriodInfo.id
    timeline.getPeriodByUid(currentPeriodId.periodUid, period)
    if (currentPeriodId.isAd) {
      val adGroupIndex = currentPeriodId.adGroupIndex
      val adCountInCurrentAdGroup = period.getAdCountInAdGroup(adGroupIndex)
      if (adCountInCurrentAdGroup == C.LENGTH_UNSET) {
        return null
      }
      val nextAdIndexInAdGroup =
          period.getNextAdIndexToPlay(adGroupIndex, currentPeriodId.adIndexInAdGroup)
      return if (nextAdIndexInAdGroup < adCountInCurrentAdGroup) {
        getMediaPeriodInfoForAd(
            timeline,
            currentPeriodId.periodUid,
            adGroupIndex,
            nextAdIndexInAdGroup,
            mediaPeriodInfo.requestedContentPositionUs,
            currentPeriodId.windowSequenceNumber)
      } else {
        var startPositionUs = mediaPeriodInfo.requestedContentPositionUs
        if (startPositionUs == C.TIME_UNSET) {
          val defaultPositionUs =
              timeline.getPeriodPositionUs(
                  window,
                  period,
                  period.windowIndex,
                  /* windowPositionUs= */ C.TIME_UNSET,
                  /* defaultPositionProjectionUs= */ max(0L, bufferedDurationUs))
                  ?: return null
          startPositionUs = defaultPositionUs.second
        }
        val minStartPositionUs =
            getMinStartPositionAfterAdGroupUs(
                timeline, currentPeriodId.periodUid, currentPeriodId.adGroupIndex)
        getMediaPeriodInfoForContent(
            timeline,
            currentPeriodId.periodUid,
            max(minStartPositionUs, startPositionUs),
            mediaPeriodInfo.requestedContentPositionUs,
            currentPeriodId.windowSequenceNumber)
      }
    } else {
      val adIndexInAdGroup = period.getFirstAdIndexToPlay(currentPeriodId.nextAdGroupIndex)
      val isPlayedServerSideInsertedAd =
          period.isServerSideInsertedAdGroup(currentPeriodId.nextAdGroupIndex) &&
              period.getAdState(currentPeriodId.nextAdGroupIndex, adIndexInAdGroup) == AdPlaybackState.AD_STATE_PLAYED
      if (adIndexInAdGroup == period.getAdCountInAdGroup(currentPeriodId.nextAdGroupIndex) ||
          isPlayedServerSideInsertedAd) {
        val startPositionUs =
            getMinStartPositionAfterAdGroupUs(
                timeline, currentPeriodId.periodUid, currentPeriodId.nextAdGroupIndex)
        return getMediaPeriodInfoForContent(
            timeline,
            currentPeriodId.periodUid,
            startPositionUs,
            /* requestedContentPositionUs= */ mediaPeriodInfo.durationUs,
            currentPeriodId.windowSequenceNumber)
      }
      return getMediaPeriodInfoForAd(
          timeline,
          currentPeriodId.periodUid,
          currentPeriodId.nextAdGroupIndex,
          adIndexInAdGroup,
          /* contentPositionUs= */ mediaPeriodInfo.durationUs,
          currentPeriodId.windowSequenceNumber)
    }
  }

  private fun getMediaPeriodInfo(
      timeline: Timeline,
      id: MediaPeriodId,
      requestedContentPositionUs: Long,
      startPositionUs: Long
  ): MediaPeriodInfo {
    timeline.getPeriodByUid(id.periodUid, period)
    return if (id.isAd) {
      getMediaPeriodInfoForAd(
          timeline,
          id.periodUid,
          id.adGroupIndex,
          id.adIndexInAdGroup,
          requestedContentPositionUs,
          id.windowSequenceNumber)
    } else {
      getMediaPeriodInfoForContent(
          timeline,
          id.periodUid,
          startPositionUs,
          requestedContentPositionUs,
          id.windowSequenceNumber)
    }
  }

  private fun getMediaPeriodInfoForAd(
      timeline: Timeline,
      periodUid: Any,
      adGroupIndex: Int,
      adIndexInAdGroup: Int,
      contentPositionUs: Long,
      windowSequenceNumber: Long
  ): MediaPeriodInfo {
    val id = MediaPeriodId(periodUid, adGroupIndex, adIndexInAdGroup, windowSequenceNumber)
    val durationUs =
        timeline
            .getPeriodByUid(id.periodUid, period)!!
            .getAdDurationUs(id.adGroupIndex, id.adIndexInAdGroup)
    var startPositionUs =
        if (adIndexInAdGroup == period.getFirstAdIndexToPlay(adGroupIndex)) {
          period.adResumePositionUs
        } else {
          0
        }
    val isFollowedByTransitionToSameStream = period.isServerSideInsertedAdGroup(id.adGroupIndex)
    if (durationUs != C.TIME_UNSET && startPositionUs >= durationUs) {
      startPositionUs = max(0L, durationUs - 1)
    }
    return MediaPeriodInfo(
        id,
        startPositionUs,
        contentPositionUs,
        /* endPositionUs= */ C.TIME_UNSET,
        durationUs,
        isFollowedByTransitionToSameStream,
        /* isLastInTimelinePeriod= */ false,
        /* isLastInTimelineWindow= */ false,
        /* isFinal= */ false)
  }

  private fun getMediaPeriodInfoForContent(
      timeline: Timeline,
      periodUid: Any,
      startPositionUs: Long,
      requestedContentPositionUs: Long,
      windowSequenceNumber: Long
  ): MediaPeriodInfo {
    timeline.getPeriodByUid(periodUid, period)
    var nextAdGroupIndex = period.getAdGroupIndexAfterPositionUs(startPositionUs)
    var clipPeriodAtContentDuration = false
    if (nextAdGroupIndex == C.INDEX_UNSET) {
      clipPeriodAtContentDuration =
          period.adGroupCount > 0 && period.isServerSideInsertedAdGroup(period.removedAdGroupCount)
    } else if (period.isServerSideInsertedAdGroup(nextAdGroupIndex) &&
        period.getAdGroupTimeUs(nextAdGroupIndex) == period.durationUs) {
      if (period.hasPlayedAdGroup(nextAdGroupIndex)) {
        nextAdGroupIndex = C.INDEX_UNSET
        clipPeriodAtContentDuration = true
      }
    }
    val id = MediaPeriodId(periodUid, windowSequenceNumber, nextAdGroupIndex)
    val isLastInPeriod = isLastInPeriod(id)
    val isLastInWindow = isLastInWindow(timeline, id)
    val isLastInTimeline = isLastInTimeline(timeline, id, isLastInPeriod)
    val isFollowedByTransitionToSameStream =
        nextAdGroupIndex != C.INDEX_UNSET && period.isServerSideInsertedAdGroup(nextAdGroupIndex)
    val endPositionUs =
        if (nextAdGroupIndex != C.INDEX_UNSET) {
          period.getAdGroupTimeUs(nextAdGroupIndex)
        } else if (clipPeriodAtContentDuration) {
          period.durationUs
        } else {
          C.TIME_UNSET
        }
    val durationUs =
        if (endPositionUs == C.TIME_UNSET || endPositionUs == C.TIME_END_OF_SOURCE) {
          period.durationUs
        } else {
          endPositionUs
        }
    var adjustedStartPositionUs = startPositionUs
    if (durationUs != C.TIME_UNSET && adjustedStartPositionUs >= durationUs) {
      val endAtLastFrame = isLastInTimeline || !clipPeriodAtContentDuration
      adjustedStartPositionUs = max(0L, durationUs - if (endAtLastFrame) 1 else 0)
    }
    return MediaPeriodInfo(
        id,
        adjustedStartPositionUs,
        requestedContentPositionUs,
        endPositionUs,
        durationUs,
        isFollowedByTransitionToSameStream,
        isLastInPeriod,
        isLastInWindow,
        isLastInTimeline)
  }

  private fun isLastInPeriod(id: MediaPeriodId): Boolean {
    return !id.isAd && id.nextAdGroupIndex == C.INDEX_UNSET
  }

  private fun isLastInWindow(timeline: Timeline, id: MediaPeriodId): Boolean {
    if (!isLastInPeriod(id)) {
      return false
    }
    val windowIndex = timeline.getPeriodByUid(id.periodUid, period)!!.windowIndex
    val periodIndex = timeline.getIndexOfPeriod(id.periodUid)
    return timeline.getWindow(windowIndex, window).lastPeriodIndex == periodIndex
  }

  private fun isLastInTimeline(
      timeline: Timeline,
      id: MediaPeriodId,
      isLastMediaPeriodInPeriod: Boolean
  ): Boolean {
    val periodIndex = timeline.getIndexOfPeriod(id.periodUid)
    val windowIndex = timeline.getPeriod(periodIndex, period).windowIndex
    return !timeline.getWindow(windowIndex, window).isDynamic &&
        timeline.isLastPeriod(periodIndex, period, window, repeatMode, shuffleModeEnabled) &&
        isLastMediaPeriodInPeriod
  }

  private fun getMinStartPositionAfterAdGroupUs(
      timeline: Timeline,
      periodUid: Any,
      adGroupIndex: Int
  ): Long {
    timeline.getPeriodByUid(periodUid, period)
    val startPositionUs = period.getAdGroupTimeUs(adGroupIndex)
    if (startPositionUs == C.TIME_END_OF_SOURCE) {
      return period.durationUs
    }
    return startPositionUs + period.getContentResumeOffsetUs(adGroupIndex)
  }

  companion object {
    /**
     * Initial renderer position offset used for the first item in the queue, in microseconds.
     */
    const val INITIAL_RENDERER_POSITION_OFFSET_US: Long = 1_000_000_000_000L

    /**
     * Limits the maximum number of periods to buffer ahead of the current playing period.
     */
    private const val MAXIMUM_BUFFER_AHEAD_PERIODS = 100

    private fun resolveMediaPeriodIdForAds(
        timeline: Timeline,
        periodUid: Any,
        positionUs: Long,
        windowSequenceNumber: Long,
        window: Timeline.Window,
        period: Timeline.Period
    ): MediaPeriodId {
      var currentPeriodUid = periodUid
      timeline.getPeriodByUid(currentPeriodUid, period)
      timeline.getWindow(period.windowIndex, window)
      var periodIndex = timeline.getIndexOfPeriod(currentPeriodUid)
      while (period.durationUs == 0L &&
          period.adGroupCount > 0 &&
          period.isServerSideInsertedAdGroup(period.removedAdGroupCount) &&
          period.getAdGroupIndexForPositionUs(0) == C.INDEX_UNSET &&
          periodIndex++ < window.lastPeriodIndex) {
        timeline.getPeriod(periodIndex, period, /* setIds= */ true)
        currentPeriodUid = Assertions.checkNotNull(period.uid)!!
      }
      timeline.getPeriodByUid(currentPeriodUid, period)
      val adGroupIndex = period.getAdGroupIndexForPositionUs(positionUs)
      return if (adGroupIndex == C.INDEX_UNSET) {
        val nextAdGroupIndex = period.getAdGroupIndexAfterPositionUs(positionUs)
        MediaPeriodId(currentPeriodUid, windowSequenceNumber, nextAdGroupIndex)
      } else {
        val adIndexInAdGroup = period.getFirstAdIndexToPlay(adGroupIndex)
        MediaPeriodId(currentPeriodUid, adGroupIndex, adIndexInAdGroup, windowSequenceNumber)
      }
    }
  }
}
