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
package com.google.android.exoplayer2.source.dash

import android.os.SystemClock
import androidx.annotation.CheckResult
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.C.TrackType
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.SeekParameters
import com.google.android.exoplayer2.analytics.PlayerId
import com.google.android.exoplayer2.source.BehindLiveWindowException
import com.google.android.exoplayer2.source.chunk.BaseMediaChunkIterator
import com.google.android.exoplayer2.source.chunk.BundledChunkExtractor
import com.google.android.exoplayer2.source.chunk.Chunk
import com.google.android.exoplayer2.source.chunk.ChunkExtractor
import com.google.android.exoplayer2.source.chunk.ChunkHolder
import com.google.android.exoplayer2.source.chunk.ContainerMediaChunk
import com.google.android.exoplayer2.source.chunk.InitializationChunk
import com.google.android.exoplayer2.source.chunk.MediaChunk
import com.google.android.exoplayer2.source.chunk.MediaChunkIterator
import com.google.android.exoplayer2.source.chunk.SingleSampleMediaChunk
import com.google.android.exoplayer2.source.dash.PlayerEmsgHandler.PlayerTrackEmsgHandler
import com.google.android.exoplayer2.source.dash.manifest.BaseUrl
import com.google.android.exoplayer2.source.dash.manifest.DashManifest
import com.google.android.exoplayer2.source.dash.manifest.RangedUri
import com.google.android.exoplayer2.source.dash.manifest.Representation
import com.google.android.exoplayer2.trackselection.ExoTrackSelection
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.HttpDataSource.InvalidResponseCodeException
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy
import com.google.android.exoplayer2.upstream.LoaderErrorThrower
import com.google.android.exoplayer2.upstream.TransferListener
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Util
import java.io.IOException
import java.util.ArrayList
import kotlin.math.max
import kotlin.math.min

