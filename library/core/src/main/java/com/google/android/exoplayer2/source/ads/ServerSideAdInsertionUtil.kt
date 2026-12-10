/*
 * Copyright 2021 The Android Open Source Project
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
package com.google.android.exoplayer2.source.ads

import androidx.annotation.CheckResult
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.source.MediaPeriodId
import com.google.android.exoplayer2.util.Util
import com.google.android.exoplayer2.util.Util.sum
import kotlin.math.max

/** A static utility class with methods to work with server-side inserted ads. */
object ServerSideAdInsertionUtil {

    /**
     * Adds a new server-side inserted ad group to an [AdPlaybackState].
     *
     * <p>If the first ad with a non-zero duration is not the first ad in the group, all ads before
     * that ad are marked as skipped.
     *
     * @param adPlaybackState The existing [AdPlaybackState].
     * @param fromPositionUs The position in the underlying server-side inserted ads stream at which
     *     the ad group starts, in microseconds.
     * @param contentResumeOffsetUs The timestamp offset which should be added to the content stream
     *     when resuming playback after the ad group. An offset of 0 collapses the ad group to a
     *     single insertion point, an offset of `toPositionUs-fromPositionUs` keeps the original
     *     stream timestamps after the ad group.
     * @param adDurationsUs The durations of the ads to be added to the group, in microseconds.
     * @return The updated [AdPlaybackState].
     */
    @JvmStatic
    @CheckResult
    fun addAdGroupToAdPlaybackState(
        adPlaybackState: AdPlaybackState,
        fromPositionUs: Long,
        contentResumeOffsetUs: Long,
        vararg adDurationsUs: Long,
    ): AdPlaybackState {
        var updatedAdPlaybackState = adPlaybackState
        val adGroupInsertionPositionUs =
            getMediaPeriodPositionUsForContent(
                fromPositionUs, /* nextAdGroupIndex= */ C.INDEX_UNSET, updatedAdPlaybackState,
            )
        var insertionIndex = updatedAdPlaybackState.removedAdGroupCount
        while (insertionIndex < updatedAdPlaybackState.adGroupCount &&
            updatedAdPlaybackState.getAdGroup(insertionIndex).timeUs != C.TIME_END_OF_SOURCE &&
            updatedAdPlaybackState.getAdGroup(insertionIndex).timeUs <= adGroupInsertionPositionUs
        ) {
            insertionIndex++
        }
        updatedAdPlaybackState =
            updatedAdPlaybackState
                .withNewAdGroup(insertionIndex, adGroupInsertionPositionUs)
                .withIsServerSideInserted(insertionIndex, /* isServerSideInserted= */ true)
                .withAdCount(insertionIndex, /* adCount= */ adDurationsUs.size)
                .withAdDurationsUs(insertionIndex, *adDurationsUs)
                .withContentResumeOffsetUs(insertionIndex, contentResumeOffsetUs)
        var adIndex = 0
        while (adIndex < adDurationsUs.size && adDurationsUs[adIndex] == 0L) {
            updatedAdPlaybackState =
                updatedAdPlaybackState.withSkippedAd(insertionIndex, /* adIndexInAdGroup= */ adIndex++)
        }
        return correctFollowingAdGroupTimes(
            updatedAdPlaybackState, insertionIndex, sum(*adDurationsUs), contentResumeOffsetUs,
        )
    }

    /**
     * Returns the position in the underlying server-side inserted ads stream for the current playback
     * position in the [Player].
     *
     * @param player The [Player].
     * @param adPlaybackState The [AdPlaybackState] defining the ad groups.
     * @return The position in the underlying server-side inserted ads stream, in microseconds, or
     *     [C.TIME_UNSET] if it can't be determined.
     */
    @JvmStatic
    fun getStreamPositionUs(player: Player, adPlaybackState: AdPlaybackState): Long {
        val timeline = player.getCurrentTimeline() ?: return C.TIME_UNSET
        if (timeline.isEmpty) {
            return C.TIME_UNSET
        }
        val period = timeline.getPeriod(player.getCurrentPeriodIndex(), Timeline.Period())
        if (!Util.areEqual(period.adsId, adPlaybackState.adsId)) {
            return C.TIME_UNSET
        }
        if (player.isPlayingAd()) {
            val adGroupIndex = player.getCurrentAdGroupIndex()
            val adIndexInAdGroup = player.getCurrentAdIndexInAdGroup()
            val adPositionUs = Util.msToUs(player.getCurrentPosition())
            return getStreamPositionUsForAd(
                adPositionUs, adGroupIndex, adIndexInAdGroup, adPlaybackState,
            )
        }
        val periodPositionUs =
            Util.msToUs(player.getCurrentPosition()) - period.positionInWindowUs
        return getStreamPositionUsForContent(
            periodPositionUs, /* nextAdGroupIndex= */ C.INDEX_UNSET, adPlaybackState,
        )
    }

