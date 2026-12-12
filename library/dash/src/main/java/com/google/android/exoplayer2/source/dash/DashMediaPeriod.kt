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

import android.util.Pair
import android.util.SparseArray
import android.util.SparseIntArray
import androidx.annotation.IntDef
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.C.TrackType
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.SeekParameters
import com.google.android.exoplayer2.analytics.PlayerId
import com.google.android.exoplayer2.drm.DrmSessionEventListener
import com.google.android.exoplayer2.drm.DrmSessionManager
import com.google.android.exoplayer2.offline.StreamKey
import com.google.android.exoplayer2.source.CompositeSequenceableLoaderFactory
import com.google.android.exoplayer2.source.EmptySampleStream
import com.google.android.exoplayer2.source.MediaPeriod
import com.google.android.exoplayer2.source.MediaSourceEventListener
import com.google.android.exoplayer2.source.SampleStream
import com.google.android.exoplayer2.source.SequenceableLoader
import com.google.android.exoplayer2.source.TrackGroup
import com.google.android.exoplayer2.source.TrackGroupArray
import com.google.android.exoplayer2.source.chunk.ChunkSampleStream
import com.google.android.exoplayer2.source.dash.PlayerEmsgHandler.PlayerEmsgCallback
import com.google.android.exoplayer2.source.dash.PlayerEmsgHandler.PlayerTrackEmsgHandler
import com.google.android.exoplayer2.source.dash.manifest.AdaptationSet
import com.google.android.exoplayer2.source.dash.manifest.DashManifest
import com.google.android.exoplayer2.source.dash.manifest.Descriptor
import com.google.android.exoplayer2.source.dash.manifest.EventStream
import com.google.android.exoplayer2.source.dash.manifest.Representation
import com.google.android.exoplayer2.trackselection.ExoTrackSelection
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy
import com.google.android.exoplayer2.upstream.LoaderErrorThrower
import com.google.android.exoplayer2.upstream.TransferListener
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.Util
import com.google.common.primitives.Ints
import java.io.IOException
import java.util.ArrayList
import java.util.Arrays
import java.util.IdentityHashMap
import java.util.regex.Pattern
import kotlin.math.min

