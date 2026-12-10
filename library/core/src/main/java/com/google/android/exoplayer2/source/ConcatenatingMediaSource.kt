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
package com.google.android.exoplayer2.source

import android.net.Uri
import android.os.Handler
import android.os.Message
import androidx.annotation.GuardedBy
import com.google.android.exoplayer2.AbstractConcatenatedTimeline
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.source.ShuffleOrder.DefaultShuffleOrder
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.upstream.TransferListener
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Util
import java.util.ArrayList
import java.util.Collections
import java.util.HashMap
import java.util.HashSet
import java.util.IdentityHashMap
import kotlin.math.max
import kotlin.math.min

/**
 * Concatenates multiple [MediaSource]s. The list of [MediaSource]s can be modified
 * during playback. It is valid for the same [MediaSource] instance to be present more than
 * once in the concatenation. Access to this class is thread-safe.
 */
class ConcatenatingMediaSource : CompositeMediaSource<ConcatenatingMediaSource.MediaSourceHolder> {

    @GuardedBy("this")
    private val mediaSourcesPublic: MutableList<MediaSourceHolder>

    @GuardedBy("this")
    private val pendingOnCompletionActions: MutableSet<HandlerAndRunnable>

    @GuardedBy("this")
    private var playbackThreadHandler: Handler? = null

    private val mediaSourceHolders: MutableList<MediaSourceHolder>
    private val mediaSourceByMediaPeriod: IdentityHashMap<MediaPeriod, MediaSourceHolder>
    private val mediaSourceByUid: MutableMap<Any, MediaSourceHolder>
    private val enabledMediaSourceHolders: MutableSet<MediaSourceHolder>
    private val isAtomic: Boolean
    private val useLazyPreparation: Boolean

    private var timelineUpdateScheduled: Boolean = false
    private var nextTimelineUpdateOnCompletionActions: MutableSet<HandlerAndRunnable>
    private var shuffleOrder: ShuffleOrder

    /**
     * @param mediaSources The [MediaSource]s to concatenate. It is valid for the same [MediaSource]
     * instance to be present more than once in the array.
     */
    constructor(vararg mediaSources: MediaSource) : this(/* isAtomic= */ false, *mediaSources)

    /**
     * @param isAtomic Whether the concatenating media source will be treated as atomic, i.e., treated
     * as a single item for repeating and shuffling.
     * @param mediaSources The [MediaSource]s to concatenate. It is valid for the same [MediaSource]
     * instance to be present more than once in the array.
     */
    constructor(isAtomic: Boolean, vararg mediaSources: MediaSource) : this(
        isAtomic,
        DefaultShuffleOrder(0),
        *mediaSources,
    )

    /**
     * @param isAtomic Whether the concatenating media source will be treated as atomic, i.e., treated
     * as a single item for repeating and shuffling.
     * @param shuffleOrder The [ShuffleOrder] to use when shuffling the child media sources.
     * @param mediaSources The [MediaSource]s to concatenate. It is valid for the same [MediaSource]
     * instance to be present more than once in the array.
     */
    constructor(
        isAtomic: Boolean,
        shuffleOrder: ShuffleOrder,
        vararg mediaSources: MediaSource,
    ) : this(isAtomic, /* useLazyPreparation= */ false, shuffleOrder, *mediaSources)

    /**
     * @param isAtomic Whether the concatenating media source will be treated as atomic, i.e., treated
     * as a single item for repeating and shuffling.
     * @param useLazyPreparation Whether playlist items are prepared lazily. If false, all manifest
     * loads and other initial preparation steps happen immediately. If true, these initial
     * preparations are triggered only when the player starts buffering the media.
     * @param shuffleOrder The [ShuffleOrder] to use when shuffling the child media sources.
     * @param mediaSources The [MediaSource]s to concatenate. It is valid for the same [MediaSource]
     * instance to be present more than once in the array.
     */
    constructor(
        isAtomic: Boolean,
        useLazyPreparation: Boolean,
        shuffleOrder: ShuffleOrder,
        vararg mediaSources: MediaSource,
    ) {
        for (mediaSource in mediaSources) {
            checkNotNull(mediaSource)
        }
        this.shuffleOrder = if (shuffleOrder.getLength() > 0) shuffleOrder.cloneAndClear() else shuffleOrder
        this.mediaSourceByMediaPeriod = IdentityHashMap()
        this.mediaSourceByUid = HashMap()
        this.mediaSourcesPublic = ArrayList()
        this.mediaSourceHolders = ArrayList()
        this.nextTimelineUpdateOnCompletionActions = HashSet()
        this.pendingOnCompletionActions = HashSet()
        this.enabledMediaSourceHolders = HashSet()
        this.isAtomic = isAtomic
        this.useLazyPreparation = useLazyPreparation
        addMediaSources(listOf(*mediaSources))
    }

