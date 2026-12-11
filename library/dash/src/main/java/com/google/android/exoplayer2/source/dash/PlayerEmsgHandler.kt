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

import android.os.Handler
import android.os.Message
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.FormatHolder
import com.google.android.exoplayer2.ParserException
import com.google.android.exoplayer2.extractor.TrackOutput
import com.google.android.exoplayer2.metadata.MetadataInputBuffer
import com.google.android.exoplayer2.metadata.emsg.EventMessage
import com.google.android.exoplayer2.metadata.emsg.EventMessageDecoder
import com.google.android.exoplayer2.source.SampleQueue
import com.google.android.exoplayer2.source.chunk.Chunk
import com.google.android.exoplayer2.source.dash.manifest.DashManifest
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.upstream.DataReader
import com.google.android.exoplayer2.util.ParsableByteArray
import com.google.android.exoplayer2.util.Util
import java.io.IOException
import java.util.TreeMap

/**
 * Handles all emsg messages from all media tracks for the player.
 *
 * <p>This class will only respond to emsg messages which have schemeIdUri
 * "urn:mpeg:dash:event:2012", and value "1"/"2"/"3". When it encounters one of these messages, it
 * will handle the message according to Section 4.5.2.1 DASH -IF IOP Version 4.1:
 *
 * <ul>
 *   <li>If both presentation time delta and event duration are zero, it means the media
 *       presentation has ended.
 *   <li>Else, it will parse the message data from the emsg message to find the publishTime of the
 *       expired manifest, and mark manifest with publishTime smaller than that values to be
 *       expired.
 * </ul>
 *
 * In both cases, the DASH media source will be notified, and a manifest reload should be triggered.
 */
