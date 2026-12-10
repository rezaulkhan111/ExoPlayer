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
package com.google.android.exoplayer2.source

import android.os.Handler
import android.os.Looper
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.analytics.PlayerId
import com.google.android.exoplayer2.drm.DrmSessionEventListener
import com.google.android.exoplayer2.source.MediaSource.MediaPeriodId
import com.google.android.exoplayer2.source.MediaSource.MediaSourceCaller
import com.google.android.exoplayer2.upstream.TransferListener
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Assertions.checkStateNotNull

/**
 * Base [MediaSource] implementation to handle parallel reuse and to keep a list of [MediaSourceEventListener]s.
 *
 * Whenever an implementing subclass needs to provide a new timeline, it must call [refreshSourceInfo] to notify all listeners.
 */
abstract class BaseMediaSource : MediaSource {

    private val mediaSourceCallers: ArrayList<MediaSourceCaller> = ArrayList(/* initialCapacity= */ 1)
    private val enabledMediaSourceCallers: HashSet<MediaSourceCaller> = HashSet(/* initialCapacity= */ 1)
    private val eventDispatcher: MediaSourceEventListener.EventDispatcher = MediaSourceEventListener.EventDispatcher()
    private val drmEventDispatcher: DrmSessionEventListener.EventDispatcher = DrmSessionEventListener.EventDispatcher()

    private var looper: Looper? = null
    private var timeline: Timeline? = null
    private var playerId: PlayerId? = null

    /**
     * Starts source preparation and enables the source, see [prepareSource].
     * This method is called at most once until the next call to [releaseSourceInternal].
     *
     * @param mediaTransferListener The transfer listener which should be informed of any media data
     *     transfers. May be null if no listener is available. Note that this listener should usually
     *     be only informed of transfers related to the media loads and not of auxiliary loads for
     *     manifests and other data.
     */
    protected abstract fun prepareSourceInternal(mediaTransferListener: TransferListener?)

    /** Enables the source, see [enable]. */
    protected open fun enableInternal() {}

    /** Disables the source, see [disable]. */
    protected open fun disableInternal() {}

    /**
     * Releases the source, see [releaseSource]. This method is called
     * exactly once after each call to [prepareSourceInternal].
     */
    protected abstract fun releaseSourceInternal()

    /**
     * Updates timeline and manifest and notifies all listeners of the update.
     *
     * @param timeline The new [Timeline].
     */
    protected fun refreshSourceInfo(timeline: Timeline) {
        this.timeline = timeline
        for (caller in mediaSourceCallers) {
            caller.onSourceInfoRefreshed(/* source= */ this, timeline)
        }
    }

    /**
     * Returns a [MediaSourceEventListener.EventDispatcher] which dispatches all events to the
     * registered listeners with the specified [MediaPeriodId].
     *
     * @param mediaPeriodId The [MediaPeriodId] to be reported with the events. May be null, if
     *     the events do not belong to a specific media period.
     * @return An event dispatcher with pre-configured media period id.
     */
    protected fun createEventDispatcher(mediaPeriodId: MediaPeriodId?): MediaSourceEventListener.EventDispatcher {
        return eventDispatcher.withParameters(/* windowIndex= */ 0, mediaPeriodId, /* mediaTimeOffsetMs= */ 0)
    }

    /**
     * Returns a [MediaSourceEventListener.EventDispatcher] which dispatches all events to the
     * registered listeners with the specified [MediaPeriodId] and time offset.
     *
     * @param mediaPeriodId The [MediaPeriodId] to be reported with the events.
     * @param mediaTimeOffsetMs The offset to be added to all media times, in milliseconds.
     * @return An event dispatcher with pre-configured media period id and time offset.
     */
    protected fun createEventDispatcher(
        mediaPeriodId: MediaPeriodId,
        mediaTimeOffsetMs: Long,
    ): MediaSourceEventListener.EventDispatcher {
        Assertions.checkNotNull(mediaPeriodId)
        return eventDispatcher.withParameters(/* windowIndex= */ 0, mediaPeriodId, mediaTimeOffsetMs)
    }

    /**
     * Returns a [MediaSourceEventListener.EventDispatcher] which dispatches all events to the
     * registered listeners with the specified window index, [MediaPeriodId] and time offset.
     *
     * @param windowIndex The timeline window index to be reported with the events.
     * @param mediaPeriodId The [MediaPeriodId] to be reported with the events. May be null, if
     *     the events do not belong to a specific media period.
     * @param mediaTimeOffsetMs The offset to be added to all media times, in milliseconds.
     * @return An event dispatcher with pre-configured media period id and time offset.
     */
    protected fun createEventDispatcher(
        windowIndex: Int,
        mediaPeriodId: MediaPeriodId?,
        mediaTimeOffsetMs: Long,
    ): MediaSourceEventListener.EventDispatcher {
        return eventDispatcher.withParameters(windowIndex, mediaPeriodId, mediaTimeOffsetMs)
    }

