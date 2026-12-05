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
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.DefaultLoadErrorHandlingPolicy
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy
import com.google.android.exoplayer2.upstream.TransferListener
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.MimeTypes
import com.google.common.collect.ImmutableList
import com.google.errorprone.annotations.CanIgnoreReturnValue

/**
 * Loads data at a given [Uri] as a single sample belonging to a single [MediaPeriod].
 */
class SingleSampleMediaSource private constructor(
    trackId: String?,
    subtitleConfiguration: MediaItem.SubtitleConfiguration,
    private val dataSourceFactory: DataSource.Factory,
    private val durationUs: Long,
    private val loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
    private val treatLoadErrorsAsEndOfStream: Boolean,
    tag: Any?,
) : BaseMediaSource() {

    /** Factory for [SingleSampleMediaSource]. */
    class Factory(dataSourceFactory: DataSource.Factory) {

        private val dataSourceFactory: DataSource.Factory = checkNotNull(dataSourceFactory)!!
        private var loadErrorHandlingPolicy: LoadErrorHandlingPolicy = DefaultLoadErrorHandlingPolicy()
        private var treatLoadErrorsAsEndOfStream: Boolean = true
        private var tag: Any? = null
        private var trackId: String? = null

        /**
         * Sets a tag for the media source which will be published in the [Timeline] of the source
         * as [MediaItem.LocalConfiguration.tag].
         *
         * @param tag A tag for the media source.
         * @return This factory, for convenience.
         */
        @CanIgnoreReturnValue
        fun setTag(tag: Any?): Factory {
            this.tag = tag
            return this
        }

        /**
         * @deprecated Use [MediaItem.SubtitleConfiguration.Builder.setId] instead.
         */
        @CanIgnoreReturnValue
        @Deprecated("Use MediaItem.SubtitleConfiguration.Builder.setId instead.")
        fun setTrackId(trackId: String?): Factory {
            this.trackId = trackId
            return this
        }

        /**
         * Sets the [LoadErrorHandlingPolicy].
         */
        @CanIgnoreReturnValue
        fun setLoadErrorHandlingPolicy(
            loadErrorHandlingPolicy: LoadErrorHandlingPolicy?,
        ): Factory {
            this.loadErrorHandlingPolicy =
                loadErrorHandlingPolicy ?: DefaultLoadErrorHandlingPolicy()
            return this
        }

        /**
         * Sets whether load errors will be treated as end-of-stream signal.
         */
        @CanIgnoreReturnValue
        fun setTreatLoadErrorsAsEndOfStream(treatLoadErrorsAsEndOfStream: Boolean): Factory {
            this.treatLoadErrorsAsEndOfStream = treatLoadErrorsAsEndOfStream
            return this
        }

        /**
         * Returns a new [SingleSampleMediaSource] using the current parameters.
         */
        fun createMediaSource(
            subtitleConfiguration: MediaItem.SubtitleConfiguration,
            durationUs: Long,
        ): SingleSampleMediaSource {
            return SingleSampleMediaSource(
                trackId,
                subtitleConfiguration,
                dataSourceFactory,
                durationUs,
                loadErrorHandlingPolicy,
                treatLoadErrorsAsEndOfStream,
                tag,
            )
        }
    }

    private val dataSpec: DataSpec
    private val format: Format
    private val timeline: Timeline
    private val mediaItem: MediaItem

    private var transferListener: TransferListener? = null

    init {
        mediaItem =
            MediaItem.Builder()
                .setUri(Uri.EMPTY)
                .setMediaId(subtitleConfiguration.uri.toString())
                .setSubtitleConfigurations(ImmutableList.of(subtitleConfiguration))
                .setTag(tag)
                .build()
        format =
            Format.Builder()
                .setSampleMimeType(subtitleConfiguration.mimeType ?: MimeTypes.TEXT_UNKNOWN)
                .setLanguage(subtitleConfiguration.language)
                .setSelectionFlags(subtitleConfiguration.selectionFlags)
                .setRoleFlags(subtitleConfiguration.roleFlags)
                .setLabel(subtitleConfiguration.label)
                .setId(subtitleConfiguration.id ?: trackId)
                .build()
        dataSpec =
            DataSpec.Builder()
                .setUri(subtitleConfiguration.uri)
                .setFlags(DataSpec.FLAG_ALLOW_GZIP)
                .build()
        timeline =
            SinglePeriodTimeline(
                durationUs,
                /* isSeekable= */ true,
                /* isDynamic= */ false,
                /* useLiveConfiguration= */ false,
                /* manifest= */ null,
                mediaItem,
            )
    }

    override fun getMediaItem(): MediaItem {
        return mediaItem
    }

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        transferListener = mediaTransferListener
        refreshSourceInfo(timeline)
    }

    override fun maybeThrowSourceInfoRefreshError() {
        // Do nothing.
    }

    override fun createPeriod(id: MediaSource.MediaPeriodId?, allocator: Allocator?, startPositionUs: Long): MediaPeriod {
        return SingleSampleMediaPeriod(
            dataSpec,
            dataSourceFactory,
            transferListener,
            format,
            durationUs,
            loadErrorHandlingPolicy,
            createEventDispatcher(id),
            treatLoadErrorsAsEndOfStream,
        )
    }

    override fun releasePeriod(mediaPeriod: MediaPeriod?) {
        (mediaPeriod as SingleSampleMediaPeriod).release()
    }

    override fun releaseSourceInternal() {
        // Do nothing.
    }
}