class PlayerEmsgHandler(
    private var manifest: DashManifest,
    private val playerEmsgCallback: PlayerEmsgCallback,
    private val allocator: Allocator
) : Handler.Callback {

  /** Callbacks for player emsg events encountered during DASH live stream. */
  interface PlayerEmsgCallback {

    /** Called when the current manifest should be refreshed. */
    fun onDashManifestRefreshRequested()

    /**
     * Called when the manifest with the publish time has been expired.
     *
     * @param expiredManifestPublishTimeUs The manifest publish time that has been expired.
     */
    fun onDashManifestPublishTimeExpired(expiredManifestPublishTimeUs: Long)
  }

  private val decoder: EventMessageDecoder = EventMessageDecoder()
  private val handler: Handler = Util.createHandlerForCurrentLooper(this)
  private val manifestPublishTimeToExpiryTimeUs: TreeMap<Long, Long> = TreeMap()

  private var expiredManifestPublishTimeUs: Long = C.TIME_UNSET
  private var chunkLoadedCompletedSinceLastManifestRefreshRequest: Boolean = false
  private var isWaitingForManifestRefresh: Boolean = false
  private var released: Boolean = false

  /**
   * Updates the [DashManifest] that this handler works on.
   *
   * @param newManifest The updated manifest.
   */
  fun updateManifest(newManifest: DashManifest) {
    isWaitingForManifestRefresh = false
    expiredManifestPublishTimeUs = C.TIME_UNSET
    this.manifest = newManifest
    removePreviouslyExpiredManifestPublishTimeValues()
  }

  /** Returns a [TrackOutput] that emsg messages could be written to. */
  fun newPlayerTrackEmsgHandler(): PlayerTrackEmsgHandler {
    return PlayerTrackEmsgHandler(allocator)
  }

  /** Release this emsg handler. It should not be reused after this call. */
  fun release() {
    released = true
    handler.removeCallbacksAndMessages(null)
  }

  override fun handleMessage(message: Message): Boolean {
    if (released) {
      return true
    }
    when (message.what) {
      EMSG_MANIFEST_EXPIRED -> {
        val messageObj = message.obj as ManifestExpiryEventInfo
        handleManifestExpiredMessage(
            messageObj.eventTimeUs, messageObj.manifestPublishTimeMsInEmsg)
        return true
      }
      else -> return false
    }
  }

  // Internal methods.

  internal fun maybeRefreshManifestBeforeLoadingNextChunk(presentationPositionUs: Long): Boolean {
    if (!manifest.dynamic) {
      return false
    }
    if (isWaitingForManifestRefresh) {
      return true
    }
    var manifestRefreshNeeded = false
    // Find the smallest publishTime (greater than or equal to the current manifest's publish time)
    // that has a corresponding expiry time.
    val expiredEntry = ceilingExpiryEntryForPublishTime(manifest.publishTimeMs)
    if (expiredEntry != null) {
      val expiredPointUs = expiredEntry.value
      if (expiredPointUs < presentationPositionUs) {
        expiredManifestPublishTimeUs = expiredEntry.key
        notifyManifestPublishTimeExpired()
        manifestRefreshNeeded = true
      }
    }
    if (manifestRefreshNeeded) {
      maybeNotifyDashManifestRefreshNeeded()
    }
    return manifestRefreshNeeded
  }

  internal fun onChunkLoadCompleted(chunk: Chunk) {
    chunkLoadedCompletedSinceLastManifestRefreshRequest = true
  }

  internal fun onChunkLoadError(isForwardSeek: Boolean): Boolean {
    if (!manifest.dynamic) {
      return false
    }
    if (isWaitingForManifestRefresh) {
      return true
    }
    if (isForwardSeek) {
      // If a forward seek has occurred, there's a chance that the seek has skipped EMSGs signalling
      // end-of-stream or manifest expiration. We must assume that the manifest might need to be
      // refreshed.
      maybeNotifyDashManifestRefreshNeeded()
      return true
    }
    return false
  }

  private fun handleManifestExpiredMessage(eventTimeUs: Long, manifestPublishTimeMsInEmsg: Long) {
    val previousExpiryTimeUs = manifestPublishTimeToExpiryTimeUs[manifestPublishTimeMsInEmsg]
    if (previousExpiryTimeUs == null || previousExpiryTimeUs > eventTimeUs) {
      manifestPublishTimeToExpiryTimeUs[manifestPublishTimeMsInEmsg] = eventTimeUs
    }
  }

  private fun ceilingExpiryEntryForPublishTime(publishTimeMs: Long): Map.Entry<Long, Long>? {
    return manifestPublishTimeToExpiryTimeUs.ceilingEntry(publishTimeMs)
  }

  private fun removePreviouslyExpiredManifestPublishTimeValues() {
    val it = manifestPublishTimeToExpiryTimeUs.entries.iterator()
    while (it.hasNext()) {
      val entry = it.next()
      val expiredManifestPublishTime = entry.key
      if (expiredManifestPublishTime < manifest.publishTimeMs) {
        it.remove()
      }
    }
  }

  private fun notifyManifestPublishTimeExpired() {
    playerEmsgCallback.onDashManifestPublishTimeExpired(expiredManifestPublishTimeUs)
  }

  /** Requests DASH media manifest to be refreshed if necessary. */
  private fun maybeNotifyDashManifestRefreshNeeded() {
    if (!chunkLoadedCompletedSinceLastManifestRefreshRequest) {
      // Don't request a refresh unless some progress has been made.
      return
    }
    isWaitingForManifestRefresh = true
    chunkLoadedCompletedSinceLastManifestRefreshRequest = false
    playerEmsgCallback.onDashManifestRefreshRequested()
  }

  /** Handles emsg messages for a specific track for the player. */
  inner class PlayerTrackEmsgHandler internal constructor(allocator: Allocator) : TrackOutput {

    private val sampleQueue: SampleQueue = SampleQueue.createWithoutDrm(allocator)
    private val formatHolder: FormatHolder = FormatHolder()
    private val buffer: MetadataInputBuffer = MetadataInputBuffer()

    private var maxLoadedChunkEndTimeUs: Long = C.TIME_UNSET

    override fun format(format: Format?) {
      sampleQueue.format(format)
    }

    @Throws(IOException::class)
    override fun sampleData(
        input: DataReader?,
        length: Int,
        allowEndOfInput: Boolean,
        sampleDataPart: Int
    ): Int {
      return sampleQueue.sampleData(input, length, allowEndOfInput, sampleDataPart)
    }

    override fun sampleData(
        data: ParsableByteArray?,
        length: Int,
        sampleDataPart: Int
    ) {
      sampleQueue.sampleData(data, length, sampleDataPart)
    }

    override fun sampleMetadata(
        timeUs: Long,
        flags: Int,
        size: Int,
        offset: Int,
        cryptoData: TrackOutput.CryptoData?
    ) {
      sampleQueue.sampleMetadata(timeUs, flags, size, offset, cryptoData)
      parseAndDiscardSamples()
    }

    /**
     * For live streaming, check if the DASH manifest is expired before the next segment start time.
     * If it is, the DASH media source will be notified to refresh the manifest.
     *
     * @param presentationPositionUs The next load position in presentation time.
     * @return True if manifest refresh has been requested, false otherwise.
     */
    fun maybeRefreshManifestBeforeLoadingNextChunk(presentationPositionUs: Long): Boolean {
      return this@PlayerEmsgHandler.maybeRefreshManifestBeforeLoadingNextChunk(
          presentationPositionUs)
    }

    /**
     * Called when a chunk load has been completed.
     *
     * @param chunk The chunk whose load has been completed.
     */
    fun onChunkLoadCompleted(chunk: Chunk) {
      if (maxLoadedChunkEndTimeUs == C.TIME_UNSET || chunk.endTimeUs > maxLoadedChunkEndTimeUs) {
        maxLoadedChunkEndTimeUs = chunk.endTimeUs
      }
      this@PlayerEmsgHandler.onChunkLoadCompleted(chunk)
    }

    /**
     * Called when a chunk load has encountered an error.
     *
     * @param chunk The chunk whose load encountered an error.
     * @return Whether a manifest refresh has been requested.
     */
    fun onChunkLoadError(chunk: Chunk): Boolean {
      val isAfterForwardSeek =
          maxLoadedChunkEndTimeUs != C.TIME_UNSET && maxLoadedChunkEndTimeUs < chunk.startTimeUs
      return this@PlayerEmsgHandler.onChunkLoadError(isAfterForwardSeek)
    }

    /** Release this track emsg handler. It should not be reused after this call. */
    fun release() {
      sampleQueue.release()
    }

    // Internal methods.

    private fun parseAndDiscardSamples() {
      while (sampleQueue.isReady(/* loadingFinished= */ false)) {
        val inputBuffer = dequeueSample() ?: continue
        val eventTimeUs = inputBuffer.timeUs
        val metadata = decoder.decode(inputBuffer) ?: continue
        val eventMessage = metadata.get(0) as EventMessage
        if (isPlayerEmsgEvent(eventMessage.schemeIdUri, eventMessage.value)) {
          parsePlayerEmsgEvent(eventTimeUs, eventMessage)
        }
      }
      sampleQueue.discardToRead()
    }

    private fun dequeueSample(): MetadataInputBuffer? {
      buffer.clear()
      val result =
          sampleQueue.read(formatHolder, buffer, /* readFlags= */ 0, /* loadingFinished= */ false)
      if (result == C.RESULT_BUFFER_READ) {
        buffer.flip()
        return buffer
      }
      return null
    }

    private fun parsePlayerEmsgEvent(eventTimeUs: Long, eventMessage: EventMessage) {
      val manifestPublishTimeMsInEmsg = getManifestPublishTimeMsInEmsg(eventMessage)
      if (manifestPublishTimeMsInEmsg == C.TIME_UNSET) {
        return
      }
      onManifestExpiredMessageEncountered(eventTimeUs, manifestPublishTimeMsInEmsg)
    }

    private fun onManifestExpiredMessageEncountered(
        eventTimeUs: Long,
        manifestPublishTimeMsInEmsg: Long
    ) {
      val manifestExpiryEventInfo =
          ManifestExpiryEventInfo(eventTimeUs, manifestPublishTimeMsInEmsg)
      handler.sendMessage(handler.obtainMessage(EMSG_MANIFEST_EXPIRED, manifestExpiryEventInfo))
    }
  }

  /** Holds information related to a manifest expiry event. */
  private class ManifestExpiryEventInfo(
      @JvmField val eventTimeUs: Long,
      @JvmField val manifestPublishTimeMsInEmsg: Long
  )

  companion object {
    private const val EMSG_MANIFEST_EXPIRED = 1

    private fun getManifestPublishTimeMsInEmsg(eventMessage: EventMessage): Long {
      return try {
        Util.parseXsDateTime(Util.fromUtf8Bytes(eventMessage.messageData))
      } catch (ignored: ParserException) {
        C.TIME_UNSET
      }
    }

    /**
     * Returns whether an event with given schemeIdUri and value is a DASH emsg event targeting the
     * player.
     */
    private fun isPlayerEmsgEvent(schemeIdUri: String?, value: String?): Boolean {
      return "urn:mpeg:dash:event:2012" == schemeIdUri &&
          ("1" == value || "2" == value || "3" == value)
    }
  }
}