/** A DASH [MediaPeriod]. */
internal class DashMediaPeriod(
    @JvmField val id: Int,
    private var manifest: DashManifest,
    private val baseUrlExclusionList: BaseUrlExclusionList,
    private var periodIndex: Int,
    private val chunkSourceFactory: DashChunkSource.Factory,
    private val transferListener: TransferListener?,
    private val drmSessionManager: DrmSessionManager,
    private val drmEventDispatcher: DrmSessionEventListener.EventDispatcher,
    private val loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
    private val mediaSourceEventDispatcher: MediaSourceEventListener.EventDispatcher,
    private val elapsedRealtimeOffsetMs: Long,
    private val manifestLoaderErrorThrower: LoaderErrorThrower,
    private val allocator: Allocator,
    private val compositeSequenceableLoaderFactory: CompositeSequenceableLoaderFactory,
    playerEmsgCallback: PlayerEmsgCallback,
    private val playerId: PlayerId
) : MediaPeriod,
    SequenceableLoader.Callback<ChunkSampleStream<DashChunkSource>>,
    ChunkSampleStream.ReleaseCallback<DashChunkSource> {

  private val trackGroups: TrackGroupArray
  private val trackGroupInfos: Array<TrackGroupInfo>
  private val playerEmsgHandler: PlayerEmsgHandler = PlayerEmsgHandler(manifest, playerEmsgCallback, allocator)
  private val trackEmsgHandlerBySampleStream: IdentityHashMap<ChunkSampleStream<DashChunkSource>, PlayerTrackEmsgHandler> =
      IdentityHashMap()

  private var callback: MediaPeriod.Callback? = null
  private var sampleStreams: Array<ChunkSampleStream<DashChunkSource>>
  private var eventSampleStreams: Array<EventSampleStream>
  private var compositeSequenceableLoader: SequenceableLoader
  private var eventStreams: List<EventStream>

  init {
    sampleStreams = newSampleStreamArray(0)
    eventSampleStreams = arrayOf()
    compositeSequenceableLoader =
        compositeSequenceableLoaderFactory.createCompositeSequenceableLoader(*sampleStreams)!!
    val period = manifest.getPeriod(periodIndex)
    eventStreams = period.eventStreams
    val result = buildTrackGroups(drmSessionManager, period.adaptationSets, eventStreams)
    trackGroups = result.first
    trackGroupInfos = result.second
  }

  /**
   * Updates the [DashManifest] and the index of this period in the manifest.
   *
   * @param manifest The updated manifest.
   * @param periodIndex the new index of this period in the updated manifest.
   */
  fun updateManifest(manifest: DashManifest, periodIndex: Int) {
    this.manifest = manifest
    this.periodIndex = periodIndex
    playerEmsgHandler.updateManifest(manifest)
    for (sampleStream in sampleStreams) {
      sampleStream.chunkSource.updateManifest(manifest, periodIndex)
    }
    callback?.onContinueLoadingRequested(this)
    eventStreams = manifest.getPeriod(periodIndex).eventStreams
    for (eventSampleStream in eventSampleStreams) {
      for (eventStream in eventStreams) {
        if (eventStream.id() == eventSampleStream.eventStreamId()) {
          val lastPeriodIndex = manifest.periodCount - 1
          eventSampleStream.updateEventStream(
              eventStream,
              /* eventStreamAppendable= */ manifest.dynamic && periodIndex == lastPeriodIndex)
          break
        }
      }
    }
  }

  fun release() {
    playerEmsgHandler.release()
    for (sampleStream in sampleStreams) {
      sampleStream.release(this)
    }
    callback = null
  }

  // ChunkSampleStream.ReleaseCallback implementation.

  @Synchronized
  override fun onSampleStreamReleased(chunkSampleStream: ChunkSampleStream<DashChunkSource>) {
    val trackEmsgHandler = trackEmsgHandlerBySampleStream.remove(chunkSampleStream)
    trackEmsgHandler?.release()
  }

  // MediaPeriod implementation.

  override fun prepare(callback: MediaPeriod.Callback?, positionUs: Long) {
    this.callback = callback
    callback?.onPrepared(this)
  }

  @Throws(IOException::class)
  override fun maybeThrowPrepareError() {
    manifestLoaderErrorThrower.maybeThrowError()
  }

  override fun getTrackGroups(): TrackGroupArray {
    return trackGroups
  }

  override fun getStreamKeys(trackSelections: List<ExoTrackSelection?>?): List<StreamKey> {
    if (trackSelections == null) return emptyList()
    val manifestAdaptationSets = manifest.getPeriod(periodIndex).adaptationSets
    val streamKeys = ArrayList<StreamKey>()
    for (trackSelection in trackSelections) {
      if (trackSelection == null) continue
      val trackGroupIndex = trackGroups.indexOf(trackSelection.getTrackGroup())
      val trackGroupInfo = trackGroupInfos[trackGroupIndex]
      if (trackGroupInfo.trackGroupCategory != TrackGroupInfo.CATEGORY_PRIMARY) {
        // Ignore non-primary tracks.
        continue
      }
      val adaptationSetIndices = trackGroupInfo.adaptationSetIndices
      val trackIndices = IntArray(trackSelection.length())
      for (i in 0 until trackSelection.length()) {
        trackIndices[i] = trackSelection.getIndexInTrackGroup(i)
      }
      Arrays.sort(trackIndices)

      var currentAdaptationSetIndex = 0
      var totalTracksInPreviousAdaptationSets = 0
      var tracksInCurrentAdaptationSet =
          manifestAdaptationSets[adaptationSetIndices[0]].representations.size
      for (trackIndex in trackIndices) {
        while (trackIndex >= totalTracksInPreviousAdaptationSets + tracksInCurrentAdaptationSet) {
          currentAdaptationSetIndex++
          totalTracksInPreviousAdaptationSets += tracksInCurrentAdaptationSet
          tracksInCurrentAdaptationSet =
              manifestAdaptationSets[adaptationSetIndices[currentAdaptationSetIndex]]
                  .representations
                  .size
        }
        streamKeys.add(
            StreamKey(
                periodIndex,
                adaptationSetIndices[currentAdaptationSetIndex],
                trackIndex - totalTracksInPreviousAdaptationSets))
      }
    }
    return streamKeys
  }

  override fun selectTracks(
      selections: Array<ExoTrackSelection?>?,
      mayRetainStreamFlags: BooleanArray?,
      streams: Array<SampleStream?>?,
      streamResetFlags: BooleanArray?,
      positionUs: Long
  ): Long {
    val nonNullSelections = selections ?: arrayOfNulls(0)
    val nonNullMayRetain = mayRetainStreamFlags ?: BooleanArray(0)
    val nonNullStreams = streams ?: arrayOfNulls(0)
    val nonNullResetFlags = streamResetFlags ?: BooleanArray(0)

    val streamIndexToTrackGroupIndex = getStreamIndexToTrackGroupIndex(nonNullSelections)
    releaseDisabledStreams(nonNullSelections, nonNullMayRetain, nonNullStreams)
    releaseOrphanEmbeddedStreams(nonNullSelections, nonNullStreams, streamIndexToTrackGroupIndex)
    selectNewStreams(
        nonNullSelections, nonNullStreams, nonNullResetFlags, positionUs, streamIndexToTrackGroupIndex)

    val sampleStreamList = ArrayList<ChunkSampleStream<DashChunkSource>>()
    val eventSampleStreamList = ArrayList<EventSampleStream>()
    for (sampleStream in nonNullStreams) {
      if (sampleStream is ChunkSampleStream<*>) {
        @Suppress("UNCHECKED_CAST")
        val stream = sampleStream as ChunkSampleStream<DashChunkSource>
        sampleStreamList.add(stream)
      } else if (sampleStream is EventSampleStream) {
        eventSampleStreamList.add(sampleStream)
      }
    }
    sampleStreams = newSampleStreamArray(sampleStreamList.size)
    sampleStreamList.toArray(sampleStreams)
    eventSampleStreams = eventSampleStreamList.toTypedArray()

    compositeSequenceableLoader =
        compositeSequenceableLoaderFactory.createCompositeSequenceableLoader(*sampleStreams)!!
    return positionUs
  }

  override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) {
    for (sampleStream in sampleStreams) {
      sampleStream.discardBuffer(positionUs, toKeyframe)
    }
  }

  override fun reevaluateBuffer(positionUs: Long) {
    compositeSequenceableLoader.reevaluateBuffer(positionUs)
  }

  override fun continueLoading(positionUs: Long): Boolean {
    return compositeSequenceableLoader.continueLoading(positionUs)
  }

  override fun isLoading(): Boolean {
    return compositeSequenceableLoader.isLoading()
  }

  override fun getNextLoadPositionUs(): Long {
    return compositeSequenceableLoader.getNextLoadPositionUs()
  }

  override fun readDiscontinuity(): Long {
    return C.TIME_UNSET
  }

  override fun getBufferedPositionUs(): Long {
    return compositeSequenceableLoader.getBufferedPositionUs()
  }

  override fun seekToUs(positionUs: Long): Long {
    for (sampleStream in sampleStreams) {
      sampleStream.seekToUs(positionUs)
    }
    for (sampleStream in eventSampleStreams) {
      sampleStream.seekToUs(positionUs)
    }
    return positionUs
  }

  override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters?): Long {
    val parameters = seekParameters ?: SeekParameters.DEFAULT
    for (sampleStream in sampleStreams) {
      if (sampleStream.primaryTrackType == C.TRACK_TYPE_VIDEO) {
        return sampleStream.getAdjustedSeekPositionUs(positionUs, parameters)
      }
    }
    return positionUs
  }

  // SequenceableLoader.Callback implementation.

  override fun onContinueLoadingRequested(source: ChunkSampleStream<DashChunkSource>) {
    callback?.onContinueLoadingRequested(this)
  }

  // Internal methods.

  private fun getStreamIndexToTrackGroupIndex(selections: Array<out ExoTrackSelection?>): IntArray {
    val streamIndexToTrackGroupIndex = IntArray(selections.size)
    for (i in selections.indices) {
      val selection = selections[i]
      if (selection != null) {
        streamIndexToTrackGroupIndex[i] = trackGroups.indexOf(selection.getTrackGroup())
      } else {
        streamIndexToTrackGroupIndex[i] = C.INDEX_UNSET
      }
    }
    return streamIndexToTrackGroupIndex
  }

  private fun releaseDisabledStreams(
      selections: Array<out ExoTrackSelection?>,
      mayRetainStreamFlags: BooleanArray,
      streams: Array<SampleStream?>
  ) {
    for (i in selections.indices) {
      if (selections[i] == null || !mayRetainStreamFlags[i]) {
        val stream = streams[i]
        if (stream is ChunkSampleStream<*>) {
          @Suppress("UNCHECKED_CAST")
          (stream as ChunkSampleStream<DashChunkSource>).release(this)
        } else if (stream is ChunkSampleStream<*>.EmbeddedSampleStream) {
          stream.release()
        }
        streams[i] = null
      }
    }
  }

  private fun releaseOrphanEmbeddedStreams(
      selections: Array<out ExoTrackSelection?>,
      streams: Array<SampleStream?>,
      streamIndexToTrackGroupIndex: IntArray
  ) {
    for (i in selections.indices) {
      val stream = streams[i]
      if (stream is EmptySampleStream || stream is ChunkSampleStream<*>.EmbeddedSampleStream) {
        val primaryStreamIndex = getPrimaryStreamIndex(i, streamIndexToTrackGroupIndex)
        val mayRetainStream =
            if (primaryStreamIndex == C.INDEX_UNSET) {
              stream is EmptySampleStream
            } else {
              (stream is ChunkSampleStream<*>.EmbeddedSampleStream) && stream.parent == streams[primaryStreamIndex]
            }
        if (!mayRetainStream) {
          if (stream is ChunkSampleStream<*>.EmbeddedSampleStream) {
            stream.release()
          }
          streams[i] = null
        }
      }
    }
  }

  private fun selectNewStreams(
      selections: Array<out ExoTrackSelection?>,
      streams: Array<SampleStream?>,
      streamResetFlags: BooleanArray,
      positionUs: Long,
      streamIndexToTrackGroupIndex: IntArray
  ) {
    for (i in selections.indices) {
      val selection = selections[i] ?: continue
      if (streams[i] == null) {
        streamResetFlags[i] = true
        val trackGroupIndex = streamIndexToTrackGroupIndex[i]
        val trackGroupInfo = trackGroupInfos[trackGroupIndex]
        if (trackGroupInfo.trackGroupCategory == TrackGroupInfo.CATEGORY_PRIMARY) {
          streams[i] = buildSampleStream(trackGroupInfo, selection, positionUs)
        } else if (trackGroupInfo.trackGroupCategory == TrackGroupInfo.CATEGORY_MANIFEST_EVENTS) {
          val eventStream = eventStreams[trackGroupInfo.eventStreamGroupIndex]
          val format = selection.getTrackGroup()!!.getFormat(0)
          streams[i] = EventSampleStream(eventStream, format, manifest.dynamic)
        }
      } else if (streams[i] is ChunkSampleStream<*>) {
        @Suppress("UNCHECKED_CAST")
        val stream = streams[i] as ChunkSampleStream<DashChunkSource>
        stream.chunkSource.updateTrackSelection(selection)
      }
    }
    for (i in selections.indices) {
      if (streams[i] == null && selections[i] != null) {
        val trackGroupIndex = streamIndexToTrackGroupIndex[i]
        val trackGroupInfo = trackGroupInfos[trackGroupIndex]
        if (trackGroupInfo.trackGroupCategory == TrackGroupInfo.CATEGORY_EMBEDDED) {
          val primaryStreamIndex = getPrimaryStreamIndex(i, streamIndexToTrackGroupIndex)
          if (primaryStreamIndex == C.INDEX_UNSET) {
            streams[i] = EmptySampleStream()
          } else {
            streams[i] =
                (streams[primaryStreamIndex] as ChunkSampleStream<*>)
                    .selectEmbeddedTrack(positionUs, trackGroupInfo.trackType)
          }
        }
      }
    }
  }

  private fun getPrimaryStreamIndex(
      embeddedStreamIndex: Int,
      streamIndexToTrackGroupIndex: IntArray
  ): Int {
    val embeddedTrackGroupIndex = streamIndexToTrackGroupIndex[embeddedStreamIndex]
    if (embeddedTrackGroupIndex == C.INDEX_UNSET) {
      return C.INDEX_UNSET
    }
    val primaryTrackGroupIndex = trackGroupInfos[embeddedTrackGroupIndex].primaryTrackGroupIndex
    for (i in streamIndexToTrackGroupIndex.indices) {
      val trackGroupIndex = streamIndexToTrackGroupIndex[i]
      if (trackGroupIndex == primaryTrackGroupIndex &&
          trackGroupInfos[trackGroupIndex].trackGroupCategory == TrackGroupInfo.CATEGORY_PRIMARY) {
        return i
      }
    }
    return C.INDEX_UNSET
  }

  private fun buildSampleStream(
      trackGroupInfo: TrackGroupInfo,
      selection: ExoTrackSelection,
      positionUs: Long
  ): ChunkSampleStream<DashChunkSource> {
    var embeddedTrackCount = 0
    val enableEventMessageTrack =
        trackGroupInfo.embeddedEventMessageTrackGroupIndex != C.INDEX_UNSET
    var embeddedEventMessageTrackGroup: TrackGroup? = null
    if (enableEventMessageTrack) {
      embeddedEventMessageTrackGroup =
          trackGroups.get(trackGroupInfo.embeddedEventMessageTrackGroupIndex)
      embeddedTrackCount++
    }
    val enableClosedCaptionTrack =
        trackGroupInfo.embeddedClosedCaptionTrackGroupIndex != C.INDEX_UNSET
    var embeddedClosedCaptionTrackGroup: TrackGroup? = null
    if (enableClosedCaptionTrack) {
      embeddedClosedCaptionTrackGroup =
          trackGroups.get(trackGroupInfo.embeddedClosedCaptionTrackGroupIndex)
      embeddedTrackCount += embeddedClosedCaptionTrackGroup.length
    }

    val embeddedTrackFormats = arrayOfNulls<Format>(embeddedTrackCount)
    val embeddedTrackTypes = IntArray(embeddedTrackCount)
    embeddedTrackCount = 0
    if (enableEventMessageTrack) {
      embeddedTrackFormats[embeddedTrackCount] = embeddedEventMessageTrackGroup!!.getFormat(0)
      embeddedTrackTypes[embeddedTrackCount] = C.TRACK_TYPE_METADATA
      embeddedTrackCount++
    }
    val embeddedClosedCaptionTrackFormats = ArrayList<Format>()
    if (enableClosedCaptionTrack) {
      for (i in 0 until embeddedClosedCaptionTrackGroup!!.length) {
        val format = embeddedClosedCaptionTrackGroup.getFormat(i)
        embeddedTrackFormats[embeddedTrackCount] = format
        embeddedTrackTypes[embeddedTrackCount] = C.TRACK_TYPE_TEXT
        embeddedClosedCaptionTrackFormats.add(format)
        embeddedTrackCount++
      }
    }

    val trackPlayerEmsgHandler =
        if (manifest.dynamic && enableEventMessageTrack)
          playerEmsgHandler.newPlayerTrackEmsgHandler()
        else
          null
    val chunkSource =
        chunkSourceFactory.createDashChunkSource(
            manifestLoaderErrorThrower,
            manifest,
            baseUrlExclusionList,
            periodIndex,
            trackGroupInfo.adaptationSetIndices,
            selection,
            trackGroupInfo.trackType,
            elapsedRealtimeOffsetMs,
            enableEventMessageTrack,
            embeddedClosedCaptionTrackFormats,
            trackPlayerEmsgHandler,
            transferListener,
            playerId)!!
    @Suppress("UNCHECKED_CAST")
    val stream =
        ChunkSampleStream(
            trackGroupInfo.trackType,
            embeddedTrackTypes,
            embeddedTrackFormats as Array<Format>,
            chunkSource,
            this,
            allocator,
            positionUs,
            drmSessionManager,
            drmEventDispatcher,
            loadErrorHandlingPolicy,
            mediaSourceEventDispatcher)
    synchronized(this) {
      trackEmsgHandlerBySampleStream[stream] = trackPlayerEmsgHandler
    }
    return stream
  }

  companion object {
    // Defined by ANSI/SCTE 214-1 2016 7.2.3.
    private val CEA608_SERVICE_DESCRIPTOR_REGEX = Pattern.compile("CC([1-4])=(.+)")

    // Defined by ANSI/SCTE 214-1 2016 7.2.2.
    private val CEA708_SERVICE_DESCRIPTOR_REGEX =
        Pattern.compile("([1-4])=lang:(\\w+)(,.+)?")

    private fun buildTrackGroups(
        drmSessionManager: DrmSessionManager,
        adaptationSets: List<AdaptationSet>,
        eventStreams: List<EventStream>
    ): Pair<TrackGroupArray, Array<TrackGroupInfo>> {
      val groupedAdaptationSetIndices = getGroupedAdaptationSetIndices(adaptationSets)

      val primaryGroupCount = groupedAdaptationSetIndices.size
      val primaryGroupHasEventMessageTrackFlags = BooleanArray(primaryGroupCount)
      val primaryGroupClosedCaptionTrackFormats = arrayOfNulls<Array<Format>>(primaryGroupCount)
      val totalEmbeddedTrackGroupCount =
          identifyEmbeddedTracks(
              primaryGroupCount,
              adaptationSets,
              groupedAdaptationSetIndices,
              primaryGroupHasEventMessageTrackFlags,
              primaryGroupClosedCaptionTrackFormats)

      val totalGroupCount = primaryGroupCount + totalEmbeddedTrackGroupCount + eventStreams.size
      val trackGroups = arrayOfNulls<TrackGroup>(totalGroupCount)
      val trackGroupInfos = arrayOfNulls<TrackGroupInfo>(totalGroupCount)

      val trackGroupCount =
          buildPrimaryAndEmbeddedTrackGroupInfos(
              drmSessionManager,
              adaptationSets,
              groupedAdaptationSetIndices,
              primaryGroupCount,
              primaryGroupHasEventMessageTrackFlags,
              primaryGroupClosedCaptionTrackFormats,
              trackGroups,
              trackGroupInfos)

      buildManifestEventTrackGroupInfos(eventStreams, trackGroups, trackGroupInfos, trackGroupCount)

      @Suppress("UNCHECKED_CAST")
      return Pair.create(
          TrackGroupArray(*(trackGroups as Array<TrackGroup>)),
          trackGroupInfos as Array<TrackGroupInfo>)
    }

    private fun getGroupedAdaptationSetIndices(adaptationSets: List<AdaptationSet>): Array<IntArray> {
      val adaptationSetCount = adaptationSets.size
      val adaptationSetIdToIndex = SparseIntArray(adaptationSetCount)
      val adaptationSetGroupedIndices = ArrayList<MutableList<Int>>(adaptationSetCount)
      val adaptationSetIndexToGroupedIndices = SparseArray<MutableList<Int>>(adaptationSetCount)

      for (i in 0 until adaptationSetCount) {
        adaptationSetIdToIndex.put(adaptationSets[i].id, i)
        val initialGroup = ArrayList<Int>()
        initialGroup.add(i)
        adaptationSetGroupedIndices.add(initialGroup)
        adaptationSetIndexToGroupedIndices.put(i, initialGroup)
      }

      for (i in 0 until adaptationSetCount) {
        var mergedGroupIndex = i
        val adaptationSet = adaptationSets[i]

        var trickPlayProperty = findTrickPlayProperty(adaptationSet.essentialProperties)
        if (trickPlayProperty == null) {
          trickPlayProperty = findTrickPlayProperty(adaptationSet.supplementalProperties)
        }
        if (trickPlayProperty != null) {
          val mainAdaptationSetId = trickPlayProperty.value!!.toInt()
          val mainAdaptationSetIndex =
              adaptationSetIdToIndex.get(mainAdaptationSetId, /* valueIfKeyNotFound= */ -1)
          if (mainAdaptationSetIndex != -1) {
            mergedGroupIndex = mainAdaptationSetIndex
          }
        }

        if (mergedGroupIndex == i) {
          val adaptationSetSwitchingProperty =
              findAdaptationSetSwitchingProperty(adaptationSet.supplementalProperties)
          if (adaptationSetSwitchingProperty != null) {
            val otherAdaptationSetIds = Util.split(adaptationSetSwitchingProperty.value!!, ",")
            for (adaptationSetId in otherAdaptationSetIds) {
              val otherAdaptationSetId =
                  adaptationSetIdToIndex.get(
                      adaptationSetId!!.trim().toInt(), /* valueIfKeyNotFound= */ -1)
              if (otherAdaptationSetId != -1) {
                mergedGroupIndex = min(mergedGroupIndex, otherAdaptationSetId)
              }
            }
          }
        }

        if (mergedGroupIndex != i) {
          val thisGroup = adaptationSetIndexToGroupedIndices.get(i)
          val mergedGroup = adaptationSetIndexToGroupedIndices.get(mergedGroupIndex)
          mergedGroup.addAll(thisGroup)
          adaptationSetIndexToGroupedIndices.put(i, mergedGroup)
          adaptationSetGroupedIndices.remove(thisGroup)
        }
      }

      val groupedAdaptationSetIndices = Array(adaptationSetGroupedIndices.size) { IntArray(0) }
      for (i in groupedAdaptationSetIndices.indices) {
        groupedAdaptationSetIndices[i] = Ints.toArray(adaptationSetGroupedIndices[i])
        Arrays.sort(groupedAdaptationSetIndices[i])
      }
      return groupedAdaptationSetIndices
    }

    private fun identifyEmbeddedTracks(
        primaryGroupCount: Int,
        adaptationSets: List<AdaptationSet>,
        groupedAdaptationSetIndices: Array<IntArray>,
        primaryGroupHasEventMessageTrackFlags: BooleanArray,
        primaryGroupClosedCaptionTrackFormats: Array<Array<Format>?>
    ): Int {
      var numEmbeddedTrackGroups = 0
      for (i in 0 until primaryGroupCount) {
        if (hasEventMessageTrack(adaptationSets, groupedAdaptationSetIndices[i])) {
          primaryGroupHasEventMessageTrackFlags[i] = true
          numEmbeddedTrackGroups++
        }
        primaryGroupClosedCaptionTrackFormats[i] =
            getClosedCaptionTrackFormats(adaptationSets, groupedAdaptationSetIndices[i])
        if (primaryGroupClosedCaptionTrackFormats[i]!!.isNotEmpty()) {
          numEmbeddedTrackGroups++
        }
      }
      return numEmbeddedTrackGroups
    }

    private fun buildPrimaryAndEmbeddedTrackGroupInfos(
        drmSessionManager: DrmSessionManager,
        adaptationSets: List<AdaptationSet>,
        groupedAdaptationSetIndices: Array<IntArray>,
        primaryGroupCount: Int,
        primaryGroupHasEventMessageTrackFlags: BooleanArray,
        primaryGroupClosedCaptionTrackFormats: Array<Array<Format>?>,
        trackGroups: Array<TrackGroup?>,
        trackGroupInfos: Array<TrackGroupInfo?>
    ): Int {
      var trackGroupCount = 0
      for (i in 0 until primaryGroupCount) {
        val adaptationSetIndices = groupedAdaptationSetIndices[i]
        val representations = ArrayList<Representation>()
        for (adaptationSetIndex in adaptationSetIndices) {
          representations.addAll(adaptationSets[adaptationSetIndex].representations)
        }
        val formats = arrayOfNulls<Format>(representations.size)
        for (j in formats.indices) {
          val format = representations[j].format
          formats[j] = format.copyWithCryptoType(drmSessionManager.getCryptoType(format))
        }

        val firstAdaptationSet = adaptationSets[adaptationSetIndices[0]]
        val trackGroupId =
            if (firstAdaptationSet.id != AdaptationSet.ID_UNSET)
              firstAdaptationSet.id.toString()
            else
              "unset:$i"
        val primaryTrackGroupIndex = trackGroupCount++
        val eventMessageTrackGroupIndex =
            if (primaryGroupHasEventMessageTrackFlags[i]) trackGroupCount++ else C.INDEX_UNSET
        val closedCaptionTrackGroupIndex =
            if (primaryGroupClosedCaptionTrackFormats[i]!!.isNotEmpty()) trackGroupCount++ else C.INDEX_UNSET

        @Suppress("UNCHECKED_CAST")
        trackGroups[primaryTrackGroupIndex] = TrackGroup(trackGroupId, *(formats as Array<Format>))
        trackGroupInfos[primaryTrackGroupIndex] =
            TrackGroupInfo.primaryTrack(
                firstAdaptationSet.type,
                adaptationSetIndices,
                primaryTrackGroupIndex,
                eventMessageTrackGroupIndex,
                closedCaptionTrackGroupIndex)
        if (eventMessageTrackGroupIndex != C.INDEX_UNSET) {
          val eventMessageTrackGroupId = "$trackGroupId:emsg"
          val format =
              Format.Builder()
                  .setId(eventMessageTrackGroupId)
                  .setSampleMimeType(MimeTypes.APPLICATION_EMSG)
                  .build()
          trackGroups[eventMessageTrackGroupIndex] = TrackGroup(eventMessageTrackGroupId, format)
          trackGroupInfos[eventMessageTrackGroupIndex] =
              TrackGroupInfo.embeddedEmsgTrack(adaptationSetIndices, primaryTrackGroupIndex)
        }
        if (closedCaptionTrackGroupIndex != C.INDEX_UNSET) {
          val closedCaptionTrackGroupId = "$trackGroupId:cc"
          trackGroups[closedCaptionTrackGroupIndex] =
              TrackGroup(closedCaptionTrackGroupId, *primaryGroupClosedCaptionTrackFormats[i]!!)
          trackGroupInfos[closedCaptionTrackGroupIndex] =
              TrackGroupInfo.embeddedClosedCaptionTrack(adaptationSetIndices, primaryTrackGroupIndex)
        }
      }
      return trackGroupCount
    }

    private fun buildManifestEventTrackGroupInfos(
        eventStreams: List<EventStream>,
        trackGroups: Array<TrackGroup?>,
        trackGroupInfos: Array<TrackGroupInfo?>,
        existingTrackGroupCount: Int
    ) {
      var trackGroupCount = existingTrackGroupCount
      for (i in eventStreams.indices) {
        val eventStream = eventStreams[i]
        val format =
            Format.Builder()
                .setId(eventStream.id())
                .setSampleMimeType(MimeTypes.APPLICATION_EMSG)
                .build()
        val uniqueTrackGroupId = "${eventStream.id()}:$i"
        trackGroups[trackGroupCount] = TrackGroup(uniqueTrackGroupId, format)
        trackGroupInfos[trackGroupCount++] = TrackGroupInfo.mpdEventTrack(i)
      }
    }

    private fun findAdaptationSetSwitchingProperty(descriptors: List<Descriptor>): Descriptor? {
      return findDescriptor(descriptors, "urn:mpeg:dash:adaptation-set-switching:2016")
    }

    private fun findTrickPlayProperty(descriptors: List<Descriptor>): Descriptor? {
      return findDescriptor(descriptors, "http://dashif.org/guidelines/trickmode")
    }

    private fun findDescriptor(descriptors: List<Descriptor>, schemeIdUri: String): Descriptor? {
      for (i in descriptors.indices) {
        val descriptor = descriptors[i]
        if (schemeIdUri == descriptor.schemeIdUri) {
          return descriptor
        }
      }
      return null
    }

    private fun hasEventMessageTrack(
        adaptationSets: List<AdaptationSet>,
        adaptationSetIndices: IntArray
    ): Boolean {
      for (i in adaptationSetIndices) {
        val representations = adaptationSets[i].representations
        for (j in representations.indices) {
          val representation = representations[j]
          if (representation.inbandEventStreams.isNotEmpty()) {
            return true
          }
        }
      }
      return false
    }

    private fun getClosedCaptionTrackFormats(
        adaptationSets: List<AdaptationSet>,
        adaptationSetIndices: IntArray
    ): Array<Format> {
      for (i in adaptationSetIndices) {
        val adaptationSet = adaptationSets[i]
        val descriptors = adaptationSet.accessibilityDescriptors
        for (j in descriptors.indices) {
          val descriptor = descriptors[j]
          if ("urn:scte:dash:cc:cea-608:2015" == descriptor.schemeIdUri) {
            val cea608Format =
                Format.Builder()
                    .setSampleMimeType(MimeTypes.APPLICATION_CEA608)
                    .setId("${adaptationSet.id}:cea608")
                    .build()
            return parseClosedCaptionDescriptor(
                descriptor, CEA608_SERVICE_DESCRIPTOR_REGEX, cea608Format)
          } else if ("urn:scte:dash:cc:cea-708:2015" == descriptor.schemeIdUri) {
            val cea708Format =
                Format.Builder()
                    .setSampleMimeType(MimeTypes.APPLICATION_CEA708)
                    .setId("${adaptationSet.id}:cea708")
                    .build()
            return parseClosedCaptionDescriptor(
                descriptor, CEA708_SERVICE_DESCRIPTOR_REGEX, cea708Format)
          }
        }
      }
      return arrayOf()
    }

    private fun parseClosedCaptionDescriptor(
        descriptor: Descriptor,
        serviceDescriptorRegex: Pattern,
        baseFormat: Format
    ): Array<Format> {
      val value = descriptor.value
          ?: return arrayOf(baseFormat)
      val services = Util.split(value, ";")
      val formats = arrayOfNulls<Format>(services.size)
      for (i in services.indices) {
        val matcher = serviceDescriptorRegex.matcher(services[i]!!)
        if (!matcher.matches()) {
          return arrayOf(baseFormat)
        }
        val accessibilityChannel = matcher.group(1)!!.toInt()
        formats[i] =
            baseFormat
                .buildUpon()
                .setId("${baseFormat.id}:$accessibilityChannel")
                .setAccessibilityChannel(accessibilityChannel)
                .setLanguage(matcher.group(2))
                .build()
      }
      @Suppress("UNCHECKED_CAST")
      return formats as Array<Format>
    }

    @Suppress("UNCHECKED_CAST")
    private fun newSampleStreamArray(length: Int): Array<ChunkSampleStream<DashChunkSource>> {
      return arrayOfNulls<ChunkSampleStream<*>>(length) as Array<ChunkSampleStream<DashChunkSource>>
    }
  }

  private class TrackGroupInfo private constructor(
      @TrackType val trackType: Int,
      @TrackGroupCategory val trackGroupCategory: Int,
      val adaptationSetIndices: IntArray,
      val primaryTrackGroupIndex: Int,
      val embeddedEventMessageTrackGroupIndex: Int,
      val embeddedClosedCaptionTrackGroupIndex: Int,
      val eventStreamGroupIndex: Int
  ) {

    @MustBeDocumented
    @Retention(AnnotationRetention.SOURCE)
    @Target(
        AnnotationTarget.FIELD,
        AnnotationTarget.FUNCTION,
        AnnotationTarget.PROPERTY_GETTER,
        AnnotationTarget.PROPERTY_SETTER,
        AnnotationTarget.VALUE_PARAMETER,
        AnnotationTarget.LOCAL_VARIABLE,
        AnnotationTarget.TYPE
    )
    @IntDef(CATEGORY_PRIMARY, CATEGORY_EMBEDDED, CATEGORY_MANIFEST_EVENTS)
    annotation class TrackGroupCategory

    companion object {
      const val CATEGORY_PRIMARY = 0
      const val CATEGORY_EMBEDDED = 1
      const val CATEGORY_MANIFEST_EVENTS = 2

      fun primaryTrack(
          trackType: Int,
          adaptationSetIndices: IntArray,
          primaryTrackGroupIndex: Int,
          embeddedEventMessageTrackGroupIndex: Int,
          embeddedClosedCaptionTrackGroupIndex: Int
      ): TrackGroupInfo {
        return TrackGroupInfo(
            trackType,
            CATEGORY_PRIMARY,
            adaptationSetIndices,
            primaryTrackGroupIndex,
            embeddedEventMessageTrackGroupIndex,
            embeddedClosedCaptionTrackGroupIndex,
            /* eventStreamGroupIndex= */ -1)
      }

      fun embeddedEmsgTrack(
          adaptationSetIndices: IntArray,
          primaryTrackGroupIndex: Int
      ): TrackGroupInfo {
        return TrackGroupInfo(
            C.TRACK_TYPE_METADATA,
            CATEGORY_EMBEDDED,
            adaptationSetIndices,
            primaryTrackGroupIndex,
            C.INDEX_UNSET,
            C.INDEX_UNSET,
            /* eventStreamGroupIndex= */ -1)
      }

      fun embeddedClosedCaptionTrack(
          adaptationSetIndices: IntArray,
          primaryTrackGroupIndex: Int
      ): TrackGroupInfo {
        return TrackGroupInfo(
            C.TRACK_TYPE_TEXT,
            CATEGORY_EMBEDDED,
            adaptationSetIndices,
            primaryTrackGroupIndex,
            C.INDEX_UNSET,
            C.INDEX_UNSET,
            /* eventStreamGroupIndex= */ -1)
      }

      fun mpdEventTrack(eventStreamIndex: Int): TrackGroupInfo {
        return TrackGroupInfo(
            C.TRACK_TYPE_METADATA,
            CATEGORY_MANIFEST_EVENTS,
            IntArray(0),
            /* primaryTrackGroupIndex= */ -1,
            C.INDEX_UNSET,
            C.INDEX_UNSET,
            eventStreamIndex)
      }
    }
  }
}
