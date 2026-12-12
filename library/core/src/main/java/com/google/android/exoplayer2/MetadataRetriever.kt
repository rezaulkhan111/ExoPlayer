/*
 * Copyright 2020 The Android Open Source Project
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

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Message
import androidx.annotation.VisibleForTesting
import com.google.android.exoplayer2.analytics.PlayerId
import com.google.android.exoplayer2.extractor.DefaultExtractorsFactory
import com.google.android.exoplayer2.extractor.mp4.Mp4Extractor
import com.google.android.exoplayer2.source.DefaultMediaSourceFactory
import com.google.android.exoplayer2.source.MediaPeriod
import com.google.android.exoplayer2.source.MediaSource
import com.google.android.exoplayer2.source.TrackGroupArray
import com.google.android.exoplayer2.upstream.DefaultAllocator
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Clock
import com.google.android.exoplayer2.util.HandlerWrapper
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture

/** Retrieves the static metadata of [MediaItem]s. */
class MetadataRetriever private constructor() {

  companion object {
    /**
     * Retrieves the [TrackGroupArray] corresponding to a [MediaItem].
     *
     * <p>This is equivalent to using [retrieveMetadata] with a
     * [DefaultMediaSourceFactory] and a [DefaultExtractorsFactory] with [Mp4Extractor.FLAG_READ_MOTION_PHOTO_METADATA] and [Mp4Extractor.FLAG_READ_SEF_DATA] set.
     *
     * @param context The [Context].
     * @param mediaItem The [MediaItem] whose metadata should be retrieved.
     * @return A [ListenableFuture] of the result.
     */
    @JvmStatic
    fun retrieveMetadata(context: Context, mediaItem: MediaItem): ListenableFuture<TrackGroupArray> {
      return retrieveMetadata(context, mediaItem, Clock.DEFAULT)
    }

    /**
     * Retrieves the [TrackGroupArray] corresponding to a [MediaItem].
     *
     * <p>This method is thread-safe.
     *
     * @param mediaSourceFactory The [MediaSource.Factory] to use to read the data.
     * @param mediaItem The [MediaItem] whose metadata should be retrieved.
     * @return A [ListenableFuture] of the result.
     */
    @JvmStatic
    fun retrieveMetadata(
        mediaSourceFactory: MediaSource.Factory,
        mediaItem: MediaItem
    ): ListenableFuture<TrackGroupArray> {
      return retrieveMetadata(mediaSourceFactory, mediaItem, Clock.DEFAULT)
    }

    @VisibleForTesting
    @JvmStatic
    internal fun retrieveMetadata(
        context: Context,
        mediaItem: MediaItem,
        clock: Clock
    ): ListenableFuture<TrackGroupArray> {
      val extractorsFactory =
          DefaultExtractorsFactory()
              .setMp4ExtractorFlags(
                  Mp4Extractor.FLAG_READ_MOTION_PHOTO_METADATA or Mp4Extractor.FLAG_READ_SEF_DATA)
      val mediaSourceFactory: MediaSource.Factory =
          DefaultMediaSourceFactory(context, extractorsFactory)
      return retrieveMetadata(mediaSourceFactory, mediaItem, clock)
    }

    private fun retrieveMetadata(
        mediaSourceFactory: MediaSource.Factory,
        mediaItem: MediaItem,
        clock: Clock
    ): ListenableFuture<TrackGroupArray> {
      // Recreate thread and handler every time this method is called so that it can be used
      // concurrently.
      return MetadataRetrieverInternal(mediaSourceFactory, clock).retrieveMetadata(mediaItem)
    }
  }

