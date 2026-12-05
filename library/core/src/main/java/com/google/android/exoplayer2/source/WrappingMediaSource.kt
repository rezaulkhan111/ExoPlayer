/*
 * Copyright (C) 2022 The Android Open Source Project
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

import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.upstream.TransferListener

/**
 * An abstract [MediaSource] wrapping a single child [MediaSource].
 */
abstract class WrappingMediaSource(
    /** The wrapped child [MediaSource]. */
    @JvmField protected val mediaSource: MediaSource,
) : CompositeMediaSource<Void?>() {

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        super.prepareSourceInternal(mediaTransferListener)
        prepareSourceInternal()
    }

    /**
     * Starts source preparation and enables the source, see [prepareSource].
     * This method is called at most once until the next call to [releaseSourceInternal].
     */
    protected open fun prepareSourceInternal() {
        prepareChildSource()
    }

    override fun getInitialTimeline(): Timeline? {
        return mediaSource.getInitialTimeline()
    }

    override fun isSingleWindow(): Boolean {
        return mediaSource.isSingleWindow()
    }

    override fun getMediaItem(): MediaItem? {
        return mediaSource.getMediaItem()
    }

    override fun createPeriod(
        id: MediaSource.MediaPeriodId?,
        allocator: Allocator?,
        startPositionUs: Long,
    ): MediaPeriod? {
        return mediaSource.createPeriod(id, allocator, startPositionUs)
    }

    override fun releasePeriod(mediaPeriod: MediaPeriod?) {
        mediaSource.releasePeriod(mediaPeriod)
    }

    override fun onChildSourceInfoRefreshed(
        childSourceId: Void?,
        mediaSource: MediaSource,
        newTimeline: Timeline,
    ) {
        onChildSourceInfoRefreshed(newTimeline)
    }

    /**
     * Called when the child source info has been refreshed.
     *
     * @param newTimeline The timeline of the child source.
     */
    protected open fun onChildSourceInfoRefreshed(newTimeline: Timeline) {
        refreshSourceInfo(newTimeline)
    }

    override fun getWindowIndexForChildWindowIndex(childSourceId: Void?, windowIndex: Int): Int {
        return getWindowIndexForChildWindowIndex(windowIndex)
    }

    /**
     * Returns the window index in the wrapping source corresponding to the specified window index in
     * a child source. The default implementation does not change the window index.
     *
     * @param windowIndex A window index of the child source.
     * @return The corresponding window index in the wrapping source.
     */
    protected open fun getWindowIndexForChildWindowIndex(windowIndex: Int): Int {
        return windowIndex
    }

    override fun getMediaPeriodIdForChildMediaPeriodId(
        childSourceId: Void?,
        mediaPeriodId: MediaSource.MediaPeriodId,
    ): MediaSource.MediaPeriodId? {
        return getMediaPeriodIdForChildMediaPeriodId(mediaPeriodId)
    }

    /**
     * Returns the [MediaSource.MediaPeriodId] in the wrapping source corresponding to the specified [MediaSource.MediaPeriodId] in a child source. The default implementation does not change the media period id.
     *
     * @param mediaPeriodId A [MediaSource.MediaPeriodId] of the child source.
     * @return The corresponding [MediaSource.MediaPeriodId] in the wrapping source. Null if no corresponding media period id can be determined.
     */
    protected open fun getMediaPeriodIdForChildMediaPeriodId(mediaPeriodId: MediaSource.MediaPeriodId): MediaSource.MediaPeriodId? {
        return mediaPeriodId
    }

    override fun getMediaTimeForChildMediaTime(childSourceId: Void?, mediaTimeMs: Long): Long {
        return getMediaTimeForChildMediaTime(mediaTimeMs)
    }

    /**
     * Returns the media time in the [MediaPeriod] of the wrapping source corresponding to the
     * specified media time in the [MediaPeriod] of the child source. The default implementation
     * does not change the media time.
     *
     * @param mediaTimeMs A media time in the [MediaPeriod] of the child source, in milliseconds.
     * @return The corresponding media time in the [MediaPeriod] of the wrapping source, in milliseconds.
     */
    protected open fun getMediaTimeForChildMediaTime(mediaTimeMs: Long): Long {
        return mediaTimeMs
    }

    /**
     * Prepares the wrapped child source.
     *
     * [onChildSourceInfoRefreshed] will be called when the child source updates its timeline.
     *
     * If sources aren't explicitly released with [releaseChildSource] they will be released in [releaseSourceInternal].
     */
    protected fun prepareChildSource() {
        prepareChildSource(CHILD_SOURCE_ID, mediaSource)
    }

    /** Enables the child source. */
    protected fun enableChildSource() {
        enableChildSource(CHILD_SOURCE_ID)
    }

    /** Disables the child source. */
    protected fun disableChildSource() {
        disableChildSource(CHILD_SOURCE_ID)
    }

    /** Releases the child source. */
    protected fun releaseChildSource() {
        releaseChildSource(CHILD_SOURCE_ID)
    }

    companion object {
        private val CHILD_SOURCE_ID: Void? = null
    }
}