    @Synchronized
    override fun getInitialTimeline(): Timeline {
        val order =
            if (shuffleOrder.getLength() != mediaSourcesPublic.size) {
                shuffleOrder
                    .cloneAndClear()
                    .cloneAndInsert(/* insertionIndex= */ 0, /* insertionCount= */ mediaSourcesPublic.size)
            } else {
                shuffleOrder
            }
        return ConcatenatedTimeline(mediaSourcesPublic, order, isAtomic)
    }

    override fun isSingleWindow(): Boolean {
        return false
    }

    /**
     * Appends a [MediaSource] to the playlist.
     *
     * @param mediaSource The [MediaSource] to be added to the list.
     */
    @Synchronized
    fun addMediaSource(mediaSource: MediaSource) {
        addMediaSource(mediaSourcesPublic.size, mediaSource)
    }

    /**
     * Appends a [MediaSource] to the playlist and executes a custom action on completion.
     *
     * @param mediaSource The [MediaSource] to be added to the list.
     * @param handler The [Handler] to run `onCompletionAction`.
     * @param onCompletionAction A [Runnable] which is executed immediately after the media
     * source has been added to the playlist.
     */
    @Synchronized
    fun addMediaSource(
        mediaSource: MediaSource,
        handler: Handler,
        onCompletionAction: Runnable,
    ) {
        addMediaSource(mediaSourcesPublic.size, mediaSource, handler, onCompletionAction)
    }

    /**
     * Adds a [MediaSource] to the playlist.
     *
     * @param index The index at which the new [MediaSource] will be inserted. This index must
     * be in the range of 0 <= index <= [getSize].
     * @param mediaSource The [MediaSource] to be added to the list.
     */
    @Synchronized
    fun addMediaSource(index: Int, mediaSource: MediaSource) {
        addPublicMediaSources(
            index,
            Collections.singletonList(mediaSource),
            /* handler= */ null,
            /* onCompletionAction= */ null,
        )
    }

    /**
     * Adds a [MediaSource] to the playlist and executes a custom action on completion.
     *
     * @param index The index at which the new [MediaSource] will be inserted. This index must
     * be in the range of 0 <= index <= [getSize].
     * @param mediaSource The [MediaSource] to be added to the list.
     * @param handler The [Handler] to run `onCompletionAction`.
     * @param onCompletionAction A [Runnable] which is executed immediately after the media
     * source has been added to the playlist.
     */
    @Synchronized
    fun addMediaSource(
        index: Int,
        mediaSource: MediaSource,
        handler: Handler,
        onCompletionAction: Runnable,
    ) {
        addPublicMediaSources(
            index, Collections.singletonList(mediaSource), handler, onCompletionAction,
        )
    }

    /**
     * Appends multiple [MediaSource]s to the playlist.
     *
     * @param mediaSources A collection of [MediaSource]s to be added to the list. The media
     * sources are added in the order in which they appear in this collection.
     */
    @Synchronized
    fun addMediaSources(mediaSources: Collection<MediaSource>) {
        addPublicMediaSources(
            mediaSourcesPublic.size,
            mediaSources,
            /* handler= */ null,
            /* onCompletionAction= */ null,
        )
    }

    /**
     * Appends multiple [MediaSource]s to the playlist and executes a custom action on
     * completion.
     *
     * @param mediaSources A collection of [MediaSource]s to be added to the list. The media
     * sources are added in the order in which they appear in this collection.
     * @param handler The [Handler] to run `onCompletionAction`.
     * @param onCompletionAction A [Runnable] which is executed immediately after the media
     * sources have been added to the playlist.
     */
    @Synchronized
    fun addMediaSources(
        mediaSources: Collection<MediaSource>,
        handler: Handler,
        onCompletionAction: Runnable,
    ) {
        addPublicMediaSources(mediaSourcesPublic.size, mediaSources, handler, onCompletionAction)
    }

    /**
     * Adds multiple [MediaSource]s to the playlist.
     *
     * @param index The index at which the new [MediaSource]s will be inserted. This index must
     * be in the range of 0 <= index <= [getSize].
     * @param mediaSources A collection of [MediaSource]s to be added to the list. The media
     * sources are added in the order in which they appear in this collection.
     */
    @Synchronized
    fun addMediaSources(index: Int, mediaSources: Collection<MediaSource>) {
        addPublicMediaSources(index, mediaSources, /* handler= */ null, /* onCompletionAction= */ null)
    }