  private class MetadataRetrieverInternal(
      private val mediaSourceFactory: MediaSource.Factory,
      clock: Clock
  ) {

    private companion object {
      private const val MESSAGE_PREPARE_SOURCE = 0
      private const val MESSAGE_CHECK_FOR_FAILURE = 1
      private const val MESSAGE_CONTINUE_LOADING = 2
      private const val MESSAGE_RELEASE = 3
    }

    private val mediaSourceThread: HandlerThread = HandlerThread("ExoPlayer:MetadataRetriever")
    private val mediaSourceHandler: HandlerWrapper
    private val trackGroupsFuture: SettableFuture<TrackGroupArray> = SettableFuture.create()

    init {
      mediaSourceThread.start()
      mediaSourceHandler =
          clock.createHandler(mediaSourceThread.looper, MediaSourceHandlerCallback())
    }

    fun retrieveMetadata(mediaItem: MediaItem): ListenableFuture<TrackGroupArray> {
      mediaSourceHandler.obtainMessage(MESSAGE_PREPARE_SOURCE, mediaItem).sendToTarget()
      return trackGroupsFuture
    }

    private inner class MediaSourceHandlerCallback : Handler.Callback {

      private val mediaSourceCaller: MediaSourceCaller = MediaSourceCaller()
      private var mediaSource: MediaSource? = null
      private var mediaPeriod: MediaPeriod? = null

      override fun handleMessage(msg: Message): Boolean {
        when (msg.what) {
          MESSAGE_PREPARE_SOURCE -> {
            val mediaItem = msg.obj as MediaItem
            val source = mediaSourceFactory.createMediaSource(mediaItem)!!
            mediaSource = source
            source.prepareSource(
                mediaSourceCaller, /* mediaTransferListener= */ null, PlayerId.UNSET)
            mediaSourceHandler.sendEmptyMessage(MESSAGE_CHECK_FOR_FAILURE)
            return true
          }
          MESSAGE_CHECK_FOR_FAILURE -> {
            try {
              val currentMediaPeriod = mediaPeriod
              if (currentMediaPeriod == null) {
                checkNotNull(mediaSource)!!.maybeThrowSourceInfoRefreshError()
              } else {
                currentMediaPeriod.maybeThrowPrepareError()
              }
              mediaSourceHandler.sendEmptyMessageDelayed(
                  MESSAGE_CHECK_FOR_FAILURE, /* delayMs= */ 100)
            } catch (e: Exception) {
              trackGroupsFuture.setException(e)
              mediaSourceHandler.obtainMessage(MESSAGE_RELEASE).sendToTarget()
            }
            return true
          }
          MESSAGE_CONTINUE_LOADING -> {
            checkNotNull(mediaPeriod)!!.continueLoading(/* positionUs= */ 0)
            return true
          }
          MESSAGE_RELEASE -> {
            val currentMediaPeriod = mediaPeriod
            if (currentMediaPeriod != null) {
              checkNotNull(mediaSource)!!.releasePeriod(currentMediaPeriod)
            }
            checkNotNull(mediaSource)!!.releaseSource(mediaSourceCaller)
            mediaSourceHandler.removeCallbacksAndMessages(/* token= */ null)
            mediaSourceThread.quit()
            return true
          }
          else -> return false
        }
      }

      private inner class MediaSourceCaller : MediaSource.MediaSourceCaller {

        private val mediaPeriodCallback: MediaPeriodCallback = MediaPeriodCallback()
        private val allocator: DefaultAllocator =
            DefaultAllocator(
                /* trimOnReset= */ true,
                /* individualAllocationSize= */ C.DEFAULT_BUFFER_SEGMENT_SIZE)
        private var mediaPeriodCreated = false

        override fun onSourceInfoRefreshed(source: MediaSource?, timeline: Timeline?) {
          if (mediaPeriodCreated || source == null || timeline == null) {
            return
          }
          mediaPeriodCreated = true
          val period =
              source.createPeriod(
                  MediaSource.MediaPeriodId(timeline.getUidOfPeriod(/* periodIndex= */ 0)),
                  allocator,
                  /* startPositionUs= */ 0)!!
          mediaPeriod = period
          period.prepare(mediaPeriodCallback, /* positionUs= */ 0)
        }

        private inner class MediaPeriodCallback : MediaPeriod.Callback {

          override fun onPrepared(mediaPeriod: MediaPeriod?) {
            if (mediaPeriod != null) {
              trackGroupsFuture.set(mediaPeriod.getTrackGroups())
            }
            mediaSourceHandler.obtainMessage(MESSAGE_RELEASE).sendToTarget()
          }

          override fun onContinueLoadingRequested(source: MediaPeriod?) {
            mediaSourceHandler.obtainMessage(MESSAGE_CONTINUE_LOADING).sendToTarget()
          }
        }
      }
    }
  }
}
