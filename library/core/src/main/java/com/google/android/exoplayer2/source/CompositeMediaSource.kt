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
import androidx.annotation.CallSuper
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.drm.DrmSession
import com.google.android.exoplayer2.drm.DrmSessionEventListener
import com.google.android.exoplayer2.upstream.TransferListener
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.UnknownNull
import com.google.android.exoplayer2.util.Util
import java.io.IOException
import java.util.HashMap

/**
 * Composite [MediaSource] consisting of multiple child sources.
 *
 * @param <T> The type of the id used to identify prepared child sources.
 */
abstract class CompositeMediaSource<T> : BaseMediaSource() {

    private val childSources: HashMap<T, MediaSourceAndListener<T>> = HashMap()

    private var eventHandler: Handler? = null
    private var mediaTransferListener: TransferListener? = null

    @CallSuper
    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        this.mediaTransferListener = mediaTransferListener
        eventHandler = Util.createHandlerForCurrentLooper()
    }

    @CallSuper
    @Throws(IOException::class)
    override fun maybeThrowSourceInfoRefreshError() {
        for (childSource in childSources.values) {
            childSource.mediaSource.maybeThrowSourceInfoRefreshError()
        }
    }

    @CallSuper
    override fun enableInternal() {
        for (childSource in childSources.values) {
            childSource.mediaSource.enable(childSource.caller)
        }
    }

    @CallSuper
    override fun disableInternal() {
        for (childSource in childSources.values) {
            childSource.mediaSource.disable(childSource.caller)
        }
    }

    @CallSuper
    override fun releaseSourceInternal() {
        for (childSource in childSources.values) {
            childSource.mediaSource.releaseSource(childSource.caller)
            childSource.mediaSource.removeEventListener(childSource.eventListener)
            childSource.mediaSource.removeDrmEventListener(childSource.eventListener)
        }
        childSources.clear()
    }

    /**
     * Called when the source info of a child source has been refreshed.
     *
     * @param childSourceId The unique id used to prepare the child source.
     * @param mediaSource The child source whose source info has been refreshed.
     * @param newTimeline The timeline of the child source.
     */
    protected abstract fun onChildSourceInfoRefreshed(
        @UnknownNull childSourceId: T,
        mediaSource: MediaSource,
        newTimeline: Timeline,
    )

    /**
     * Prepares a child source.
     *
     * [onChildSourceInfoRefreshed] will be called when the child source updates its timeline with the same `id` passed to this method.
     *
     * Any child sources that aren't explicitly released with [releaseChildSource] will be released in [releaseSourceInternal].
     *
     * @param id A unique id to identify the child source preparation. Null is allowed as an id.
     * @param mediaSource The child [MediaSource].
     */
    protected fun prepareChildSource(@UnknownNull id: T, mediaSource: MediaSource) {
        Assertions.checkArgument(!childSources.containsKey(id))
        val caller = MediaSource.MediaSourceCaller { source, timeline ->
            onChildSourceInfoRefreshed(id, source!!, timeline!!)
        }
        val eventListener = ForwardingEventListener(id)
        childSources[id] = MediaSourceAndListener(mediaSource, caller, eventListener)
        mediaSource.addEventListener(checkNotNull(eventHandler)!!, eventListener)
        mediaSource.addDrmEventListener(checkNotNull(eventHandler)!!, eventListener)
        mediaSource.prepareSource(caller, mediaTransferListener, getPlayerId())
        if (!isEnabled()) {
            mediaSource.disable(caller)
        }
    }

    /**
     * Enables a child source.
     *
     * @param id The unique id used to prepare the child source.
     */
    protected fun enableChildSource(@UnknownNull id: T) {
        val enabledChild = checkNotNull(childSources[id])!!
        enabledChild.mediaSource.enable(enabledChild.caller)
    }

    /**
     * Disables a child source.
     *
     * @param id The unique id used to prepare the child source.
     */
    protected fun disableChildSource(@UnknownNull id: T) {
        val disabledChild = checkNotNull(childSources[id])!!
        disabledChild.mediaSource.disable(disabledChild.caller)
    }

    /**
     * Releases a child source.
     *
     * @param id The unique id used to prepare the child source.
     */
    protected fun releaseChildSource(@UnknownNull id: T) {
        val removedChild = checkNotNull(childSources.remove(id))!!
        removedChild.mediaSource.releaseSource(removedChild.caller)
        removedChild.mediaSource.removeEventListener(removedChild.eventListener)
        removedChild.mediaSource.removeDrmEventListener(removedChild.eventListener)
    }

    /**
     * Returns the window index in the composite source corresponding to the specified window index in
     * a child source. The default implementation does not change the window index.
     *
     * @param childSourceId The unique id used to prepare the child source.
     * @param windowIndex A window index of the child source.
     * @return The corresponding window index in the composite source.
     */
    protected open fun getWindowIndexForChildWindowIndex(@UnknownNull childSourceId: T, windowIndex: Int): Int {
        return windowIndex
    }

    /**
     * Returns the [MediaSource.MediaPeriodId] in the composite source corresponding to the specified [MediaSource.MediaPeriodId] in a child source. The default implementation does not change the media period id.
     *
     * @param childSourceId The unique id used to prepare the child source.
     * @param mediaPeriodId A [MediaSource.MediaPeriodId] of the child source.
     * @return The corresponding [MediaSource.MediaPeriodId] in the composite source. Null if no corresponding media period id can be determined.
     */
    protected open fun getMediaPeriodIdForChildMediaPeriodId(
        @UnknownNull childSourceId: T,
        mediaPeriodId: MediaSource.MediaPeriodId,
    ): MediaSource.MediaPeriodId? {
        return mediaPeriodId
    }

    /**
     * Returns the media time in the [MediaPeriod] of the composite source corresponding to the
     * specified media time in the [MediaPeriod] of the child source. The default implementation
     * does not change the media time.
     *
     * @param childSourceId The unique id used to prepare the child source.
     * @param mediaTimeMs A media time in the [MediaPeriod] of the child source, in
     *     milliseconds.
     * @return The corresponding media time in the [MediaPeriod] of the composite source, in
     *     milliseconds.
     */
    protected open fun getMediaTimeForChildMediaTime(@UnknownNull childSourceId: T, mediaTimeMs: Long): Long {
        return mediaTimeMs
    }

    private class MediaSourceAndListener<T>(
        @JvmField val mediaSource: MediaSource,
        @JvmField val caller: MediaSource.MediaSourceCaller,
        @JvmField val eventListener: CompositeMediaSource<T>.ForwardingEventListener,
    )

    private inner class ForwardingEventListener(@UnknownNull private val id: T) :
        MediaSourceEventListener,
        DrmSessionEventListener {

        private var mediaSourceEventDispatcher: MediaSourceEventListener.EventDispatcher =
            createEventDispatcher(/* mediaPeriodId= */ null)
        private var drmEventDispatcher: DrmSessionEventListener.EventDispatcher =
            createDrmEventDispatcher(/* mediaPeriodId= */ null)

        override fun onLoadStarted(
            windowIndex: Int,
            mediaPeriodId: MediaSource.MediaPeriodId?,
            loadEventInfo: LoadEventInfo?,
            mediaLoadData: MediaLoadData?,
        ) {
            if (maybeUpdateEventDispatcher(windowIndex, mediaPeriodId)) {
                mediaSourceEventDispatcher.loadStarted(
                    checkNotNull(loadEventInfo)!!, maybeUpdateMediaLoadData(checkNotNull(mediaLoadData)!!),
                )
            }
        }

        override fun onLoadCompleted(
            windowIndex: Int,
            mediaPeriodId: MediaSource.MediaPeriodId?,
            loadEventInfo: LoadEventInfo?,
            mediaLoadData: MediaLoadData?,
        ) {
            if (maybeUpdateEventDispatcher(windowIndex, mediaPeriodId)) {
                mediaSourceEventDispatcher.loadCompleted(
                    checkNotNull(loadEventInfo)!!, maybeUpdateMediaLoadData(checkNotNull(mediaLoadData)!!),
                )
            }
        }

        override fun onLoadCanceled(
            windowIndex: Int,
            mediaPeriodId: MediaSource.MediaPeriodId?,
            loadEventInfo: LoadEventInfo?,
            mediaLoadData: MediaLoadData?,
        ) {
            if (maybeUpdateEventDispatcher(windowIndex, mediaPeriodId)) {
                mediaSourceEventDispatcher.loadCanceled(
                    checkNotNull(loadEventInfo)!!, maybeUpdateMediaLoadData(checkNotNull(mediaLoadData)!!),
                )
            }
        }

        override fun onLoadError(
            windowIndex: Int,
            mediaPeriodId: MediaSource.MediaPeriodId?,
            loadEventInfo: LoadEventInfo?,
            mediaLoadData: MediaLoadData?,
            error: IOException?,
            wasCanceled: Boolean,
        ) {
            if (maybeUpdateEventDispatcher(windowIndex, mediaPeriodId)) {
                mediaSourceEventDispatcher.loadError(
                    checkNotNull(loadEventInfo)!!, maybeUpdateMediaLoadData(checkNotNull(mediaLoadData)!!), checkNotNull(error)!!, wasCanceled,
                )
            }
        }

        override fun onUpstreamDiscarded(
            windowIndex: Int,
            mediaPeriodId: MediaSource.MediaPeriodId?,
            mediaLoadData: MediaLoadData?,
        ) {
            if (maybeUpdateEventDispatcher(windowIndex, mediaPeriodId)) {
                mediaSourceEventDispatcher.upstreamDiscarded(maybeUpdateMediaLoadData(checkNotNull(mediaLoadData)!!))
            }
        }

        override fun onDownstreamFormatChanged(
            windowIndex: Int,
            mediaPeriodId: MediaSource.MediaPeriodId?,
            mediaLoadData: MediaLoadData?,
        ) {
            if (maybeUpdateEventDispatcher(windowIndex, mediaPeriodId)) {
                mediaSourceEventDispatcher.downstreamFormatChanged(maybeUpdateMediaLoadData(checkNotNull(mediaLoadData)!!))
            }
        }

        override fun onDrmSessionAcquired(
            windowIndex: Int,
            mediaPeriodId: MediaSource.MediaPeriodId?,
            @DrmSession.State state: Int,
        ) {
            if (maybeUpdateEventDispatcher(windowIndex, mediaPeriodId)) {
                drmEventDispatcher.drmSessionAcquired(state)
            }
        }

        override fun onDrmKeysLoaded(windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?) {
            if (maybeUpdateEventDispatcher(windowIndex, mediaPeriodId)) {
                drmEventDispatcher.drmKeysLoaded()
            }
        }

        override fun onDrmSessionManagerError(
            windowIndex: Int,
            mediaPeriodId: MediaSource.MediaPeriodId?,
            error: Exception?,
        ) {
            if (maybeUpdateEventDispatcher(windowIndex, mediaPeriodId)) {
                drmEventDispatcher.drmSessionManagerError(checkNotNull(error)!!)
            }
        }

        override fun onDrmKeysRestored(windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?) {
            if (maybeUpdateEventDispatcher(windowIndex, mediaPeriodId)) {
                drmEventDispatcher.drmKeysRestored()
            }
        }

        override fun onDrmKeysRemoved(windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?) {
            if (maybeUpdateEventDispatcher(windowIndex, mediaPeriodId)) {
                drmEventDispatcher.drmKeysRemoved()
            }
        }

        override fun onDrmSessionReleased(windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?) {
            if (maybeUpdateEventDispatcher(windowIndex, mediaPeriodId)) {
                drmEventDispatcher.drmSessionReleased()
            }
        }

        private fun maybeUpdateEventDispatcher(
            childWindowIndex: Int,
            childMediaPeriodId: MediaSource.MediaPeriodId?,
        ): Boolean {
            var mediaPeriodId: MediaSource.MediaPeriodId? = null
            if (childMediaPeriodId != null) {
                mediaPeriodId = getMediaPeriodIdForChildMediaPeriodId(id, childMediaPeriodId)
                if (mediaPeriodId == null) {
                    return false
                }
            }
            val windowIndex = getWindowIndexForChildWindowIndex(id, childWindowIndex)
            if (mediaSourceEventDispatcher.windowIndex != windowIndex ||
                !Util.areEqual(mediaSourceEventDispatcher.mediaPeriodId, mediaPeriodId)
            ) {
                mediaSourceEventDispatcher =
                    createEventDispatcher(windowIndex, mediaPeriodId, /* mediaTimeOffsetMs= */ 0)
            }
            if (drmEventDispatcher.windowIndex != windowIndex ||
                !Util.areEqual(drmEventDispatcher.mediaPeriodId, mediaPeriodId)
            ) {
                drmEventDispatcher = createDrmEventDispatcher(windowIndex, mediaPeriodId)
            }
            return true
        }

        private fun maybeUpdateMediaLoadData(mediaLoadData: MediaLoadData): MediaLoadData {
            val mediaStartTimeMs = getMediaTimeForChildMediaTime(id, mediaLoadData.mediaStartTimeMs)
            val mediaEndTimeMs = getMediaTimeForChildMediaTime(id, mediaLoadData.mediaEndTimeMs)
            if (mediaStartTimeMs == mediaLoadData.mediaStartTimeMs &&
                mediaEndTimeMs == mediaLoadData.mediaEndTimeMs
            ) {
                return mediaLoadData
            }
            return MediaLoadData(
                mediaLoadData.dataType,
                mediaLoadData.trackType,
                mediaLoadData.trackFormat,
                mediaLoadData.trackSelectionReason,
                mediaLoadData.trackSelectionData,
                mediaStartTimeMs,
                mediaEndTimeMs,
            )
        }
    }
}