    /**
     * Adds multiple [MediaSource]s to the playlist and executes a custom action on completion.
     *
     * @param index The index at which the new [MediaSource]s will be inserted. This index must
     * be in the range of 0 <= index <= [getSize].
     * @param mediaSources A collection of [MediaSource]s to be added to the list. The media
     * sources are added in the order in which they appear in this collection.
     * @param handler The [Handler] to run `onCompletionAction`.
     * @param onCompletionAction A [Runnable] which is executed immediately after the media
     * sources have been added to the playlist.
     */
    @Synchronized
    fun addMediaSources(
        index: Int,
        mediaSources: Collection<MediaSource>,
        handler: Handler,
        onCompletionAction: Runnable,
    ) {
        addPublicMediaSources(index, mediaSources, handler, onCompletionAction)
    }

    /**
     * Removes a [MediaSource] from the playlist.
     *
     * @param index The index at which the media source will be removed. This index must be in the
     * range of 0 <= index < [getSize].
     * @return The removed [MediaSource].
     */
    @Synchronized
    fun removeMediaSource(index: Int): MediaSource {
        val removedMediaSource = getMediaSource(index)
        removePublicMediaSources(index, index + 1, /* handler= */ null, /* onCompletionAction= */ null)
        return removedMediaSource
    }

    /**
     * Removes a [MediaSource] from the playlist and executes a custom action on completion.
     *
     * @param index The index at which the media source will be removed. This index must be in the
     * range of 0 <= index < [getSize].
     * @param handler The [Handler] to run `onCompletionAction`.
     * @param onCompletionAction A [Runnable] which is executed immediately after the media
     * source has been removed from the playlist.
     * @return The removed [MediaSource].
     */
    @Synchronized
    fun removeMediaSource(
        index: Int,
        handler: Handler,
        onCompletionAction: Runnable,
    ): MediaSource {
        val removedMediaSource = getMediaSource(index)
        removePublicMediaSources(index, index + 1, handler, onCompletionAction)
        return removedMediaSource
    }

    /**
     * Removes a range of [MediaSource]s from the playlist, by specifying an initial index
     * (included) and a final index (excluded).
     *
     * @param fromIndex The initial range index, pointing to the first media source that will be
     * removed. This index must be in the range of 0 <= index <= [getSize].
     * @param toIndex The final range index, pointing to the first media source that will be left
     * untouched. This index must be in the range of 0 <= index <= [getSize].
     * @throws IndexOutOfBoundsException When the range is malformed.
     */
    @Synchronized
    fun removeMediaSourceRange(fromIndex: Int, toIndex: Int) {
        removePublicMediaSources(
            fromIndex, toIndex, /* handler= */ null, /* onCompletionAction= */ null,
        )
    }

    /**
     * Removes a range of [MediaSource]s from the playlist, by specifying an initial index
     * (included) and a final index (excluded), and executes a custom action on completion.
     *
     * @param fromIndex The initial range index, pointing to the first media source that will be
     * removed. This index must be in the range of 0 <= index <= [getSize].
     * @param toIndex The final range index, pointing to the first media source that will be left
     * untouched. This index must be in the range of 0 <= index <= [getSize].
     * @param handler The [Handler] to run `onCompletionAction`.
     * @param onCompletionAction A [Runnable] which is executed immediately after the media
     * source range has been removed from the playlist.
     * @throws IllegalArgumentException When the range is malformed.
     */
    @Synchronized
    fun removeMediaSourceRange(
        fromIndex: Int,
        toIndex: Int,
        handler: Handler,
        onCompletionAction: Runnable,
    ) {
        removePublicMediaSources(fromIndex, toIndex, handler, onCompletionAction)
    }

    /**
     * Moves an existing [MediaSource] within the playlist.
     *
     * @param currentIndex The current index of the media source in the playlist.
     * @param newIndex The target index of the media source in the playlist.
     */
    @Synchronized
    fun moveMediaSource(currentIndex: Int, newIndex: Int) {
        movePublicMediaSource(
            currentIndex, newIndex, /* handler= */ null, /* onCompletionAction= */ null,
        )
    }

    /**
     * Moves an existing [MediaSource] within the playlist and executes a custom action on
     * completion.
     *
     * @param currentIndex The current index of the media source in the playlist.
     * @param newIndex The target index of the media source in the playlist.
     * @param handler The [Handler] to run `onCompletionAction`.
     * @param onCompletionAction A [Runnable] which is executed immediately after the media
     * source has been moved.
     */
    @Synchronized
    fun moveMediaSource(
        currentIndex: Int,
        newIndex: Int,
        handler: Handler,
        onCompletionAction: Runnable,
    ) {
        movePublicMediaSource(currentIndex, newIndex, handler, onCompletionAction)
    }

    /** Clears the playlist. */
    @Synchronized
    fun clear() {
        removeMediaSourceRange(0, getSize())
    }

