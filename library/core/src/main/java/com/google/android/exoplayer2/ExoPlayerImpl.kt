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
package com.google.android.exoplayer2

import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaFormat
import android.media.metrics.LogSessionId
import android.os.Handler
import android.os.Looper
import android.util.Pair
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import androidx.annotation.DoNotInline
import androidx.annotation.RequiresApi
import com.google.android.exoplayer2.C.TrackType
import com.google.android.exoplayer2.Player.DiscontinuityReason
import com.google.android.exoplayer2.Player.Listener
import com.google.android.exoplayer2.Player.PlayWhenReadyChangeReason
import com.google.android.exoplayer2.Player.PlaybackSuppressionReason
import com.google.android.exoplayer2.Player.PositionInfo
import com.google.android.exoplayer2.Player.RepeatMode
import com.google.android.exoplayer2.Player.State
import com.google.android.exoplayer2.Player.TimelineChangeReason
import com.google.android.exoplayer2.analytics.AnalyticsCollector
import com.google.android.exoplayer2.analytics.AnalyticsListener
import com.google.android.exoplayer2.analytics.MediaMetricsListener
import com.google.android.exoplayer2.analytics.PlayerId
import com.google.android.exoplayer2.audio.AudioAttributes
import com.google.android.exoplayer2.audio.AudioRendererEventListener
import com.google.android.exoplayer2.audio.AuxEffectInfo
import com.google.android.exoplayer2.decoder.DecoderCounters
import com.google.android.exoplayer2.decoder.DecoderReuseEvaluation
import com.google.android.exoplayer2.metadata.Metadata
import com.google.android.exoplayer2.metadata.MetadataOutput
import com.google.android.exoplayer2.source.MediaPeriodId
import com.google.android.exoplayer2.source.MediaSource
import com.google.android.exoplayer2.source.ShuffleOrder
import com.google.android.exoplayer2.source.TrackGroupArray
import com.google.android.exoplayer2.text.Cue
import com.google.android.exoplayer2.text.CueGroup
import com.google.android.exoplayer2.text.TextOutput
import com.google.android.exoplayer2.trackselection.TrackSelectionArray
import com.google.android.exoplayer2.trackselection.TrackSelectionParameters
import com.google.android.exoplayer2.trackselection.TrackSelector
import com.google.android.exoplayer2.trackselection.TrackSelectorResult
import com.google.android.exoplayer2.upstream.BandwidthMeter
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Clock
import com.google.android.exoplayer2.util.ConditionVariable
import com.google.android.exoplayer2.util.HandlerWrapper
import com.google.android.exoplayer2.util.ListenerSet
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.PriorityTaskManager
import com.google.android.exoplayer2.util.Size
import com.google.android.exoplayer2.util.Util
import com.google.android.exoplayer2.video.MediaCodecVideoRenderer
import com.google.android.exoplayer2.video.VideoDecoderOutputBufferRenderer
import com.google.android.exoplayer2.video.VideoFrameMetadataListener
import com.google.android.exoplayer2.video.VideoRendererEventListener
import com.google.android.exoplayer2.video.VideoSize
import com.google.android.exoplayer2.video.spherical.CameraMotionListener
import com.google.android.exoplayer2.video.spherical.SphericalGLSurfaceView
import com.google.common.collect.ImmutableList
import java.util.ArrayList
import java.util.Collections
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeoutException

internal class ExoPlayerImpl(
    builder: ExoPlayer.Builder,
    wrappingPlayer: Player?
) : BasePlayer(),
    ExoPlayer,
    ExoPlayer.AudioComponent,
    ExoPlayer.VideoComponent,
    ExoPlayer.TextComponent,
    ExoPlayer.DeviceComponent {

  private companion object {
    private const val TAG = "ExoPlayerImpl"
  }

  val emptyTrackSelectorResult: TrackSelectorResult
  private val permanentAvailableCommands: Player.Commands
  private val constructorFinished: ConditionVariable = ConditionVariable()
  private val applicationContext: Context
  private val wrappingPlayer: Player
  private val renderers: Array<Renderer>
  private val trackSelectorInternal: TrackSelector
  private val playbackInfoUpdateHandler: HandlerWrapper
  private val internalPlayer: ExoPlayerImplInternal
  private val listeners: ListenerSet<Listener>
  private val audioOffloadListeners: CopyOnWriteArraySet<ExoPlayer.AudioOffloadListener>
  private val period: Timeline.Period
  private val mediaSourceHolderSnapshots: MutableList<MediaSourceHolderSnapshot>
  private val useLazyPreparation: Boolean
  private val mediaSourceFactory: MediaSource.Factory
  private val analyticsCollectorInternal: AnalyticsCollector
  private val applicationLooperInternal: Looper
  private val bandwidthMeter: BandwidthMeter
  private val seekBackIncrementMs: Long
  private val seekForwardIncrementMs: Long
  private val clockInternal: Clock
  private val componentListener: ComponentListener
  private val frameMetadataListener: FrameMetadataListener
  private val audioBecomingNoisyManager: AudioBecomingNoisyManager
  private val audioFocusManager: AudioFocusManager
  private val streamVolumeManager: StreamVolumeManager
  private val wakeLockManager: WakeLockManager
  private val wifiLockManager: WifiLockManager
  private val detachSurfaceTimeoutMs: Long

  private var repeatMode: Int = Player.REPEAT_MODE_OFF
  private var shuffleModeEnabled: Boolean = false
  private var pendingOperationAcks: Int = 0
  private var pendingDiscontinuityReason: Int = 0
  private var pendingDiscontinuity: Boolean = false
  private var pendingPlayWhenReadyChangeReason: Int = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
  private var foregroundMode: Boolean = false
  private var seekParametersInternal: SeekParameters = SeekParameters.DEFAULT
  private var shuffleOrder: ShuffleOrder = ShuffleOrder.DefaultShuffleOrder(0)
  private var pauseAtEndOfMediaItemsInternal: Boolean = false
  private var availableCommands: Player.Commands = Player.Commands.EMPTY
  private var mediaMetadata: MediaMetadata = MediaMetadata.EMPTY
  private var playlistMetadata: MediaMetadata = MediaMetadata.EMPTY
  private var staticAndDynamicMediaMetadata: MediaMetadata = MediaMetadata.EMPTY
  private var videoFormatInternal: Format? = null
  private var audioFormatInternal: Format? = null
  private var keepSessionIdAudioTrack: AudioTrack? = null
  private var videoOutput: Any? = null
  private var ownedSurface: Surface? = null
  private var surfaceHolder: SurfaceHolder? = null
  private var sphericalGLSurfaceView: SphericalGLSurfaceView? = null
  private var surfaceHolderSurfaceIsVideoOutput: Boolean = false
  private var textureView: TextureView? = null
  private var videoScalingModeInternal: Int = C.VIDEO_SCALING_MODE_DEFAULT
  private var videoChangeFrameRateStrategyInternal: Int = C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
  private var surfaceSize: Size = Size.UNKNOWN
  private var videoDecoderCountersInternal: DecoderCounters? = null
  private var audioDecoderCountersInternal: DecoderCounters? = null
  private var audioSessionIdInternal: Int = C.AUDIO_SESSION_ID_UNSET
  private var audioAttributes: AudioAttributes = AudioAttributes.DEFAULT
  private var volume: Float = 1f
  private var skipSilenceEnabledInternal: Boolean = false
  private var currentCueGroup: CueGroup = CueGroup.EMPTY_TIME_ZERO
  private var videoFrameMetadataListener: VideoFrameMetadataListener? = null
  private var cameraMotionListener: CameraMotionListener? = null
  private var throwsWhenUsingWrongThread: Boolean = true
  private var hasNotifiedFullWrongThreadWarning: Boolean = false
  private var priorityTaskManager: PriorityTaskManager? = null
  private var isPriorityTaskManagerRegistered: Boolean = false
  private var playerReleased: Boolean = false
  private var deviceInfo: DeviceInfo = DeviceInfo.UNKNOWN
  private var videoSize: VideoSize = VideoSize.UNKNOWN
  private var playbackInfo: PlaybackInfo
  private var maskingWindowIndex: Int = C.INDEX_UNSET
  private var maskingPeriodIndex: Int = 0
  private var maskingWindowPositionMs: Long = 0

  init {
    try {
      this.wrappingPlayer = wrappingPlayer ?: this
      this.clockInternal = builder.clock
      this.analyticsCollectorInternal = builder.analyticsCollectorFunction!!.apply(clockInternal)
      this.applicationContext = builder.context
      this.priorityTaskManager = builder.priorityTaskManager
      this.mediaSourceFactory = builder.mediaSourceFactorySupplier!!.get()
      this.trackSelectorInternal = builder.trackSelectorSupplier!!.get()
      this.bandwidthMeter = builder.bandwidthMeterSupplier!!.get()
      this.useLazyPreparation = builder.useLazyPreparation
      this.seekBackIncrementMs = builder.seekBackIncrementMs
      this.seekForwardIncrementMs = builder.seekForwardIncrementMs
      this.detachSurfaceTimeoutMs = builder.detachSurfaceTimeoutMs
      this.applicationLooperInternal = builder.looper!!
      this.componentListener = ComponentListener()
      this.frameMetadataListener = FrameMetadataListener()
      this.mediaSourceHolderSnapshots = ArrayList()
      this.listeners = ListenerSet(applicationLooperInternal, clockInternal) { listener, flags ->
        listener.onEvents(this.wrappingPlayer, Player.Events(flags))
      }
      this.audioOffloadListeners = CopyOnWriteArraySet()
      this.period = Timeline.Period()

      val eventHandler = Handler(applicationLooperInternal)
      this.playbackInfoUpdateHandler = clockInternal.createHandler(applicationLooperInternal, null)

      @Suppress("UNCHECKED_CAST")
      val createdRenderers = builder.renderersFactorySupplier!!.get().createRenderers(
          eventHandler,
          componentListener,
          componentListener,
          componentListener,
          componentListener) as Array<Renderer>
      this.renderers = createdRenderers

      this.emptyTrackSelectorResult = TrackSelectorResult(
          arrayOfNulls(renderers.size),
          arrayOfNulls(renderers.size),
          Tracks.EMPTY,
          null)
      this.playbackInfo = PlaybackInfo.createDummy(emptyTrackSelectorResult)
      this.permanentAvailableCommands = builder.permanentAvailableCommands

      this.audioBecomingNoisyManager = AudioBecomingNoisyManager(applicationContext, eventHandler, componentListener)
      this.audioFocusManager = AudioFocusManager(applicationContext, eventHandler, componentListener)
      this.streamVolumeManager = StreamVolumeManager(applicationContext, eventHandler, componentListener)
      this.wakeLockManager = WakeLockManager(applicationContext)
      this.wifiLockManager = WifiLockManager(applicationContext)

      val playerId = if (Util.SDK_INT >= 31) {
        Api31.registerMediaMetricsListener(builder.context, this, builder.usePlatformDiagnostics)
      } else {
        PlayerId.UNSET
      }

      this.internalPlayer = ExoPlayerImplInternal(
          renderers,
          trackSelectorInternal,
          emptyTrackSelectorResult,
          builder.loadControlSupplier!!.get(),
          bandwidthMeter,
          repeatMode,
          shuffleModeEnabled,
          analyticsCollectorInternal,
          seekParametersInternal,
          builder.livePlaybackSpeedControl!!,
          builder.releaseTimeoutMs,
          pauseAtEndOfMediaItemsInternal,
          applicationLooperInternal,
          clockInternal,
          { playbackInfoUpdate -> playbackInfoUpdateHandler.post { handlePlaybackInfo(playbackInfoUpdate) } },
          playerId)
    } finally {
      constructorFinished.open()
    }
  }

  override val audioComponent: ExoPlayer.AudioComponent get() = this
  override val videoComponent: ExoPlayer.VideoComponent get() = this
  override val textComponent: ExoPlayer.TextComponent get() = this
  override val deviceComponent: ExoPlayer.DeviceComponent get() = this
  override val analyticsCollector: AnalyticsCollector get() = analyticsCollectorInternal
  override val rendererCount: Int get() = getRendererCount()
  override val trackSelector: TrackSelector get() = trackSelectorInternal
  override val currentTrackGroups: TrackGroupArray get() = getCurrentTrackGroups()
  override val currentTrackSelections: TrackSelectionArray get() = getCurrentTrackSelections()
  override val playbackLooper: Looper get() = getPlaybackLooper()
  override val clock: Clock get() = clockInternal
  override var audioSessionId: Int
    get() = getAudioSessionId()
    set(value) = setAudioSessionId(value)
  override var skipSilenceEnabled: Boolean
    get() = getSkipSilenceEnabled()
    set(value) = setSkipSilenceEnabled(value)
  override var videoScalingMode: Int
    get() = getVideoScalingMode()
    set(value) = setVideoScalingMode(value)
  override var videoChangeFrameRateStrategy: Int
    get() = getVideoChangeFrameRateStrategy()
    set(value) = setVideoChangeFrameRateStrategy(value)
  override var seekParameters: SeekParameters?
    get() = getSeekParameters()
    set(value) = setSeekParameters(value)
  override var pauseAtEndOfMediaItems: Boolean
    get() = getPauseAtEndOfMediaItems()
    set(value) = setPauseAtEndOfMediaItems(value)
  override val audioFormat: Format? get() = getAudioFormat()
  override val videoFormat: Format? get() = getVideoFormat()
  override val audioDecoderCounters: DecoderCounters? get() = getAudioDecoderCounters()
  override val videoDecoderCounters: DecoderCounters? get() = getVideoDecoderCounters()
  override val playerError: ExoPlaybackException? get() = getPlayerError()

  override fun getAudioComponent(): ExoPlayer.AudioComponent = this
  override fun getVideoComponent(): ExoPlayer.VideoComponent = this
  override fun getTextComponent(): ExoPlayer.TextComponent = this
  override fun getDeviceComponent(): ExoPlayer.DeviceComponent = this

  override fun experimentalSetOffloadSchedulingEnabled(offloadSchedulingEnabled: Boolean) {
    verifyApplicationThread()
    internalPlayer.experimentalSetOffloadSchedulingEnabled(offloadSchedulingEnabled)
  }

  override fun experimentalIsSleepingForOffload(): Boolean {
    verifyApplicationThread()
    return playbackInfo.sleepingForOffload
  }

  override fun getPlaybackLooper(): Looper = internalPlayer.playbackLooper
  override fun getApplicationLooper(): Looper = applicationLooperInternal
  override fun getClock(): Clock = clockInternal

  override fun addAudioOffloadListener(listener: ExoPlayer.AudioOffloadListener?) {
    if (listener != null) audioOffloadListeners.add(listener)
  }

  override fun removeAudioOffloadListener(listener: ExoPlayer.AudioOffloadListener?) {
    if (listener != null) audioOffloadListeners.remove(listener)
  }

  override fun getAvailableCommands(): Player.Commands {
    verifyApplicationThread()
    return availableCommands
  }

  override fun getPlaybackState(): Int {
    verifyApplicationThread()
    return playbackInfo.playbackState
  }

  override fun getPlaybackSuppressionReason(): Int {
    verifyApplicationThread()
    return playbackInfo.playbackSuppressionReason
  }

  override fun getPlayerError(): ExoPlaybackException? {
    verifyApplicationThread()
    return playbackInfo.playbackError
  }

  override fun retry() {
    verifyApplicationThread()
    prepare()
  }

  override fun prepare() {
    verifyApplicationThread()
    val playWhenReady = getPlayWhenReady()
    val playerCommand = audioFocusManager.updateAudioFocus(playWhenReady, Player.STATE_BUFFERING)
    updatePlayWhenReady(playWhenReady, playerCommand, getPlayWhenReadyChangeReason(playWhenReady, playerCommand))
    internalPlayer.prepare()
  }

  override fun prepare(mediaSource: MediaSource?) {
    if (mediaSource != null) setMediaSource(mediaSource)
    prepare()
  }

  override fun prepare(mediaSource: MediaSource?, resetPosition: Boolean, resetState: Boolean) {
    if (mediaSource != null) setMediaSource(mediaSource, resetPosition)
    prepare()
  }

  override fun setMediaItems(mediaItems: List<MediaItem?>?, resetPosition: Boolean) {
    verifyApplicationThread()
    val items = mediaItems?.filterNotNull() ?: emptyList()
    setMediaSources(createMediaSources(items), resetPosition)
  }

  override fun setMediaItems(mediaItems: List<MediaItem?>?, startIndex: Int, startPositionMs: Long) {
    verifyApplicationThread()
    val items = mediaItems?.filterNotNull() ?: emptyList()
    setMediaSources(createMediaSources(items), startIndex, startPositionMs)
  }

  override fun setMediaSource(mediaSource: MediaSource?) {
    verifyApplicationThread()
    if (mediaSource != null) setMediaSources(listOf(mediaSource))
  }

  override fun setMediaSource(mediaSource: MediaSource?, startPositionMs: Long) {
    verifyApplicationThread()
    if (mediaSource != null) setMediaSources(listOf(mediaSource), 0, startPositionMs)
  }

  override fun setMediaSource(mediaSource: MediaSource?, resetPosition: Boolean) {
    verifyApplicationThread()
    if (mediaSource != null) setMediaSources(listOf(mediaSource), resetPosition)
  }

  override fun setMediaSources(mediaSources: List<MediaSource?>?) {
    verifyApplicationThread()
    val sources = mediaSources?.filterNotNull() ?: emptyList()
    setMediaSources(sources, true)
  }

  override fun setMediaSources(mediaSources: List<MediaSource?>?, resetPosition: Boolean) {
    verifyApplicationThread()
    val sources = mediaSources?.filterNotNull() ?: emptyList()
    setMediaSourcesInternal(sources, C.INDEX_UNSET, C.TIME_UNSET, resetPosition)
  }

  override fun setMediaSources(mediaSources: List<MediaSource?>?, startMediaItemIndex: Int, startPositionMs: Long) {
    verifyApplicationThread()
    val sources = mediaSources?.filterNotNull() ?: emptyList()
    setMediaSourcesInternal(sources, startMediaItemIndex, startPositionMs, false)
  }

  override fun addMediaItems(index: Int, mediaItems: List<MediaItem?>?) {
    verifyApplicationThread()
    val items = mediaItems?.filterNotNull() ?: emptyList()
    val minIndex = Math.min(index, mediaSourceHolderSnapshots.size)
    addMediaSources(minIndex, createMediaSources(items))
  }

  override fun addMediaSource(mediaSource: MediaSource?) {
    verifyApplicationThread()
    if (mediaSource != null) addMediaSources(listOf(mediaSource))
  }

  override fun addMediaSource(index: Int, mediaSource: MediaSource?) {
    verifyApplicationThread()
    if (mediaSource != null) addMediaSources(index, listOf(mediaSource))
  }

  override fun addMediaSources(mediaSources: List<MediaSource?>?) {
    verifyApplicationThread()
    val sources = mediaSources?.filterNotNull() ?: emptyList()
    addMediaSources(mediaSourceHolderSnapshots.size, sources)
  }

  override fun addMediaSources(index: Int, mediaSources: List<MediaSource?>?) {
    verifyApplicationThread()
    val sources = mediaSources?.filterNotNull() ?: emptyList()
    Assertions.checkArgument(index >= 0)
    val oldTimeline = getCurrentTimeline()
    pendingOperationAcks++
    val holders = addMediaSourceHolders(index, sources)
    val newTimeline = createMaskingTimeline()
    val newPlaybackInfo = maskTimelineAndPosition(playbackInfo, newTimeline, getPeriodPositionUsAfterTimelineChanged(oldTimeline, newTimeline))
    internalPlayer.addMediaSources(index, holders, shuffleOrder)
    updatePlaybackInfo(newPlaybackInfo, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST, false, false, Player.DISCONTINUITY_REASON_INTERNAL, C.TIME_UNSET, C.INDEX_UNSET, false)
  }

  override fun removeMediaItems(fromIndex: Int, toIndex: Int) {
    verifyApplicationThread()
    val maxIndex = Math.min(toIndex, mediaSourceHolderSnapshots.size)
    val newPlaybackInfo = removeMediaItemsInternal(fromIndex, maxIndex)
    val positionDiscontinuity = newPlaybackInfo.periodId.periodUid != playbackInfo.periodId.periodUid
    updatePlaybackInfo(newPlaybackInfo, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST, false, positionDiscontinuity, Player.DISCONTINUITY_REASON_REMOVE, getCurrentPositionUsInternal(newPlaybackInfo), C.INDEX_UNSET, false)
  }

  override fun moveMediaItems(fromIndex: Int, toIndex: Int, newFromIndex: Int) {
    verifyApplicationThread()
    Assertions.checkArgument(fromIndex >= 0 && fromIndex <= toIndex && toIndex <= mediaSourceHolderSnapshots.size && newFromIndex >= 0)
    val oldTimeline = getCurrentTimeline()
    pendingOperationAcks++
    val targetIndex = Math.min(newFromIndex, mediaSourceHolderSnapshots.size - (toIndex - fromIndex))
    Util.moveItems(mediaSourceHolderSnapshots, fromIndex, toIndex, targetIndex)
    val newTimeline = createMaskingTimeline()
    val newPlaybackInfo = maskTimelineAndPosition(playbackInfo, newTimeline, getPeriodPositionUsAfterTimelineChanged(oldTimeline, newTimeline))
    internalPlayer.moveMediaSources(fromIndex, toIndex, targetIndex, shuffleOrder)
    updatePlaybackInfo(newPlaybackInfo, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST, false, false, Player.DISCONTINUITY_REASON_INTERNAL, C.TIME_UNSET, C.INDEX_UNSET, false)
  }

  override fun setShuffleOrder(shuffleOrder: ShuffleOrder?) {
    verifyApplicationThread()
    if (shuffleOrder == null) return
    this.shuffleOrder = shuffleOrder
    val timeline = createMaskingTimeline()
    val newPlaybackInfo = maskTimelineAndPosition(playbackInfo, timeline, maskWindowPositionMsOrGetPeriodPositionUs(timeline, getCurrentMediaItemIndex(), getCurrentPosition()))
    pendingOperationAcks++
    internalPlayer.setShuffleOrder(shuffleOrder)
    updatePlaybackInfo(newPlaybackInfo, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST, false, false, Player.DISCONTINUITY_REASON_INTERNAL, C.TIME_UNSET, C.INDEX_UNSET, false)
  }

  override fun setPauseAtEndOfMediaItems(pauseAtEndOfMediaItems: Boolean) {
    verifyApplicationThread()
    if (this.pauseAtEndOfMediaItemsInternal == pauseAtEndOfMediaItems) {
      return
    }
    this.pauseAtEndOfMediaItemsInternal = pauseAtEndOfMediaItems
    internalPlayer.setPauseAtEndOfWindow(pauseAtEndOfMediaItems)
  }

  override fun getPauseAtEndOfMediaItems(): Boolean {
    verifyApplicationThread()
    return pauseAtEndOfMediaItemsInternal
  }

  override fun setPlayWhenReady(playWhenReady: Boolean) {
    verifyApplicationThread()
    val playerCommand = audioFocusManager.updateAudioFocus(playWhenReady, getPlaybackState())
    updatePlayWhenReady(playWhenReady, playerCommand, getPlayWhenReadyChangeReason(playWhenReady, playerCommand))
  }

  override fun getPlayWhenReady(): Boolean {
    verifyApplicationThread()
    return playbackInfo.playWhenReady
  }

  override fun setRepeatMode(@RepeatMode repeatMode: Int) {
    verifyApplicationThread()
    if (this.repeatMode != repeatMode) {
      this.repeatMode = repeatMode
      internalPlayer.setRepeatMode(repeatMode)
      listeners.queueEvent(Player.EVENT_REPEAT_MODE_CHANGED) { listener -> listener.onRepeatModeChanged(repeatMode) }
      updateAvailableCommands()
      listeners.flushEvents()
    }
  }

  override fun getRepeatMode(): Int {
    verifyApplicationThread()
    return repeatMode
  }

  override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
    verifyApplicationThread()
    if (this.shuffleModeEnabled != shuffleModeEnabled) {
      this.shuffleModeEnabled = shuffleModeEnabled
      internalPlayer.setShuffleModeEnabled(shuffleModeEnabled)
      listeners.queueEvent(Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED) { listener -> listener.onShuffleModeEnabledChanged(shuffleModeEnabled) }
      updateAvailableCommands()
      listeners.flushEvents()
    }
  }

  override fun getShuffleModeEnabled(): Boolean {
    verifyApplicationThread()
    return shuffleModeEnabled
  }

  override fun isLoading(): Boolean {
    verifyApplicationThread()
    return playbackInfo.isLoading
  }

  override fun repeatCurrentMediaItem() {
    verifyApplicationThread()
    seekToInternal(getCurrentMediaItemIndex(), C.TIME_UNSET, true)
  }

  override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
    verifyApplicationThread()
    seekToInternal(mediaItemIndex, positionMs, false)
  }

  override fun getSeekBackIncrement(): Long {
    verifyApplicationThread()
    return seekBackIncrementMs
  }

  override fun getSeekForwardIncrement(): Long {
    verifyApplicationThread()
    return seekForwardIncrementMs
  }

  override fun getMaxSeekToPreviousPosition(): Long {
    verifyApplicationThread()
    return C.DEFAULT_MAX_SEEK_TO_PREVIOUS_POSITION_MS
  }

  override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
    verifyApplicationThread()
    val params = playbackParameters
    if (playbackInfo.playbackParameters == params) {
      return
    }
    val newPlaybackInfo = playbackInfo.copyWithPlaybackParameters(params)
    pendingOperationAcks++
    internalPlayer.setPlaybackParameters(params)
    updatePlaybackInfo(newPlaybackInfo, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST, false, false, Player.DISCONTINUITY_REASON_INTERNAL, C.TIME_UNSET, C.INDEX_UNSET, false)
  }

  override fun getPlaybackParameters(): PlaybackParameters {
    verifyApplicationThread()
    return playbackInfo.playbackParameters
  }

  override fun setSeekParameters(seekParameters: SeekParameters?) {
    verifyApplicationThread()
    val params = seekParameters ?: SeekParameters.DEFAULT
    if (this.seekParametersInternal != params) {
      this.seekParametersInternal = params
      internalPlayer.setSeekParameters(params)
    }
  }

  override fun getSeekParameters(): SeekParameters {
    verifyApplicationThread()
    return seekParametersInternal
  }

  override fun setForegroundMode(foregroundMode: Boolean) {
    verifyApplicationThread()
    if (this.foregroundMode != foregroundMode) {
      this.foregroundMode = foregroundMode
      if (!internalPlayer.setForegroundMode(foregroundMode)) {
        stopInternal(false, ExoPlaybackException.createForUnexpected(ExoTimeoutException(ExoTimeoutException.TIMEOUT_OPERATION_SET_FOREGROUND_MODE), PlaybackException.ERROR_CODE_TIMEOUT))
      }
    }
  }

  override fun stop() {
    verifyApplicationThread()
    stop(false)
  }

  override fun stop(reset: Boolean) {
    verifyApplicationThread()
    audioFocusManager.updateAudioFocus(getPlayWhenReady(), Player.STATE_IDLE)
    stopInternal(reset, null)
    currentCueGroup = CueGroup(ImmutableList.of(), playbackInfo.positionUs)
  }

  override fun release() {
    Log.i(TAG, "Release " + Integer.toHexString(System.identityHashCode(this)) + " [" + ExoPlayerLibraryInfo.VERSION_SLASHY + "] [" + Util.DEVICE_DEBUG_INFO + "] [" + ExoPlayerLibraryInfo.registeredModules() + "]")
    verifyApplicationThread()
    if (Util.SDK_INT < 21 && keepSessionIdAudioTrack != null) {
      keepSessionIdAudioTrack?.release()
      keepSessionIdAudioTrack = null
    }
    audioBecomingNoisyManager.setEnabled(false)
    streamVolumeManager.release()
    wakeLockManager.setStayAwake(false)
    wifiLockManager.setStayAwake(false)
    audioFocusManager.release()
    if (!internalPlayer.release()) {
      listeners.sendEvent(Player.EVENT_PLAYER_ERROR) { listener ->
        listener.onPlayerError(ExoPlaybackException.createForUnexpected(ExoTimeoutException(ExoTimeoutException.TIMEOUT_OPERATION_RELEASE), PlaybackException.ERROR_CODE_TIMEOUT))
      }
    }
    listeners.release()
    playbackInfoUpdateHandler.removeCallbacksAndMessages(null)
    bandwidthMeter.removeEventListener(analyticsCollectorInternal)
    playbackInfo = playbackInfo.copyWithPlaybackState(Player.STATE_IDLE)
    playbackInfo = playbackInfo.copyWithLoadingMediaPeriodId(playbackInfo.periodId)
    playbackInfo.bufferedPositionUs = playbackInfo.positionUs
    playbackInfo.totalBufferedDurationUs = 0
    analyticsCollectorInternal.release()
    trackSelectorInternal.release()
    removeSurfaceCallbacks()
    ownedSurface?.release()
    ownedSurface = null
    if (isPriorityTaskManagerRegistered) {
      Assertions.checkNotNull(priorityTaskManager).remove(C.PRIORITY_PLAYBACK)
      isPriorityTaskManagerRegistered = false
    }
    currentCueGroup = CueGroup.EMPTY_TIME_ZERO
    playerReleased = true
  }

  override fun createMessage(target: PlayerMessage.Target?): PlayerMessage {
    verifyApplicationThread()
    return createMessageInternal(target!!)
  }

  override fun getCurrentPeriodIndex(): Int {
    verifyApplicationThread()
    return if (playbackInfo.timeline.isEmpty) maskingPeriodIndex else playbackInfo.timeline.getIndexOfPeriod(playbackInfo.periodId.periodUid)
  }

  override fun getCurrentMediaItemIndex(): Int {
    verifyApplicationThread()
    val index = getCurrentWindowIndexInternal()
    return if (index == C.INDEX_UNSET) 0 else index
  }

  override fun getDuration(): Long {
    verifyApplicationThread()
    if (isPlayingAd()) {
      val periodId = playbackInfo.periodId
      playbackInfo.timeline.getPeriodByUid(periodId.periodUid, period)
      val adDurationUs = period.getAdDurationUs(periodId.adGroupIndex, periodId.adIndexInAdGroup)
      return Util.usToMs(adDurationUs)
    }
    return contentDuration
  }

  override fun getCurrentPosition(): Long {
    verifyApplicationThread()
    return Util.usToMs(getCurrentPositionUsInternal(playbackInfo))
  }

  override fun getBufferedPosition(): Long {
    verifyApplicationThread()
    return if (isPlayingAd()) {
      if (playbackInfo.loadingMediaPeriodId == playbackInfo.periodId) Util.usToMs(playbackInfo.bufferedPositionUs) else duration
    } else {
      contentBufferedPosition
    }
  }

  override fun getTotalBufferedDuration(): Long {
    verifyApplicationThread()
    return Util.usToMs(playbackInfo.totalBufferedDurationUs)
  }

  override fun isPlayingAd(): Boolean {
    verifyApplicationThread()
    return playbackInfo.periodId.isAd
  }

  override fun getCurrentAdGroupIndex(): Int {
    verifyApplicationThread()
    return if (isPlayingAd()) playbackInfo.periodId.adGroupIndex else C.INDEX_UNSET
  }

  override fun getCurrentAdIndexInAdGroup(): Int {
    verifyApplicationThread()
    return if (isPlayingAd()) playbackInfo.periodId.adIndexInAdGroup else C.INDEX_UNSET
  }

  override fun getContentPosition(): Long {
    verifyApplicationThread()
    return if (isPlayingAd()) {
      playbackInfo.timeline.getPeriodByUid(playbackInfo.periodId.periodUid, period)
      if (playbackInfo.requestedContentPositionUs == C.TIME_UNSET) {
        playbackInfo.timeline.getWindow(currentMediaItemIndex, window).defaultPositionMs
      } else {
        period.positionInWindowMs + Util.usToMs(playbackInfo.requestedContentPositionUs)
      }
    } else {
      currentPosition
    }
  }

  override fun getContentBufferedPosition(): Long {
    verifyApplicationThread()
    if (playbackInfo.timeline.isEmpty) {
      return maskingWindowPositionMs
    }
    if (playbackInfo.loadingMediaPeriodId.windowSequenceNumber != playbackInfo.periodId.windowSequenceNumber) {
      return playbackInfo.timeline.getWindow(currentMediaItemIndex, window).durationMs
    }
    var contentBufferedPositionUs = playbackInfo.bufferedPositionUs
    if (playbackInfo.loadingMediaPeriodId.isAd) {
      val loadingPeriod = playbackInfo.timeline.getPeriodByUid(playbackInfo.loadingMediaPeriodId.periodUid, period)
      contentBufferedPositionUs = loadingPeriod.getAdGroupTimeUs(playbackInfo.loadingMediaPeriodId.adGroupIndex)
      if (contentBufferedPositionUs == C.TIME_END_OF_SOURCE) {
        contentBufferedPositionUs = loadingPeriod.durationUs
      }
    }
    return Util.usToMs(periodPositionUsToWindowPositionUs(playbackInfo.timeline, playbackInfo.loadingMediaPeriodId, contentBufferedPositionUs))
  }

  override fun getRendererCount(): Int {
    verifyApplicationThread()
    return renderers.size
  }

  override fun getRendererType(index: Int): Int {
    verifyApplicationThread()
    return renderers[index].trackType
  }

  override fun getRenderer(index: Int): Renderer {
    verifyApplicationThread()
    return renderers[index]
  }

  override fun getTrackSelector(): TrackSelector {
    verifyApplicationThread()
    return trackSelectorInternal
  }

  override fun getCurrentTrackGroups(): TrackGroupArray {
    verifyApplicationThread()
    return playbackInfo.trackGroups
  }

  override fun getCurrentTrackSelections(): TrackSelectionArray {
    verifyApplicationThread()
    return TrackSelectionArray(*playbackInfo.trackSelectorResult.selections)
  }

  override fun getCurrentTracks(): Tracks {
    verifyApplicationThread()
    return playbackInfo.trackSelectorResult.tracks
  }

  override fun getTrackSelectionParameters(): TrackSelectionParameters {
    verifyApplicationThread()
    return trackSelectorInternal.parameters
  }

  override fun setTrackSelectionParameters(parameters: TrackSelectionParameters) {
    verifyApplicationThread()
    if (!trackSelectorInternal.isSetParametersSupported || parameters == trackSelectorInternal.parameters) {
      return
    }
    trackSelectorInternal.parameters = parameters
    listeners.sendEvent(Player.EVENT_TRACK_SELECTION_PARAMETERS_CHANGED) { listener -> listener.onTrackSelectionParametersChanged(parameters) }
  }

  override fun getMediaMetadata(): MediaMetadata {
    verifyApplicationThread()
    return mediaMetadata
  }

  override fun getPlaylistMetadata(): MediaMetadata {
    verifyApplicationThread()
    return playlistMetadata
  }

  override fun setPlaylistMetadata(mediaMetadata: MediaMetadata?) {
    verifyApplicationThread()
    if (mediaMetadata == null) return
    if (mediaMetadata == this.playlistMetadata) {
      return
    }
    this.playlistMetadata = mediaMetadata
    listeners.sendEvent(Player.EVENT_PLAYLIST_METADATA_CHANGED) { listener -> listener.onPlaylistMetadataChanged(this.playlistMetadata) }
  }

  override fun getCurrentTimeline(): Timeline {
    verifyApplicationThread()
    return playbackInfo.timeline
  }

  override fun setVideoScalingMode(videoScalingMode: Int) {
    verifyApplicationThread()
    this.videoScalingModeInternal = videoScalingMode
    sendRendererMessage(C.TRACK_TYPE_VIDEO, Renderer.MSG_SET_SCALING_MODE, videoScalingMode)
  }

  override fun getVideoScalingMode(): Int {
    verifyApplicationThread()
    return videoScalingModeInternal
  }

  override fun setVideoChangeFrameRateStrategy(videoChangeFrameRateStrategy: Int) {
    verifyApplicationThread()
    if (this.videoChangeFrameRateStrategyInternal == videoChangeFrameRateStrategy) {
      return
    }
    this.videoChangeFrameRateStrategyInternal = videoChangeFrameRateStrategy
    sendRendererMessage(C.TRACK_TYPE_VIDEO, Renderer.MSG_SET_CHANGE_FRAME_RATE_STRATEGY, videoChangeFrameRateStrategy)
  }

  override fun getVideoChangeFrameRateStrategy(): Int {
    verifyApplicationThread()
    return videoChangeFrameRateStrategyInternal
  }

  override fun getVideoSize(): VideoSize {
    verifyApplicationThread()
    return videoSize
  }

  override fun getSurfaceSize(): Size {
    verifyApplicationThread()
    return surfaceSize
  }

  override fun clearVideoSurface() {
    verifyApplicationThread()
    removeSurfaceCallbacks()
    setVideoOutputInternal(null)
    maybeNotifySurfaceSizeChanged(0, 0)
  }

  override fun clearVideoSurface(surface: Surface?) {
    verifyApplicationThread()
    if (surface != null && surface == videoOutput) {
      clearVideoSurface()
    }
  }

  override fun setVideoSurface(surface: Surface?) {
    verifyApplicationThread()
    removeSurfaceCallbacks()
    setVideoOutputInternal(surface)
    val newSurfaceSize = if (surface == null) 0 else C.LENGTH_UNSET
    maybeNotifySurfaceSizeChanged(newSurfaceSize, newSurfaceSize)
  }

  override fun setVideoSurfaceHolder(surfaceHolder: SurfaceHolder?) {
    verifyApplicationThread()
    if (surfaceHolder == null) {
      clearVideoSurface()
    } else {
      removeSurfaceCallbacks()
      this.surfaceHolderSurfaceIsVideoOutput = true
      this.surfaceHolder = surfaceHolder
      surfaceHolder.addCallback(componentListener)
      val surface = surfaceHolder.surface
      if (surface != null && surface.isValid) {
        setVideoOutputInternal(surface)
        val surfaceSize = surfaceHolder.surfaceFrame
        maybeNotifySurfaceSizeChanged(surfaceSize.width(), surfaceSize.height())
      } else {
        setVideoOutputInternal(null)
        maybeNotifySurfaceSizeChanged(0, 0)
      }
    }
  }

  override fun clearVideoSurfaceHolder(surfaceHolder: SurfaceHolder?) {
    verifyApplicationThread()
    if (surfaceHolder != null && surfaceHolder == this.surfaceHolder) {
      clearVideoSurface()
    }
  }

  override fun setVideoSurfaceView(surfaceView: SurfaceView?) {
    verifyApplicationThread()
    if (surfaceView is VideoDecoderOutputBufferRenderer) {
      removeSurfaceCallbacks()
      setVideoOutputInternal(surfaceView)
      setNonVideoOutputSurfaceHolderInternal(surfaceView.holder)
    } else if (surfaceView is SphericalGLSurfaceView) {
      removeSurfaceCallbacks()
      sphericalGLSurfaceView = surfaceView
      createMessageInternal(frameMetadataListener)
          .setType(FrameMetadataListener.MSG_SET_SPHERICAL_SURFACE_VIEW)
          .setPayload(sphericalGLSurfaceView)
          .send()
      sphericalGLSurfaceView!!.addVideoSurfaceListener(componentListener)
      setVideoOutputInternal(sphericalGLSurfaceView!!.videoSurface)
      setNonVideoOutputSurfaceHolderInternal(surfaceView.holder)
    } else {
      setVideoSurfaceHolder(surfaceView?.holder)
    }
  }

  override fun clearVideoSurfaceView(surfaceView: SurfaceView?) {
    verifyApplicationThread()
    clearVideoSurfaceHolder(surfaceView?.holder)
  }

  override fun setVideoTextureView(textureView: TextureView?) {
    verifyApplicationThread()
    if (textureView == null) {
      clearVideoSurface()
    } else {
      removeSurfaceCallbacks()
      this.textureView = textureView
      if (textureView.surfaceTextureListener != null) {
        Log.w(TAG, "Replacing existing SurfaceTextureListener.")
      }
      textureView.surfaceTextureListener = componentListener
      val surfaceTexture = if (textureView.isAvailable) textureView.surfaceTexture else null
      if (surfaceTexture == null) {
        setVideoOutputInternal(null)
        maybeNotifySurfaceSizeChanged(0, 0)
      } else {
        setSurfaceTextureInternal(surfaceTexture)
        maybeNotifySurfaceSizeChanged(textureView.width, textureView.height)
      }
    }
  }

  override fun clearVideoTextureView(textureView: TextureView?) {
    verifyApplicationThread()
    if (textureView != null && textureView == this.textureView) {
      clearVideoSurface()
    }
  }

  override fun setAudioAttributes(audioAttributes: AudioAttributes?, handleAudioFocus: Boolean) {
    verifyApplicationThread()
    val newAudioAttributes = audioAttributes ?: AudioAttributes.DEFAULT
    if (playerReleased) {
      return
    }
    if (!Util.areEqual(this.audioAttributes, newAudioAttributes)) {
      this.audioAttributes = newAudioAttributes
      sendRendererMessage(C.TRACK_TYPE_AUDIO, Renderer.MSG_SET_AUDIO_ATTRIBUTES, newAudioAttributes)
      streamVolumeManager.setStreamType(Util.getStreamTypeForAudioUsage(newAudioAttributes.usage))
      listeners.queueEvent(Player.EVENT_AUDIO_ATTRIBUTES_CHANGED) { listener -> listener.onAudioAttributesChanged(newAudioAttributes) }
    }

    audioFocusManager.setAudioAttributes(if (handleAudioFocus) newAudioAttributes else null)
    trackSelectorInternal.setAudioAttributes(newAudioAttributes)
    val playWhenReady = getPlayWhenReady()
    val playerCommand = audioFocusManager.updateAudioFocus(playWhenReady, getPlaybackState())
    updatePlayWhenReady(playWhenReady, playerCommand, getPlayWhenReadyChangeReason(playWhenReady, playerCommand))
    listeners.flushEvents()
  }

  override fun getAudioAttributes(): AudioAttributes {
    verifyApplicationThread()
    return audioAttributes
  }

  override fun setAudioSessionId(audioSessionId: Int) {
    verifyApplicationThread()
    if (this.audioSessionIdInternal == audioSessionId) {
      return
    }
    var sessionId = audioSessionId
    if (sessionId == C.AUDIO_SESSION_ID_UNSET) {
      sessionId = if (Util.SDK_INT < 21) {
        initializeKeepSessionIdAudioTrack(C.AUDIO_SESSION_ID_UNSET)
      } else {
        Util.generateAudioSessionIdV21(applicationContext)
      }
    } else if (Util.SDK_INT < 21) {
      initializeKeepSessionIdAudioTrack(sessionId)
    }
    this.audioSessionIdInternal = sessionId
    sendRendererMessage(C.TRACK_TYPE_AUDIO, Renderer.MSG_SET_AUDIO_SESSION_ID, sessionId)
    sendRendererMessage(C.TRACK_TYPE_VIDEO, Renderer.MSG_SET_AUDIO_SESSION_ID, sessionId)
    val finalAudioSessionId = sessionId
    listeners.sendEvent(Player.EVENT_AUDIO_SESSION_ID) { listener -> listener.onAudioSessionIdChanged(finalAudioSessionId) }
  }

  override fun getAudioSessionId(): Int {
    verifyApplicationThread()
    return audioSessionIdInternal
  }

  override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo?) {
    verifyApplicationThread()
    val info = auxEffectInfo ?: AuxEffectInfo(AuxEffectInfo.NO_AUX_EFFECT_ID, 0f)
    sendRendererMessage(C.TRACK_TYPE_AUDIO, Renderer.MSG_SET_AUX_EFFECT_INFO, info)
  }

  override fun clearAuxEffectInfo() {
    verifyApplicationThread()
    setAuxEffectInfo(AuxEffectInfo(AuxEffectInfo.NO_AUX_EFFECT_ID, 0f))
  }

  @RequiresApi(23)
  override fun setPreferredAudioDevice(audioDeviceInfo: AudioDeviceInfo?) {
    verifyApplicationThread()
    sendRendererMessage(C.TRACK_TYPE_AUDIO, Renderer.MSG_SET_PREFERRED_AUDIO_DEVICE, audioDeviceInfo)
  }

  override fun setVolume(volume: Float) {
    verifyApplicationThread()
    val clampedVolume = Util.constrainValue(volume, 0f, 1f)
    if (this.volume == clampedVolume) {
      return
    }
    this.volume = clampedVolume
    sendVolumeToRenderers()
    listeners.sendEvent(Player.EVENT_VOLUME_CHANGED) { listener -> listener.onVolumeChanged(clampedVolume) }
  }

  override fun getVolume(): Float {
    verifyApplicationThread()
    return volume
  }

  override fun getSkipSilenceEnabled(): Boolean {
    verifyApplicationThread()
    return skipSilenceEnabledInternal
  }

  override fun setSkipSilenceEnabled(newSkipSilenceEnabled: Boolean) {
    verifyApplicationThread()
    if (skipSilenceEnabledInternal == newSkipSilenceEnabled) {
      return
    }
    skipSilenceEnabledInternal = newSkipSilenceEnabled
    sendRendererMessage(C.TRACK_TYPE_AUDIO, Renderer.MSG_SET_SKIP_SILENCE_ENABLED, newSkipSilenceEnabled)
    listeners.sendEvent(Player.EVENT_SKIP_SILENCE_ENABLED_CHANGED) { listener -> listener.onSkipSilenceEnabledChanged(newSkipSilenceEnabled) }
  }

  override fun getAnalyticsCollector(): AnalyticsCollector {
    verifyApplicationThread()
    return analyticsCollectorInternal
  }

  override fun addAnalyticsListener(listener: AnalyticsListener?) {
    if (listener != null) analyticsCollectorInternal.addListener(listener)
  }

  override fun removeAnalyticsListener(listener: AnalyticsListener?) {
    if (listener != null) analyticsCollectorInternal.removeListener(listener)
  }

  override fun setHandleAudioBecomingNoisy(handleAudioBecomingNoisy: Boolean) {
    verifyApplicationThread()
    if (playerReleased) {
      return
    }
    audioBecomingNoisyManager.setEnabled(handleAudioBecomingNoisy)
  }

  override fun setPriorityTaskManager(priorityTaskManager: PriorityTaskManager?) {
    verifyApplicationThread()
    if (Util.areEqual(this.priorityTaskManager, priorityTaskManager)) {
      return
    }
    if (isPriorityTaskManagerRegistered) {
      Assertions.checkNotNull(this.priorityTaskManager).remove(C.PRIORITY_PLAYBACK)
    }
    if (priorityTaskManager != null && isLoading()) {
      priorityTaskManager.add(C.PRIORITY_PLAYBACK)
      isPriorityTaskManagerRegistered = true
    } else {
      isPriorityTaskManagerRegistered = false
    }
    this.priorityTaskManager = priorityTaskManager
  }

  override fun getVideoFormat(): Format? {
    verifyApplicationThread()
    return videoFormatInternal
  }

  override fun getAudioFormat(): Format? {
    verifyApplicationThread()
    return audioFormatInternal
  }

  override fun getVideoDecoderCounters(): DecoderCounters? {
    verifyApplicationThread()
    return videoDecoderCountersInternal
  }

  override fun getAudioDecoderCounters(): DecoderCounters? {
    verifyApplicationThread()
    return audioDecoderCountersInternal
  }

  override fun setVideoFrameMetadataListener(listener: VideoFrameMetadataListener?) {
    verifyApplicationThread()
    videoFrameMetadataListener = listener
    createMessageInternal(frameMetadataListener)
        .setType(FrameMetadataListener.MSG_SET_VIDEO_FRAME_METADATA_LISTENER)
        .setPayload(listener)
        .send()
  }

  override fun clearVideoFrameMetadataListener(listener: VideoFrameMetadataListener?) {
    verifyApplicationThread()
    if (videoFrameMetadataListener != listener) {
      return
    }
    createMessageInternal(frameMetadataListener)
        .setType(FrameMetadataListener.MSG_SET_VIDEO_FRAME_METADATA_LISTENER)
        .setPayload(null)
        .send()
  }

  override fun setCameraMotionListener(listener: CameraMotionListener?) {
    verifyApplicationThread()
    cameraMotionListener = listener
    createMessageInternal(frameMetadataListener)
        .setType(FrameMetadataListener.MSG_SET_CAMERA_MOTION_LISTENER)
        .setPayload(listener)
        .send()
  }

  override fun clearCameraMotionListener(listener: CameraMotionListener?) {
    verifyApplicationThread()
    if (cameraMotionListener != listener) {
      return
    }
    createMessageInternal(frameMetadataListener)
        .setType(FrameMetadataListener.MSG_SET_CAMERA_MOTION_LISTENER)
        .setPayload(null)
        .send()
  }

  override fun getCurrentCues(): CueGroup {
    verifyApplicationThread()
    return currentCueGroup
  }

  override fun addListener(listener: Listener?) {
    if (listener != null) listeners.add(listener)
  }

  override fun removeListener(listener: Listener?) {
    if (listener != null) listeners.remove(listener)
  }

  override fun setHandleWakeLock(handleWakeLock: Boolean) {
    verifyApplicationThread()
    setWakeMode(if (handleWakeLock) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NONE)
  }

  override fun setWakeMode(wakeMode: Int) {
    verifyApplicationThread()
    when (wakeMode) {
      C.WAKE_MODE_NONE -> {
        wakeLockManager.setEnabled(false)
        wifiLockManager.setEnabled(false)
      }
      C.WAKE_MODE_LOCAL -> {
        wakeLockManager.setEnabled(true)
        wifiLockManager.setEnabled(false)
      }
      C.WAKE_MODE_NETWORK -> {
        wakeLockManager.setEnabled(true)
        wifiLockManager.setEnabled(true)
      }
    }
  }

  override fun getDeviceInfo(): DeviceInfo {
    verifyApplicationThread()
    return deviceInfo
  }

  override fun getDeviceVolume(): Int {
    verifyApplicationThread()
    return streamVolumeManager.volume
  }

  override fun isDeviceMuted(): Boolean {
    verifyApplicationThread()
    return streamVolumeManager.isMuted
  }

  override fun setDeviceVolume(volume: Int) {
    verifyApplicationThread()
    streamVolumeManager.volume = volume
  }

  override fun increaseDeviceVolume() {
    verifyApplicationThread()
    streamVolumeManager.increaseVolume()
  }

  override fun decreaseDeviceVolume() {
    verifyApplicationThread()
    streamVolumeManager.decreaseVolume()
  }

  override fun setDeviceMuted(muted: Boolean) {
    verifyApplicationThread()
    streamVolumeManager.isMuted = muted
  }

  override fun isTunnelingEnabled(): Boolean {
    verifyApplicationThread()
    for (config in playbackInfo.trackSelectorResult.rendererConfigurations) {
      if (config != null && config.tunneling) {
        return true
      }
    }
    return false
  }

  internal fun setThrowsWhenUsingWrongThread(throwsWhenUsingWrongThread: Boolean) {
    this.throwsWhenUsingWrongThread = throwsWhenUsingWrongThread
  }

  private fun stopInternal(reset: Boolean, error: ExoPlaybackException?) {
    val newPlaybackInfo: PlaybackInfo = if (reset) {
      val info = removeMediaItemsInternal(0, mediaSourceHolderSnapshots.size)
      info.copyWithPlaybackError(null)
    } else {
      val info = playbackInfo.copyWithLoadingMediaPeriodId(playbackInfo.periodId)
      info.bufferedPositionUs = info.positionUs
      info.totalBufferedDurationUs = 0
      info
    }
    var updatedPlaybackInfo = newPlaybackInfo.copyWithPlaybackState(Player.STATE_IDLE)
    if (error != null) {
      updatedPlaybackInfo = updatedPlaybackInfo.copyWithPlaybackError(error)
    }
    pendingOperationAcks++
    internalPlayer.stop()
    val positionDiscontinuity = updatedPlaybackInfo.timeline.isEmpty && !playbackInfo.timeline.isEmpty
    updatePlaybackInfo(updatedPlaybackInfo, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST, false, positionDiscontinuity, Player.DISCONTINUITY_REASON_REMOVE, getCurrentPositionUsInternal(updatedPlaybackInfo), C.INDEX_UNSET, false)
  }

  private fun getCurrentWindowIndexInternal(): Int {
    return if (playbackInfo.timeline.isEmpty) {
      maskingWindowIndex
    } else {
      playbackInfo.timeline.getPeriodByUid(playbackInfo.periodId.periodUid, period).windowIndex
    }
  }

  private fun getCurrentPositionUsInternal(playbackInfo: PlaybackInfo): Long {
    return if (playbackInfo.timeline.isEmpty) {
      Util.msToUs(maskingWindowPositionMs)
    } else if (playbackInfo.periodId.isAd) {
      playbackInfo.positionUs
    } else {
      periodPositionUsToWindowPositionUs(playbackInfo.timeline, playbackInfo.periodId, playbackInfo.positionUs)
    }
  }

  private fun createMediaSources(mediaItems: List<MediaItem>): List<MediaSource> {
    val mediaSources = ArrayList<MediaSource>()
    for (i in mediaItems.indices) {
      mediaSources.add(mediaSourceFactory.createMediaSource(mediaItems[i]))
    }
    return mediaSources
  }

  private fun handlePlaybackInfo(playbackInfoUpdate: ExoPlayerImplInternal.PlaybackInfoUpdate) {
    pendingOperationAcks -= playbackInfoUpdate.operationAcks
    if (playbackInfoUpdate.positionDiscontinuity) {
      pendingDiscontinuityReason = playbackInfoUpdate.discontinuityReason
      pendingDiscontinuity = true
    }
    if (playbackInfoUpdate.hasPlayWhenReadyChangeReason) {
      pendingPlayWhenReadyChangeReason = playbackInfoUpdate.playWhenReadyChangeReason
    }
    if (pendingOperationAcks == 0) {
      val newTimeline = playbackInfoUpdate.playbackInfo.timeline
      if (!playbackInfo.timeline.isEmpty && newTimeline.isEmpty) {
        maskingWindowIndex = C.INDEX_UNSET
        maskingWindowPositionMs = 0
        maskingPeriodIndex = 0
      }
      if (!newTimeline.isEmpty) {
        val timelines = (newTimeline as PlaylistTimeline).childTimelines
        Assertions.checkState(timelines.size == mediaSourceHolderSnapshots.size)
        for (i in timelines.indices) {
          mediaSourceHolderSnapshots[i].instanceTimeline = timelines[i]
        }
      }
      var positionDiscontinuity = false
      var discontinuityWindowStartPositionUs = C.TIME_UNSET
      if (pendingDiscontinuity) {
        positionDiscontinuity = playbackInfoUpdate.playbackInfo.periodId != playbackInfo.periodId || playbackInfoUpdate.playbackInfo.discontinuityStartPositionUs != playbackInfo.positionUs
        if (positionDiscontinuity) {
          discontinuityWindowStartPositionUs = if (newTimeline.isEmpty || playbackInfoUpdate.playbackInfo.periodId.isAd) {
            playbackInfoUpdate.playbackInfo.discontinuityStartPositionUs
          } else {
            periodPositionUsToWindowPositionUs(newTimeline, playbackInfoUpdate.playbackInfo.periodId, playbackInfoUpdate.playbackInfo.discontinuityStartPositionUs)
          }
        }
      }
      pendingDiscontinuity = false
      updatePlaybackInfo(playbackInfoUpdate.playbackInfo, Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE, pendingPlayWhenReadyChangeReason, false, positionDiscontinuity, pendingDiscontinuityReason, discontinuityWindowStartPositionUs, C.INDEX_UNSET, false)
    }
  }

  private fun updatePlaybackInfo(
      playbackInfo: PlaybackInfo,
      timelineChangeReason: Int,
      playWhenReadyChangeReason: Int,
      seekProcessed: Boolean,
      positionDiscontinuity: Boolean,
      positionDiscontinuityReason: Int,
      discontinuityWindowStartPositionUs: Long,
      oldMaskingMediaItemIndex: Int,
      repeatCurrentMediaItem: Boolean
  ) {
    val previousPlaybackInfo = this.playbackInfo
    val newPlaybackInfo = playbackInfo
    this.playbackInfo = playbackInfo

    val timelineChanged = previousPlaybackInfo.timeline != newPlaybackInfo.timeline
    val mediaItemTransitionInfo = evaluateMediaItemTransitionReason(newPlaybackInfo, previousPlaybackInfo, positionDiscontinuity, positionDiscontinuityReason, timelineChanged, repeatCurrentMediaItem)
    val mediaItemTransitioned = mediaItemTransitionInfo.first
    val mediaItemTransitionReason = mediaItemTransitionInfo.second
    var newMediaMetadata = mediaMetadata
    var mediaItem: MediaItem? = null
    if (mediaItemTransitioned) {
      if (!newPlaybackInfo.timeline.isEmpty) {
        val windowIndex = newPlaybackInfo.timeline.getPeriodByUid(newPlaybackInfo.periodId.periodUid, period).windowIndex
        mediaItem = newPlaybackInfo.timeline.getWindow(windowIndex, window).mediaItem
      }
      staticAndDynamicMediaMetadata = MediaMetadata.EMPTY
    }
    if (mediaItemTransitioned || previousPlaybackInfo.staticMetadata != newPlaybackInfo.staticMetadata) {
      staticAndDynamicMediaMetadata = staticAndDynamicMediaMetadata.buildUpon().populateFromMetadata(newPlaybackInfo.staticMetadata).build()
      newMediaMetadata = buildUpdatedMediaMetadata()
    }
    val metadataChanged = newMediaMetadata != mediaMetadata
    mediaMetadata = newMediaMetadata
    val playWhenReadyChanged = previousPlaybackInfo.playWhenReady != newPlaybackInfo.playWhenReady
    val playbackStateChanged = previousPlaybackInfo.playbackState != newPlaybackInfo.playbackState
    if (playbackStateChanged || playWhenReadyChanged) {
      updateWakeAndWifiLock()
    }
    val isLoadingChanged = previousPlaybackInfo.isLoading != newPlaybackInfo.isLoading
    if (isLoadingChanged) {
      updatePriorityTaskManagerForIsLoadingChange(newPlaybackInfo.isLoading)
    }

    if (timelineChanged) {
      listeners.queueEvent(Player.EVENT_TIMELINE_CHANGED) { listener -> listener.onTimelineChanged(newPlaybackInfo.timeline, timelineChangeReason) }
    }
    if (positionDiscontinuity) {
      val previousPositionInfo = getPreviousPositionInfo(positionDiscontinuityReason, previousPlaybackInfo, oldMaskingMediaItemIndex)
      val positionInfo = getPositionInfo(discontinuityWindowStartPositionUs)
      listeners.queueEvent(Player.EVENT_POSITION_DISCONTINUITY) { listener ->
        listener.onPositionDiscontinuity(positionDiscontinuityReason)
        listener.onPositionDiscontinuity(previousPositionInfo, positionInfo, positionDiscontinuityReason)
      }
    }
    if (mediaItemTransitioned) {
      val finalMediaItem = mediaItem
      listeners.queueEvent(Player.EVENT_MEDIA_ITEM_TRANSITION) { listener -> listener.onMediaItemTransition(finalMediaItem, mediaItemTransitionReason) }
    }
    if (previousPlaybackInfo.playbackError != newPlaybackInfo.playbackError) {
      listeners.queueEvent(Player.EVENT_PLAYER_ERROR) { listener -> listener.onPlayerErrorChanged(newPlaybackInfo.playbackError) }
      if (newPlaybackInfo.playbackError != null) {
        listeners.queueEvent(Player.EVENT_PLAYER_ERROR) { listener -> listener.onPlayerError(newPlaybackInfo.playbackError!!) }
      }
    }
    if (previousPlaybackInfo.trackSelectorResult != newPlaybackInfo.trackSelectorResult) {
      trackSelectorInternal.onSelectionActivated(newPlaybackInfo.trackSelectorResult.info)
      listeners.queueEvent(Player.EVENT_TRACKS_CHANGED) { listener -> listener.onTracksChanged(newPlaybackInfo.trackSelectorResult.tracks) }
    }
    if (metadataChanged) {
      val finalMediaMetadata = mediaMetadata
      listeners.queueEvent(Player.EVENT_MEDIA_METADATA_CHANGED) { listener -> listener.onMediaMetadataChanged(finalMediaMetadata) }
    }
    if (isLoadingChanged) {
      listeners.queueEvent(Player.EVENT_IS_LOADING_CHANGED) { listener ->
        listener.onLoadingChanged(newPlaybackInfo.isLoading)
        listener.onIsLoadingChanged(newPlaybackInfo.isLoading)
      }
    }
    if (playbackStateChanged || playWhenReadyChanged) {
      listeners.queueEvent(C.INDEX_UNSET) { listener -> listener.onPlayerStateChanged(newPlaybackInfo.playWhenReady, newPlaybackInfo.playbackState) }
    }
    if (playbackStateChanged) {
      listeners.queueEvent(Player.EVENT_PLAYBACK_STATE_CHANGED) { listener -> listener.onPlaybackStateChanged(newPlaybackInfo.playbackState) }
    }
    if (playWhenReadyChanged) {
      listeners.queueEvent(Player.EVENT_PLAY_WHEN_READY_CHANGED) { listener -> listener.onPlayWhenReadyChanged(newPlaybackInfo.playWhenReady, playWhenReadyChangeReason) }
    }
    if (previousPlaybackInfo.playbackSuppressionReason != newPlaybackInfo.playbackSuppressionReason) {
      listeners.queueEvent(Player.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED) { listener -> listener.onPlaybackSuppressionReasonChanged(newPlaybackInfo.playbackSuppressionReason) }
    }
    if (isPlaying(previousPlaybackInfo) != isPlaying(newPlaybackInfo)) {
      listeners.queueEvent(Player.EVENT_IS_PLAYING_CHANGED) { listener -> listener.onIsPlayingChanged(isPlaying(newPlaybackInfo)) }
    }
    if (previousPlaybackInfo.playbackParameters != newPlaybackInfo.playbackParameters) {
      listeners.queueEvent(Player.EVENT_PLAYBACK_PARAMETERS_CHANGED) { listener -> listener.onPlaybackParametersChanged(newPlaybackInfo.playbackParameters) }
    }
    if (seekProcessed) {
      listeners.queueEvent(C.INDEX_UNSET, Listener::onSeekProcessed)
    }
    updateAvailableCommands()
    listeners.flushEvents()

    if (previousPlaybackInfo.sleepingForOffload != newPlaybackInfo.sleepingForOffload) {
      for (listener in audioOffloadListeners) {
        listener.onExperimentalSleepingForOffloadChanged(newPlaybackInfo.sleepingForOffload)
      }
    }
  }

  private fun getPreviousPositionInfo(positionDiscontinuityReason: Int, oldPlaybackInfo: PlaybackInfo, oldMaskingMediaItemIndex: Int): PositionInfo {
    var oldWindowUid: Any? = null
    var oldPeriodUid: Any? = null
    var oldMediaItemIndex = oldMaskingMediaItemIndex
    var oldPeriodIndex = C.INDEX_UNSET
    var oldMediaItem: MediaItem? = null
    val oldPeriod = Timeline.Period()
    if (!oldPlaybackInfo.timeline.isEmpty) {
      oldPeriodUid = oldPlaybackInfo.periodId.periodUid
      oldPlaybackInfo.timeline.getPeriodByUid(oldPeriodUid, oldPeriod)
      oldMediaItemIndex = oldPeriod.windowIndex
      oldPeriodIndex = oldPlaybackInfo.timeline.getIndexOfPeriod(oldPeriodUid)
      oldWindowUid = oldPlaybackInfo.timeline.getWindow(oldMediaItemIndex, window).uid
      oldMediaItem = window.mediaItem
    }
    val oldPositionUs: Long
    val oldContentPositionUs: Long
    if (positionDiscontinuityReason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
      if (oldPlaybackInfo.periodId.isAd) {
        oldPositionUs = oldPeriod.getAdDurationUs(oldPlaybackInfo.periodId.adGroupIndex, oldPlaybackInfo.periodId.adIndexInAdGroup)
        oldContentPositionUs = getRequestedContentPositionUs(oldPlaybackInfo)
      } else if (oldPlaybackInfo.periodId.nextAdGroupIndex != C.INDEX_UNSET) {
        oldPositionUs = getRequestedContentPositionUs(playbackInfo)
        oldContentPositionUs = oldPositionUs
      } else {
        oldPositionUs = oldPeriod.positionInWindowUs + oldPeriod.durationUs
        oldContentPositionUs = oldPositionUs
      }
    } else if (oldPlaybackInfo.periodId.isAd) {
      oldPositionUs = oldPlaybackInfo.positionUs
      oldContentPositionUs = getRequestedContentPositionUs(oldPlaybackInfo)
    } else {
      oldPositionUs = oldPeriod.positionInWindowUs + oldPlaybackInfo.positionUs
      oldContentPositionUs = oldPositionUs
    }
    return PositionInfo(oldWindowUid, oldMediaItemIndex, oldMediaItem, oldPeriodUid, oldPeriodIndex, Util.usToMs(oldPositionUs), Util.usToMs(oldContentPositionUs), oldPlaybackInfo.periodId.adGroupIndex, oldPlaybackInfo.periodId.adIndexInAdGroup)
  }

  private fun getPositionInfo(discontinuityWindowStartPositionUs: Long): PositionInfo {
    var newWindowUid: Any? = null
    var newPeriodUid: Any? = null
    val newMediaItemIndex = currentMediaItemIndex
    var newPeriodIndex = C.INDEX_UNSET
    var newMediaItem: MediaItem? = null
    if (!playbackInfo.timeline.isEmpty) {
      newPeriodUid = playbackInfo.periodId.periodUid
      playbackInfo.timeline.getPeriodByUid(newPeriodUid, period)
      newPeriodIndex = playbackInfo.timeline.getIndexOfPeriod(newPeriodUid)
      newWindowUid = playbackInfo.timeline.getWindow(newMediaItemIndex, window).uid
      newMediaItem = window.mediaItem
    }
    val positionMs = Util.usToMs(discontinuityWindowStartPositionUs)
    return PositionInfo(newWindowUid, newMediaItemIndex, newMediaItem, newPeriodUid, newPeriodIndex, positionMs, if (playbackInfo.periodId.isAd) Util.usToMs(getRequestedContentPositionUs(playbackInfo)) else positionMs, playbackInfo.periodId.adGroupIndex, playbackInfo.periodId.adIndexInAdGroup)
  }

  private fun getRequestedContentPositionUs(playbackInfo: PlaybackInfo): Long {
    val window = Timeline.Window()
    val period = Timeline.Period()
    playbackInfo.timeline.getPeriodByUid(playbackInfo.periodId.periodUid, period)
    return if (playbackInfo.requestedContentPositionUs == C.TIME_UNSET) {
      playbackInfo.timeline.getWindow(period.windowIndex, window).defaultPositionUs
    } else {
      period.positionInWindowUs + playbackInfo.requestedContentPositionUs
    }
  }

  private fun evaluateMediaItemTransitionReason(
      playbackInfo: PlaybackInfo,
      oldPlaybackInfo: PlaybackInfo,
      positionDiscontinuity: Boolean,
      positionDiscontinuityReason: Int,
      timelineChanged: Boolean,
      repeatCurrentMediaItem: Boolean
  ): Pair<Boolean, Int> {
    val oldTimeline = oldPlaybackInfo.timeline
    val newTimeline = playbackInfo.timeline
    if (newTimeline.isEmpty && oldTimeline.isEmpty) {
      return Pair(false, C.INDEX_UNSET)
    } else if (newTimeline.isEmpty != oldTimeline.isEmpty) {
      return Pair(true, Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
    }

    val oldWindowIndex = oldTimeline.getPeriodByUid(oldPlaybackInfo.periodId.periodUid, period).windowIndex
    val oldWindowUid = oldTimeline.getWindow(oldWindowIndex, window).uid
    val newWindowIndex = newTimeline.getPeriodByUid(playbackInfo.periodId.periodUid, period).windowIndex
    val newWindowUid = newTimeline.getWindow(newWindowIndex, window).uid
    if (oldWindowUid != newWindowUid) {
      val transitionReason = if (positionDiscontinuity && positionDiscontinuityReason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
        Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
      } else if (positionDiscontinuity && positionDiscontinuityReason == Player.DISCONTINUITY_REASON_SEEK) {
        Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
      } else if (timelineChanged) {
        Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED
      } else {
        throw IllegalStateException()
      }
      return Pair(true, transitionReason)
    } else {
      if (positionDiscontinuity && positionDiscontinuityReason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION && oldPlaybackInfo.periodId.windowSequenceNumber < playbackInfo.periodId.windowSequenceNumber) {
        return Pair(true, Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT)
      }
      if (positionDiscontinuity && positionDiscontinuityReason == Player.DISCONTINUITY_REASON_SEEK && repeatCurrentMediaItem) {
        return Pair(true, Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
      }
    }
    return Pair(false, C.INDEX_UNSET)
  }

  private fun updateAvailableCommands() {
    val previousAvailableCommands = availableCommands
    availableCommands = Util.getAvailableCommands(wrappingPlayer, permanentAvailableCommands)
    if (availableCommands != previousAvailableCommands) {
      listeners.queueEvent(Player.EVENT_AVAILABLE_COMMANDS_CHANGED) { listener -> listener.onAvailableCommandsChanged(availableCommands) }
    }
  }

  private fun setMediaSourcesInternal(mediaSources: List<MediaSource>, startWindowIndex: Int, startPositionMs: Long, resetToDefaultPosition: Boolean) {
    val currentWindowIndex = getCurrentWindowIndexInternal()
    val currentPositionMs = currentPosition
    pendingOperationAcks++
    if (mediaSourceHolderSnapshots.isNotEmpty()) {
      removeMediaSourceHolders(0, mediaSourceHolderSnapshots.size)
    }
    val holders = addMediaSourceHolders(0, mediaSources)
    val timeline = createMaskingTimeline()
    if (!timeline.isEmpty && startWindowIndex >= timeline.windowCount) {
      throw IllegalSeekPositionException(timeline, startWindowIndex, startPositionMs)
    }
    var targetWindowIndex = startWindowIndex
    var targetPositionMs = startPositionMs
    if (resetToDefaultPosition) {
      targetWindowIndex = timeline.getFirstWindowIndex(shuffleModeEnabled)
      targetPositionMs = C.TIME_UNSET
    } else if (targetWindowIndex == C.INDEX_UNSET) {
      targetWindowIndex = currentWindowIndex
      targetPositionMs = currentPositionMs
    }
    var newPlaybackInfo = maskTimelineAndPosition(playbackInfo, timeline, maskWindowPositionMsOrGetPeriodPositionUs(timeline, targetWindowIndex, targetPositionMs))
    var maskingPlaybackState = newPlaybackInfo.playbackState
    if (targetWindowIndex != C.INDEX_UNSET && newPlaybackInfo.playbackState != Player.STATE_IDLE) {
      maskingPlaybackState = if (timeline.isEmpty || targetWindowIndex >= timeline.windowCount) Player.STATE_ENDED else Player.STATE_BUFFERING
    }
    newPlaybackInfo = newPlaybackInfo.copyWithPlaybackState(maskingPlaybackState)
    internalPlayer.setMediaSources(holders, targetWindowIndex, Util.msToUs(targetPositionMs), shuffleOrder)
    val positionDiscontinuity = playbackInfo.periodId.periodUid != newPlaybackInfo.periodId.periodUid && !playbackInfo.timeline.isEmpty
    updatePlaybackInfo(newPlaybackInfo, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST, false, positionDiscontinuity, Player.DISCONTINUITY_REASON_REMOVE, getCurrentPositionUsInternal(newPlaybackInfo), C.INDEX_UNSET, false)
  }

  private fun addMediaSourceHolders(index: Int, mediaSources: List<MediaSource>): List<MediaSourceList.MediaSourceHolder> {
    val holders = ArrayList<MediaSourceList.MediaSourceHolder>()
    for (i in mediaSources.indices) {
      val holder = MediaSourceList.MediaSourceHolder(mediaSources[i], useLazyPreparation)
      holders.add(holder)
      mediaSourceHolderSnapshots.add(i + index, MediaSourceHolderSnapshot(holder.uid, holder.mediaSource.timeline))
    }
    shuffleOrder = shuffleOrder.cloneAndInsert(index, holders.size)
    return holders
  }

  private fun removeMediaItemsInternal(fromIndex: Int, toIndex: Int): PlaybackInfo {
    Assertions.checkArgument(fromIndex >= 0 && toIndex >= fromIndex && toIndex <= mediaSourceHolderSnapshots.size)
    val currentIndex = currentMediaItemIndex
    val oldTimeline = currentTimeline
    val currentMediaSourceCount = mediaSourceHolderSnapshots.size
    pendingOperationAcks++
    removeMediaSourceHolders(fromIndex, toIndex)
    val newTimeline = createMaskingTimeline()
    var newPlaybackInfo = maskTimelineAndPosition(playbackInfo, newTimeline, getPeriodPositionUsAfterTimelineChanged(oldTimeline, newTimeline))
    val transitionsToEnded = newPlaybackInfo.playbackState != Player.STATE_IDLE && newPlaybackInfo.playbackState != Player.STATE_ENDED && fromIndex < toIndex && toIndex == currentMediaSourceCount && currentIndex >= newPlaybackInfo.timeline.windowCount
    if (transitionsToEnded) {
      newPlaybackInfo = newPlaybackInfo.copyWithPlaybackState(Player.STATE_ENDED)
    }
    internalPlayer.removeMediaSources(fromIndex, toIndex, shuffleOrder)
    return newPlaybackInfo
  }

  private fun removeMediaSourceHolders(fromIndex: Int, toIndexExclusive: Int) {
    for (i in toIndexExclusive - 1 downTo fromIndex) {
      mediaSourceHolderSnapshots.removeAt(i)
    }
    shuffleOrder = shuffleOrder.cloneAndRemove(fromIndex, toIndexExclusive)
  }

  private fun createMaskingTimeline(): Timeline {
    return PlaylistTimeline(mediaSourceHolderSnapshots, shuffleOrder)
  }

  private fun maskTimelineAndPosition(playbackInfo: PlaybackInfo, timeline: Timeline, periodPositionUs: Pair<Any, Long>?): PlaybackInfo {
    Assertions.checkArgument(timeline.isEmpty || periodPositionUs != null)
    val oldTimeline = playbackInfo.timeline
    var info = playbackInfo.copyWithTimeline(timeline)

    if (timeline.isEmpty) {
      val dummyMediaPeriodId = PlaybackInfo.getDummyPeriodForEmptyTimeline()
      val positionUs = Util.msToUs(maskingWindowPositionMs)
      info = info.copyWithNewPosition(dummyMediaPeriodId, positionUs, positionUs, positionUs, 0, TrackGroupArray.EMPTY, emptyTrackSelectorResult, ImmutableList.of())
      info = info.copyWithLoadingMediaPeriodId(dummyMediaPeriodId)
      info.bufferedPositionUs = info.positionUs
      return info
    }

    val oldPeriodUid = info.periodId.periodUid
    val playingPeriodChanged = oldPeriodUid != periodPositionUs!!.first
    val newPeriodId = if (playingPeriodChanged) MediaPeriodId(periodPositionUs.first) else info.periodId
    val newContentPositionUs = periodPositionUs.second
    var oldContentPositionUs = Util.msToUs(contentPosition)
    if (!oldTimeline.isEmpty) {
      oldContentPositionUs -= oldTimeline.getPeriodByUid(oldPeriodUid, period).positionInWindowUs
    }

    if (playingPeriodChanged || newContentPositionUs < oldContentPositionUs) {
      Assertions.checkState(!newPeriodId.isAd)
      info = info.copyWithNewPosition(newPeriodId, newContentPositionUs, newContentPositionUs, newContentPositionUs, 0, if (playingPeriodChanged) TrackGroupArray.EMPTY else info.trackGroups, if (playingPeriodChanged) emptyTrackSelectorResult else info.trackSelectorResult, if (playingPeriodChanged) ImmutableList.of() else info.staticMetadata)
      info = info.copyWithLoadingMediaPeriodId(newPeriodId)
      info.bufferedPositionUs = newContentPositionUs
    } else if (newContentPositionUs == oldContentPositionUs) {
      val loadingPeriodIndex = timeline.getIndexOfPeriod(info.loadingMediaPeriodId.periodUid)
      if (loadingPeriodIndex == C.INDEX_UNSET || timeline.getPeriod(loadingPeriodIndex, period).windowIndex != timeline.getPeriodByUid(newPeriodId.periodUid, period).windowIndex) {
        timeline.getPeriodByUid(newPeriodId.periodUid, period)
        val maskedBufferedPositionUs = if (newPeriodId.isAd) period.getAdDurationUs(newPeriodId.adGroupIndex, newPeriodId.adIndexInAdGroup) else period.durationUs
        info = info.copyWithNewPosition(newPeriodId, info.positionUs, info.positionUs, info.discontinuityStartPositionUs, maskedBufferedPositionUs - info.positionUs, info.trackGroups, info.trackSelectorResult, info.staticMetadata)
        info = info.copyWithLoadingMediaPeriodId(newPeriodId)
        info.bufferedPositionUs = maskedBufferedPositionUs
      }
    } else {
      Assertions.checkState(!newPeriodId.isAd)
      val maskedTotalBufferedDurationUs = Math.max(0L, info.totalBufferedDurationUs - (newContentPositionUs - oldContentPositionUs))
      var maskedBufferedPositionUs = info.bufferedPositionUs
      if (info.loadingMediaPeriodId == info.periodId) {
        maskedBufferedPositionUs = newContentPositionUs + maskedTotalBufferedDurationUs
      }
      info = info.copyWithNewPosition(newPeriodId, newContentPositionUs, newContentPositionUs, newContentPositionUs, maskedTotalBufferedDurationUs, info.trackGroups, info.trackSelectorResult, info.staticMetadata)
      info.bufferedPositionUs = maskedBufferedPositionUs
    }
    return info
  }

  private fun getPeriodPositionUsAfterTimelineChanged(oldTimeline: Timeline, newTimeline: Timeline): Pair<Any, Long>? {
    val currentPositionMs = contentPosition
    if (oldTimeline.isEmpty || newTimeline.isEmpty) {
      val isCleared = !oldTimeline.isEmpty && newTimeline.isEmpty
      return maskWindowPositionMsOrGetPeriodPositionUs(newTimeline, if (isCleared) C.INDEX_UNSET else getCurrentWindowIndexInternal(), if (isCleared) C.TIME_UNSET else currentPositionMs)
    }
    val currentMediaItemIndex = currentMediaItemIndex
    val oldPeriodPositionUs = oldTimeline.getPeriodPositionUs(window, period, currentMediaItemIndex, Util.msToUs(currentPositionMs))
    val periodUid = oldPeriodPositionUs?.first
    if (periodUid != null && newTimeline.getIndexOfPeriod(periodUid) != C.INDEX_UNSET) {
      return Pair(periodUid, oldPeriodPositionUs.second)
    }
    val nextPeriodUid = resolveSubsequentPeriod(window, period, repeatMode, shuffleModeEnabled, periodUid, oldTimeline, newTimeline)
    return if (nextPeriodUid != null) {
      newTimeline.getPeriodByUid(nextPeriodUid, period)
      maskWindowPositionMsOrGetPeriodPositionUs(newTimeline, period.windowIndex, newTimeline.getWindow(period.windowIndex, window).defaultPositionMs)
    } else {
      maskWindowPositionMsOrGetPeriodPositionUs(newTimeline, C.INDEX_UNSET, C.TIME_UNSET)
    }
  }

  private fun resolveSubsequentPeriod(
      window: Timeline.Window,
      period: Timeline.Period,
      repeatMode: Int,
      shuffleModeEnabled: Boolean,
      periodUid: Any?,
      oldTimeline: Timeline,
      newTimeline: Timeline
  ): Any? {
    if (periodUid == null) return null
    var oldPeriodIndex = oldTimeline.getIndexOfPeriod(periodUid)
    if (oldPeriodIndex == C.INDEX_UNSET) return null
    var nextPeriodIndex = C.INDEX_UNSET
    val oldPeriodCount = oldTimeline.periodCount
    for (i in 0 until oldPeriodCount) {
      oldPeriodIndex = oldTimeline.getNextPeriodIndex(oldPeriodIndex, period, window, repeatMode, shuffleModeEnabled)
      if (oldPeriodIndex == C.INDEX_UNSET) break
      val nextPeriodUid = oldTimeline.getUidOfPeriod(oldPeriodIndex)
      if (newTimeline.getIndexOfPeriod(nextPeriodUid) != C.INDEX_UNSET) {
        return nextPeriodUid
      }
    }
    return null
  }

  private fun maskWindowPositionMsOrGetPeriodPositionUs(timeline: Timeline, windowIndex: Int, windowPositionMs: Long): Pair<Any, Long>? {
    if (timeline.isEmpty) {
      maskingWindowIndex = windowIndex
      maskingWindowPositionMs = if (windowPositionMs == C.TIME_UNSET) 0 else windowPositionMs
      maskingPeriodIndex = 0
      return null
    }
    var targetWindowIndex = windowIndex
    var targetPositionMs = windowPositionMs
    if (targetWindowIndex == C.INDEX_UNSET || targetWindowIndex >= timeline.windowCount) {
      targetWindowIndex = timeline.getFirstWindowIndex(shuffleModeEnabled)
      targetPositionMs = timeline.getWindow(targetWindowIndex, window).defaultPositionMs
    }
    val pair = timeline.getPeriodPositionUs(window, period, targetWindowIndex, Util.msToUs(targetPositionMs))
    return if (pair != null) Pair(pair.first, pair.second) else null
  }

  private fun periodPositionUsToWindowPositionUs(timeline: Timeline, periodId: MediaPeriodId, positionUs: Long): Long {
    timeline.getPeriodByUid(periodId.periodUid, period)
    return positionUs + period.positionInWindowUs
  }

  private fun createMessageInternal(target: PlayerMessage.Target): PlayerMessage {
    val currentWindowIndex = getCurrentWindowIndexInternal()
    return PlayerMessage(internalPlayer, target, playbackInfo.timeline, if (currentWindowIndex == C.INDEX_UNSET) 0 else currentWindowIndex, clockInternal, internalPlayer.playbackLooper)
  }

  private fun buildUpdatedMediaMetadata(): MediaMetadata {
    val timeline = currentTimeline
    if (timeline.isEmpty) {
      return staticAndDynamicMediaMetadata
    }
    val mediaItem = timeline.getWindow(currentMediaItemIndex, window).mediaItem
    return staticAndDynamicMediaMetadata.buildUpon().populate(mediaItem.mediaMetadata).build()
  }

  private fun removeSurfaceCallbacks() {
    if (sphericalGLSurfaceView != null) {
      createMessageInternal(frameMetadataListener).setType(FrameMetadataListener.MSG_SET_SPHERICAL_SURFACE_VIEW).setPayload(null).send()
      sphericalGLSurfaceView!!.removeVideoSurfaceListener(componentListener)
      sphericalGLSurfaceView = null
    }
    if (textureView != null) {
      if (textureView!!.surfaceTextureListener != componentListener) {
        Log.w(TAG, "SurfaceTextureListener already unset or replaced.")
      } else {
        textureView!!.surfaceTextureListener = null
      }
      textureView = null
    }
    if (surfaceHolder != null) {
      surfaceHolder!!.removeCallback(componentListener)
      surfaceHolder = null
    }
  }

  private fun setSurfaceTextureInternal(surfaceTexture: SurfaceTexture) {
    val surface = Surface(surfaceTexture)
    setVideoOutputInternal(surface)
    ownedSurface = surface
  }

  private fun setVideoOutputInternal(videoOutput: Any?) {
    val messages = ArrayList<PlayerMessage>()
    for (renderer in renderers) {
      if (renderer.trackType == C.TRACK_TYPE_VIDEO) {
        messages.add(createMessageInternal(renderer).setType(Renderer.MSG_SET_VIDEO_OUTPUT).setPayload(videoOutput).send())
      }
    }
    var messageDeliveryTimedOut = false
    if (this.videoOutput != null && this.videoOutput != videoOutput) {
      try {
        for (message in messages) {
          message.blockUntilDelivered(detachSurfaceTimeoutMs)
        }
      } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
      } catch (e: TimeoutException) {
        messageDeliveryTimedOut = true
      }
      if (this.videoOutput == ownedSurface) {
        ownedSurface?.release()
        ownedSurface = null
      }
    }
    this.videoOutput = videoOutput
    if (messageDeliveryTimedOut) {
      stopInternal(false, ExoPlaybackException.createForUnexpected(ExoTimeoutException(ExoTimeoutException.TIMEOUT_OPERATION_DETACH_SURFACE), PlaybackException.ERROR_CODE_TIMEOUT))
    }
  }

  private fun setNonVideoOutputSurfaceHolderInternal(nonVideoOutputSurfaceHolder: SurfaceHolder) {
    surfaceHolderSurfaceIsVideoOutput = false
    surfaceHolder = nonVideoOutputSurfaceHolder
    surfaceHolder!!.addCallback(componentListener)
    val surface = surfaceHolder!!.surface
    if (surface != null && surface.isValid) {
      val surfaceSize = surfaceHolder!!.surfaceFrame
      maybeNotifySurfaceSizeChanged(surfaceSize.width(), surfaceSize.height())
    } else {
      maybeNotifySurfaceSizeChanged(0, 0)
    }
  }

  private fun maybeNotifySurfaceSizeChanged(width: Int, height: Int) {
    if (width != surfaceSize.width || height != surfaceSize.height) {
      surfaceSize = Size(width, height)
      listeners.sendEvent(Player.EVENT_SURFACE_SIZE_CHANGED) { listener -> listener.onSurfaceSizeChanged(width, height) }
    }
  }

  private fun sendVolumeToRenderers() {
    val scaledVolume = volume * audioFocusManager.volumeMultiplier
    sendRendererMessage(C.TRACK_TYPE_AUDIO, Renderer.MSG_SET_VOLUME, scaledVolume)
  }

  private fun updatePlayWhenReady(playWhenReady: Boolean, playerCommand: Int, playWhenReadyChangeReason: Int) {
    val effectivePlayWhenReady = playWhenReady && playerCommand != AudioFocusManager.PLAYER_COMMAND_DO_NOT_PLAY
    val playbackSuppressionReason = if (effectivePlayWhenReady && playerCommand != AudioFocusManager.PLAYER_COMMAND_PLAY_WHEN_READY) {
      Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
    } else {
      Player.PLAYBACK_SUPPRESSION_REASON_NONE
    }
    if (playbackInfo.playWhenReady == effectivePlayWhenReady && playbackInfo.playbackSuppressionReason == playbackSuppressionReason) {
      return
    }
    pendingOperationAcks++
    val info = playbackInfo.copyWithPlayWhenReady(effectivePlayWhenReady, playbackSuppressionReason)
    internalPlayer.setPlayWhenReady(effectivePlayWhenReady, playbackSuppressionReason)
    updatePlaybackInfo(info, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED, playWhenReadyChangeReason, false, false, Player.DISCONTINUITY_REASON_INTERNAL, C.TIME_UNSET, C.INDEX_UNSET, false)
  }

  private fun updateWakeAndWifiLock() {
    val playbackState = playbackState
    when (playbackState) {
      Player.STATE_READY, Player.STATE_BUFFERING -> {
        val isSleeping = experimentalIsSleepingForOffload()
        wakeLockManager.setStayAwake(getPlayWhenReady() && !isSleeping)
        wifiLockManager.setStayAwake(getPlayWhenReady())
      }
      Player.STATE_ENDED, Player.STATE_IDLE -> {
        wakeLockManager.setStayAwake(false)
        wifiLockManager.setStayAwake(false)
      }
    }
  }

  private fun verifyApplicationThread() {
    constructorFinished.blockUninterruptible()
    if (Thread.currentThread() != applicationLooperInternal.thread) {
      val message = Util.formatInvariant(
          "Player is accessed on the wrong thread.\nCurrent thread: '%s'\nExpected thread: '%s'\nSee https://exoplayer.dev/issues/player-accessed-on-wrong-thread",
          Thread.currentThread().name,
          applicationLooperInternal.thread.name)
      if (throwsWhenUsingWrongThread) {
        throw IllegalStateException(message)
      }
      Log.w(TAG, message, if (hasNotifiedFullWrongThreadWarning) null else IllegalStateException())
      hasNotifiedFullWrongThreadWarning = true
    }
  }

  private fun sendRendererMessage(trackType: Int, messageType: Int, payload: Any?) {
    for (renderer in renderers) {
      if (renderer.trackType == trackType) {
        createMessageInternal(renderer).setType(messageType).setPayload(payload).send()
      }
    }
  }

  private fun initializeKeepSessionIdAudioTrack(audioSessionId: Int): Int {
    if (keepSessionIdAudioTrack != null && keepSessionIdAudioTrack!!.audioSessionId != audioSessionId) {
      keepSessionIdAudioTrack!!.release()
      keepSessionIdAudioTrack = null
    }
    if (keepSessionIdAudioTrack == null) {
      val sampleRate = 4000
      val channelConfig = AudioFormat.CHANNEL_OUT_MONO
      val encoding = C.ENCODING_PCM_16BIT
      val bufferSize = 2
      keepSessionIdAudioTrack = AudioTrack(C.STREAM_TYPE_DEFAULT, sampleRate, channelConfig, encoding, bufferSize, AudioTrack.MODE_STATIC, audioSessionId)
    }
    return keepSessionIdAudioTrack!!.audioSessionId
  }

  private fun updatePriorityTaskManagerForIsLoadingChange(isLoading: Boolean) {
    if (priorityTaskManager != null) {
      if (isLoading && !isPriorityTaskManagerRegistered) {
        priorityTaskManager!!.add(C.PRIORITY_PLAYBACK)
        isPriorityTaskManagerRegistered = true
      } else if (!isLoading && isPriorityTaskManagerRegistered) {
        priorityTaskManager!!.remove(C.PRIORITY_PLAYBACK)
        isPriorityTaskManagerRegistered = false
      }
    }
  }

  private fun seekToInternal(mediaItemIndex: Int, positionMs: Long, repeatMediaItem: Boolean) {
    analyticsCollectorInternal.notifySeekStarted()
    val timeline = playbackInfo.timeline
    if (mediaItemIndex < 0 || (!timeline.isEmpty && mediaItemIndex >= timeline.windowCount)) {
      throw IllegalSeekPositionException(timeline, mediaItemIndex, positionMs)
    }
    pendingOperationAcks++
    if (isPlayingAd()) {
      Log.w(TAG, "seekTo ignored because an ad is playing")
      val playbackInfoUpdate = ExoPlayerImplInternal.PlaybackInfoUpdate(playbackInfo)
      playbackInfoUpdate.incrementPendingOperationAcks(1)
      handlePlaybackInfo(playbackInfoUpdate)
      return
    }
    val newPlaybackState = if (playbackState == Player.STATE_IDLE) Player.STATE_IDLE else Player.STATE_BUFFERING
    val oldMaskingMediaItemIndex = currentMediaItemIndex
    var newPlaybackInfo = playbackInfo.copyWithPlaybackState(newPlaybackState)
    newPlaybackInfo = maskTimelineAndPosition(newPlaybackInfo, timeline, maskWindowPositionMsOrGetPeriodPositionUs(timeline, mediaItemIndex, positionMs))
    internalPlayer.seekTo(timeline, mediaItemIndex, Util.msToUs(positionMs))
    updatePlaybackInfo(newPlaybackInfo, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST, true, true, Player.DISCONTINUITY_REASON_SEEK, getCurrentPositionUsInternal(newPlaybackInfo), oldMaskingMediaItemIndex, repeatMediaItem)
  }

  private fun createDeviceInfo(streamVolumeManager: StreamVolumeManager): DeviceInfo {
    return DeviceInfo(DeviceInfo.PLAYBACK_TYPE_LOCAL, streamVolumeManager.minVolume, streamVolumeManager.maxVolume)
  }

  private fun getPlayWhenReadyChangeReason(playWhenReady: Boolean, playerCommand: Int): Int {
    return if (playWhenReady && playerCommand != AudioFocusManager.PLAYER_COMMAND_PLAY_WHEN_READY) {
      Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
    } else {
      Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
    }
  }

  private fun isPlaying(playbackInfo: PlaybackInfo): Boolean {
    return playbackInfo.playbackState == Player.STATE_READY && playbackInfo.playWhenReady && playbackInfo.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
  }

  private class MediaSourceHolderSnapshot(val instanceUid: Any, var instanceTimeline: Timeline) : MediaSourceInfoHolder {
    override fun getUid(): Any = instanceUid
    override fun getTimeline(): Timeline = instanceTimeline
  }

  private inner class ComponentListener :
      VideoRendererEventListener,
      AudioRendererEventListener,
      TextOutput,
      MetadataOutput,
      SurfaceHolder.Callback,
      TextureView.SurfaceTextureListener,
      SphericalGLSurfaceView.VideoSurfaceListener,
      AudioFocusManager.PlayerControl,
      AudioBecomingNoisyManager.EventListener,
      StreamVolumeManager.Listener,
      ExoPlayer.AudioOffloadListener {

    override fun onVideoEnabled(counters: DecoderCounters?) {
      videoDecoderCountersInternal = counters
      if (counters != null) analyticsCollectorInternal.onVideoEnabled(counters)
    }

    override fun onVideoDecoderInitialized(decoderName: String?, initializedTimestampMs: Long, initializationDurationMs: Long) {
      if (decoderName != null) analyticsCollectorInternal.onVideoDecoderInitialized(decoderName, initializedTimestampMs, initializationDurationMs)
    }

    override fun onVideoInputFormatChanged(format: Format?, decoderReuseEvaluation: DecoderReuseEvaluation?) {
      videoFormatInternal = format
      if (format != null) analyticsCollectorInternal.onVideoInputFormatChanged(format, decoderReuseEvaluation)
    }

    override fun onDroppedFrames(count: Int, elapsed: Long) {
      analyticsCollectorInternal.onDroppedFrames(count, elapsed)
    }

    override fun onVideoSizeChanged(newVideoSize: VideoSize?) {
      if (newVideoSize != null) {
        videoSize = newVideoSize
        listeners.sendEvent(Player.EVENT_VIDEO_SIZE_CHANGED) { listener -> listener.onVideoSizeChanged(newVideoSize) }
      }
    }

    override fun onRenderedFirstFrame(output: Any?, renderTimeMs: Long) {
      if (output != null) analyticsCollectorInternal.onRenderedFirstFrame(output, renderTimeMs)
      if (videoOutput == output) {
        listeners.sendEvent(Player.EVENT_RENDERED_FIRST_FRAME, Listener::onRenderedFirstFrame)
      }
    }

    override fun onVideoDecoderReleased(decoderName: String?) {
      if (decoderName != null) analyticsCollectorInternal.onVideoDecoderReleased(decoderName)
    }

    override fun onVideoDisabled(counters: DecoderCounters?) {
      if (counters != null) analyticsCollectorInternal.onVideoDisabled(counters)
      videoFormatInternal = null
      videoDecoderCountersInternal = null
    }

    override fun onVideoFrameProcessingOffset(totalProcessingOffsetUs: Long, frameCount: Int) {
      analyticsCollectorInternal.onVideoFrameProcessingOffset(totalProcessingOffsetUs, frameCount)
    }

    override fun onVideoCodecError(videoCodecError: Exception?) {
      if (videoCodecError != null) analyticsCollectorInternal.onVideoCodecError(videoCodecError)
    }

    override fun onAudioEnabled(counters: DecoderCounters?) {
      audioDecoderCountersInternal = counters
      if (counters != null) analyticsCollectorInternal.onAudioEnabled(counters)
    }

    override fun onAudioDecoderInitialized(decoderName: String?, initializedTimestampMs: Long, initializationDurationMs: Long) {
      if (decoderName != null) analyticsCollectorInternal.onAudioDecoderInitialized(decoderName, initializedTimestampMs, initializationDurationMs)
    }

    override fun onAudioInputFormatChanged(format: Format?, decoderReuseEvaluation: DecoderReuseEvaluation?) {
      audioFormatInternal = format
      if (format != null) analyticsCollectorInternal.onAudioInputFormatChanged(format, decoderReuseEvaluation)
    }

    override fun onAudioPositionAdvancing(playoutStartSystemTimeMs: Long) {
      analyticsCollectorInternal.onAudioPositionAdvancing(playoutStartSystemTimeMs)
    }

    override fun onAudioUnderrun(bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
      analyticsCollectorInternal.onAudioUnderrun(bufferSize, bufferSizeMs, elapsedSinceLastFeedMs)
    }

    override fun onAudioDecoderReleased(decoderName: String?) {
      if (decoderName != null) analyticsCollectorInternal.onAudioDecoderReleased(decoderName)
    }

    override fun onAudioDisabled(counters: DecoderCounters?) {
      if (counters != null) analyticsCollectorInternal.onAudioDisabled(counters)
      audioFormatInternal = null
      audioDecoderCountersInternal = null
    }

    override fun onSkipSilenceEnabledChanged(newSkipSilenceEnabled: Boolean) {
      if (skipSilenceEnabledInternal == newSkipSilenceEnabled) {
        return
      }
      skipSilenceEnabledInternal = newSkipSilenceEnabled
      listeners.sendEvent(Player.EVENT_SKIP_SILENCE_ENABLED_CHANGED) { listener -> listener.onSkipSilenceEnabledChanged(newSkipSilenceEnabled) }
    }

    override fun onAudioSinkError(audioSinkError: Exception?) {
      if (audioSinkError != null) analyticsCollectorInternal.onAudioSinkError(audioSinkError)
    }

    override fun onAudioCodecError(audioCodecError: Exception?) {
      if (audioCodecError != null) analyticsCollectorInternal.onAudioCodecError(audioCodecError)
    }

    override fun onCues(cues: List<Cue?>?) {
      val list = cues?.filterNotNull() ?: emptyList()
      listeners.sendEvent(Player.EVENT_CUES) { listener -> listener.onCues(list) }
    }

    override fun onCues(cueGroup: CueGroup?) {
      if (cueGroup != null) {
        currentCueGroup = cueGroup
        listeners.sendEvent(Player.EVENT_CUES) { listener -> listener.onCues(cueGroup) }
      }
    }

    override fun onMetadata(metadata: Metadata?) {
      if (metadata == null) return
      staticAndDynamicMediaMetadata = staticAndDynamicMediaMetadata.buildUpon().populateFromMetadata(metadata).build()
      val newMediaMetadata = buildUpdatedMediaMetadata()
      if (newMediaMetadata != mediaMetadata) {
        mediaMetadata = newMediaMetadata
        listeners.queueEvent(Player.EVENT_MEDIA_METADATA_CHANGED) { listener -> listener.onMediaMetadataChanged(mediaMetadata) }
      }
      listeners.queueEvent(Player.EVENT_METADATA) { listener -> listener.onMetadata(metadata) }
      listeners.flushEvents()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
      if (surfaceHolderSurfaceIsVideoOutput) {
        setVideoOutputInternal(holder.surface)
      }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
      maybeNotifySurfaceSizeChanged(width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
      if (surfaceHolderSurfaceIsVideoOutput) {
        setVideoOutputInternal(null)
      }
      maybeNotifySurfaceSizeChanged(0, 0)
    }

    override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
      setSurfaceTextureInternal(surfaceTexture)
      maybeNotifySurfaceSizeChanged(width, height)
    }

    override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
      maybeNotifySurfaceSizeChanged(width, height)
    }

    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
      setVideoOutputInternal(null)
      maybeNotifySurfaceSizeChanged(0, 0)
      return true
    }

    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {}

    override fun onVideoSurfaceCreated(surface: Surface) {
      setVideoOutputInternal(surface)
    }

    override fun onVideoSurfaceDestroyed(surface: Surface) {
      setVideoOutputInternal(null)
    }

    override fun setVolumeMultiplier(volumeMultiplier: Float) {
      sendVolumeToRenderers()
    }

    override fun executePlayerCommand(playerCommand: Int) {
      val playWhenReady = getPlayWhenReady()
      updatePlayWhenReady(playWhenReady, playerCommand, getPlayWhenReadyChangeReason(playWhenReady, playerCommand))
    }

    override fun onAudioBecomingNoisy() {
      updatePlayWhenReady(false, AudioFocusManager.PLAYER_COMMAND_DO_NOT_PLAY, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
    }

    override fun onStreamTypeChanged(streamType: Int) {
      val newDeviceInfo = createDeviceInfo(streamVolumeManager)
      if (newDeviceInfo != deviceInfo) {
        deviceInfo = newDeviceInfo
        listeners.sendEvent(Player.EVENT_DEVICE_INFO_CHANGED) { listener -> listener.onDeviceInfoChanged(newDeviceInfo) }
      }
    }

    override fun onStreamVolumeChanged(streamVolume: Int, streamMuted: Boolean) {
      listeners.sendEvent(Player.EVENT_DEVICE_VOLUME_CHANGED) { listener -> listener.onDeviceVolumeChanged(streamVolume, streamMuted) }
    }

    override fun onExperimentalSleepingForOffloadChanged(sleepingForOffload: Boolean) {
      updateWakeAndWifiLock()
    }
  }

  private inner class FrameMetadataListener : VideoFrameMetadataListener, CameraMotionListener, PlayerMessage.Target {
    var videoFrameMetadataListener: VideoFrameMetadataListener? = null
    var cameraMotionListener: CameraMotionListener? = null
    var internalVideoFrameMetadataListener: VideoFrameMetadataListener? = null
    var internalCameraMotionListener: CameraMotionListener? = null

    override fun handleMessage(messageType: Int, message: Any?) {
      when (messageType) {
        Renderer.MSG_SET_VIDEO_FRAME_METADATA_LISTENER -> videoFrameMetadataListener = message as VideoFrameMetadataListener?
        Renderer.MSG_SET_CAMERA_MOTION_LISTENER -> cameraMotionListener = message as CameraMotionListener?
        Renderer.MSG_CUSTOM_BASE -> {
          val surfaceView = message as SphericalGLSurfaceView?
          if (surfaceView == null) {
            internalVideoFrameMetadataListener = null
            internalCameraMotionListener = null
          } else {
            internalVideoFrameMetadataListener = surfaceView.videoFrameMetadataListener
            internalCameraMotionListener = surfaceView.cameraMotionListener
          }
        }
      }
    }

    override fun onVideoFrameAboutToBeRendered(presentationTimeUs: Long, releaseTimeNs: Long, format: Format?, mediaFormat: MediaFormat?) {
      if (format != null) {
        internalVideoFrameMetadataListener?.onVideoFrameAboutToBeRendered(presentationTimeUs, releaseTimeNs, format, mediaFormat)
        videoFrameMetadataListener?.onVideoFrameAboutToBeRendered(presentationTimeUs, releaseTimeNs, format, mediaFormat)
      }
    }

    override fun onCameraMotion(timeUs: Long, rotation: FloatArray?) {
      if (rotation != null) {
        internalCameraMotionListener?.onCameraMotion(timeUs, rotation)
        cameraMotionListener?.onCameraMotion(timeUs, rotation)
      }
    }

    override fun onCameraMotionReset() {
      internalCameraMotionListener?.onCameraMotionReset()
      cameraMotionListener?.onCameraMotionReset()
    }
  }

  @RequiresApi(31)
  private object Api31 {
    @DoNotInline
    fun registerMediaMetricsListener(context: Context, player: ExoPlayerImpl, usePlatformDiagnostics: Boolean): PlayerId {
      val listener = MediaMetricsListener.create(context) ?: return PlayerId(LogSessionId.LOG_SESSION_ID_NONE)
      if (usePlatformDiagnostics) {
        player.addAnalyticsListener(listener)
      }
      return PlayerId(listener.logSessionId)
    }
  }
}
