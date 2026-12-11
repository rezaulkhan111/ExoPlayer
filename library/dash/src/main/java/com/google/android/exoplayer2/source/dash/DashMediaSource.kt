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

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.SparseArray
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.ExoPlayerLibraryInfo
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.ParserException
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.drm.DefaultDrmSessionManagerProvider
import com.google.android.exoplayer2.drm.DrmSessionEventListener
import com.google.android.exoplayer2.drm.DrmSessionManager
import com.google.android.exoplayer2.drm.DrmSessionManagerProvider
import com.google.android.exoplayer2.offline.FilteringManifestParser
import com.google.android.exoplayer2.offline.StreamKey
import com.google.android.exoplayer2.source.BaseMediaSource
import com.google.android.exoplayer2.source.CompositeSequenceableLoaderFactory
import com.google.android.exoplayer2.source.DefaultCompositeSequenceableLoaderFactory
import com.google.android.exoplayer2.source.LoadEventInfo
import com.google.android.exoplayer2.source.MediaLoadData
import com.google.android.exoplayer2.source.MediaPeriod
import com.google.android.exoplayer2.source.MediaSource
import com.google.android.exoplayer2.source.MediaSourceEventListener
import com.google.android.exoplayer2.source.MediaSourceEventListener.EventDispatcher
import com.google.android.exoplayer2.source.MediaSourceFactory
import com.google.android.exoplayer2.source.SequenceableLoader
import com.google.android.exoplayer2.source.dash.PlayerEmsgHandler.PlayerEmsgCallback
import com.google.android.exoplayer2.source.dash.manifest.AdaptationSet
import com.google.android.exoplayer2.source.dash.manifest.DashManifest
import com.google.android.exoplayer2.source.dash.manifest.DashManifestParser
import com.google.android.exoplayer2.source.dash.manifest.Period
import com.google.android.exoplayer2.source.dash.manifest.Representation
import com.google.android.exoplayer2.source.dash.manifest.UtcTimingElement
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DefaultLoadErrorHandlingPolicy
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import com.google.android.exoplayer2.upstream.Loader
import com.google.android.exoplayer2.upstream.Loader.LoadErrorAction
import com.google.android.exoplayer2.upstream.LoaderErrorThrower
import com.google.android.exoplayer2.upstream.ParsingLoadable
import com.google.android.exoplayer2.upstream.TransferListener
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Assertions.checkState
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.SntpClient
import com.google.android.exoplayer2.util.Util
import com.google.common.base.Charsets
import com.google.common.math.LongMath
import com.google.errorprone.annotations.CanIgnoreReturnValue
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.math.RoundingMode
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.regex.Matcher
import java.util.regex.Pattern
import kotlin.math.max
import kotlin.math.min