    /**
     * Clears the playlist and executes a custom action on completion.
     *
     * @param handler The [Handler] to run `onCompletionAction`.
     * @param onCompletionAction A [Runnable] which is executed immediately after the playlist
     * has been cleared.
     */
    @Synchronized
    fun clear(handler: Handler, onCompletionAction: Runnable) {
        removeMediaSourceRange(0, getSize(), handler, onCompletionAction)
    }

    /** Returns the number of media sources in the playlist. */
    @Synchronized
    fun getSize(): Int {
        return mediaSourcesPublic.size
    }

    /**
     * Returns the [MediaSource] at a specified index.
     *
     * @param index An index in the range of 0 <= index <= [getSize].
     * @return The [MediaSource] at this index.
     */
    @Synchronized
    fun getMediaSource(index: Int): MediaSource {
        return mediaSourcesPublic[index].mediaSource
    }

    /**
     * Sets a new shuffle order to use when shuffling the child media sources.
     *
     * @param shuffleOrder A [ShuffleOrder].
     */
    @Synchronized
    fun setShuffleOrder(shuffleOrder: ShuffleOrder) {
        setPublicShuffleOrder(shuffleOrder, /* handler= */ null, /* onCompletionAction= */ null)
    }

    /**
     * Sets a new shuffle order to use when shuffling the child media sources.
     *
     * @param shuffleOrder A [ShuffleOrder].
     * @param handler The [Handler] to run `onCompletionAction`.
     * @param onCompletionAction A [Runnable] which is executed immediately after the shuffle
     * order has been changed.
     */
    @Synchronized
    fun setShuffleOrder(
        shuffleOrder: ShuffleOrder,
        handler: Handler,
        onCompletionAction: Runnable,
    ) {
        setPublicShuffleOrder(shuffleOrder, handler, onCompletionAction)
    }

    override fun getMediaItem(): MediaItem {
        return EMPTY_MEDIA_ITEM
    }