/** A default [DashChunkSource] implementation. */
open class DefaultDashChunkSource(
    chunkExtractorFactory: ChunkExtractor.Factory,
    private val manifestLoaderErrorThrower: LoaderErrorThrower?,
    manifest: DashManifest?,
    private val baseUrlExclusionList: BaseUrlExclusionList?,
    private val adaptationSetIndices: IntArray?,
    private var trackSelection: ExoTrackSelection?,
    private val trackType: @TrackType Int,
    private val dataSource: DataSource,
    private val elapsedRealtimeOffsetMs: Long,
    private val maxSegmentsPerLoad: Int,
    enableEventMessageTrack: Boolean,
    closedCaptionFormats: List<Format?>?,
    private val playerTrackEmsgHandler: PlayerTrackEmsgHandler?,
    playerId: PlayerId?
) : DashChunkSource {

  class Factory @JvmOverloads constructor(
      private val chunkExtractorFactory: ChunkExtractor.Factory,
      private val dataSourceFactory: DataSource.Factory,
      private val maxSegmentsPerLoad: Int = 1
  ) : DashChunkSource.Factory {

    @JvmOverloads
    constructor(
        dataSourceFactory: DataSource.Factory,
        maxSegmentsPerLoad: Int = 1
    ) : this(BundledChunkExtractor.FACTORY, dataSourceFactory, maxSegmentsPerLoad)

    override fun createDashChunkSource(
        manifestLoaderErrorThrower: LoaderErrorThrower?,
        manifest: DashManifest?,
        baseUrlExclusionList: BaseUrlExclusionList?,
        periodIndex: Int,
        adaptationSetIndices: IntArray?,
        trackSelection: ExoTrackSelection?,
        trackType: Int,
        elapsedRealtimeOffsetMs: Long,
        enableEventMessageTrack: Boolean,
        closedCaptionFormats: List<Format?>?,
        playerEmsgHandler: PlayerTrackEmsgHandler?,
        transferListener: TransferListener?,
        playerId: PlayerId?
    ): DashChunkSource {
      val dataSource = dataSourceFactory.createDataSource()!!
      if (transferListener != null) {
        dataSource.addTransferListener(transferListener)
      }
      return DefaultDashChunkSource(
          chunkExtractorFactory,
          manifestLoaderErrorThrower,
          manifest,
          baseUrlExclusionList,
          periodIndex,
          adaptationSetIndices,
          trackSelection,
          trackType,
          dataSource,
          elapsedRealtimeOffsetMs,
          maxSegmentsPerLoad,
          enableEventMessageTrack,
          closedCaptionFormats,
          playerEmsgHandler,
          playerId)
    }
  }

  @JvmField protected val representationHolders: Array<RepresentationHolder>

  private var manifest: DashManifest? = manifest
  private var periodIndex: Int = 0
  private var fatalError: IOException? = null
  private var missingLastSegment: Boolean = false

  init {
    val nonNullManifest = Assertions.checkNotNull(manifest)!!
    val nonNullTrackSelection = Assertions.checkNotNull(trackSelection)!!
    val nonNullBaseUrlExclusionList = Assertions.checkNotNull(baseUrlExclusionList)!!
    val periodDurationUs = nonNullManifest.getPeriodDurationUs(periodIndex)

    val representations = getRepresentations()
    representationHolders =
        Array(nonNullTrackSelection.length()) { i ->
          val representation = representations[nonNullTrackSelection.getIndexInTrackGroup(i)]
          val selectedBaseUrl = nonNullBaseUrlExclusionList.selectBaseUrl(representation.baseUrls)
          RepresentationHolder(
              periodDurationUs,
              representation,
              selectedBaseUrl ?: representation.baseUrls[0],
              chunkExtractorFactory.createProgressiveMediaExtractor(
                  trackType,
                  representation.format,
                  enableEventMessageTrack,
                  closedCaptionFormats ?: emptyList(),
                  playerTrackEmsgHandler,
                  playerId),
              /* segmentNumShift= */ 0,
              representation.index)
        }
  }

  constructor(
      chunkExtractorFactory: ChunkExtractor.Factory,
      manifestLoaderErrorThrower: LoaderErrorThrower?,
      manifest: DashManifest?,
      baseUrlExclusionList: BaseUrlExclusionList?,
      periodIndex: Int,
      adaptationSetIndices: IntArray?,
      trackSelection: ExoTrackSelection?,
      trackType: @TrackType Int,
      dataSource: DataSource,
      elapsedRealtimeOffsetMs: Long,
      maxSegmentsPerLoad: Int,
      enableEventMessageTrack: Boolean,
      closedCaptionFormats: List<Format?>?,
      playerTrackEmsgHandler: PlayerTrackEmsgHandler?,
      playerId: PlayerId?
  ) : this(
      chunkExtractorFactory,
      manifestLoaderErrorThrower,
      manifest,
      baseUrlExclusionList,
      adaptationSetIndices,
      trackSelection,
      trackType,
      dataSource,
      elapsedRealtimeOffsetMs,
      maxSegmentsPerLoad,
      enableEventMessageTrack,
      closedCaptionFormats,
      playerTrackEmsgHandler,
      playerId) {
    this.periodIndex = periodIndex
  }

  override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters?): Long {
    val parameters = seekParameters ?: SeekParameters.DEFAULT
    for (representationHolder in representationHolders) {
      if (representationHolder.segmentIndex != null) {
        val segmentNum = representationHolder.getSegmentNum(positionUs)
        val firstSyncUs = representationHolder.getSegmentStartTimeUs(segmentNum)
        val segmentCount = representationHolder.segmentCount
        val secondSyncUs =
            if (firstSyncUs < positionUs &&
                (segmentCount == DashSegmentIndex.INDEX_UNBOUNDED.toLong() ||
                    segmentNum < representationHolder.firstSegmentNum + segmentCount - 1)) {
              representationHolder.getSegmentStartTimeUs(segmentNum + 1)
            } else {
              firstSyncUs
            }
        return parameters.resolveSeekPositionUs(positionUs, firstSyncUs, secondSyncUs)
      }
    }
    return positionUs
  }

  override fun updateManifest(newManifest: DashManifest?, periodIndex: Int) {
    try {
      manifest = newManifest
      this.periodIndex = periodIndex
      val currentManifest = Assertions.checkNotNull(manifest)!!
      val currentTrackSelection = Assertions.checkNotNull(trackSelection)!!
      val periodDurationUs = currentManifest.getPeriodDurationUs(this.periodIndex)
      val representations = getRepresentations()
      for (i in representationHolders.indices) {
        val representation = representations[currentTrackSelection.getIndexInTrackGroup(i)]
        representationHolders[i] =
            representationHolders[i].copyWithNewRepresentation(periodDurationUs, representation)
      }
    } catch (e: BehindLiveWindowException) {
      fatalError = e
    }
  }

  override fun updateTrackSelection(trackSelection: ExoTrackSelection?) {
    this.trackSelection = trackSelection
  }

  @Throws(IOException::class)
  override fun maybeThrowError() {
    if (fatalError != null) {
      throw fatalError!!
    } else {
      manifestLoaderErrorThrower?.maybeThrowError()
    }
  }

  override fun getPreferredQueueSize(playbackPositionUs: Long, queue: List<MediaChunk?>?): Int {
    if (fatalError != null || trackSelection == null || trackSelection!!.length() < 2) {
      return queue?.size ?: 0
    }
    return trackSelection!!.evaluateQueueSize(playbackPositionUs, queue ?: emptyList())
  }

  override fun shouldCancelLoad(
      playbackPositionUs: Long,
      loadingChunk: Chunk?,
      queue: List<MediaChunk?>?
  ): Boolean {
    if (fatalError != null || trackSelection == null || loadingChunk == null) {
      return false
    }
    return trackSelection!!.shouldCancelChunkLoad(playbackPositionUs, loadingChunk, queue ?: emptyList())
  }

  override fun getNextChunk(
      playbackPositionUs: Long,
      loadPositionUs: Long,
      queue: List<MediaChunk?>?,
      out: ChunkHolder?
  ) {
    if (fatalError != null || out == null || trackSelection == null || manifest == null) {
      return
    }

    val currentManifest = manifest!!
    val currentTrackSelection = trackSelection!!
    val nonNullQueue = queue ?: emptyList()

    val bufferedDurationUs = loadPositionUs - playbackPositionUs
    val presentationPositionUs =
        Util.msToUs(currentManifest.availabilityStartTimeMs) +
            Util.msToUs(currentManifest.getPeriod(periodIndex).startMs) +
            loadPositionUs

    if (playerTrackEmsgHandler != null &&
        playerTrackEmsgHandler.maybeRefreshManifestBeforeLoadingNextChunk(presentationPositionUs)) {
      return
    }

    val nowUnixTimeUs = Util.msToUs(Util.getNowUnixTimeMs(elapsedRealtimeOffsetMs))
    val nowPeriodTimeUs = getNowPeriodTimeUs(nowUnixTimeUs)
    val previous = if (nonNullQueue.isEmpty()) null else nonNullQueue[nonNullQueue.size - 1]
    val chunkIterators = arrayOfNulls<MediaChunkIterator>(currentTrackSelection.length())
    for (i in chunkIterators.indices) {
      var representationHolder = representationHolders[i]
      if (representationHolder.segmentIndex == null) {
        chunkIterators[i] = MediaChunkIterator.EMPTY
      } else {
        val firstAvailableSegmentNum =
            representationHolder.getFirstAvailableSegmentNum(nowUnixTimeUs)
        val lastAvailableSegmentNum =
            representationHolder.getLastAvailableSegmentNum(nowUnixTimeUs)
        val segmentNum =
            getSegmentNum(
                representationHolder,
                previous,
                loadPositionUs,
                firstAvailableSegmentNum,
                lastAvailableSegmentNum)
        if (segmentNum < firstAvailableSegmentNum) {
          chunkIterators[i] = MediaChunkIterator.EMPTY
        } else {
          representationHolder = updateSelectedBaseUrl(/* trackIndex= */ i)
          chunkIterators[i] =
              RepresentationSegmentIterator(
                  representationHolder, segmentNum, lastAvailableSegmentNum, nowPeriodTimeUs)
        }
      }
    }

    val availableLiveDurationUs = getAvailableLiveDurationUs(nowUnixTimeUs, playbackPositionUs)
    currentTrackSelection.updateSelectedTrack(
        playbackPositionUs, bufferedDurationUs, availableLiveDurationUs, nonNullQueue, chunkIterators)

    val representationHolder =
        updateSelectedBaseUrl(currentTrackSelection.getSelectedIndex())
    if (representationHolder.chunkExtractor != null) {
      val selectedRepresentation = representationHolder.representation
      var pendingInitializationUri: RangedUri? = null
      var pendingIndexUri: RangedUri? = null
      if (representationHolder.chunkExtractor.getSampleFormats() == null) {
        pendingInitializationUri = selectedRepresentation.initializationUri
      }
      if (representationHolder.segmentIndex == null) {
        pendingIndexUri = selectedRepresentation.indexUri
      }
      if (pendingInitializationUri != null || pendingIndexUri != null) {
        out.chunk =
            newInitializationChunk(
                representationHolder,
                dataSource,
                currentTrackSelection.getSelectedFormat()!!,
                currentTrackSelection.getSelectionReason(),
                currentTrackSelection.getSelectionData(),
                pendingInitializationUri,
                pendingIndexUri)
        return
      }
    }

    val periodDurationUs = representationHolder.periodDurationUs
    val periodEnded = periodDurationUs != C.TIME_UNSET

    if (representationHolder.segmentCount == 0L) {
      out.endOfStream = periodEnded
      return
    }

    val firstAvailableSegmentNum = representationHolder.getFirstAvailableSegmentNum(nowUnixTimeUs)
    val lastAvailableSegmentNum = representationHolder.getLastAvailableSegmentNum(nowUnixTimeUs)
    val segmentNum =
        getSegmentNum(
            representationHolder,
            previous,
            loadPositionUs,
            firstAvailableSegmentNum,
            lastAvailableSegmentNum)
    if (segmentNum < firstAvailableSegmentNum) {
      fatalError = BehindLiveWindowException()
      return
    }

    if (segmentNum > lastAvailableSegmentNum ||
        (missingLastSegment && segmentNum >= lastAvailableSegmentNum)) {
      out.endOfStream = periodEnded
      return
    }

    if (periodEnded && representationHolder.getSegmentStartTimeUs(segmentNum) >= periodDurationUs) {
      out.endOfStream = true
      return
    }

    var maxSegmentCount = min(maxSegmentsPerLoad.toLong(), lastAvailableSegmentNum - segmentNum + 1).toInt()
    if (periodDurationUs != C.TIME_UNSET) {
      while (maxSegmentCount > 1 &&
          representationHolder.getSegmentStartTimeUs(segmentNum + maxSegmentCount - 1) >=
              periodDurationUs) {
        maxSegmentCount--
      }
    }

    val seekTimeUs = if (nonNullQueue.isEmpty()) loadPositionUs else C.TIME_UNSET
    out.chunk =
        newMediaChunk(
            representationHolder,
            dataSource,
            trackType,
            currentTrackSelection.getSelectedFormat()!!,
            currentTrackSelection.getSelectionReason(),
            currentTrackSelection.getSelectionData(),
            segmentNum,
            maxSegmentCount,
            seekTimeUs,
            nowPeriodTimeUs)
  }

  override fun onChunkLoadCompleted(chunk: Chunk?) {
    if (chunk == null) return
    if (chunk is InitializationChunk) {
      val trackIndex = trackSelection!!.indexOf(chunk.trackFormat)
      val representationHolder = representationHolders[trackIndex]
      if (representationHolder.segmentIndex == null) {
        val chunkIndex = representationHolder.chunkExtractor?.getChunkIndex()
        if (chunkIndex != null) {
          representationHolders[trackIndex] =
              representationHolder.copyWithNewSegmentIndex(
                  DashWrappingSegmentIndex(
                      chunkIndex, representationHolder.representation.presentationTimeOffsetUs))
        }
      }
    }
    playerTrackEmsgHandler?.onChunkLoadCompleted(chunk)
  }

  override fun onChunkLoadError(
      chunk: Chunk?,
      cancelable: Boolean,
      loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo?,
      loadErrorHandlingPolicy: LoadErrorHandlingPolicy?
  ): Boolean {
    if (!cancelable || chunk == null || loadErrorInfo == null || loadErrorHandlingPolicy == null) {
      return false
    }
    if (playerTrackEmsgHandler != null && playerTrackEmsgHandler.onChunkLoadError(chunk)) {
      return true
    }
    val currentManifest = manifest ?: return false
    val currentTrackSelection = trackSelection ?: return false

    if (!currentManifest.dynamic &&
        chunk is MediaChunk &&
        loadErrorInfo.exception is InvalidResponseCodeException &&
        (loadErrorInfo.exception as InvalidResponseCodeException).responseCode == 404) {
      val representationHolder =
          representationHolders[currentTrackSelection.indexOf(chunk.trackFormat)]
      val segmentCount = representationHolder.segmentCount
      if (segmentCount != DashSegmentIndex.INDEX_UNBOUNDED.toLong() && segmentCount != 0L) {
        val lastAvailableSegmentNum = representationHolder.firstSegmentNum + segmentCount - 1
        if (chunk.getNextChunkIndex() > lastAvailableSegmentNum) {
          missingLastSegment = true
          return true
        }
      }
    }

    val trackIndex = currentTrackSelection.indexOf(chunk.trackFormat)
    val representationHolder = representationHolders[trackIndex]
    val newBaseUrl =
        baseUrlExclusionList?.selectBaseUrl(representationHolder.representation.baseUrls)
    if (newBaseUrl != null && representationHolder.selectedBaseUrl != newBaseUrl) {
      return true
    }

    val fallbackOptions =
        createFallbackOptions(currentTrackSelection, representationHolder.representation.baseUrls)
    if (!fallbackOptions.isFallbackAvailable(LoadErrorHandlingPolicy.FALLBACK_TYPE_TRACK) &&
        !fallbackOptions.isFallbackAvailable(LoadErrorHandlingPolicy.FALLBACK_TYPE_LOCATION)) {
      return false
    }
    val fallbackSelection =
        loadErrorHandlingPolicy.getFallbackSelectionFor(fallbackOptions, loadErrorInfo)
            ?: return false
    if (!fallbackOptions.isFallbackAvailable(fallbackSelection.type)) {
      return false
    }

    var cancelLoad = false
    if (fallbackSelection.type == LoadErrorHandlingPolicy.FALLBACK_TYPE_TRACK) {
      cancelLoad =
          currentTrackSelection.blacklist(
              currentTrackSelection.indexOf(chunk.trackFormat), fallbackSelection.exclusionDurationMs)
    } else if (fallbackSelection.type == LoadErrorHandlingPolicy.FALLBACK_TYPE_LOCATION) {
      baseUrlExclusionList?.exclude(
          representationHolder.selectedBaseUrl, fallbackSelection.exclusionDurationMs)
      cancelLoad = true
    }
    return cancelLoad
  }

  override fun release() {
    for (representationHolder in representationHolders) {
      representationHolder.chunkExtractor?.release()
    }
  }

  // Internal methods.

  private fun createFallbackOptions(
      trackSelection: ExoTrackSelection,
      baseUrls: List<BaseUrl>
  ): LoadErrorHandlingPolicy.FallbackOptions {
    val nowMs = SystemClock.elapsedRealtime()
    val numberOfTracks = trackSelection.length()
    var numberOfExcludedTracks = 0
    for (i in 0 until numberOfTracks) {
      if (trackSelection.isBlacklisted(i, nowMs)) {
        numberOfExcludedTracks++
      }
    }
    val priorityCount = BaseUrlExclusionList.getPriorityCount(baseUrls)
    val excludedLocations =
        if (baseUrlExclusionList != null)
          priorityCount - baseUrlExclusionList.getPriorityCountAfterExclusion(baseUrls)
        else
          0
    return LoadErrorHandlingPolicy.FallbackOptions(
        /* numberOfLocations= */ priorityCount,
        /* numberOfExcludedLocations= */ excludedLocations,
        numberOfTracks,
        numberOfExcludedTracks)
  }

  private fun getSegmentNum(
      representationHolder: RepresentationHolder,
      previousChunk: MediaChunk?,
      loadPositionUs: Long,
      firstAvailableSegmentNum: Long,
      lastAvailableSegmentNum: Long
  ): Long {
    return previousChunk?.getNextChunkIndex()
        ?: Util.constrainValue(
            representationHolder.getSegmentNum(loadPositionUs),
            firstAvailableSegmentNum,
            lastAvailableSegmentNum)
  }

  private fun getRepresentations(): ArrayList<Representation> {
    val currentManifest = Assertions.checkNotNull(manifest)!!
    val nonNullAdaptationSetIndices = Assertions.checkNotNull(adaptationSetIndices)!!
    val manifestAdaptationSets = currentManifest.getPeriod(periodIndex).adaptationSets
    val representations = ArrayList<Representation>()
    for (adaptationSetIndex in nonNullAdaptationSetIndices) {
      representations.addAll(manifestAdaptationSets[adaptationSetIndex].representations)
    }
    return representations
  }

  private fun getAvailableLiveDurationUs(nowUnixTimeUs: Long, playbackPositionUs: Long): Long {
    val currentManifest = manifest ?: return C.TIME_UNSET
    if (!currentManifest.dynamic) {
      return C.TIME_UNSET
    }
    val lastSegmentNum = representationHolders[0].getLastAvailableSegmentNum(nowUnixTimeUs)
    val lastSegmentEndTimeUs = representationHolders[0].getSegmentEndTimeUs(lastSegmentNum)
    val nowPeriodTimeUs = getNowPeriodTimeUs(nowUnixTimeUs)
    val availabilityEndTimeUs = min(nowPeriodTimeUs, lastSegmentEndTimeUs)
    return max(0L, availabilityEndTimeUs - playbackPositionUs)
  }

  private fun getNowPeriodTimeUs(nowUnixTimeUs: Long): Long {
    val currentManifest = manifest ?: return C.TIME_UNSET
    return if (currentManifest.availabilityStartTimeMs == C.TIME_UNSET) {
      C.TIME_UNSET
    } else {
      nowUnixTimeUs - Util.msToUs(currentManifest.availabilityStartTimeMs + currentManifest.getPeriod(periodIndex).startMs)
    }
  }

  protected open fun newInitializationChunk(
      representationHolder: RepresentationHolder,
      dataSource: DataSource,
      trackFormat: Format,
      trackSelectionReason: Int,
      trackSelectionData: Any?,
      initializationUri: RangedUri?,
      indexUri: RangedUri?
  ): Chunk {
    val representation = representationHolder.representation
    val requestUri: RangedUri? =
        if (initializationUri != null) {
          initializationUri.attemptMerge(indexUri, representationHolder.selectedBaseUrl.url)
              ?: initializationUri
        } else {
          indexUri
        }
    val dataSpec =
        DashUtil.buildDataSpec(
            representation, representationHolder.selectedBaseUrl.url, requestUri!!, /* flags= */ 0)
    return InitializationChunk(
        dataSource,
        dataSpec,
        trackFormat,
        trackSelectionReason,
        trackSelectionData,
        representationHolder.chunkExtractor!!)
  }

  protected open fun newMediaChunk(
      representationHolder: RepresentationHolder,
      dataSource: DataSource,
      trackType: @TrackType Int,
      trackFormat: Format,
      trackSelectionReason: Int,
      trackSelectionData: Any?,
      firstSegmentNum: Long,
      maxSegmentCount: Int,
      seekTimeUs: Long,
      nowPeriodTimeUs: Long
  ): Chunk {
    val representation = representationHolder.representation
    val startTimeUs = representationHolder.getSegmentStartTimeUs(firstSegmentNum)
    var segmentUri = representationHolder.getSegmentUrl(firstSegmentNum)
    if (representationHolder.chunkExtractor == null) {
      val endTimeUs = representationHolder.getSegmentEndTimeUs(firstSegmentNum)
      val flags =
          if (representationHolder.isSegmentAvailableAtFullNetworkSpeed(firstSegmentNum, nowPeriodTimeUs)) {
            0
          } else {
            DataSpec.FLAG_MIGHT_NOT_USE_FULL_NETWORK_SPEED
          }
      val dataSpec =
          DashUtil.buildDataSpec(
              representation, representationHolder.selectedBaseUrl.url, segmentUri, flags)
      return SingleSampleMediaChunk(
          dataSource,
          dataSpec,
          trackFormat,
          trackSelectionReason,
          trackSelectionData,
          startTimeUs,
          endTimeUs,
          firstSegmentNum,
          trackType,
          trackFormat)
    } else {
      var segmentCount = 1
      for (i in 1 until maxSegmentCount) {
        val nextSegmentUri = representationHolder.getSegmentUrl(firstSegmentNum + i)
        val mergedSegmentUri =
            segmentUri.attemptMerge(nextSegmentUri, representationHolder.selectedBaseUrl.url)
                ?: break
        segmentUri = mergedSegmentUri
        segmentCount++
      }
      val segmentNum = firstSegmentNum + segmentCount - 1
      val endTimeUs = representationHolder.getSegmentEndTimeUs(segmentNum)
      val periodDurationUs = representationHolder.periodDurationUs
      val clippedEndTimeUs =
          if (periodDurationUs != C.TIME_UNSET && periodDurationUs <= endTimeUs) {
            periodDurationUs
          } else {
            C.TIME_UNSET
          }
      val flags =
          if (representationHolder.isSegmentAvailableAtFullNetworkSpeed(segmentNum, nowPeriodTimeUs)) {
            0
          } else {
            DataSpec.FLAG_MIGHT_NOT_USE_FULL_NETWORK_SPEED
          }
      val dataSpec =
          DashUtil.buildDataSpec(
              representation, representationHolder.selectedBaseUrl.url, segmentUri, flags)
      val sampleOffsetUs = -representation.presentationTimeOffsetUs
      return ContainerMediaChunk(
          dataSource,
          dataSpec,
          trackFormat,
          trackSelectionReason,
          trackSelectionData,
          startTimeUs,
          endTimeUs,
          seekTimeUs,
          clippedEndTimeUs,
          firstSegmentNum,
          segmentCount,
          sampleOffsetUs,
          representationHolder.chunkExtractor)
    }
  }

  private fun updateSelectedBaseUrl(trackIndex: Int): RepresentationHolder {
    var representationHolder = representationHolders[trackIndex]
    val selectedBaseUrl =
        baseUrlExclusionList?.selectBaseUrl(representationHolder.representation.baseUrls)
    if (selectedBaseUrl != null && selectedBaseUrl != representationHolder.selectedBaseUrl) {
      representationHolder = representationHolder.copyWithNewSelectedBaseUrl(selectedBaseUrl)
      representationHolders[trackIndex] = representationHolder
    }
    return representationHolder
  }

  // Protected classes.

  /** [MediaChunkIterator] wrapping a [RepresentationHolder]. */
  protected class RepresentationSegmentIterator(
      private val representationHolder: RepresentationHolder,
      firstAvailableSegmentNum: Long,
      lastAvailableSegmentNum: Long,
      private val nowPeriodTimeUs: Long
  ) : BaseMediaChunkIterator(firstAvailableSegmentNum, lastAvailableSegmentNum) {

    override fun getDataSpec(): DataSpec {
      checkInBounds()
      val currentIndex = getCurrentIndex()
      val segmentUri = representationHolder.getSegmentUrl(currentIndex)
      val flags =
          if (representationHolder.isSegmentAvailableAtFullNetworkSpeed(currentIndex, nowPeriodTimeUs)) {
            0
          } else {
            DataSpec.FLAG_MIGHT_NOT_USE_FULL_NETWORK_SPEED
          }
      return DashUtil.buildDataSpec(
          representationHolder.representation,
          representationHolder.selectedBaseUrl.url,
          segmentUri,
          flags)
    }

    override fun getChunkStartTimeUs(): Long {
      checkInBounds()
      return representationHolder.getSegmentStartTimeUs(getCurrentIndex())
    }

    override fun getChunkEndTimeUs(): Long {
      checkInBounds()
      return representationHolder.getSegmentEndTimeUs(getCurrentIndex())
    }
  }

  /** Holds information about a snapshot of a single [Representation]. */
  protected class RepresentationHolder internal constructor(
      @JvmField val periodDurationUs: Long,
      @JvmField val representation: Representation,
      @JvmField val selectedBaseUrl: BaseUrl,
      @JvmField val chunkExtractor: ChunkExtractor?,
      private val segmentNumShift: Long,
      @JvmField val segmentIndex: DashSegmentIndex?
  ) {

    @CheckResult
    internal fun copyWithNewRepresentation(
        newPeriodDurationUs: Long,
        newRepresentation: Representation
    ): RepresentationHolder {
      val oldIndex = representation.index
      val newIndex = newRepresentation.index

      if (oldIndex == null) {
        return RepresentationHolder(
            newPeriodDurationUs,
            newRepresentation,
            selectedBaseUrl,
            chunkExtractor,
            segmentNumShift,
            oldIndex)
      }

      if (!oldIndex.isExplicit()) {
        return RepresentationHolder(
            newPeriodDurationUs,
            newRepresentation,
            selectedBaseUrl,
            chunkExtractor,
            segmentNumShift,
            newIndex)
      }

      val oldIndexSegmentCount = oldIndex.getSegmentCount(newPeriodDurationUs)
      if (oldIndexSegmentCount == 0L) {
        return RepresentationHolder(
            newPeriodDurationUs,
            newRepresentation,
            selectedBaseUrl,
            chunkExtractor,
            segmentNumShift,
            newIndex)
      }

      val oldIndexFirstSegmentNum = oldIndex.getFirstSegmentNum()
      val oldIndexStartTimeUs = oldIndex.getTimeUs(oldIndexFirstSegmentNum)
      val oldIndexLastSegmentNum = oldIndexFirstSegmentNum + oldIndexSegmentCount - 1
      val oldIndexEndTimeUs =
          oldIndex.getTimeUs(oldIndexLastSegmentNum) +
              oldIndex.getDurationUs(oldIndexLastSegmentNum, newPeriodDurationUs)
      val newIndexFirstSegmentNum = newIndex!!.getFirstSegmentNum()
      val newIndexStartTimeUs = newIndex.getTimeUs(newIndexFirstSegmentNum)
      var newSegmentNumShift = segmentNumShift
      if (oldIndexEndTimeUs == newIndexStartTimeUs) {
        newSegmentNumShift += oldIndexLastSegmentNum + 1 - newIndexFirstSegmentNum
      } else if (oldIndexEndTimeUs < newIndexStartTimeUs) {
        throw BehindLiveWindowException()
      } else if (newIndexStartTimeUs < oldIndexStartTimeUs) {
        newSegmentNumShift -=
            newIndex.getSegmentNum(oldIndexStartTimeUs, newPeriodDurationUs) -
                oldIndexFirstSegmentNum
      } else {
        newSegmentNumShift +=
            oldIndex.getSegmentNum(newIndexStartTimeUs, newPeriodDurationUs) -
                newIndexFirstSegmentNum
      }
      return RepresentationHolder(
          newPeriodDurationUs,
          newRepresentation,
          selectedBaseUrl,
          chunkExtractor,
          newSegmentNumShift,
          newIndex)
    }

    @CheckResult
    internal fun copyWithNewSegmentIndex(segmentIndex: DashSegmentIndex): RepresentationHolder {
      return RepresentationHolder(
          periodDurationUs,
          representation,
          selectedBaseUrl,
          chunkExtractor,
          segmentNumShift,
          segmentIndex)
    }

    @CheckResult
    internal fun copyWithNewSelectedBaseUrl(selectedBaseUrl: BaseUrl): RepresentationHolder {
      return RepresentationHolder(
          periodDurationUs,
          representation,
          selectedBaseUrl,
          chunkExtractor,
          segmentNumShift,
          segmentIndex)
    }

    val firstSegmentNum: Long
      get() = segmentIndex!!.getFirstSegmentNum() + segmentNumShift

    fun getFirstAvailableSegmentNum(nowUnixTimeUs: Long): Long {
      return segmentIndex!!.getFirstAvailableSegmentNum(periodDurationUs, nowUnixTimeUs) +
          segmentNumShift
    }

    val segmentCount: Long
      get() = segmentIndex!!.getSegmentCount(periodDurationUs)

    fun getSegmentStartTimeUs(segmentNum: Long): Long {
      return segmentIndex!!.getTimeUs(segmentNum - segmentNumShift)
    }

    fun getSegmentEndTimeUs(segmentNum: Long): Long {
      return getSegmentStartTimeUs(segmentNum) +
          segmentIndex!!.getDurationUs(segmentNum - segmentNumShift, periodDurationUs)
    }

    fun getSegmentNum(positionUs: Long): Long {
      return segmentIndex!!.getSegmentNum(positionUs, periodDurationUs) + segmentNumShift
    }

    fun getSegmentUrl(segmentNum: Long): RangedUri {
      return segmentIndex!!.getSegmentUrl(segmentNum - segmentNumShift)!!
    }

    fun getLastAvailableSegmentNum(nowUnixTimeUs: Long): Long {
      return getFirstAvailableSegmentNum(nowUnixTimeUs) +
          segmentIndex!!.getAvailableSegmentCount(periodDurationUs, nowUnixTimeUs) -
          1
    }

    fun isSegmentAvailableAtFullNetworkSpeed(segmentNum: Long, nowPeriodTimeUs: Long): Boolean {
      if (segmentIndex!!.isExplicit()) {
        return true
      }
      return nowPeriodTimeUs == C.TIME_UNSET || getSegmentEndTimeUs(segmentNum) <= nowPeriodTimeUs
    }
  }
}