    /**
     * Returns the position in the underlying server-side inserted ads stream for a position in a
     * [MediaPeriod][com.google.android.exoplayer2.source.MediaPeriod].
     *
     * @param positionUs The position in the [MediaPeriod][com.google.android.exoplayer2.source.MediaPeriod], in microseconds.
     * @param mediaPeriodId The [MediaPeriodId] of the [MediaPeriod][com.google.android.exoplayer2.source.MediaPeriod].
     * @param adPlaybackState The [AdPlaybackState] defining the ad groups.
     * @return The position in the underlying server-side inserted ads stream, in microseconds.
     */
    @JvmStatic
    fun getStreamPositionUs(
        positionUs: Long,
        mediaPeriodId: MediaPeriodId,
        adPlaybackState: AdPlaybackState,
    ): Long {
        return if (mediaPeriodId.isAd) {
            getStreamPositionUsForAd(
                positionUs, mediaPeriodId.adGroupIndex, mediaPeriodId.adIndexInAdGroup, adPlaybackState,
            )
        } else {
            getStreamPositionUsForContent(
                positionUs, mediaPeriodId.nextAdGroupIndex, adPlaybackState,
            )
        }
    }

    /**
     * Returns the position in a [MediaPeriod][com.google.android.exoplayer2.source.MediaPeriod] for a position in the underlying server-side
     * inserted ads stream.
     *
     * @param positionUs The position in the underlying server-side inserted ads stream, in
     *     microseconds.
     * @param mediaPeriodId The [MediaPeriodId] of the [MediaPeriod][com.google.android.exoplayer2.source.MediaPeriod].
     * @param adPlaybackState The [AdPlaybackState] defining the ad groups.
     * @return The position in the [MediaPeriod][com.google.android.exoplayer2.source.MediaPeriod], in microseconds.
     */
    @JvmStatic
    fun getMediaPeriodPositionUs(
        positionUs: Long,
        mediaPeriodId: MediaPeriodId,
        adPlaybackState: AdPlaybackState,
    ): Long {
        return if (mediaPeriodId.isAd) {
            getMediaPeriodPositionUsForAd(
                positionUs, mediaPeriodId.adGroupIndex, mediaPeriodId.adIndexInAdGroup, adPlaybackState,
            )
        } else {
            getMediaPeriodPositionUsForContent(
                positionUs, mediaPeriodId.nextAdGroupIndex, adPlaybackState,
            )
        }
    }

    /**
     * Returns the position in the underlying server-side inserted ads stream for a position in an ad
     * [MediaPeriod][com.google.android.exoplayer2.source.MediaPeriod].
     *
     * @param positionUs The position in the ad [MediaPeriod][com.google.android.exoplayer2.source.MediaPeriod], in microseconds.
     * @param adGroupIndex The ad group index of the ad.
     * @param adIndexInAdGroup The index of the ad in the ad group.
     * @param adPlaybackState The [AdPlaybackState] defining the ad groups.
     * @return The position in the underlying server-side inserted ads stream, in microseconds.
     */
    @JvmStatic
    fun getStreamPositionUsForAd(
        positionUs: Long,
        adGroupIndex: Int,
        adIndexInAdGroup: Int,
        adPlaybackState: AdPlaybackState,
    ): Long {
        var calculatedPositionUs = positionUs
        val currentAdGroup = adPlaybackState.getAdGroup(adGroupIndex)
        calculatedPositionUs += currentAdGroup.timeUs
        for (i in adPlaybackState.removedAdGroupCount until adGroupIndex) {
            val adGroup = adPlaybackState.getAdGroup(i)
            for (j in 0 until getAdCountInGroup(adPlaybackState, /* adGroupIndex= */ i)) {
                calculatedPositionUs += adGroup.durationsUs[j]
            }
            calculatedPositionUs -= adGroup.contentResumeOffsetUs
        }
        if (adIndexInAdGroup < getAdCountInGroup(adPlaybackState, adGroupIndex)) {
            for (i in 0 until adIndexInAdGroup) {
                calculatedPositionUs += currentAdGroup.durationsUs[i]
            }
        }
        return calculatedPositionUs
    }