    /**
     * Returns a [DrmSessionEventListener.EventDispatcher] which dispatches all events to the
     * registered listeners with the specified [MediaPeriodId]
     *
     * @param mediaPeriodId The [MediaPeriodId] to be reported with the events. May be null, if
     *     the events do not belong to a specific media period.
     * @return An event dispatcher with pre-configured media period id.
     */
    protected fun createDrmEventDispatcher(mediaPeriodId: MediaPeriodId?): DrmSessionEventListener.EventDispatcher {
        return drmEventDispatcher.withParameters(/* windowIndex= */ 0, mediaPeriodId)!!
    }

    /**
     * Returns a [DrmSessionEventListener.EventDispatcher] which dispatches all events to the
     * registered listeners with the specified window index and [MediaPeriodId].
     *
     * @param windowIndex The timeline window index to be reported with the events.
     * @param mediaPeriodId The [MediaPeriodId] to be reported with the events. May be null, if
     *     the events do not belong to a specific media period.
     * @return An event dispatcher with pre-configured media period id and time offset.
     */
    protected fun createDrmEventDispatcher(
        windowIndex: Int,
        mediaPeriodId: MediaPeriodId?,
    ): DrmSessionEventListener.EventDispatcher {
        return drmEventDispatcher.withParameters(windowIndex, mediaPeriodId)!!
    }

    /** Returns whether the source is enabled. */
    protected fun isEnabled(): Boolean {
        return enabledMediaSourceCallers.isNotEmpty()
    }

    /**
     * Returns the [PlayerId] of the player using this media source.
     *
     * Must only be used when the media source is [prepared][prepareSourceInternal].
     */
    protected fun getPlayerId(): PlayerId {
        return checkStateNotNull(playerId)!!
    }

    override fun addEventListener(handler: Handler?, eventListener: MediaSourceEventListener?) {
        Assertions.checkNotNull(handler)
        Assertions.checkNotNull(eventListener)
        eventDispatcher.addEventListener(handler!!, eventListener!!)
    }

    override fun removeEventListener(eventListener: MediaSourceEventListener?) {
        eventDispatcher.removeEventListener(eventListener!!)
    }

    override fun addDrmEventListener(handler: Handler?, eventListener: DrmSessionEventListener?) {
        Assertions.checkNotNull(handler)
        Assertions.checkNotNull(eventListener)
        drmEventDispatcher.addEventListener(handler!!, eventListener!!)
    }

    override fun removeDrmEventListener(eventListener: DrmSessionEventListener?) {
        drmEventDispatcher.removeEventListener(eventListener!!)
    }

    @Suppress("DEPRECATION") // Overriding deprecated method to make it final.
    @Deprecated("Implement prepareSource(MediaSourceCaller, TransferListener, PlayerId) instead.")
    override fun prepareSource(
        caller: MediaSourceCaller?,
        mediaTransferListener: TransferListener?,
    ) {
        prepareSource(caller, mediaTransferListener, PlayerId.UNSET)
    }

    override fun prepareSource(
        caller: MediaSourceCaller?,
        mediaTransferListener: TransferListener?,
        playerId: PlayerId?,
    ) {
        val looper = Looper.myLooper()
        Assertions.checkArgument((this.looper == null) || (this.looper === looper))
        this.playerId = playerId
        val timeline = this.timeline
        mediaSourceCallers.add(caller!!)
        if (this.looper == null) {
            this.looper = looper
            enabledMediaSourceCallers.add(caller)
            prepareSourceInternal(mediaTransferListener)
        } else if (timeline != null) {
            enable(caller)
            caller.onSourceInfoRefreshed(/* source= */ this, timeline)
        }
    }

    override fun enable(caller: MediaSourceCaller?) {
        Assertions.checkNotNull(looper)
        val wasDisabled = enabledMediaSourceCallers.isEmpty()
        enabledMediaSourceCallers.add(caller!!)
        if (wasDisabled) {
            enableInternal()
        }
    }

    override fun disable(caller: MediaSourceCaller?) {
        val wasEnabled = enabledMediaSourceCallers.isNotEmpty()
        enabledMediaSourceCallers.remove(caller)
        if (wasEnabled && enabledMediaSourceCallers.isEmpty()) {
            disableInternal()
        }
    }

    override fun releaseSource(caller: MediaSourceCaller?) {
        mediaSourceCallers.remove(caller)
        if (mediaSourceCallers.isEmpty()) {
            looper = null
            timeline = null
            playerId = null
            enabledMediaSourceCallers.clear()
            releaseSourceInternal()
        } else {
            disable(caller)
        }
    }
}