/** A DASH [MediaSource]. */
class DashMediaSource private constructor(
    private val mediaItem: MediaItem,
    manifest: DashManifest?,
    private val manifestDataSourceFactory: DataSource.Factory?,
    private val manifestParser: ParsingLoadable.Parser<out DashManifest>?,
    private val chunkSourceFactory: DashChunkSource.Factory,
    private val compositeSequenceableLoaderFactory: CompositeSequenceableLoaderFactory,
    private val drmSessionManager: DrmSessionManager,
    private val loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
    private val fallbackTargetLiveOffsetMs: Long
) : BaseMediaSource() {

  /** Factory for [DashMediaSource]s. */
  @Suppress("deprecation")
  class Factory : MediaSourceFactory {

    private val chunkSourceFactory: DashChunkSource.Factory
    private val manifestDataSourceFactory: DataSource.Factory?

    private var drmSessionManagerProvider: DrmSessionManagerProvider
    private var compositeSequenceableLoaderFactory: CompositeSequenceableLoaderFactory
    private var loadErrorHandlingPolicy: LoadErrorHandlingPolicy
    private var fallbackTargetLiveOffsetMs: Long = 0
    private var manifestParser: ParsingLoadable.Parser<out DashManifest>? = null

    /**
     * Creates a new factory for [DashMediaSource]s.
     *
     * @param dataSourceFactory A factory for [DataSource] instances that will be used to load
     *     manifest and media data.
     */
    constructor(dataSourceFactory: DataSource.Factory) : this(
        DefaultDashChunkSource.Factory(dataSourceFactory), dataSourceFactory)

    /**
     * Creates a new factory for [DashMediaSource]s.
     *
     * @param chunkSourceFactory A factory for [DashChunkSource] instances.
     * @param manifestDataSourceFactory A factory for [DataSource] instances that will be used
     *     to load (and refresh) the manifest. May be `null` if the factory will only ever be
     *     used to create create media sources with sideloaded manifests via
     *     [createMediaSource].
     */
    constructor(
        chunkSourceFactory: DashChunkSource.Factory,
        manifestDataSourceFactory: DataSource.Factory?
    ) {
      this.chunkSourceFactory = checkNotNull(chunkSourceFactory)!!
      this.manifestDataSourceFactory = manifestDataSourceFactory
      drmSessionManagerProvider = DefaultDrmSessionManagerProvider()
      loadErrorHandlingPolicy = DefaultLoadErrorHandlingPolicy()
      fallbackTargetLiveOffsetMs = DEFAULT_FALLBACK_TARGET_LIVE_OFFSET_MS
      compositeSequenceableLoaderFactory = DefaultCompositeSequenceableLoaderFactory()
    }

    @CanIgnoreReturnValue
    override fun setDrmSessionManagerProvider(
        drmSessionManagerProvider: DrmSessionManagerProvider?
    ): Factory {
      this.drmSessionManagerProvider =
          checkNotNull(
              drmSessionManagerProvider,
              "MediaSource.Factory#setDrmSessionManagerProvider no longer handles null by" +
                  " instantiating a new DefaultDrmSessionManagerProvider. Explicitly construct" +
                  " and pass an instance in order to retain the old behavior.")!!
      return this
    }

    @CanIgnoreReturnValue
    override fun setLoadErrorHandlingPolicy(
        loadErrorHandlingPolicy: LoadErrorHandlingPolicy?
    ): Factory {
      this.loadErrorHandlingPolicy =
          checkNotNull(
              loadErrorHandlingPolicy,
              "MediaSource.Factory#setLoadErrorHandlingPolicy no longer handles null by" +
                  " instantiating a new DefaultLoadErrorHandlingPolicy. Explicitly construct and" +
                  " pass an instance in order to retain the old behavior.")!!
      return this
    }

    /**
     * Sets the target [offset for live streams][Player.getCurrentLiveOffset] that is used if
     * no value is defined in the [MediaItem] or the manifest.
     *
     * <p>The default value is [DEFAULT_FALLBACK_TARGET_LIVE_OFFSET_MS].
     *
     * @param fallbackTargetLiveOffsetMs The fallback live target offset in milliseconds.
     * @return This factory, for convenience.
     */
    @CanIgnoreReturnValue
    fun setFallbackTargetLiveOffsetMs(fallbackTargetLiveOffsetMs: Long): Factory {
      this.fallbackTargetLiveOffsetMs = fallbackTargetLiveOffsetMs
      return this
    }

    /**
     * Sets the manifest parser to parse loaded manifest data when loading a manifest URI.
     *
     * @param manifestParser A parser for loaded manifest data.
     * @return This factory, for convenience.
     */
    @CanIgnoreReturnValue
    fun setManifestParser(
        manifestParser: ParsingLoadable.Parser<out DashManifest>?
    ): Factory {
      this.manifestParser = manifestParser
      return this
    }

    /**
     * Sets the factory to create composite [SequenceableLoader]s for when this media source
     * loads data from multiple streams (video, audio etc...). The default is an instance of [DefaultCompositeSequenceableLoaderFactory].
     *
     * @param compositeSequenceableLoaderFactory A factory to create composite [SequenceableLoader]s for when this media source loads data from multiple streams (video, audio etc...).
     * @return This factory, for convenience.
     */
    @CanIgnoreReturnValue
    fun setCompositeSequenceableLoaderFactory(
        compositeSequenceableLoaderFactory: CompositeSequenceableLoaderFactory
    ): Factory {
      this.compositeSequenceableLoaderFactory =
          checkNotNull(
              compositeSequenceableLoaderFactory,
              "DashMediaSource.Factory#setCompositeSequenceableLoaderFactory no longer handles null" +
                  " by instantiating a new DefaultCompositeSequenceableLoaderFactory. Explicitly" +
                  " construct and pass an instance in order to retain the old behavior.")!!
      return this
    }

    /**
     * Returns a new [DashMediaSource] using the current parameters and the specified
     * sideloaded manifest.
     *
     * @param manifest The manifest. [DashManifest.dynamic] must be false.
     * @return The new [DashMediaSource].
     * @throws IllegalArgumentException If [DashManifest.dynamic] is true.
     */
    fun createMediaSource(manifest: DashManifest): DashMediaSource {
      return createMediaSource(
          manifest,
          MediaItem.Builder()
              .setUri(Uri.EMPTY)
              .setMediaId(DEFAULT_MEDIA_ID)
              .setMimeType(MimeTypes.APPLICATION_MPD)
              .build())
    }

    /**
     * Returns a new [DashMediaSource] using the current parameters and the specified
     * sideloaded manifest.
     *
     * @param manifest The manifest. [DashManifest.dynamic] must be false.
     * @param mediaItem The [MediaItem] to be included in the timeline.
     * @return The new [DashMediaSource].
     * @throws IllegalArgumentException If [DashManifest.dynamic] is true.
     */
    fun createMediaSource(manifest: DashManifest, mediaItem: MediaItem): DashMediaSource {
      Assertions.checkArgument(!manifest.dynamic)
      val mediaItemBuilder =
          mediaItem.buildUpon().setMimeType(MimeTypes.APPLICATION_MPD)
      if (mediaItem.localConfiguration == null) {
        mediaItemBuilder.setUri(Uri.EMPTY)
      }
      val finalMediaItem = mediaItemBuilder.build()
      return DashMediaSource(
          finalMediaItem,
          manifest,
          /* manifestDataSourceFactory= */ null,
          /* manifestParser= */ null,
          chunkSourceFactory,
          compositeSequenceableLoaderFactory,
          drmSessionManagerProvider.get(finalMediaItem)!!,
          loadErrorHandlingPolicy,
          fallbackTargetLiveOffsetMs)
    }

    /**
     * Returns a new [DashMediaSource] using the current parameters.
     *
     * @param mediaItem The media item of the dash stream.
     * @return The new [DashMediaSource].
     * @throws NullPointerException if [MediaItem.localConfiguration] is `null`.
     */
    override fun createMediaSource(mediaItem: MediaItem?): DashMediaSource {
      val item = Assertions.checkNotNull(mediaItem)!!
      Assertions.checkNotNull(item.localConfiguration)
      var parser = manifestParser
      if (parser == null) {
        parser = DashManifestParser()
      }
      val streamKeys = item.localConfiguration!!.streamKeys
      if (streamKeys.isNotEmpty()) {
        parser = FilteringManifestParser(parser, streamKeys)
      }

      return DashMediaSource(
          item,
          /* manifest= */ null,
          manifestDataSourceFactory,
          parser,
          chunkSourceFactory,
          compositeSequenceableLoaderFactory,
          drmSessionManagerProvider.get(item)!!,
          loadErrorHandlingPolicy,
          fallbackTargetLiveOffsetMs)
    }

    override fun getSupportedTypes(): IntArray {
      return intArrayOf(C.CONTENT_TYPE_DASH)
    }
  }

  private val sideloadedManifest: Boolean = manifest != null
  private val baseUrlExclusionList: BaseUrlExclusionList = BaseUrlExclusionList()
  private val manifestEventDispatcher: EventDispatcher = createEventDispatcher(/* mediaPeriodId= */ null)
  private val manifestUriLock: Any = Any()
  private val periodsById: SparseArray<DashMediaPeriod> = SparseArray()
  private val playerEmsgCallback: PlayerEmsgCallback = DefaultPlayerEmsgCallback()
  private val manifestCallback: ManifestCallback?
  private val refreshManifestRunnable: Runnable?
  private val simulateManifestRefreshRunnable: Runnable?
  private val manifestLoadErrorThrower: LoaderErrorThrower

  private var dataSource: DataSource? = null
  private var loader: Loader? = null
  private var mediaTransferListener: TransferListener? = null

  private var manifestFatalError: IOException? = null
  private var handler: Handler? = null

  private var liveConfiguration: MediaItem.LiveConfiguration? = mediaItem.liveConfiguration
  private var manifestUri: Uri = Assertions.checkNotNull(mediaItem.localConfiguration)!!.uri
  private var initialManifestUri: Uri = mediaItem.localConfiguration!!.uri
  private var manifest: DashManifest? = manifest
  private var manifestLoadPending: Boolean = false
  private var manifestLoadStartTimestampMs: Long = 0
  private var manifestLoadEndTimestampMs: Long = 0
  private var elapsedRealtimeOffsetMs: Long = C.TIME_UNSET

  private var staleManifestReloadAttempt: Int = 0
  private var expiredManifestPublishTimeUs: Long = C.TIME_UNSET

  private var firstPeriodId: Int = 0

  init {
    if (sideloadedManifest) {
      Assertions.checkState(!this.manifest!!.dynamic)
      manifestCallback = null
      refreshManifestRunnable = null
      simulateManifestRefreshRunnable = null
      manifestLoadErrorThrower = LoaderErrorThrower.Dummy()
    } else {
      manifestCallback = ManifestCallback()
      manifestLoadErrorThrower = ManifestLoadErrorThrower()
      refreshManifestRunnable = Runnable { startLoadingManifest() }
      simulateManifestRefreshRunnable = Runnable { processManifest(false) }
    }
  }

  /**
   * Manually replaces the manifest [Uri].
   *
   * @param manifestUri The replacement manifest [Uri].
   */
  fun replaceManifestUri(manifestUri: Uri) {
    synchronized(manifestUriLock) {
      this.manifestUri = manifestUri
      initialManifestUri = manifestUri
    }
  }

  // MediaSource implementation.

  override fun getMediaItem(): MediaItem {
    return mediaItem
  }

  override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
    this.mediaTransferListener = mediaTransferListener
    drmSessionManager.prepare()
    drmSessionManager.setPlayer(/* playbackLooper= */ Looper.myLooper()!!, getPlayerId())
    if (sideloadedManifest) {
      processManifest(false)
    } else {
      dataSource = manifestDataSourceFactory!!.createDataSource()
      loader = Loader("DashMediaSource")
      handler = Util.createHandlerForCurrentLooper()
      startLoadingManifest()
    }
  }

  @Throws(IOException::class)
  override fun maybeThrowSourceInfoRefreshError() {
    manifestLoadErrorThrower.maybeThrowError()
  }

  override fun createPeriod(id: MediaSource.MediaPeriodId?, allocator: Allocator?, startPositionUs: Long): MediaPeriod {
    val periodId = Assertions.checkNotNull(id)!!
    val alloc = Assertions.checkNotNull(allocator)!!
    val periodIndex = (periodId.periodUid as Int) - firstPeriodId
    val currentManifest = manifest!!
    val periodEventDispatcher =
        createEventDispatcher(periodId, currentManifest.getPeriod(periodIndex).startMs)
    val drmEventDispatcher = createDrmEventDispatcher(periodId)
    val mediaPeriod =
        DashMediaPeriod(
            firstPeriodId + periodIndex,
            currentManifest,
            baseUrlExclusionList,
            periodIndex,
            chunkSourceFactory,
            mediaTransferListener,
            drmSessionManager,
            drmEventDispatcher,
            loadErrorHandlingPolicy,
            periodEventDispatcher,
            elapsedRealtimeOffsetMs,
            manifestLoadErrorThrower,
            alloc,
            compositeSequenceableLoaderFactory,
            playerEmsgCallback,
            getPlayerId())
    periodsById.put(mediaPeriod.id, mediaPeriod)
    return mediaPeriod
  }

  override fun releasePeriod(mediaPeriod: MediaPeriod?) {
    checkNotNull(mediaPeriod)
    val dashMediaPeriod = mediaPeriod as DashMediaPeriod
    dashMediaPeriod.release()
    periodsById.remove(dashMediaPeriod.id)
  }

  override fun releaseSourceInternal() {
    manifestLoadPending = false
    dataSource = null
    loader?.release()
    loader = null
    manifestLoadStartTimestampMs = 0
    manifestLoadEndTimestampMs = 0
    manifest = if (sideloadedManifest) manifest else null
    manifestUri = initialManifestUri
    manifestFatalError = null
    handler?.removeCallbacksAndMessages(null)
    handler = null
    elapsedRealtimeOffsetMs = C.TIME_UNSET
    staleManifestReloadAttempt = 0
    expiredManifestPublishTimeUs = C.TIME_UNSET
    firstPeriodId = 0
    periodsById.clear()
    baseUrlExclusionList.reset()
    drmSessionManager.release()
  }

  // PlayerEmsgCallback callbacks.

  internal fun onDashManifestRefreshRequested() {
    handler?.removeCallbacks(simulateManifestRefreshRunnable!!)
    startLoadingManifest()
  }

  internal fun onDashManifestPublishTimeExpired(expiredManifestPublishTimeUs: Long) {
    if (this.expiredManifestPublishTimeUs == C.TIME_UNSET ||
        this.expiredManifestPublishTimeUs < expiredManifestPublishTimeUs) {
      this.expiredManifestPublishTimeUs = expiredManifestPublishTimeUs
    }
  }

  // Loadable callbacks.

  internal fun onManifestLoadCompleted(
      loadable: ParsingLoadable<DashManifest>,
      elapsedRealtimeMs: Long,
      loadDurationMs: Long
  ) {
    val loadEventInfo =
        LoadEventInfo(
            loadable.loadTaskId,
            loadable.dataSpec,
            loadable.getUri(),
            loadable.getResponseHeaders(),
            elapsedRealtimeMs,
            loadDurationMs,
            loadable.bytesLoaded())
    loadErrorHandlingPolicy.onLoadTaskConcluded(loadable.loadTaskId)
    manifestEventDispatcher.loadCompleted(loadEventInfo, loadable.type)
    val newManifest = loadable.getResult()!!

    val oldPeriodCount = manifest?.periodCount ?: 0
    var removedPeriodCount = 0
    val newFirstPeriodStartTimeMs = newManifest.getPeriod(0).startMs
    while (removedPeriodCount < oldPeriodCount &&
        manifest!!.getPeriod(removedPeriodCount).startMs < newFirstPeriodStartTimeMs) {
      removedPeriodCount++
    }

    if (newManifest.dynamic) {
      var isManifestStale = false
      if (oldPeriodCount - removedPeriodCount > newManifest.periodCount) {
        Log.w(TAG, "Loaded out of sync manifest")
        isManifestStale = true
      } else if (expiredManifestPublishTimeUs != C.TIME_UNSET &&
          newManifest.publishTimeMs * 1000 <= expiredManifestPublishTimeUs) {
        Log.w(
            TAG,
            "Loaded stale dynamic manifest: " +
                newManifest.publishTimeMs +
                ", " +
                expiredManifestPublishTimeUs)
        isManifestStale = true
      }

      if (isManifestStale) {
        if (staleManifestReloadAttempt++ <
            loadErrorHandlingPolicy.getMinimumLoadableRetryCount(loadable.type)) {
          scheduleManifestRefresh(getManifestLoadRetryDelayMillis())
        } else {
          manifestFatalError = DashManifestStaleException()
        }
        return
      }
      staleManifestReloadAttempt = 0
    }

    manifest = newManifest
    manifestLoadPending = manifestLoadPending and newManifest.dynamic
    manifestLoadStartTimestampMs = elapsedRealtimeMs - loadDurationMs
    manifestLoadEndTimestampMs = elapsedRealtimeMs

    synchronized(manifestUriLock) {
      val isSameUriInstance = loadable.dataSpec.uri === manifestUri
      if (isSameUriInstance) {
        manifestUri = newManifest.location ?: loadable.getUri()
      }
    }

    if (oldPeriodCount == 0) {
      if (newManifest.dynamic) {
        if (newManifest.utcTiming != null) {
          resolveUtcTimingElement(newManifest.utcTiming)
        } else {
          loadNtpTimeOffset()
        }
      } else {
        processManifest(true)
      }
    } else {
      firstPeriodId += removedPeriodCount
      processManifest(true)
    }
  }

  internal fun onManifestLoadError(
      loadable: ParsingLoadable<DashManifest>,
      elapsedRealtimeMs: Long,
      loadDurationMs: Long,
      error: IOException,
      errorCount: Int
  ): LoadErrorAction {
    val loadEventInfo =
        LoadEventInfo(
            loadable.loadTaskId,
            loadable.dataSpec,
            loadable.getUri(),
            loadable.getResponseHeaders(),
            elapsedRealtimeMs,
            loadDurationMs,
            loadable.bytesLoaded())
    val mediaLoadData = MediaLoadData(loadable.type)
    val loadErrorInfo = LoadErrorInfo(loadEventInfo, mediaLoadData, error, errorCount)
    val retryDelayMs = loadErrorHandlingPolicy.getRetryDelayMsFor(loadErrorInfo)
    val loadErrorAction =
        if (retryDelayMs == C.TIME_UNSET)
          Loader.DONT_RETRY_FATAL
        else
          Loader.createRetryAction(/* resetErrorCount= */ false, retryDelayMs)
    val wasCanceled = !loadErrorAction.isRetry()
    manifestEventDispatcher.loadError(loadEventInfo, loadable.type, error, wasCanceled)
    if (wasCanceled) {
      loadErrorHandlingPolicy.onLoadTaskConcluded(loadable.loadTaskId)
    }
    return loadErrorAction
  }

  internal fun onUtcTimestampLoadCompleted(
      loadable: ParsingLoadable<Long>,
      elapsedRealtimeMs: Long,
      loadDurationMs: Long
  ) {
    val loadEventInfo =
        LoadEventInfo(
            loadable.loadTaskId,
            loadable.dataSpec,
            loadable.getUri(),
            loadable.getResponseHeaders(),
            elapsedRealtimeMs,
            loadDurationMs,
            loadable.bytesLoaded())
    loadErrorHandlingPolicy.onLoadTaskConcluded(loadable.loadTaskId)
    manifestEventDispatcher.loadCompleted(loadEventInfo, loadable.type)
    onUtcTimestampResolved(loadable.getResult()!! - elapsedRealtimeMs)
  }

  internal fun onUtcTimestampLoadError(
      loadable: ParsingLoadable<Long>,
      elapsedRealtimeMs: Long,
      loadDurationMs: Long,
      error: IOException
  ): LoadErrorAction {
    manifestEventDispatcher.loadError(
        LoadEventInfo(
            loadable.loadTaskId,
            loadable.dataSpec,
            loadable.getUri(),
            loadable.getResponseHeaders(),
            elapsedRealtimeMs,
            loadDurationMs,
            loadable.bytesLoaded()),
        loadable.type,
        error,
        /* wasCanceled= */ true)
    loadErrorHandlingPolicy.onLoadTaskConcluded(loadable.loadTaskId)
    onUtcTimestampResolutionError(error)
    return Loader.DONT_RETRY
  }

  internal fun onLoadCanceled(
      loadable: ParsingLoadable<*>,
      elapsedRealtimeMs: Long,
      loadDurationMs: Long
  ) {
    val loadEventInfo =
        LoadEventInfo(
            loadable.loadTaskId,
            loadable.dataSpec,
            loadable.getUri(),
            loadable.getResponseHeaders(),
            elapsedRealtimeMs,
            loadDurationMs,
            loadable.bytesLoaded())
    loadErrorHandlingPolicy.onLoadTaskConcluded(loadable.loadTaskId)
    manifestEventDispatcher.loadCanceled(loadEventInfo, loadable.type)
  }

  // Internal methods.

  private fun resolveUtcTimingElement(timingElement: UtcTimingElement) {
    val scheme = timingElement.schemeIdUri
    if (Util.areEqual(scheme, "urn:mpeg:dash:utc:direct:2014") ||
        Util.areEqual(scheme, "urn:mpeg:dash:utc:direct:2012")) {
      resolveUtcTimingElementDirect(timingElement)
    } else if (Util.areEqual(scheme, "urn:mpeg:dash:utc:http-iso:2014") ||
        Util.areEqual(scheme, "urn:mpeg:dash:utc:http-iso:2012")) {
      resolveUtcTimingElementHttp(timingElement, Iso8601Parser())
    } else if (Util.areEqual(scheme, "urn:mpeg:dash:utc:http-xsdate:2014") ||
        Util.areEqual(scheme, "urn:mpeg:dash:utc:http-xsdate:2012")) {
      resolveUtcTimingElementHttp(timingElement, XsDateTimeParser())
    } else if (Util.areEqual(scheme, "urn:mpeg:dash:utc:ntp:2014") ||
        Util.areEqual(scheme, "urn:mpeg:dash:utc:ntp:2012")) {
      loadNtpTimeOffset()
    } else {
      onUtcTimestampResolutionError(IOException("Unsupported UTC timing scheme"))
    }
  }

  private fun resolveUtcTimingElementDirect(timingElement: UtcTimingElement) {
    try {
      val utcTimestampMs = Util.parseXsDateTime(timingElement.value)
      onUtcTimestampResolved(utcTimestampMs - manifestLoadEndTimestampMs)
    } catch (e: ParserException) {
      onUtcTimestampResolutionError(e)
    }
  }

  private fun resolveUtcTimingElementHttp(
      timingElement: UtcTimingElement,
      parser: ParsingLoadable.Parser<Long>
  ) {
    startLoading(
        ParsingLoadable(
            dataSource!!, Uri.parse(timingElement.value), C.DATA_TYPE_TIME_SYNCHRONIZATION, parser),
        UtcTimestampCallback(),
        1)
  }

  private fun loadNtpTimeOffset() {
    SntpClient.initialize(
        loader!!,
        object : SntpClient.InitializationCallback {
          override fun onInitialized() {
            onUtcTimestampResolved(SntpClient.getElapsedRealtimeOffsetMs())
          }

          override fun onInitializationFailed(error: IOException) {
            onUtcTimestampResolutionError(error)
          }
        })
  }

  private fun onUtcTimestampResolved(elapsedRealtimeOffsetMs: Long) {
    this.elapsedRealtimeOffsetMs = elapsedRealtimeOffsetMs
    processManifest(true)
  }

  private fun onUtcTimestampResolutionError(error: IOException) {
    Log.e(TAG, "Failed to resolve time offset.", error)
    processManifest(true)
  }

  private fun processManifest(scheduleRefresh: Boolean) {
    val currentManifest = manifest!!
    for (i in 0 until periodsById.size()) {
      val id = periodsById.keyAt(i)
      if (id >= firstPeriodId) {
        periodsById.valueAt(i).updateManifest(currentManifest, id - firstPeriodId)
      }
    }

    val firstPeriod = currentManifest.getPeriod(0)
    val lastPeriodIndex = currentManifest.periodCount - 1
    val lastPeriod = currentManifest.getPeriod(lastPeriodIndex)
    val lastPeriodDurationUs = currentManifest.getPeriodDurationUs(lastPeriodIndex)
    val nowUnixTimeUs = Util.msToUs(Util.getNowUnixTimeMs(elapsedRealtimeOffsetMs))
    var windowStartTimeInManifestUs =
        getAvailableStartTimeInManifestUs(
            firstPeriod, currentManifest.getPeriodDurationUs(0), nowUnixTimeUs)
    val windowEndTimeInManifestUs =
        getAvailableEndTimeInManifestUs(lastPeriod, lastPeriodDurationUs, nowUnixTimeUs)
    val windowChangingImplicitly = currentManifest.dynamic && !isIndexExplicit(lastPeriod)
    if (windowChangingImplicitly && currentManifest.timeShiftBufferDepthMs != C.TIME_UNSET) {
      val timeShiftBufferStartTimeInManifestUs =
          windowEndTimeInManifestUs - Util.msToUs(currentManifest.timeShiftBufferDepthMs)
      windowStartTimeInManifestUs =
          max(windowStartTimeInManifestUs, timeShiftBufferStartTimeInManifestUs)
    }
    val windowDurationUs = windowEndTimeInManifestUs - windowStartTimeInManifestUs
    var windowStartUnixTimeMs = C.TIME_UNSET
    var windowDefaultPositionUs: Long = 0
    if (currentManifest.dynamic) {
      checkState(currentManifest.availabilityStartTimeMs != C.TIME_UNSET)
      val nowInWindowUs =
          nowUnixTimeUs -
              Util.msToUs(currentManifest.availabilityStartTimeMs) -
              windowStartTimeInManifestUs
      updateLiveConfiguration(nowInWindowUs, windowDurationUs)
      windowStartUnixTimeMs =
          currentManifest.availabilityStartTimeMs + Util.usToMs(windowStartTimeInManifestUs)
      windowDefaultPositionUs = nowInWindowUs - Util.msToUs(liveConfiguration!!.targetOffsetMs)
      val minimumWindowDefaultPositionUs =
          min(MIN_LIVE_DEFAULT_START_POSITION_US, windowDurationUs / 2)
      if (windowDefaultPositionUs < minimumWindowDefaultPositionUs) {
        windowDefaultPositionUs = minimumWindowDefaultPositionUs
      }
    }
    val offsetInFirstPeriodUs = windowStartTimeInManifestUs - Util.msToUs(firstPeriod.startMs)
    val timeline =
        DashTimeline(
            currentManifest.availabilityStartTimeMs,
            windowStartUnixTimeMs,
            elapsedRealtimeOffsetMs,
            firstPeriodId,
            offsetInFirstPeriodUs,
            windowDurationUs,
            windowDefaultPositionUs,
            currentManifest,
            mediaItem,
            if (currentManifest.dynamic) liveConfiguration else null)
    refreshSourceInfo(timeline)

    if (!sideloadedManifest) {
      handler?.removeCallbacks(simulateManifestRefreshRunnable!!)
      if (windowChangingImplicitly) {
        handler?.postDelayed(
            simulateManifestRefreshRunnable!!,
            getIntervalUntilNextManifestRefreshMs(
                currentManifest, Util.getNowUnixTimeMs(elapsedRealtimeOffsetMs)))
      }
      if (manifestLoadPending) {
        startLoadingManifest()
      } else if (scheduleRefresh &&
          currentManifest.dynamic &&
          currentManifest.minUpdatePeriodMs != C.TIME_UNSET) {
        var minUpdatePeriodMs = currentManifest.minUpdatePeriodMs
        if (minUpdatePeriodMs == 0L) {
          minUpdatePeriodMs = 5000
        }
        val nextLoadTimestampMs = manifestLoadStartTimestampMs + minUpdatePeriodMs
        val delayUntilNextLoadMs = max(0L, nextLoadTimestampMs - SystemClock.elapsedRealtime())
        scheduleManifestRefresh(delayUntilNextLoadMs)
      }
    }
  }

  private fun updateLiveConfiguration(nowInWindowUs: Long, windowDurationUs: Long) {
    val currentManifest = manifest!!
    val maxPossibleLiveOffsetMs = Util.usToMs(nowInWindowUs)
    var maxLiveOffsetMs = maxPossibleLiveOffsetMs
    if (mediaItem.liveConfiguration.maxOffsetMs != C.TIME_UNSET) {
      maxLiveOffsetMs = min(maxLiveOffsetMs, mediaItem.liveConfiguration.maxOffsetMs)
    } else if (currentManifest.serviceDescription != null &&
        currentManifest.serviceDescription!!.maxOffsetMs != C.TIME_UNSET) {
      maxLiveOffsetMs = min(maxLiveOffsetMs, currentManifest.serviceDescription!!.maxOffsetMs)
    }
    var minLiveOffsetMs = Util.usToMs(nowInWindowUs - windowDurationUs)
    if (minLiveOffsetMs < 0 && maxLiveOffsetMs > 0) {
      minLiveOffsetMs = 0
    }
    if (currentManifest.minBufferTimeMs != C.TIME_UNSET) {
      minLiveOffsetMs = min(minLiveOffsetMs + currentManifest.minBufferTimeMs, maxPossibleLiveOffsetMs)
    }
    if (mediaItem.liveConfiguration.minOffsetMs != C.TIME_UNSET) {
      minLiveOffsetMs =
          Util.constrainValue(
              mediaItem.liveConfiguration.minOffsetMs, minLiveOffsetMs, maxPossibleLiveOffsetMs)
    } else if (currentManifest.serviceDescription != null &&
        currentManifest.serviceDescription!!.minOffsetMs != C.TIME_UNSET) {
      minLiveOffsetMs =
          Util.constrainValue(
              currentManifest.serviceDescription!!.minOffsetMs, minLiveOffsetMs, maxPossibleLiveOffsetMs)
    }
    if (minLiveOffsetMs > maxLiveOffsetMs) {
      maxLiveOffsetMs = minLiveOffsetMs
    }
    var targetOffsetMs: Long
    if (liveConfiguration!!.targetOffsetMs != C.TIME_UNSET) {
      targetOffsetMs = liveConfiguration!!.targetOffsetMs
    } else if (currentManifest.serviceDescription != null &&
        currentManifest.serviceDescription!!.targetOffsetMs != C.TIME_UNSET) {
      targetOffsetMs = currentManifest.serviceDescription!!.targetOffsetMs
    } else if (currentManifest.suggestedPresentationDelayMs != C.TIME_UNSET) {
      targetOffsetMs = currentManifest.suggestedPresentationDelayMs
    } else {
      targetOffsetMs = fallbackTargetLiveOffsetMs
    }
    if (targetOffsetMs < minLiveOffsetMs) {
      targetOffsetMs = minLiveOffsetMs
    }
    if (targetOffsetMs > maxLiveOffsetMs) {
      val safeDistanceFromWindowStartUs =
          min(MIN_LIVE_DEFAULT_START_POSITION_US, windowDurationUs / 2)
      val maxTargetOffsetForSafeDistanceToWindowStartMs =
          Util.usToMs(nowInWindowUs - safeDistanceFromWindowStartUs)
      targetOffsetMs =
          Util.constrainValue(
              maxTargetOffsetForSafeDistanceToWindowStartMs, minLiveOffsetMs, maxLiveOffsetMs)
    }
    var minPlaybackSpeed = C.RATE_UNSET
    if (mediaItem.liveConfiguration.minPlaybackSpeed != C.RATE_UNSET) {
      minPlaybackSpeed = mediaItem.liveConfiguration.minPlaybackSpeed
    } else if (currentManifest.serviceDescription != null) {
      minPlaybackSpeed = currentManifest.serviceDescription!!.minPlaybackSpeed
    }
    var maxPlaybackSpeed = C.RATE_UNSET
    if (mediaItem.liveConfiguration.maxPlaybackSpeed != C.RATE_UNSET) {
      maxPlaybackSpeed = mediaItem.liveConfiguration.maxPlaybackSpeed
    } else if (currentManifest.serviceDescription != null) {
      maxPlaybackSpeed = currentManifest.serviceDescription!!.maxPlaybackSpeed
    }
    if (minPlaybackSpeed == C.RATE_UNSET &&
        maxPlaybackSpeed == C.RATE_UNSET &&
        (currentManifest.serviceDescription == null ||
            currentManifest.serviceDescription!!.targetOffsetMs == C.TIME_UNSET)) {
      minPlaybackSpeed = 1f
      maxPlaybackSpeed = 1f
    }
    liveConfiguration =
        MediaItem.LiveConfiguration.Builder()
            .setTargetOffsetMs(targetOffsetMs)
            .setMinOffsetMs(minLiveOffsetMs)
            .setMaxOffsetMs(maxLiveOffsetMs)
            .setMinPlaybackSpeed(minPlaybackSpeed)
            .setMaxPlaybackSpeed(maxPlaybackSpeed)
            .build()
  }

  private fun scheduleManifestRefresh(delayUntilNextLoadMs: Long) {
    handler?.postDelayed(refreshManifestRunnable!!, delayUntilNextLoadMs)
  }

  private fun startLoadingManifest() {
    handler?.removeCallbacks(refreshManifestRunnable!!)
    val currentLoader = loader!!
    if (currentLoader.hasFatalError()) {
      return
    }
    if (currentLoader.isLoading()) {
      manifestLoadPending = true
      return
    }
    val currentManifestUri: Uri
    synchronized(manifestUriLock) {
      currentManifestUri = manifestUri
    }
    manifestLoadPending = false
    startLoading(
        ParsingLoadable(dataSource!!, currentManifestUri, C.DATA_TYPE_MANIFEST, manifestParser!!),
        manifestCallback!!,
        loadErrorHandlingPolicy.getMinimumLoadableRetryCount(C.DATA_TYPE_MANIFEST))
  }

  private fun getManifestLoadRetryDelayMillis(): Long {
    return min((staleManifestReloadAttempt - 1) * 1000L, 5000L)
  }

  private fun <T> startLoading(
      loadable: ParsingLoadable<T>,
      callback: Loader.Callback<ParsingLoadable<T>>,
      minRetryCount: Int
  ) {
    val elapsedRealtimeMs = loader!!.startLoading(loadable, callback, minRetryCount)
    manifestEventDispatcher.loadStarted(
        LoadEventInfo(loadable.loadTaskId, loadable.dataSpec, elapsedRealtimeMs),
        loadable.type)
  }

  private class DashTimeline(
      private val presentationStartTimeMs: Long,
      private val windowStartTimeMs: Long,
      private val elapsedRealtimeEpochOffsetMs: Long,
      private val firstPeriodId: Int,
      private val offsetInFirstPeriodUs: Long,
      private val windowDurationUs: Long,
      private val windowDefaultStartPositionUs: Long,
      private val manifest: DashManifest,
      private val mediaItem: MediaItem,
      private val liveConfiguration: MediaItem.LiveConfiguration?
  ) : Timeline() {

    init {
      checkState(manifest.dynamic == (liveConfiguration != null))
    }

    override val periodCount: Int
      get() = manifest.periodCount

    override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
      Assertions.checkIndex(periodIndex, 0, periodCount)
      val id = if (setIds) manifest.getPeriod(periodIndex).id else null
      val uid = if (setIds) (firstPeriodId + periodIndex) else null
      return period.set(
          id,
          uid,
          0,
          manifest.getPeriodDurationUs(periodIndex),
          Util.msToUs(manifest.getPeriod(periodIndex).startMs - manifest.getPeriod(0).startMs) -
              offsetInFirstPeriodUs)
    }

    override val windowCount: Int
      get() = 1

    override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window {
      Assertions.checkIndex(windowIndex, 0, 1)
      val adjustedWindowDefaultStartPositionUs =
          getAdjustedWindowDefaultStartPositionUs(defaultPositionProjectionUs)
      return window.set(
          Window.SINGLE_WINDOW_UID,
          mediaItem,
          manifest,
          presentationStartTimeMs,
          windowStartTimeMs,
          elapsedRealtimeEpochOffsetMs,
          /* isSeekable= */ true,
          /* isDynamic= */ isMovingLiveWindow(manifest),
          liveConfiguration,
          adjustedWindowDefaultStartPositionUs,
          windowDurationUs,
          /* firstPeriodIndex= */ 0,
          /* lastPeriodIndex= */ periodCount - 1,
          offsetInFirstPeriodUs)
    }

    override fun getIndexOfPeriod(uid: Any?): Int {
      if (uid !is Int) {
        return C.INDEX_UNSET
      }
      val periodId = uid
      val periodIndex = periodId - firstPeriodId
      return if (periodIndex < 0 || periodIndex >= periodCount) C.INDEX_UNSET else periodIndex
    }

    private fun getAdjustedWindowDefaultStartPositionUs(defaultPositionProjectionUs: Long): Long {
      var adjustedWindowDefaultStartPositionUs = this.windowDefaultStartPositionUs
      if (!isMovingLiveWindow(manifest)) {
        return adjustedWindowDefaultStartPositionUs
      }
      if (defaultPositionProjectionUs > 0) {
        adjustedWindowDefaultStartPositionUs += defaultPositionProjectionUs
        if (adjustedWindowDefaultStartPositionUs > windowDurationUs) {
          return C.TIME_UNSET
        }
      }
      var periodIndex = 0
      var defaultStartPositionInPeriodUs =
          offsetInFirstPeriodUs + adjustedWindowDefaultStartPositionUs
      var periodDurationUs = manifest.getPeriodDurationUs(periodIndex)
      while (periodIndex < manifest.periodCount - 1 &&
          defaultStartPositionInPeriodUs >= periodDurationUs) {
        defaultStartPositionInPeriodUs -= periodDurationUs
        periodIndex++
        periodDurationUs = manifest.getPeriodDurationUs(periodIndex)
      }
      val period = manifest.getPeriod(periodIndex)
      val videoAdaptationSetIndex = period.getAdaptationSetIndex(C.TRACK_TYPE_VIDEO)
      if (videoAdaptationSetIndex == C.INDEX_UNSET) {
        return adjustedWindowDefaultStartPositionUs
      }
      val snapIndex =
          period.adaptationSets[videoAdaptationSetIndex].representations[0].index
      if (snapIndex == null || snapIndex.getSegmentCount(periodDurationUs) == 0L) {
        return adjustedWindowDefaultStartPositionUs
      }
      val segmentNum = snapIndex.getSegmentNum(defaultStartPositionInPeriodUs, periodDurationUs)
      return adjustedWindowDefaultStartPositionUs +
          snapIndex.getTimeUs(segmentNum) -
          defaultStartPositionInPeriodUs
    }

    override fun getUidOfPeriod(periodIndex: Int): Any {
      Assertions.checkIndex(periodIndex, 0, periodCount)
      return firstPeriodId + periodIndex
    }

    companion object {
      private fun isMovingLiveWindow(manifest: DashManifest): Boolean {
        return manifest.dynamic &&
            manifest.minUpdatePeriodMs != C.TIME_UNSET &&
            manifest.durationMs == C.TIME_UNSET
      }
    }
  }

  private inner class DefaultPlayerEmsgCallback : PlayerEmsgCallback {
    override fun onDashManifestRefreshRequested() {
      this@DashMediaSource.onDashManifestRefreshRequested()
    }

    override fun onDashManifestPublishTimeExpired(expiredManifestPublishTimeUs: Long) {
      this@DashMediaSource.onDashManifestPublishTimeExpired(expiredManifestPublishTimeUs)
    }
  }

  private inner class ManifestCallback : Loader.Callback<ParsingLoadable<DashManifest>> {
    override fun onLoadCompleted(
        loadable: ParsingLoadable<DashManifest>,
        elapsedRealtimeMs: Long,
        loadDurationMs: Long
    ) {
      onManifestLoadCompleted(loadable, elapsedRealtimeMs, loadDurationMs)
    }

    override fun onLoadCanceled(
        loadable: ParsingLoadable<DashManifest>,
        elapsedRealtimeMs: Long,
        loadDurationMs: Long,
        released: Boolean
    ) {
      this@DashMediaSource.onLoadCanceled(loadable, elapsedRealtimeMs, loadDurationMs)
    }

    override fun onLoadError(
        loadable: ParsingLoadable<DashManifest>,
        elapsedRealtimeMs: Long,
        loadDurationMs: Long,
        error: IOException,
        errorCount: Int
    ): LoadErrorAction {
      return onManifestLoadError(loadable, elapsedRealtimeMs, loadDurationMs, error, errorCount)
    }
  }

  private inner class UtcTimestampCallback : Loader.Callback<ParsingLoadable<Long>> {
    override fun onLoadCompleted(
        loadable: ParsingLoadable<Long>,
        elapsedRealtimeMs: Long,
        loadDurationMs: Long
    ) {
      onUtcTimestampLoadCompleted(loadable, elapsedRealtimeMs, loadDurationMs)
    }

    override fun onLoadCanceled(
        loadable: ParsingLoadable<Long>,
        elapsedRealtimeMs: Long,
        loadDurationMs: Long,
        released: Boolean
    ) {
      this@DashMediaSource.onLoadCanceled(loadable, elapsedRealtimeMs, loadDurationMs)
    }

    override fun onLoadError(
        loadable: ParsingLoadable<Long>,
        elapsedRealtimeMs: Long,
        loadDurationMs: Long,
        error: IOException,
        errorCount: Int
    ): LoadErrorAction {
      return onUtcTimestampLoadError(loadable, elapsedRealtimeMs, loadDurationMs, error)
    }
  }

  private class XsDateTimeParser : ParsingLoadable.Parser<Long> {
    @Throws(IOException::class)
    override fun parse(uri: Uri, inputStream: InputStream): Long {
      val firstLine = BufferedReader(InputStreamReader(inputStream)).readLine()
      return Util.parseXsDateTime(firstLine)
    }
  }

  internal class Iso8601Parser : ParsingLoadable.Parser<Long> {
    @Throws(IOException::class)
    override fun parse(uri: Uri, inputStream: InputStream): Long {
      val firstLine = BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).readLine()
      try {
        val matcher = TIMESTAMP_WITH_TIMEZONE_PATTERN.matcher(firstLine)
        if (!matcher.matches()) {
          throw ParserException.createForMalformedManifest(
              "Couldn't parse timestamp: $firstLine", /* cause= */ null)
        }
        val timestampWithoutTimezone = matcher.group(1)!!
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        var timestampMs = format.parse(timestampWithoutTimezone)!!.time
        val timezone = matcher.group(2)
        if ("Z" != timezone) {
          val sign: Long = if ("+" == matcher.group(4)) 1 else -1
          val hours = matcher.group(5)!!.toLong()
          val minutesString = matcher.group(7)
          val minutes = if (TextUtils.isEmpty(minutesString)) 0L else minutesString!!.toLong()
          val timestampOffsetMs = sign * ((hours * 60 + minutes) * 60 * 1000)
          timestampMs -= timestampOffsetMs
        }
        return timestampMs
      } catch (e: ParseException) {
        throw ParserException.createForMalformedManifest(/* message= */ null, /* cause= */ e)
      }
    }

    companion object {
      private val TIMESTAMP_WITH_TIMEZONE_PATTERN =
          Pattern.compile("(.+?)(Z|((\\+|-|−)(\\d\\d)(:?(\\d\\d))?))")
    }
  }

  internal inner class ManifestLoadErrorThrower : LoaderErrorThrower {
    @Throws(IOException::class)
    override fun maybeThrowError() {
      loader!!.maybeThrowError()
      maybeThrowManifestError()
    }

    @Throws(IOException::class)
    override fun maybeThrowError(minRetryCount: Int) {
      loader!!.maybeThrowError(minRetryCount)
      maybeThrowManifestError()
    }

    @Throws(IOException::class)
    private fun maybeThrowManifestError() {
      if (manifestFatalError != null) {
        throw manifestFatalError!!
      }
    }
  }

  companion object {
    init {
      ExoPlayerLibraryInfo.registerModule("goog.exo.dash")
    }

    /** The default target live offset in milliseconds. */
    const val DEFAULT_FALLBACK_TARGET_LIVE_OFFSET_MS: Long = 30_000

    @Deprecated("Use DEFAULT_FALLBACK_TARGET_LIVE_OFFSET_MS instead.")
    const val DEFAULT_LIVE_PRESENTATION_DELAY_MS: Long = 30_000

    const val DEFAULT_MEDIA_ID: String = "DashMediaSource"

    private const val DEFAULT_NOTIFY_MANIFEST_INTERVAL_MS: Long = 5000
    private const val MIN_LIVE_DEFAULT_START_POSITION_US: Long = 5_000_000
    private const val TAG: String = "DashMediaSource"

    private fun getIntervalUntilNextManifestRefreshMs(
        manifest: DashManifest,
        nowUnixTimeMs: Long
    ): Long {
      val periodIndex = manifest.periodCount - 1
      val period = manifest.getPeriod(periodIndex)
      val periodStartUs = Util.msToUs(period.startMs)
      val periodDurationUs = manifest.getPeriodDurationUs(periodIndex)
      val nowUnixTimeUs = Util.msToUs(nowUnixTimeMs)
      val availabilityStartTimeUs = Util.msToUs(manifest.availabilityStartTimeMs)
      var intervalUs = Util.msToUs(DEFAULT_NOTIFY_MANIFEST_INTERVAL_MS)
      for (i in period.adaptationSets.indices) {
        val representations = period.adaptationSets[i].representations
        if (representations.isEmpty()) {
          continue
        }
        val index = representations[0].index
        if (index != null) {
          val nextSegmentShiftUnixTimeUs =
              availabilityStartTimeUs +
                  periodStartUs +
                  index.getNextSegmentAvailableTimeUs(periodDurationUs, nowUnixTimeUs)
          val requiredIntervalUs = nextSegmentShiftUnixTimeUs - nowUnixTimeUs
          if (requiredIntervalUs < intervalUs - 100_000 ||
              (requiredIntervalUs > intervalUs && requiredIntervalUs < intervalUs + 100_000)) {
            intervalUs = requiredIntervalUs
          }
        }
      }
      return LongMath.divide(intervalUs, 1000, RoundingMode.CEILING)
    }

    private fun getAvailableStartTimeInManifestUs(
        period: Period,
        periodDurationUs: Long,
        nowUnixTimeUs: Long
    ): Long {
      val periodStartTimeInManifestUs = Util.msToUs(period.startMs)
      var availableStartTimeInManifestUs = periodStartTimeInManifestUs
      val haveAudioVideoAdaptationSets = hasVideoOrAudioAdaptationSets(period)
      for (i in period.adaptationSets.indices) {
        val adaptationSet = period.adaptationSets[i]
        val representations = adaptationSet.representations
        if ((haveAudioVideoAdaptationSets && adaptationSet.type == C.TRACK_TYPE_TEXT) ||
            representations.isEmpty()) {
          continue
        }
        val index = representations[0].index
            ?: return periodStartTimeInManifestUs
        val availableSegmentCount = index.getAvailableSegmentCount(periodDurationUs, nowUnixTimeUs)
        if (availableSegmentCount == 0L) {
          return periodStartTimeInManifestUs
        }
        val firstAvailableSegmentNum =
            index.getFirstAvailableSegmentNum(periodDurationUs, nowUnixTimeUs)
        val adaptationSetAvailableStartTimeInManifestUs =
            periodStartTimeInManifestUs + index.getTimeUs(firstAvailableSegmentNum)
        availableStartTimeInManifestUs =
            max(availableStartTimeInManifestUs, adaptationSetAvailableStartTimeInManifestUs)
      }
      return availableStartTimeInManifestUs
    }

    private fun getAvailableEndTimeInManifestUs(
        period: Period,
        periodDurationUs: Long,
        nowUnixTimeUs: Long
    ): Long {
      val periodStartTimeInManifestUs = Util.msToUs(period.startMs)
      var availableEndTimeInManifestUs = Long.MAX_VALUE
      val haveAudioVideoAdaptationSets = hasVideoOrAudioAdaptationSets(period)
      for (i in period.adaptationSets.indices) {
        val adaptationSet = period.adaptationSets[i]
        val representations = adaptationSet.representations
        if ((haveAudioVideoAdaptationSets && adaptationSet.type == C.TRACK_TYPE_TEXT) ||
            representations.isEmpty()) {
          continue
        }
        val index = representations[0].index
            ?: return periodStartTimeInManifestUs + periodDurationUs
        val availableSegmentCount = index.getAvailableSegmentCount(periodDurationUs, nowUnixTimeUs)
        if (availableSegmentCount == 0L) {
          return periodStartTimeInManifestUs
        }
        val firstAvailableSegmentNum =
            index.getFirstAvailableSegmentNum(periodDurationUs, nowUnixTimeUs)
        val lastAvailableSegmentNum = firstAvailableSegmentNum + availableSegmentCount - 1
        val adaptationSetAvailableEndTimeInManifestUs =
            periodStartTimeInManifestUs +
                index.getTimeUs(lastAvailableSegmentNum) +
                index.getDurationUs(lastAvailableSegmentNum, periodDurationUs)
        availableEndTimeInManifestUs =
            min(availableEndTimeInManifestUs, adaptationSetAvailableEndTimeInManifestUs)
      }
      return availableEndTimeInManifestUs
    }

    private fun isIndexExplicit(period: Period): Boolean {
      for (i in period.adaptationSets.indices) {
        val index = period.adaptationSets[i].representations[0].index
        if (index == null || index.isExplicit()) {
          return true
        }
      }
      return false
    }

    private fun hasVideoOrAudioAdaptationSets(period: Period): Boolean {
      for (i in period.adaptationSets.indices) {
        val type = period.adaptationSets[i].type
        if (type == C.TRACK_TYPE_AUDIO || type == C.TRACK_TYPE_VIDEO) {
          return true
        }
      }
      return false
    }
  }
}