    /**
     * Returns the position in an ad [MediaPeriod][com.google.android.exoplayer2.source.MediaPeriod] for a position in the underlying server-side
     * inserted ads stream.
     *
     * @param positionUs The position in the underlying server-side inserted ads stream, in
     *     microseconds.
     * @param adGroupIndex The ad group index of the ad.
     * @param adIndexInAdGroup The index of the ad in the ad group.
     * @param adPlaybackState The [AdPlaybackState] defining the ad groups.
     * @return The position in the ad [MediaPeriod][com.google.android.exoplayer2.source.MediaPeriod], in microseconds.
     */
    @JvmStatic
    fun getMediaPeriodPositionUsForAd(
        positionUs: Long,
        adGroupIndex: Int,
        adIndexInAdGroup: Int,
        adPlaybackState: AdPlaybackState,
    ): Long {
        var calculatedPositionUs = positionUs
        val currentAdGroup = adPlaybackState.getAdGroup(adGroupIndex)
        calculatedPositionUs -= currentAdGroup.timeUs
        for (i in adPlaybackState.removedAdGroupCount until adGroupIndex) {
            val adGroup = adPlaybackState.getAdGroup(i)
            for (j in 0 until getAdCountInGroup(adPlaybackState, /* adGroupIndex= */ i)) {
                calculatedPositionUs -= adGroup.durationsUs[j]
            }
            calculatedPositionUs += adGroup.contentResumeOffsetUs
        }
        if (adIndexInAdGroup < getAdCountInGroup(adPlaybackState, adGroupIndex)) {
            for (i in 0 until adIndexInAdGroup) {
                calculatedPositionUs -= currentAdGroup.durationsUs[i]
            }
        }
        return calculatedPositionUs
    }

    /**
     * Returns the position in the underlying server-side inserted ads stream for a position in a
     * content [MediaPeriod][com.google.android.exoplayer2.source.MediaPeriod].
     *
     * @param positionUs The position in the content [MediaPeriod][com.google.android.exoplayer2.source.MediaPeriod], in microseconds.
     * @param nextAdGroupIndex The next ad group index after the content, or [C.INDEX_UNSET] if
     *     there is no following ad group. Ad groups from this index are not used to adjust the
     *     position.
     * @param adPlaybackState The [AdPlaybackState] defining the ad groups.
     * @return The position in the underlying server-side inserted ads stream, in microseconds.
     */
    @JvmStatic
    fun getStreamPositionUsForContent(
        positionUs: Long,
        nextAdGroupIndex: Int,
        adPlaybackState: AdPlaybackState,
    ): Long {
        var totalAdDurationBeforePositionUs = 0L
        var limitAdGroupIndex = nextAdGroupIndex
        if (limitAdGroupIndex == C.INDEX_UNSET) {
            limitAdGroupIndex = adPlaybackState.adGroupCount
        }
        for (i in adPlaybackState.removedAdGroupCount until limitAdGroupIndex) {
            val adGroup = adPlaybackState.getAdGroup(i)
            if (adGroup.timeUs == C.TIME_END_OF_SOURCE || adGroup.timeUs > positionUs) {
                break
            }
            val adGroupStreamStartPositionUs = adGroup.timeUs + totalAdDurationBeforePositionUs
            for (j in 0 until getAdCountInGroup(adPlaybackState, /* adGroupIndex= */ i)) {
                totalAdDurationBeforePositionUs += adGroup.durationsUs[j]
            }
            totalAdDurationBeforePositionUs -= adGroup.contentResumeOffsetUs
            val adGroupResumePositionUs = adGroup.timeUs + adGroup.contentResumeOffsetUs
            if (adGroupResumePositionUs > positionUs) {
                return max(adGroupStreamStartPositionUs, positionUs + totalAdDurationBeforePositionUs)
            }
        }
        return positionUs + totalAdDurationBeforePositionUs
    }

