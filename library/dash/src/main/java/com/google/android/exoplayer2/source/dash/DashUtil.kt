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
package com.google.android.exoplayer2.source.dash

import android.net.Uri
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.C.TrackType
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.extractor.ChunkIndex
import com.google.android.exoplayer2.extractor.Extractor
import com.google.android.exoplayer2.extractor.mkv.MatroskaExtractor
import com.google.android.exoplayer2.extractor.mp4.FragmentedMp4Extractor
import com.google.android.exoplayer2.source.chunk.BundledChunkExtractor
import com.google.android.exoplayer2.source.chunk.ChunkExtractor
import com.google.android.exoplayer2.source.chunk.InitializationChunk
import com.google.android.exoplayer2.source.dash.manifest.DashManifest
import com.google.android.exoplayer2.source.dash.manifest.DashManifestParser
import com.google.android.exoplayer2.source.dash.manifest.Period
import com.google.android.exoplayer2.source.dash.manifest.RangedUri
import com.google.android.exoplayer2.source.dash.manifest.Representation
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.ParsingLoadable
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.MimeTypes
import java.io.IOException

/** Utility methods for DASH streams. */
class DashUtil private constructor() {

  companion object {
    /**
     * Builds a [DataSpec] for a given [RangedUri] belonging to [Representation].
     *
     * @param representation The [Representation] to which the request belongs.
     * @param baseUrl The base url with which to resolve the request URI.
     * @param requestUri The [RangedUri] of the data to request.
     * @param flags Flags to be set on the returned [DataSpec]. See [DataSpec.Builder.setFlags].
     * @return The [DataSpec].
     */
    @JvmStatic
    fun buildDataSpec(
        representation: Representation,
        baseUrl: String,
        requestUri: RangedUri,
        flags: Int
    ): DataSpec {
      return DataSpec.Builder()
          .setUri(requestUri.resolveUri(baseUrl))
          .setPosition(requestUri.start)
          .setLength(requestUri.length)
          .setKey(resolveCacheKey(representation, requestUri))
          .setFlags(flags)
          .build()
    }

    /**
     * Builds a [DataSpec] for a given [RangedUri] belonging to [Representation].
     *
     * <p>Uses the first base URL of the representation to build the data spec.
     *
     * @param representation The [Representation] to which the request belongs.
     * @param requestUri The [RangedUri] of the data to request.
     * @param flags Flags to be set on the returned [DataSpec]. See [DataSpec.Builder.setFlags].
     * @return The [DataSpec].
     */
    @JvmStatic
    fun buildDataSpec(
        representation: Representation,
        requestUri: RangedUri,
        flags: Int
    ): DataSpec {
      return buildDataSpec(representation, representation.baseUrls[0].url, requestUri, flags)
    }

    /**
     * Loads a DASH manifest.
     *
     * @param dataSource The [DataSource] from which the manifest should be read.
     * @param uri The [Uri] of the manifest to be read.
     * @return An instance of [DashManifest].
     * @throws IOException Thrown when there is an error while loading.
     */
    @JvmStatic
    @Throws(IOException::class)
    fun loadManifest(dataSource: DataSource, uri: Uri): DashManifest {
      return ParsingLoadable.load(dataSource, DashManifestParser(), uri, C.DATA_TYPE_MANIFEST)
    }

    /**
     * Loads a [Format] for acquiring keys for a given period in a DASH manifest.
     *
     * @param dataSource The [DataSource] from which data should be loaded.
     * @param period The [Period].
     * @return The loaded [Format], or null if none is defined.
     * @throws IOException Thrown when there is an error while loading.
     */
    @JvmStatic
    @Throws(IOException::class)
    fun loadFormatWithDrmInitData(dataSource: DataSource, period: Period): Format? {
      var primaryTrackType: @TrackType Int = C.TRACK_TYPE_VIDEO
      var representation = getFirstRepresentation(period, primaryTrackType)
      if (representation == null) {
        primaryTrackType = C.TRACK_TYPE_AUDIO
        representation = getFirstRepresentation(period, primaryTrackType)
        if (representation == null) {
          return null
        }
      }
      val manifestFormat = representation.format
      val sampleFormat = loadSampleFormat(dataSource, primaryTrackType, representation)
      return sampleFormat?.withManifestFormatInfo(manifestFormat) ?: manifestFormat
    }

    /**
     * Loads initialization data for the `representation` and returns the sample [Format].
     *
     * @param dataSource The source from which the data should be loaded.
     * @param trackType The type of the representation. Typically one of the [C] `TRACK_TYPE_*` constants.
     * @param representation The representation which initialization chunk belongs to.
     * @param baseUrlIndex The index of the base URL to be picked from the [Representation.baseUrls] list of base URLs.
     * @return the sample [Format] of the given representation.
     * @throws IOException Thrown when there is an error while loading.
     */
    @JvmStatic
    @Throws(IOException::class)
    fun loadSampleFormat(
        dataSource: DataSource,
        trackType: Int,
        representation: Representation,
        baseUrlIndex: Int
    ): Format? {
      if (representation.getInitializationUri() == null) {
        return null
      }
      val chunkExtractor = newChunkExtractor(trackType, representation.format)
      try {
        loadInitializationData(
            chunkExtractor, dataSource, representation, baseUrlIndex, /* loadIndex= */ false)
      } finally {
        chunkExtractor.release()
      }
      return Assertions.checkStateNotNull(chunkExtractor.getSampleFormats())!![0]
    }

    /**
     * Loads initialization data for the `representation` and returns the sample [Format].
     *
     * <p>Uses the first base URL for loading the format.
     *
     * @param dataSource The source from which the data should be loaded.
     * @param trackType The type of the representation. Typically one of the [C] `TRACK_TYPE_*` constants.
     * @param representation The representation which initialization chunk belongs to.
     * @return the sample [Format] of the given representation.
     * @throws IOException Thrown when there is an error while loading.
     */
    @JvmStatic
    @Throws(IOException::class)
    fun loadSampleFormat(
        dataSource: DataSource,
        trackType: Int,
        representation: Representation
    ): Format? {
      return loadSampleFormat(dataSource, trackType, representation, /* baseUrlIndex= */ 0)
    }

    /**
     * Loads initialization and index data for the `representation` and returns the [ChunkIndex].
     *
     * @param dataSource The source from which the data should be loaded.
     * @param trackType The type of the representation. Typically one of the [C] `TRACK_TYPE_*` constants.
     * @param representation The representation which initialization chunk belongs to.
     * @param baseUrlIndex The index of the base URL with which to resolve the request URI.
     * @return The [ChunkIndex] of the given representation, or null if no initialization or index data exists.
     * @throws IOException Thrown when there is an error while loading.
     */
    @JvmStatic
    @Throws(IOException::class)
    fun loadChunkIndex(
        dataSource: DataSource,
        trackType: Int,
        representation: Representation,
        baseUrlIndex: Int
    ): ChunkIndex? {
      if (representation.getInitializationUri() == null) {
        return null
      }
      val chunkExtractor = newChunkExtractor(trackType, representation.format)
      try {
        loadInitializationData(
            chunkExtractor, dataSource, representation, baseUrlIndex, /* loadIndex= */ true)
      } finally {
        chunkExtractor.release()
      }
      return chunkExtractor.getChunkIndex()
    }

    /**
     * Loads initialization and index data for the `representation` and returns the [ChunkIndex].
     *
     * <p>Uses the first base URL for loading the index.
     *
     * @param dataSource The source from which the data should be loaded.
     * @param trackType The type of the representation. Typically one of the [C] `TRACK_TYPE_*` constants.
     * @param representation The representation which initialization chunk belongs to.
     * @return The [ChunkIndex] of the given representation, or null if no initialization or index data exists.
     * @throws IOException Thrown when there is an error while loading.
     */
    @JvmStatic
    @Throws(IOException::class)
    fun loadChunkIndex(
        dataSource: DataSource,
        trackType: Int,
        representation: Representation
    ): ChunkIndex? {
      return loadChunkIndex(dataSource, trackType, representation, /* baseUrlIndex= */ 0)
    }

    /**
     * Loads initialization data for the `representation` and optionally index data then returns
     * a [BundledChunkExtractor] which contains the output.
     *
     * @param chunkExtractor The [ChunkExtractor] to use.
     * @param dataSource The source from which the data should be loaded.
     * @param representation The representation which initialization chunk belongs to.
     * @param loadIndex Whether to load index data too.
     * @throws IOException Thrown when there is an error while loading.
     */
    @JvmStatic
    @Throws(IOException::class)
    fun loadInitializationData(
        chunkExtractor: ChunkExtractor,
        dataSource: DataSource,
        representation: Representation,
        loadIndex: Boolean
    ) {
      loadInitializationData(
          chunkExtractor, dataSource, representation, /* baseUrlIndex= */ 0, loadIndex)
    }

    private fun loadInitializationData(
        chunkExtractor: ChunkExtractor,
        dataSource: DataSource,
        representation: Representation,
        baseUrlIndex: Int,
        loadIndex: Boolean
    ) {
      val initializationUri = Assertions.checkNotNull(representation.getInitializationUri())!!
      var requestUri: RangedUri?
      if (loadIndex) {
        val indexUri = representation.getIndexUri()
            ?: return
        requestUri = initializationUri.attemptMerge(indexUri, representation.baseUrls[baseUrlIndex].url)
        if (requestUri == null) {
          loadInitializationData(
              dataSource, representation, baseUrlIndex, chunkExtractor, initializationUri)
          requestUri = indexUri
        }
      } else {
        requestUri = initializationUri
      }
      loadInitializationData(dataSource, representation, baseUrlIndex, chunkExtractor, requestUri)
    }

    private fun loadInitializationData(
        dataSource: DataSource,
        representation: Representation,
        baseUrlIndex: Int,
        chunkExtractor: ChunkExtractor,
        requestUri: RangedUri
    ) {
      val dataSpec =
          buildDataSpec(
              representation,
              representation.baseUrls[baseUrlIndex].url,
              requestUri,
              /* flags= */ 0)
      val initializationChunk =
          InitializationChunk(
              dataSource,
              dataSpec,
              representation.format,
              C.SELECTION_REASON_UNKNOWN,
              /* trackSelectionData= */ null,
              chunkExtractor)
      initializationChunk.load()
    }

    /**
     * Resolves the cache key to be used when requesting the given ranged URI for the given [Representation].
     *
     * @param representation The [Representation] to which the URI belongs to.
     * @param rangedUri The URI for which to resolve the cache key.
     * @return The cache key.
     */
    @JvmStatic
    fun resolveCacheKey(representation: Representation, rangedUri: RangedUri): String {
      val cacheKey = representation.cacheKey
      return cacheKey ?: rangedUri.resolveUri(representation.baseUrls[0].url).toString()
    }

    private fun newChunkExtractor(trackType: Int, format: Format): ChunkExtractor {
      val mimeType = format.containerMimeType
      val isWebm =
          mimeType != null &&
              (mimeType.startsWith(MimeTypes.VIDEO_WEBM) || mimeType.startsWith(MimeTypes.AUDIO_WEBM))
      val extractor: Extractor = if (isWebm) MatroskaExtractor() else FragmentedMp4Extractor()
      return BundledChunkExtractor(extractor, trackType, format)
    }

    private fun getFirstRepresentation(period: Period, @TrackType type: Int): Representation? {
      val index = period.getAdaptationSetIndex(type)
      if (index == C.INDEX_UNSET) {
        return null
      }
      val representations = period.adaptationSets[index].representations
      return if (representations.isEmpty()) null else representations[0]
    }
  }
}
