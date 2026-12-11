/*
 * Copyright (C) 2019 The Android Open Source Project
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
import com.google.android.exoplayer2.analytics.AnalyticsCollector
import com.google.android.exoplayer2.analytics.PlayerId
import com.google.android.exoplayer2.drm.DrmSession
import com.google.android.exoplayer2.drm.DrmSessionEventListener
import com.google.android.exoplayer2.source.LoadEventInfo
import com.google.android.exoplayer2.source.MaskingMediaPeriod
import com.google.android.exoplayer2.source.MaskingMediaSource
import com.google.android.exoplayer2.source.MediaLoadData
import com.google.android.exoplayer2.source.MediaPeriod
import com.google.android.exoplayer2.source.MediaSource
import com.google.android.exoplayer2.source.MediaSourceEventListener
import com.google.android.exoplayer2.source.ShuffleOrder
import com.google.android.exoplayer2.source.ShuffleOrder.DefaultShuffleOrder
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.upstream.TransferListener
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.Util
import java.io.IOException
import java.util.ArrayList
import java.util.HashMap
import java.util.HashSet
import java.util.IdentityHashMap

/**
 * Concatenates multiple [MediaSource]s. The list of [MediaSource]s can be modified
 * during playback. It is valid for the same [MediaSource] instance to be present more than
 * once in the playlist.
 *
 * <p>With the exception of the constructor, all methods are called on the playback thread.
 */