    /**
     * Returns the position in a content [MediaPeriod][com.google.android.exoplayer2.source.MediaPeriod] for a position in the underlying
     * server-side inserted ads stream.
     *
     * @param positionUs The position in the underlying server-side inserted ads stream, in
     *     microseconds.
     * @param nextAdGroupIndex The next ad group index after the content, or [C.INDEX_UNSET] if
     *     there is no following ad group. Ad groups from this index are not used to adjust the
     *     position.
     * @param adPlaybackState The [AdPlaybackState] defining the ad groups.
     * @return The position in the content [MediaPeriod][com.google.android.exoplayer2.source.MediaPeriod], in microseconds.
     */
    @JvmStatic
    fun getMediaPeriodPositionUsForContent(
        positionUs: Long,
        nextAdGroupIndex: Int,
        adPlaybackState: AdPlaybackState,
    ): Long {
        var totalAdDurationBeforePositionUs = 0L
        var limitAdGroupIndex = nextAdGroupIndex
        if (limitAdGroupIndex == C.INDEX_UNSET) {
            limitAdGroupIndex = adPlaybackState.adGroupCount
        }
        for (i in adPlaybackState.removedAdGroupCount until limitAdGroupIndex) {
            val adGroup = adPlaybackState.getAdGroup(i)
            if (adGroup.timeUs == C.TIME_END_OF_SOURCE ||
                adGroup.timeUs > positionUs - totalAdDurationBeforePositionUs
            ) {
                break
            }
            for (j in 0 until getAdCountInGroup(adPlaybackState, /* adGroupIndex= */ i)) {
                totalAdDurationBeforePositionUs += adGroup.durationsUs[j]
            }
            totalAdDurationBeforePositionUs -= adGroup.contentResumeOffsetUs
            val adGroupResumePositionUs = adGroup.timeUs + adGroup.contentResumeOffsetUs
            if (adGroupResumePositionUs > positionUs - totalAdDurationBeforePositionUs) {
                return max(adGroup.timeUs, positionUs - totalAdDurationBeforePositionUs)
            }
        }
        return positionUs - totalAdDurationBeforePositionUs
    }

    /**
     * Returns the number of ads in an ad group, treating an unknown number as zero ads.
     *
     * @param adPlaybackState The [AdPlaybackState].
     * @param adGroupIndex The index of the ad group.
     * @return The number of ads in the ad group.
     */
    @JvmStatic
    fun getAdCountInGroup(adPlaybackState: AdPlaybackState, adGroupIndex: Int): Int {
        val adGroup = adPlaybackState.getAdGroup(adGroupIndex)
        return if (adGroup.count == C.LENGTH_UNSET) 0 else adGroup.count
    }

    private fun correctFollowingAdGroupTimes(
        adPlaybackState: AdPlaybackState,
        adGroupInsertionIndex: Int,
        insertedAdDurationUs: Long,
        addedContentResumeOffsetUs: Long,
    ): AdPlaybackState {
        var updatedAdPlaybackState = adPlaybackState
        val followingAdGroupTimeUsOffset = -insertedAdDurationUs + addedContentResumeOffsetUs
        for (i in adGroupInsertionIndex + 1 until updatedAdPlaybackState.adGroupCount) {
            val adGroupTimeUs = updatedAdPlaybackState.getAdGroup(i).timeUs
            if (adGroupTimeUs != C.TIME_END_OF_SOURCE) {
                updatedAdPlaybackState =
                    updatedAdPlaybackState.withAdGroupTimeUs(
                        /* adGroupIndex= */ i, adGroupTimeUs + followingAdGroupTimeUsOffset,
                    )
            }
        }
        return updatedAdPlaybackState
    }
}
