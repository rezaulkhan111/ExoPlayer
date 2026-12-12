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
package com.google.android.exoplayer2.source.dash.offline

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.extractor.ChunkIndex
import com.google.android.exoplayer2.offline.DownloadException
import com.google.android.exoplayer2.offline.SegmentDownloader
import com.google.android.exoplayer2.source.dash.DashSegmentIndex
import com.google.android.exoplayer2.source.dash.DashUtil
import com.google.android.exoplayer2.source.dash.DashWrappingSegmentIndex
import com.google.android.exoplayer2.source.dash.manifest.AdaptationSet
import com.google.android.exoplayer2.source.dash.manifest.DashManifest
import com.google.android.exoplayer2.source.dash.manifest.DashManifestParser
import com.google.android.exoplayer2.source.dash.manifest.RangedUri
import com.google.android.exoplayer2.source.dash.manifest.Representation
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.ParsingLoadable
import com.google.android.exoplayer2.upstream.cache.CacheDataSource
import com.google.android.exoplayer2.util.RunnableFutureTask
import java.io.IOException
import java.util.ArrayList
import java.util.concurrent.Executor

/**
 * A downloader for DASH streams.
 *
 * <p>Example usage:
 *
 * <pre>`
 * SimpleCache cache = new SimpleCache(downloadFolder, new NoOpCacheEvictor(), databaseProvider);
 * CacheDataSource.Factory cacheDataSourceFactory =
 *     new CacheDataSource.Factory()
 *         .setCache(cache)
 *         .setUpstreamDataSourceFactory(new DefaultHttpDataSource.Factory());
 * // Create a downloader for the first representation of the first period.
 * DashDownloader downloader =
 *     new DashDownloader(
 *         new MediaItem.Builder()
 *             .setUri(manifestUrl)
 *             .setStreamKeys(
 *                 Collections.singletonList(
 *                     new StreamKey(0, 0, 0)))
 *             .build(),
 *         cacheDataSourceFactory);
 * // Perform the download.
 * downloader.download(progressListener);
 * `</pre>
 */
class DashDownloader @JvmOverloads constructor(
    mediaItem: MediaItem,
    manifestParser: ParsingLoadable.Parser<DashManifest>,
    cacheDataSourceFactory: CacheDataSource.Factory,
    executor: Executor = Executor { it.run() }
) : SegmentDownloader<DashManifest>(mediaItem, manifestParser, cacheDataSourceFactory, executor) {

  /**
   * Creates a new instance.
   *
   * @param mediaItem The [MediaItem] to be downloaded.
   * @param cacheDataSourceFactory A factory for [CacheDataSource] instances for the cache
   *     into which the download will be written.
   */
  constructor(mediaItem: MediaItem, cacheDataSourceFactory: CacheDataSource.Factory) : this(
      mediaItem, DashManifestParser(), cacheDataSourceFactory, Executor { it.run() })

  /**
   * Creates a new instance.
   *
   * @param mediaItem The [MediaItem] to be downloaded.
   * @param cacheDataSourceFactory A factory for [CacheDataSource] instances for the cache
   *     into which the download will be written.
   * @param executor An [Executor] used to make blocking calls. The executor must keep the
   *     tasks passed to it after shutdown to avoid leaking resources.
   */
  constructor(
      mediaItem: MediaItem,
      cacheDataSourceFactory: CacheDataSource.Factory,
      executor: Executor
  ) : this(mediaItem, DashManifestParser(), cacheDataSourceFactory, executor)

  @Throws(IOException::class, InterruptedException::class)
  override fun getSegments(
      dataSource: DataSource,
      manifest: DashManifest,
      removing: Boolean
  ): MutableList<Segment> {
    val segments = ArrayList<Segment>()
    for (i in 0 until manifest.periodCount) {
      val period = manifest.getPeriod(i)
      val startKey = period.startMs
      val periodDurationUs = manifest.getPeriodDurationUs(i)
      val adaptationSets = period.adaptationSets
      for (j in adaptationSets.indices) {
        addSegmentsForAdaptationSet(
            dataSource,
            adaptationSets[j],
            startKey,
            periodDurationUs,
            removing,
            segments)
      }
    }
    return segments
  }

  @Throws(IOException::class, InterruptedException::class)
  private fun addSegmentsForAdaptationSet(
      dataSource: DataSource,
      adaptationSet: AdaptationSet,
      periodStartUs: Long,
      periodDurationUs: Long,
      removing: Boolean,
      out: ArrayList<Segment>
  ) {
    for (i in adaptationSet.representations.indices) {
      val representation = adaptationSet.representations[i]
      val index: DashSegmentIndex? =
          try {
            getSegmentIndex(dataSource, adaptationSet.type, representation, removing)
                ?: throw DownloadException("Missing megment index")
          } catch (e: IOException) {
            if (!removing) {
              throw e
            }
            continue
          }

      val segmentCount = index!!.getSegmentCount(periodDurationUs)
      if (segmentCount == C.LENGTH_UNSET.toLong()) {
        throw DownloadException("Unbounded segment index")
      }

      val baseUrl = representation.baseUrls[0].url
      val initializationUri = representation.initializationUri
      if (initializationUri != null) {
        addSegment(representation, baseUrl, periodStartUs, initializationUri, out)
      }
      val indexUri = representation.indexUri
      if (indexUri != null) {
        addSegment(representation, baseUrl, periodStartUs, indexUri, out)
      }
      val firstSegmentNum = index.getFirstSegmentNum()
      val lastSegmentNum = firstSegmentNum + segmentCount - 1
      for (j in firstSegmentNum..lastSegmentNum) {
        addSegment(
            representation,
            baseUrl,
            periodStartUs + index.getTimeUs(j),
            index.getSegmentUrl(j)!!,
            out)
      }
    }
  }

  private fun addSegment(
      representation: Representation,
      baseUrl: String,
      startTimeUs: Long,
      rangedUri: RangedUri,
      out: ArrayList<Segment>
  ) {
    val dataSpec = DashUtil.buildDataSpec(representation, baseUrl, rangedUri, /* flags= */ 0)
    out.add(Segment(startTimeUs, dataSpec))
  }

  @Throws(IOException::class, InterruptedException::class)
  private fun getSegmentIndex(
      dataSource: DataSource,
      trackType: Int,
      representation: Representation,
      removing: Boolean
  ): DashSegmentIndex? {
    val index = representation.index
    if (index != null) {
      return index
    }
    val runnable =
        object : RunnableFutureTask<ChunkIndex, IOException>() {
          @Throws(IOException::class)
          override fun doWork(): ChunkIndex {
            return DashUtil.loadChunkIndex(dataSource, trackType, representation)!!
          }
        }
    execute(runnable, removing)
    val seedChunkIndex = runnable.get()
    return if (seedChunkIndex == null) {
      null
    } else {
      DashWrappingSegmentIndex(seedChunkIndex, representation.presentationTimeOffsetUs)
    }
  }
}