    @Synchronized
    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        super.prepareSourceInternal(mediaTransferListener)
        playbackThreadHandler = Util.createHandlerForCurrentLooper { msg -> handleMessage(msg) }
        if (mediaSourcesPublic.isEmpty()) {
            updateTimelineAndScheduleOnCompletionActions()
        } else {
            shuffleOrder = shuffleOrder.cloneAndInsert(0, mediaSourcesPublic.size)
            addMediaSourcesInternal(0, mediaSourcesPublic)
            scheduleTimelineUpdate()
        }
    }

    @Suppress("MissingSuperCall")
    override fun enableInternal() {
        // Suppress enabling all child sources here as they can be lazily enabled when creating periods.
    }

    override fun createPeriod(
        id: MediaSource.MediaPeriodId?,
        allocator: Allocator?,
        startPositionUs: Long,
    ): MediaPeriod {
        val validId = id!!
        val validAllocator = allocator!!
        val mediaSourceHolderUid = getMediaSourceHolderUid(validId.periodUid)
        val childMediaPeriodId = validId.copyWithPeriodUid(getChildPeriodUid(validId.periodUid))
        var holder = mediaSourceByUid[mediaSourceHolderUid]
        if (holder == null) {
            holder = MediaSourceHolder(FakeMediaSource(), useLazyPreparation)
            holder.isRemoved = true
            prepareChildSource(holder, holder.mediaSource)
        }
        enableMediaSource(holder)
        holder.activeMediaPeriodIds.add(childMediaPeriodId)
        val mediaPeriod = holder.mediaSource.createPeriod(childMediaPeriodId, validAllocator, startPositionUs)
        mediaSourceByMediaPeriod[mediaPeriod] = holder
        disableUnusedMediaSources()
        return mediaPeriod
    }

    override fun releasePeriod(mediaPeriod: MediaPeriod?) {
        val validPeriod = checkNotNull(mediaPeriod)
        val holder = checkNotNull(mediaSourceByMediaPeriod.remove(validPeriod))!!
        holder.mediaSource.releasePeriod(validPeriod)
        holder.activeMediaPeriodIds.remove((validPeriod as MaskingMediaPeriod).id)
        if (mediaSourceByMediaPeriod.isNotEmpty()) {
            disableUnusedMediaSources()
        }
        maybeReleaseChildSource(holder)
    }

    override fun disableInternal() {
        super.disableInternal()
        enabledMediaSourceHolders.clear()
    }

    @Synchronized
    override fun releaseSourceInternal() {
        super.releaseSourceInternal()
        mediaSourceHolders.clear()
        enabledMediaSourceHolders.clear()
        mediaSourceByUid.clear()
        shuffleOrder = shuffleOrder.cloneAndClear()
        if (playbackThreadHandler != null) {
            playbackThreadHandler!!.removeCallbacksAndMessages(null)
            playbackThreadHandler = null
        }
        timelineUpdateScheduled = false
        nextTimelineUpdateOnCompletionActions.clear()
        dispatchOnCompletionActions(pendingOnCompletionActions)
    }

    override fun onChildSourceInfoRefreshed(
        childSourceId: MediaSourceHolder,
        mediaSource: MediaSource,
        newTimeline: Timeline,
    ) {
        updateMediaSourceInternal(childSourceId, newTimeline)
    }

    override fun getMediaPeriodIdForChildMediaPeriodId(
        childSourceId: MediaSourceHolder,
        mediaPeriodId: MediaSource.MediaPeriodId,
    ): MediaSource.MediaPeriodId? {
        for (i in childSourceId.activeMediaPeriodIds.indices) {
            if (childSourceId.activeMediaPeriodIds[i].windowSequenceNumber == mediaPeriodId.windowSequenceNumber) {
                val periodUid = getPeriodUid(childSourceId, mediaPeriodId.periodUid)
                return mediaPeriodId.copyWithPeriodUid(periodUid)
            }
        }
        return null
    }

    override fun getWindowIndexForChildWindowIndex(
        childSourceId: MediaSourceHolder,
        windowIndex: Int,
    ): Int {
        return windowIndex + childSourceId.firstWindowIndexInChild
    }

    @GuardedBy("this")
    private fun addPublicMediaSources(
        index: Int,
        mediaSources: Collection<MediaSource>,
        handler: Handler?,
        onCompletionAction: Runnable?,
    ) {
        Assertions.checkArgument((handler == null) == (onCompletionAction == null))
        val currentPlaybackThreadHandler = this.playbackThreadHandler
        for (mediaSource in mediaSources) {
            checkNotNull(mediaSource)
        }
        val holders = ArrayList<MediaSourceHolder>(mediaSources.size)
        for (mediaSource in mediaSources) {
            holders.add(MediaSourceHolder(mediaSource, useLazyPreparation))
        }
        mediaSourcesPublic.addAll(index, holders)
        if (currentPlaybackThreadHandler != null && mediaSources.isNotEmpty()) {
            val callbackAction = createOnCompletionAction(handler, onCompletionAction)
            currentPlaybackThreadHandler
                .obtainMessage(MSG_ADD, MessageData(index, holders as Collection<MediaSourceHolder>, callbackAction))
                .sendToTarget()
        } else if (onCompletionAction != null && handler != null) {
            handler.post(onCompletionAction)
        }
    }

    @GuardedBy("this")
    private fun removePublicMediaSources(
        fromIndex: Int,
        toIndex: Int,
        handler: Handler?,
        onCompletionAction: Runnable?,
    ) {
        Assertions.checkArgument((handler == null) == (onCompletionAction == null))
        val currentPlaybackThreadHandler = this.playbackThreadHandler
        Util.removeRange(mediaSourcesPublic, fromIndex, toIndex)
        if (currentPlaybackThreadHandler != null) {
            val callbackAction = createOnCompletionAction(handler, onCompletionAction)
            currentPlaybackThreadHandler
                .obtainMessage(MSG_REMOVE, MessageData(fromIndex, toIndex, callbackAction))
                .sendToTarget()
        } else if (onCompletionAction != null && handler != null) {
            handler.post(onCompletionAction)
        }
    }

    @GuardedBy("this")
    private fun movePublicMediaSource(
        currentIndex: Int,
        newIndex: Int,
        handler: Handler?,
        onCompletionAction: Runnable?,
    ) {
        Assertions.checkArgument((handler == null) == (onCompletionAction == null))
        val currentPlaybackThreadHandler = this.playbackThreadHandler
        mediaSourcesPublic.add(newIndex, mediaSourcesPublic.removeAt(currentIndex))
        if (currentPlaybackThreadHandler != null) {
            val callbackAction = createOnCompletionAction(handler, onCompletionAction)
            currentPlaybackThreadHandler
                .obtainMessage(MSG_MOVE, MessageData(currentIndex, newIndex, callbackAction))
                .sendToTarget()
        } else if (onCompletionAction != null && handler != null) {
            handler.post(onCompletionAction)
        }
    }

    @GuardedBy("this")
    private fun setPublicShuffleOrder(
        shuffleOrder: ShuffleOrder,
        handler: Handler?,
        onCompletionAction: Runnable?,
    ) {
        var newShuffleOrder = shuffleOrder
        Assertions.checkArgument((handler == null) == (onCompletionAction == null))
        val currentPlaybackThreadHandler = this.playbackThreadHandler
        if (currentPlaybackThreadHandler != null) {
            val size = getSize()
            if (newShuffleOrder.getLength() != size) {
                newShuffleOrder =
                    newShuffleOrder
                        .cloneAndClear()
                        .cloneAndInsert(/* insertionIndex= */ 0, /* insertionCount= */ size)
            }
            val callbackAction = createOnCompletionAction(handler, onCompletionAction)
            currentPlaybackThreadHandler
                .obtainMessage(
                    MSG_SET_SHUFFLE_ORDER,
                    MessageData(/* index= */ 0, newShuffleOrder, callbackAction),
                )
                .sendToTarget()
        } else {
            this.shuffleOrder =
                if (newShuffleOrder.getLength() > 0) newShuffleOrder.cloneAndClear() else newShuffleOrder
            if (onCompletionAction != null && handler != null) {
                handler.post(onCompletionAction)
            }
        }
    }

    @GuardedBy("this")
    private fun createOnCompletionAction(
        handler: Handler?,
        runnable: Runnable?,
    ): HandlerAndRunnable? {
        if (handler == null || runnable == null) {
            return null
        }
        val handlerAndRunnable = HandlerAndRunnable(handler, runnable)
        pendingOnCompletionActions.add(handlerAndRunnable)
        return handlerAndRunnable
    }

    private fun handleMessage(msg: Message): Boolean {
        switchHandlerMessage(msg)
        return true
    }

    @Suppress("UNCHECKED_CAST")
    private fun switchHandlerMessage(msg: Message) {
        when (msg.what) {
            MSG_ADD -> {
                val addMessage = Util.castNonNull(msg.obj) as MessageData<Collection<MediaSourceHolder>>
                shuffleOrder = shuffleOrder.cloneAndInsert(addMessage.index, addMessage.customData.size)
                addMediaSourcesInternal(addMessage.index, addMessage.customData)
                scheduleTimelineUpdate(addMessage.onCompletionAction)
            }
            MSG_REMOVE -> {
                val removeMessage = Util.castNonNull(msg.obj) as MessageData<Int>
                val fromIndex = removeMessage.index
                val toIndex = removeMessage.customData
                shuffleOrder = if (fromIndex == 0 && toIndex == shuffleOrder.getLength()) {
                    shuffleOrder.cloneAndClear()
                } else {
                    shuffleOrder.cloneAndRemove(fromIndex, toIndex)
                }
                for (index in toIndex - 1 downTo fromIndex) {
                    removeMediaSourceInternal(index)
                }
                scheduleTimelineUpdate(removeMessage.onCompletionAction)
            }
            MSG_MOVE -> {
                val moveMessage = Util.castNonNull(msg.obj) as MessageData<Int>
                shuffleOrder = shuffleOrder.cloneAndRemove(moveMessage.index, moveMessage.index + 1)
                shuffleOrder = shuffleOrder.cloneAndInsert(moveMessage.customData, 1)
                moveMediaSourceInternal(moveMessage.index, moveMessage.customData)
                scheduleTimelineUpdate(moveMessage.onCompletionAction)
            }
            MSG_SET_SHUFFLE_ORDER -> {
                val shuffleOrderMessage = Util.castNonNull(msg.obj) as MessageData<ShuffleOrder>
                shuffleOrder = shuffleOrderMessage.customData
                scheduleTimelineUpdate(shuffleOrderMessage.onCompletionAction)
            }
            MSG_UPDATE_TIMELINE -> {
                updateTimelineAndScheduleOnCompletionActions()
            }
            MSG_ON_COMPLETION -> {
                val actions = Util.castNonNull(msg.obj) as Set<HandlerAndRunnable>
                dispatchOnCompletionActions(actions)
            }
            else -> throw IllegalStateException()
        }
    }

    private fun scheduleTimelineUpdate() {
        scheduleTimelineUpdate(/* onCompletionAction= */ null)
    }

    private fun scheduleTimelineUpdate(onCompletionAction: HandlerAndRunnable?) {
        if (!timelineUpdateScheduled) {
            getPlaybackThreadHandlerOnPlaybackThread().obtainMessage(MSG_UPDATE_TIMELINE).sendToTarget()
            timelineUpdateScheduled = true
        }
        if (onCompletionAction != null) {
            nextTimelineUpdateOnCompletionActions.add(onCompletionAction)
        }
    }

    private fun updateTimelineAndScheduleOnCompletionActions() {
        timelineUpdateScheduled = false
        val onCompletionActions = nextTimelineUpdateOnCompletionActions
        nextTimelineUpdateOnCompletionActions = HashSet()
        refreshSourceInfo(ConcatenatedTimeline(mediaSourceHolders, shuffleOrder, isAtomic))
        getPlaybackThreadHandlerOnPlaybackThread()
            .obtainMessage(MSG_ON_COMPLETION, onCompletionActions)
            .sendToTarget()
    }

    private fun getPlaybackThreadHandlerOnPlaybackThread(): Handler {
        return playbackThreadHandler!!
    }

    @Synchronized
    private fun dispatchOnCompletionActions(
        onCompletionActions: Set<HandlerAndRunnable>,
    ) {
        for (pendingAction in onCompletionActions) {
            pendingAction.dispatch()
        }
        pendingOnCompletionActions.removeAll(onCompletionActions)
    }

    private fun addMediaSourcesInternal(
        index: Int,
        mediaSourceHolders: Collection<MediaSourceHolder>,
    ) {
        var currentIndex = index
        for (mediaSourceHolder in mediaSourceHolders) {
            addMediaSourceInternal(currentIndex++, mediaSourceHolder)
        }
    }

    private fun addMediaSourceInternal(newIndex: Int, newMediaSourceHolder: MediaSourceHolder) {
        if (newIndex > 0) {
            val previousHolder = mediaSourceHolders[newIndex - 1]
            val previousTimeline = previousHolder.mediaSource.timeline
            newMediaSourceHolder.reset(
                newIndex, previousHolder.firstWindowIndexInChild + previousTimeline.windowCount,
            )
        } else {
            newMediaSourceHolder.reset(newIndex, /* firstWindowIndexInChild= */ 0)
        }
        val newTimeline = newMediaSourceHolder.mediaSource.timeline
        correctOffsets(newIndex, /* childIndexUpdate= */ 1, newTimeline.windowCount)
        mediaSourceHolders.add(newIndex, newMediaSourceHolder)
        mediaSourceByUid[newMediaSourceHolder.uid] = newMediaSourceHolder
        prepareChildSource(newMediaSourceHolder, newMediaSourceHolder.mediaSource)
        if (isEnabled() && mediaSourceByMediaPeriod.isEmpty()) {
            enabledMediaSourceHolders.add(newMediaSourceHolder)
        } else {
            disableChildSource(newMediaSourceHolder)
        }
    }

    private fun updateMediaSourceInternal(mediaSourceHolder: MediaSourceHolder, timeline: Timeline) {
        if (mediaSourceHolder.childIndex + 1 < mediaSourceHolders.size) {
            val nextHolder = mediaSourceHolders[mediaSourceHolder.childIndex + 1]
            val windowOffsetUpdate =
                timeline.windowCount - (nextHolder.firstWindowIndexInChild - mediaSourceHolder.firstWindowIndexInChild)
            if (windowOffsetUpdate != 0) {
                correctOffsets(
                    mediaSourceHolder.childIndex + 1, /* childIndexUpdate= */ 0, windowOffsetUpdate,
                )
            }
        }
        scheduleTimelineUpdate()
    }

    private fun removeMediaSourceInternal(index: Int) {
        val holder = mediaSourceHolders.removeAt(index)
        mediaSourceByUid.remove(holder.uid)
        val oldTimeline = holder.mediaSource.timeline
        correctOffsets(index, /* childIndexUpdate= */ -1, -oldTimeline.windowCount)
        holder.isRemoved = true
        maybeReleaseChildSource(holder)
    }

    private fun moveMediaSourceInternal(currentIndex: Int, newIndex: Int) {
        val startIndex = min(currentIndex, newIndex)
        val endIndex = max(currentIndex, newIndex)
        var windowOffset = mediaSourceHolders[startIndex].firstWindowIndexInChild
        mediaSourceHolders.add(newIndex, mediaSourceHolders.removeAt(currentIndex))
        for (i in startIndex..endIndex) {
            val holder = mediaSourceHolders[i]
            holder.childIndex = i
            holder.firstWindowIndexInChild = windowOffset
            windowOffset += holder.mediaSource.timeline.windowCount
        }
    }

    private fun correctOffsets(startIndex: Int, childIndexUpdate: Int, windowOffsetUpdate: Int) {
        for (i in startIndex until mediaSourceHolders.size) {
            val holder = mediaSourceHolders[i]
            holder.childIndex += childIndexUpdate
            holder.firstWindowIndexInChild += windowOffsetUpdate
        }
    }

    private fun maybeReleaseChildSource(mediaSourceHolder: MediaSourceHolder) {
        if (mediaSourceHolder.isRemoved && mediaSourceHolder.activeMediaPeriodIds.isEmpty()) {
            enabledMediaSourceHolders.remove(mediaSourceHolder)
            releaseChildSource(mediaSourceHolder)
        }
    }

    private fun enableMediaSource(mediaSourceHolder: MediaSourceHolder) {
        enabledMediaSourceHolders.add(mediaSourceHolder)
        enableChildSource(mediaSourceHolder)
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

    class MediaSourceHolder(mediaSource: MediaSource, useLazyPreparation: Boolean) {
        @JvmField val mediaSource: MaskingMediaSource = MaskingMediaSource(mediaSource, useLazyPreparation)
        @JvmField val uid: Any = Any()
        @JvmField val activeMediaPeriodIds: MutableList<MediaSource.MediaPeriodId> = ArrayList()

        @JvmField var childIndex: Int = 0
        @JvmField var firstWindowIndexInChild: Int = 0
        @JvmField var isRemoved: Boolean = false

        fun reset(childIndex: Int, firstWindowIndexInChild: Int) {
            this.childIndex = childIndex
            this.firstWindowIndexInChild = firstWindowIndexInChild
            this.isRemoved = false
            this.activeMediaPeriodIds.clear()
        }
    }

    private class MessageData<T>(
        @JvmField val index: Int,
        @JvmField val customData: T,
        @JvmField val onCompletionAction: HandlerAndRunnable?,
    )

    private class ConcatenatedTimeline(
        mediaSourceHolders: Collection<MediaSourceHolder>,
        shuffleOrder: ShuffleOrder,
        isAtomic: Boolean,
    ) : AbstractConcatenatedTimeline(isAtomic, shuffleOrder) {

        private val _windowCount: Int
        private val _periodCount: Int
        private val firstPeriodInChildIndices: IntArray
        private val firstWindowInChildIndices: IntArray
        private val timelines: Array<Timeline>
        private val uids: Array<Any>
        private val childIndexByUid: HashMap<Any, Int>

        init {
            val childCount = mediaSourceHolders.size
            firstPeriodInChildIndices = IntArray(childCount)
            firstWindowInChildIndices = IntArray(childCount)
            timelines = Array(childCount) { EMPTY }
            uids = Array(childCount) { Any() }
            childIndexByUid = HashMap()
            var index = 0
            var windowCount = 0
            var periodCount = 0
            for (mediaSourceHolder in mediaSourceHolders) {
                timelines[index] = mediaSourceHolder.mediaSource.timeline
                firstWindowInChildIndices[index] = windowCount
                firstPeriodInChildIndices[index] = periodCount
                windowCount += timelines[index].windowCount
                periodCount += timelines[index].periodCount
                uids[index] = mediaSourceHolder.uid
                childIndexByUid[uids[index]] = index++
            }
            this._windowCount = windowCount
            this._periodCount = periodCount
        }

        override fun getChildIndexByPeriodIndex(periodIndex: Int): Int {
            return Util.binarySearchFloor(firstPeriodInChildIndices, periodIndex + 1, false, false)
        }

        override fun getChildIndexByWindowIndex(windowIndex: Int): Int {
            return Util.binarySearchFloor(firstWindowInChildIndices, windowIndex + 1, false, false)
        }

        override fun getChildIndexByChildUid(childUid: Any): Int {
            val index = childIndexByUid[childUid]
            return index ?: C.INDEX_UNSET
        }

        override fun getTimelineByChildIndex(childIndex: Int): Timeline {
            return timelines[childIndex]
        }

        override fun getFirstPeriodIndexByChildIndex(childIndex: Int): Int {
            return firstPeriodInChildIndices[childIndex]
        }

        override fun getFirstWindowIndexByChildIndex(childIndex: Int): Int {
            return firstWindowInChildIndices[childIndex]
        }

        override fun getChildUidByChildIndex(childIndex: Int): Any {
            return uids[childIndex]
        }

        override val windowCount: Int
            get() = _windowCount

        override val periodCount: Int
            get() = _periodCount
    }

    private class FakeMediaSource : BaseMediaSource() {
        override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
            // Do nothing.
        }

        override fun getMediaItem(): MediaItem {
            return EMPTY_MEDIA_ITEM
        }

        override fun releaseSourceInternal() {
            // Do nothing.
        }

        override fun maybeThrowSourceInfoRefreshError() {
            // Do nothing.
        }

        override fun createPeriod(id: MediaSource.MediaPeriodId?, allocator: Allocator?, startPositionUs: Long): MediaPeriod {
            throw UnsupportedOperationException()
        }

        override fun releasePeriod(mediaPeriod: MediaPeriod?) {
            // Do nothing.
        }
    }

    private class HandlerAndRunnable(
        private val handler: Handler,
        private val runnable: Runnable,
    ) {
        fun dispatch() {
            handler.post(runnable)
        }
    }

    companion object {
        private const val MSG_ADD = 0
        private const val MSG_REMOVE = 1
        private const val MSG_MOVE = 2
        private const val MSG_SET_SHUFFLE_ORDER = 3
        private const val MSG_UPDATE_TIMELINE = 4
        private const val MSG_ON_COMPLETION = 5

        private val EMPTY_MEDIA_ITEM: MediaItem =
            MediaItem.Builder().setUri(Uri.EMPTY).build()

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