internal class MediaSourceList(
    private val mediaSourceListInfoListener: MediaSourceListInfoRefreshListener,
    analyticsCollector: AnalyticsCollector,
    analyticsCollectorHandler: Handler,
    private val playerId: PlayerId
) {

    /** Listener for source events. */
    interface MediaSourceListInfoRefreshListener {
        /**
         * Called when the timeline of a media item has changed and a new timeline that reflects the
         * current playlist state needs to be created by calling [createTimeline].
         *
         * <p>Called on the playback thread.
         */
        fun onPlaylistUpdateRequested()
    }

    private val mediaSourceHolders: MutableList<MediaSourceHolder> = ArrayList()
    private val mediaSourceByMediaPeriod: IdentityHashMap<MediaPeriod, MediaSourceHolder> =
        IdentityHashMap()
    private val mediaSourceByUid: MutableMap<Any, MediaSourceHolder> = HashMap()
    private val mediaSourceEventDispatcher: MediaSourceEventListener.EventDispatcher =
        MediaSourceEventListener.EventDispatcher()
    private val drmEventDispatcher: DrmSessionEventListener.EventDispatcher =
        DrmSessionEventListener.EventDispatcher()
    private val childSources: MutableMap<MediaSourceHolder, MediaSourceAndListener> = HashMap()
    private val enabledMediaSourceHolders: MutableSet<MediaSourceHolder> = HashSet()

    private var shuffleOrder: ShuffleOrder = DefaultShuffleOrder(0)
    var isPrepared: Boolean = false
        private set

    private var mediaTransferListener: TransferListener? = null

    init {
        mediaSourceEventDispatcher.addEventListener(analyticsCollectorHandler, analyticsCollector)
        drmEventDispatcher.addEventListener(analyticsCollectorHandler, analyticsCollector)
    }

    /**
     * Sets the media sources replacing any sources previously contained in the playlist.
     *
     * @param holders The list of [MediaSourceHolder]s to set.
     * @param shuffleOrder The new shuffle order.
     * @return The new [Timeline].
     */
    fun setMediaSources(holders: List<MediaSourceHolder>, shuffleOrder: ShuffleOrder): Timeline {
        removeMediaSourcesInternal(/* fromIndex= */ 0, /* toIndex= */ mediaSourceHolders.size)
        return addMediaSources(/* index= */ mediaSourceHolders.size, holders, shuffleOrder)
    }

    /**
     * Adds multiple [MediaSourceHolder]s to the playlist.
     *
     * @param index The index at which the new [MediaSourceHolder]s will be inserted. This index
     *     must be in the range of 0 &lt;= index &lt;= [size].
     * @param holders A list of [MediaSourceHolder]s to be added.
     * @param shuffleOrder The new shuffle order.
     * @return The new [Timeline].
     */
    fun addMediaSources(
        index: Int, holders: List<MediaSourceHolder>, shuffleOrder: ShuffleOrder
    ): Timeline {
        if (holders.isNotEmpty()) {
            this.shuffleOrder = shuffleOrder
            for (insertionIndex in index until index + holders.size) {
                val holder = holders[insertionIndex - index]
                if (insertionIndex > 0) {
                    val previousHolder = mediaSourceHolders[insertionIndex - 1]
                    val previousTimeline = previousHolder.mediaSource.timeline
                    holder.reset(/* firstWindowIndexInChild= */ previousHolder.firstWindowIndexInChild + previousTimeline.windowCount
                    )
                } else {
                    holder.reset(/* firstWindowIndexInChild= */ 0)
                }
                val newTimeline = holder.mediaSource.timeline
                correctOffsets(/* startIndex= */ insertionIndex,/* windowOffsetUpdate= */
                    newTimeline.windowCount
                )
                mediaSourceHolders.add(insertionIndex, holder)
                mediaSourceByUid[holder.uid] = holder
                if (isPrepared) {
                    prepareChildSource(holder)
                    if (mediaSourceByMediaPeriod.isEmpty()) {
                        enabledMediaSourceHolders.add(holder)
                    } else {
                        disableChildSource(holder)
                    }
                }
            }
        }
        return createTimeline()
    }

    /**
     * Removes a range of [MediaSourceHolder]s from the playlist, by specifying an initial index
     * (included) and a final index (excluded).
     *
     * @param fromIndex The initial range index, pointing to the first media source that will be
     *     removed. This index must be in the range of 0 &lt;= index &lt;= [size].
     * @param toIndex The final range index, pointing to the first media source that will be left
     *     untouched. This index must be in the range of 0 &lt;= index &lt;= [size].
     * @param shuffleOrder The new shuffle order.
     * @return The new [Timeline].
     */
    fun removeMediaSourceRange(fromIndex: Int, toIndex: Int, shuffleOrder: ShuffleOrder): Timeline {
        Assertions.checkArgument(fromIndex in 0..toIndex && toIndex <= size)
        this.shuffleOrder = shuffleOrder
        removeMediaSourcesInternal(fromIndex, toIndex)
        return createTimeline()
    }

    /**
     * Moves an existing media source within the playlist.
     *
     * @param currentIndex The current index of the media source in the playlist.
     * @param newIndex The target index of the media source in the playlist.
     * @param shuffleOrder The new shuffle order.
     * @return The new [Timeline].
     */
    fun moveMediaSource(currentIndex: Int, newIndex: Int, shuffleOrder: ShuffleOrder): Timeline {
        return moveMediaSourceRange(currentIndex, currentIndex + 1, newIndex, shuffleOrder)
    }

    /**
     * Moves a range of media sources within the playlist.
     *
     * @param fromIndex The initial range index.
     * @param toIndex The final range index.
     * @param newFromIndex The target index of the first media source.
     * @param shuffleOrder The new shuffle order.
     * @return The new [Timeline].
     */
    fun moveMediaSourceRange(
        fromIndex: Int, toIndex: Int, newFromIndex: Int, shuffleOrder: ShuffleOrder
    ): Timeline {
        Assertions.checkArgument(
            fromIndex in 0..toIndex && toIndex <= size && newFromIndex >= 0
        )
        this.shuffleOrder = shuffleOrder
        if (fromIndex == toIndex || fromIndex == newFromIndex) {
            return createTimeline()
        }
        val startIndex = Math.min(fromIndex, newFromIndex)
        val newEndIndex = newFromIndex + (toIndex - fromIndex) - 1
        val endIndex = Math.max(newEndIndex, toIndex - 1)
        var windowOffset = mediaSourceHolders[startIndex].firstWindowIndexInChild
        Util.moveItems(mediaSourceHolders, fromIndex, toIndex, newFromIndex)
        for (i in startIndex..endIndex) {
            val holder = mediaSourceHolders[i]
            holder.firstWindowIndexInChild = windowOffset
            windowOffset += holder.mediaSource.timeline.windowCount
        }
        return createTimeline()
    }

    /** Clears the playlist. */
    fun clear(shuffleOrder: ShuffleOrder?): Timeline {
        this.shuffleOrder = shuffleOrder ?: this.shuffleOrder.cloneAndClear()
        removeMediaSourcesInternal(/* fromIndex= */ 0, /* toIndex= */ size)
        return createTimeline()
    }

    /** Returns the number of media sources in the playlist. */
    val size: Int
        get() = mediaSourceHolders.size

    /**
     * Sets a new shuffle order to use when shuffling the child media sources.
     *
     * @param shuffleOrder A [ShuffleOrder].
     */
    fun setShuffleOrder(shuffleOrder: ShuffleOrder): Timeline {
        var newShuffleOrder = shuffleOrder
        val currentSize = size
        if (newShuffleOrder.getLength() != currentSize) {
            newShuffleOrder = newShuffleOrder.cloneAndClear()
                .cloneAndInsert(/* insertionIndex= */ 0, /* insertionCount= */ currentSize)
        }
        this.shuffleOrder = newShuffleOrder
        return createTimeline()
    }

    /** Prepares the playlist. */
    fun prepare(mediaTransferListener: TransferListener?) {
        Assertions.checkState(!isPrepared)
        this.mediaTransferListener = mediaTransferListener
        for (i in mediaSourceHolders.indices) {
            val mediaSourceHolder = mediaSourceHolders[i]
            prepareChildSource(mediaSourceHolder)
            enabledMediaSourceHolders.add(mediaSourceHolder)
        }
        isPrepared = true
    }

    /**
     * Returns a new [MediaPeriod] identified by [id].
     *
     * @param id The identifier of the period.
     * @param allocator An [Allocator] from which to obtain media buffer allocations.
     * @param startPositionUs The expected start position, in microseconds.
     * @return A new [MediaPeriod].
     */
    fun createPeriod(
        id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long
    ): MediaPeriod {
        val mediaSourceHolderUid = getMediaSourceHolderUid(id.periodUid)
        val childMediaPeriodId = id.copyWithPeriodUid(getChildPeriodUid(id.periodUid))
        val holder = Assertions.checkNotNull(mediaSourceByUid[mediaSourceHolderUid])!!
        enableMediaSource(holder)
        holder.activeMediaPeriodIds.add(childMediaPeriodId)
        val mediaPeriod =
            holder.mediaSource.createPeriod(childMediaPeriodId, allocator, startPositionUs)
        mediaSourceByMediaPeriod[mediaPeriod] = holder
        disableUnusedMediaSources()
        return mediaPeriod
    }

    /**
     * Releases the period.
     *
     * @param mediaPeriod The period to release.
     */
    fun releasePeriod(mediaPeriod: MediaPeriod) {
        val holder = Assertions.checkNotNull(mediaSourceByMediaPeriod.remove(mediaPeriod))!!
        holder.mediaSource.releasePeriod(mediaPeriod)
        holder.activeMediaPeriodIds.remove((mediaPeriod as MaskingMediaPeriod).id)
        if (mediaSourceByMediaPeriod.isNotEmpty()) {
            disableUnusedMediaSources()
        }
        maybeReleaseChildSource(holder)
    }

    /** Releases the playlist. */
    fun release() {
        for (childSource in childSources.values) {
            try {
                childSource.mediaSource.releaseSource(childSource.caller)
            } catch (e: RuntimeException) {
                Log.e(TAG, "Failed to release child source.", e)
            }
            childSource.mediaSource.removeEventListener(childSource.eventListener)
            childSource.mediaSource.removeDrmEventListener(childSource.eventListener)
        }
        childSources.clear()
        enabledMediaSourceHolders.clear()
        isPrepared = false
    }

    /** Creates a timeline reflecting the current state of the playlist. */
    fun createTimeline(): Timeline {
        if (mediaSourceHolders.isEmpty()) {
            return Timeline.EMPTY
        }
        var windowOffset = 0
        for (i in mediaSourceHolders.indices) {
            val mediaSourceHolder = mediaSourceHolders[i]
            mediaSourceHolder.firstWindowIndexInChild = windowOffset
            windowOffset += mediaSourceHolder.mediaSource.timeline.windowCount
        }
        return PlaylistTimeline(mediaSourceHolders, shuffleOrder)
    }

    private fun enableMediaSource(mediaSourceHolder: MediaSourceHolder) {
        enabledMediaSourceHolders.add(mediaSourceHolder)
        val enabledChild = childSources[mediaSourceHolder]
        enabledChild?.mediaSource?.enable(enabledChild.caller)
    }

    private fun disableUnusedMediaSources() {
        val iterator = enabledMediaSourceHolders.iterator()
        while (iterator.hasNext()) {
            val holder = iterator.next()
            if (holder.activeMediaPeriodIds.isEmpty()) {
                disableChildSource(holder)
                iterator.remove()
            }
        }
    }

    private fun disableChildSource(holder: MediaSourceHolder) {
        val disabledChild = childSources[holder]
        disabledChild?.mediaSource?.disable(disabledChild.caller)
    }

    private fun removeMediaSourcesInternal(fromIndex: Int, toIndex: Int) {
        for (index in toIndex - 1 downTo fromIndex) {
            val holder = mediaSourceHolders.removeAt(index)
            mediaSourceByUid.remove(holder.uid)
            val oldTimeline = holder.mediaSource.timeline
            correctOffsets(/* startIndex= */ index, /* windowOffsetUpdate= */
                -oldTimeline.windowCount
            )
            holder.isRemoved = true
            if (isPrepared) {
                maybeReleaseChildSource(holder)
            }
        }
    }

    private fun correctOffsets(startIndex: Int, windowOffsetUpdate: Int) {
        for (i in startIndex until mediaSourceHolders.size) {
            val mediaSourceHolder = mediaSourceHolders[i]
            mediaSourceHolder.firstWindowIndexInChild += windowOffsetUpdate
        }
    }

    private fun prepareChildSource(holder: MediaSourceHolder) {
        val mediaSource = holder.mediaSource
        val caller = object : MediaSource.MediaSourceCaller {
            override fun onSourceInfoRefreshed(source: MediaSource?, timeline: Timeline?) {
                mediaSourceListInfoListener.onPlaylistUpdateRequested()
            }
        }
        val eventListener = ForwardingEventListener(holder)
        childSources[holder] = MediaSourceAndListener(mediaSource, caller, eventListener)
        mediaSource.addEventListener(Util.createHandlerForCurrentOrMainLooper(), eventListener)
        mediaSource.addDrmEventListener(Util.createHandlerForCurrentOrMainLooper(), eventListener)
        mediaSource.prepareSource(caller, mediaTransferListener, playerId)
    }

    private fun maybeReleaseChildSource(mediaSourceHolder: MediaSourceHolder) {
        if (mediaSourceHolder.isRemoved && mediaSourceHolder.activeMediaPeriodIds.isEmpty()) {
            val removedChild = Assertions.checkNotNull(childSources.remove(mediaSourceHolder))!!
            removedChild.mediaSource.releaseSource(removedChild.caller)
            removedChild.mediaSource.removeEventListener(removedChild.eventListener)
            removedChild.mediaSource.removeDrmEventListener(removedChild.eventListener)
            enabledMediaSourceHolders.remove(mediaSourceHolder)
        }
    }

    /** Data class to hold playlist media sources together with meta data needed to process them. */
    class MediaSourceHolder(
        mediaSource: MediaSource, useLazyPreparation: Boolean
    ) : MediaSourceInfoHolder {

        @JvmField
        val mediaSource: MaskingMediaSource = MaskingMediaSource(mediaSource, useLazyPreparation)

        @JvmField
        val uid: Any = Any()

        @JvmField
        val activeMediaPeriodIds: MutableList<MediaSource.MediaPeriodId> = ArrayList()

        @JvmField
        var firstWindowIndexInChild: Int = 0

        @JvmField
        var isRemoved: Boolean = false

        fun reset(firstWindowIndexInChild: Int) {
            this.firstWindowIndexInChild = firstWindowIndexInChild
            this.isRemoved = false
            this.activeMediaPeriodIds.clear()
        }

        override fun getUid(): Any = uid

        override fun getTimeline(): Timeline = mediaSource.timeline
    }

    private class MediaSourceAndListener(
        val mediaSource: MediaSource,
        val caller: MediaSource.MediaSourceCaller,
        val eventListener: ForwardingEventListener
    )

    private inner class ForwardingEventListener(
        private val id: MediaSourceHolder
    ) : MediaSourceEventListener, DrmSessionEventListener {

        private var mediaSourceEventDispatcher: MediaSourceEventListener.EventDispatcher =
            this@MediaSourceList.mediaSourceEventDispatcher
        private var drmEventDispatcher: DrmSessionEventListener.EventDispatcher =
            this@MediaSourceList.drmEventDispatcher

        override fun onLoadStarted(
            windowIndex: Int,
            mediaPeriodId: MediaSource.MediaPeriodId?,
            loadEventInfo: LoadEventInfo?,
            mediaLoadData: MediaLoadData?
        ) {
            if (maybeUpdateEventDispatcher(
                    windowIndex, mediaPeriodId
                ) && loadEventInfo != null && mediaLoadData != null
            ) {
                mediaSourceEventDispatcher.loadStarted(loadEventInfo, mediaLoadData)
            }
        }

        override fun onLoadCompleted(
            windowIndex: Int,
            mediaPeriodId: MediaSource.MediaPeriodId?,
            loadEventInfo: LoadEventInfo?,
            mediaLoadData: MediaLoadData?
        ) {
            if (maybeUpdateEventDispatcher(
                    windowIndex, mediaPeriodId
                ) && loadEventInfo != null && mediaLoadData != null
            ) {
                mediaSourceEventDispatcher.loadCompleted(loadEventInfo, mediaLoadData)
            }
        }

        override fun onLoadCanceled(
            windowIndex: Int,
            mediaPeriodId: MediaSource.MediaPeriodId?,
            loadEventInfo: LoadEventInfo?,
            mediaLoadData: MediaLoadData?
        ) {
            if (maybeUpdateEventDispatcher(
                    windowIndex, mediaPeriodId
                ) && loadEventInfo != null && mediaLoadData != null
            ) {
                mediaSourceEventDispatcher.loadCanceled(loadEventInfo, mediaLoadData)
            }
        }

        override fun onLoadError(
            windowIndex: Int,
            mediaPeriodId: MediaSource.MediaPeriodId?,
            loadEventInfo: LoadEventInfo?,
            mediaLoadData: MediaLoadData?,
            error: IOException?,
            wasCanceled: Boolean
        ) {
            if (maybeUpdateEventDispatcher(
                    windowIndex, mediaPeriodId
                ) && loadEventInfo != null && mediaLoadData != null && error != null
            ) {
                mediaSourceEventDispatcher.loadError(
                    loadEventInfo, mediaLoadData, error, wasCanceled
                )
            }
        }

        override fun onUpstreamDiscarded(
            windowIndex: Int,
            mediaPeriodId: MediaSource.MediaPeriodId?,
            mediaLoadData: MediaLoadData?
        ) {
            if (maybeUpdateEventDispatcher(windowIndex, mediaPeriodId) && mediaLoadData != null) {
                mediaSourceEventDispatcher.upstreamDiscarded(mediaLoadData)
            }
        }

        override fun onDownstreamFormatChanged(
            windowIndex: Int,
            mediaPeriodId: MediaSource.MediaPeriodId?,
            mediaLoadData: MediaLoadData?
        ) {
            if (maybeUpdateEventDispatcher(windowIndex, mediaPeriodId) && mediaLoadData != null) {
                mediaSourceEventDispatcher.downstreamFormatChanged(mediaLoadData)
            }
        }

        override fun onDrmSessionAcquired(
            windowIndex: Int,
            mediaPeriodId: MediaSource.MediaPeriodId?,
            @DrmSession.State state: Int
        ) {
            if (maybeUpdateEventDispatcher(windowIndex, mediaPeriodId)) {
                drmEventDispatcher.drmSessionAcquired(state)
            }
        }

        override fun onDrmKeysLoaded(
            windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?
        ) {
            if (maybeUpdateEventDispatcher(windowIndex, mediaPeriodId)) {
                drmEventDispatcher.drmKeysLoaded()
            }
        }

        override fun onDrmSessionManagerError(
            windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?, error: Exception?
        ) {
            if (maybeUpdateEventDispatcher(windowIndex, mediaPeriodId) && error != null) {
                drmEventDispatcher.drmSessionManagerError(error)
            }
        }

        override fun onDrmKeysRestored(
            windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?
        ) {
            if (maybeUpdateEventDispatcher(windowIndex, mediaPeriodId)) {
                drmEventDispatcher.drmKeysRestored()
            }
        }

        override fun onDrmKeysRemoved(
            windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?
        ) {
            if (maybeUpdateEventDispatcher(windowIndex, mediaPeriodId)) {
                drmEventDispatcher.drmKeysRemoved()
            }
        }

        override fun onDrmSessionReleased(
            windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?
        ) {
            if (maybeUpdateEventDispatcher(windowIndex, mediaPeriodId)) {
                drmEventDispatcher.drmSessionReleased()
            }
        }

        private fun maybeUpdateEventDispatcher(
            childWindowIndex: Int, childMediaPeriodId: MediaSource.MediaPeriodId?
        ): Boolean {
            var mediaPeriodId: MediaSource.MediaPeriodId? = null
            if (childMediaPeriodId != null) {
                mediaPeriodId = getMediaPeriodIdForChildMediaPeriodId(id, childMediaPeriodId)
                if (mediaPeriodId == null) {
                    return false
                }
            }
            val windowIndex = getWindowIndexForChildWindowIndex(id, childWindowIndex)
            if (mediaSourceEventDispatcher.windowIndex != windowIndex || !Util.areEqual(
                    mediaSourceEventDispatcher.mediaPeriodId, mediaPeriodId
                )
            ) {
                mediaSourceEventDispatcher =
                    this@MediaSourceList.mediaSourceEventDispatcher.withParameters(
                        windowIndex, mediaPeriodId, /* mediaTimeOffsetMs= */ 0L
                    )
            }
            if (drmEventDispatcher.windowIndex != windowIndex || !Util.areEqual(
                    drmEventDispatcher.mediaPeriodId, mediaPeriodId
                )
            ) {
                val newDispatcher = this@MediaSourceList.drmEventDispatcher.withParameters(
                    windowIndex, mediaPeriodId
                )
                if (newDispatcher != null) {
                    drmEventDispatcher = newDispatcher
                }
            }
            return true
        }
    }

    companion object {
        private const val TAG = "MediaSourceList"

        private fun getMediaPeriodIdForChildMediaPeriodId(
            mediaSourceHolder: MediaSourceHolder, mediaPeriodId: MediaSource.MediaPeriodId
        ): MediaSource.MediaPeriodId? {
            for (i in mediaSourceHolder.activeMediaPeriodIds.indices) {
                if (mediaSourceHolder.activeMediaPeriodIds[i].windowSequenceNumber == mediaPeriodId.windowSequenceNumber) {
                    val periodUid = getPeriodUid(mediaSourceHolder, mediaPeriodId.periodUid)
                    return mediaPeriodId.copyWithPeriodUid(periodUid)
                }
            }
            return null
        }

        private fun getWindowIndexForChildWindowIndex(
            mediaSourceHolder: MediaSourceHolder, windowIndex: Int
        ): Int {
            return windowIndex + mediaSourceHolder.firstWindowIndexInChild
        }

        private fun getMediaSourceHolderUid(periodUid: Any): Any {
            return AbstractConcatenatedTimeline.getChildTimelineUidFromConcatenatedUid(periodUid)
        }

        private fun getChildPeriodUid(periodUid: Any): Any {
            return AbstractConcatenatedTimeline.getChildPeriodUidFromConcatenatedUid(periodUid)
        }

        private fun getPeriodUid(holder: MediaSourceHolder, childPeriodUid: Any): Any {
            return AbstractConcatenatedTimeline.getConcatenatedUid(holder.uid, childPeriodUid)
        }
    }
}
