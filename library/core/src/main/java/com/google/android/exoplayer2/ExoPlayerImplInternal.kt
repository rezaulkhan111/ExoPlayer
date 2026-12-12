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

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.Process
import android.os.SystemClock
import android.util.Pair
import com.google.android.exoplayer2.DefaultMediaClock.PlaybackParametersListener
import com.google.android.exoplayer2.Player.DiscontinuityReason
import com.google.android.exoplayer2.Player.PlayWhenReadyChangeReason
import com.google.android.exoplayer2.Player.PlaybackSuppressionReason
import com.google.android.exoplayer2.Player.RepeatMode
import com.google.android.exoplayer2.analytics.AnalyticsCollector
import com.google.android.exoplayer2.analytics.PlayerId
import com.google.android.exoplayer2.source.BehindLiveWindowException
import com.google.android.exoplayer2.source.MediaPeriod
import com.google.android.exoplayer2.source.MediaSource.MediaPeriodId
import com.google.android.exoplayer2.source.SampleStream
import com.google.android.exoplayer2.source.ShuffleOrder
import com.google.android.exoplayer2.source.TrackGroupArray
import com.google.android.exoplayer2.trackselection.ExoTrackSelection
import com.google.android.exoplayer2.trackselection.TrackSelector
import com.google.android.exoplayer2.trackselection.TrackSelectorResult
import com.google.android.exoplayer2.upstream.BandwidthMeter
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Clock
import com.google.android.exoplayer2.util.HandlerWrapper
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.TraceUtil
import com.google.android.exoplayer2.util.Util
import com.google.common.collect.ImmutableList
import com.google.common.collect.Sets
import java.io.IOException
import java.util.ArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** Implements the internal behavior of [ExoPlayerImpl]. */
internal class ExoPlayerImplInternal(
    private val renderers: Array<Renderer>,
    private val trackSelector: TrackSelector,
    private val emptyTrackSelectorResult: TrackSelectorResult,
    private val loadControl: LoadControl,
    private val bandwidthMeter: BandwidthMeter,
    @param:RepeatMode private var repeatMode: Int,
    private var shuffleModeEnabled: Boolean,
    analyticsCollector: AnalyticsCollector,
    private var seekParameters: SeekParameters,
    private val livePlaybackSpeedControl: LivePlaybackSpeedControl,
    private val releaseTimeoutMs: Long,
    private var pauseAtEndOfWindow: Boolean,
    applicationLooper: Looper,
    private val clock: Clock,
    private val playbackInfoUpdateListener: PlaybackInfoUpdateListener,
    playerId: PlayerId
) : Handler.Callback,
    MediaPeriod.Callback,
    TrackSelector.InvalidationListener,
    MediaSourceList.MediaSourceListInfoRefreshListener,
    PlaybackParametersListener,
    PlayerMessage.Sender {

  class PlaybackInfoUpdate(var playbackInfo: PlaybackInfo) {
    internal var hasPendingChange = false
    @JvmField var operationAcks = 0
    @JvmField var positionDiscontinuity = false
    @JvmField @DiscontinuityReason var discontinuityReason = 0
    @JvmField var hasPlayWhenReadyChangeReason = false
    @JvmField @PlayWhenReadyChangeReason var playWhenReadyChangeReason = 0

    fun incrementPendingOperationAcks(operationAcks: Int) {
      hasPendingChange = hasPendingChange || operationAcks > 0
      this.operationAcks += operationAcks
    }

    fun setPlaybackInfo(playbackInfo: PlaybackInfo) {
      hasPendingChange = hasPendingChange || this.playbackInfo != playbackInfo
      this.playbackInfo = playbackInfo
    }

    fun setPositionDiscontinuity(@DiscontinuityReason discontinuityReason: Int) {
      if (positionDiscontinuity && this.discontinuityReason != Player.DISCONTINUITY_REASON_INTERNAL) {
        Assertions.checkArgument(discontinuityReason == Player.DISCONTINUITY_REASON_INTERNAL)
        return
      }
      hasPendingChange = true
      positionDiscontinuity = true
      this.discontinuityReason = discontinuityReason
    }

    fun setPlayWhenReadyChangeReason(@PlayWhenReadyChangeReason playWhenReadyChangeReason: Int) {
      hasPendingChange = true
      hasPlayWhenReadyChangeReason = true
      this.playWhenReadyChangeReason = playWhenReadyChangeReason
    }
  }

  fun interface PlaybackInfoUpdateListener {
    fun onPlaybackInfoUpdate(playbackInfo: PlaybackInfoUpdate)
  }

  private val renderersToReset: MutableSet<Renderer> = Sets.newIdentityHashSet()
  private val rendererCapabilities: Array<RendererCapabilities> =
      Array(renderers.size) { i ->
        renderers[i].init(i, playerId)
        renderers[i].getCapabilities()!!
      }
  private val handler: HandlerWrapper
  private val internalPlaybackThread: HandlerThread =
      HandlerThread("ExoPlayer:Playback", Process.THREAD_PRIORITY_AUDIO)
  val playbackLooper: Looper
  private val window: Timeline.Window = Timeline.Window()
  private val period: Timeline.Period = Timeline.Period()
  private val backBufferDurationUs: Long = loadControl.getBackBufferDurationUs()
  private val retainBackBufferFromKeyframe: Boolean = loadControl.retainBackBufferFromKeyframe()
  private val mediaClock: DefaultMediaClock = DefaultMediaClock(this, clock)
  private val pendingMessages: ArrayList<PendingMessageInfo> = ArrayList()
  private val queue: MediaPeriodQueue
  private val mediaSourceList: MediaSourceList

  private var playbackInfo: PlaybackInfo = PlaybackInfo.createDummy(emptyTrackSelectorResult)
  private var playbackInfoUpdate: PlaybackInfoUpdate = PlaybackInfoUpdate(playbackInfo)
  private var released = false
  private var pendingPauseAtEndOfPeriod = false
  private var isRebuffering = false
  private var shouldContinueLoading = false
  private var foregroundMode = false
  private var requestForRendererSleep = false
  private var offloadSchedulingEnabled = false
  private var enabledRendererCount = 0
  private var pendingInitialSeekPosition: SeekPosition? = null
  private var rendererPositionUs: Long = 0
  private var nextPendingMessageIndexHint = 0
  private var deliverPendingMessageAtStartPositionRequired = true
  private var pendingRecoverableRendererError: ExoPlaybackException? = null
  private var setForegroundModeTimeoutMs: Long = releaseTimeoutMs
  private var playbackMaybeBecameStuckAtMs: Long = C.TIME_UNSET

  init {
    trackSelector.init(this, bandwidthMeter)
    deliverPendingMessageAtStartPositionRequired = true

    val eventHandler = Handler(applicationLooper)
    queue = MediaPeriodQueue(analyticsCollector, eventHandler)
    mediaSourceList = MediaSourceList(this, analyticsCollector, eventHandler, playerId)

    internalPlaybackThread.start()
    playbackLooper = internalPlaybackThread.looper
    handler = clock.createHandler(playbackLooper, this)
  }

  fun experimentalSetForegroundModeTimeoutMs(setForegroundModeTimeoutMs: Long) {
    this.setForegroundModeTimeoutMs = setForegroundModeTimeoutMs
  }

  fun experimentalSetOffloadSchedulingEnabled(offloadSchedulingEnabled: Boolean) {
    handler
        .obtainMessage(
            MSG_SET_OFFLOAD_SCHEDULING_ENABLED, if (offloadSchedulingEnabled) 1 else 0, 0)
        .sendToTarget()
  }

  fun prepare() {
    handler.obtainMessage(MSG_PREPARE).sendToTarget()
  }

  fun setPlayWhenReady(playWhenReady: Boolean, @PlaybackSuppressionReason playbackSuppressionReason: Int) {
    handler
        .obtainMessage(MSG_SET_PLAY_WHEN_READY, if (playWhenReady) 1 else 0, playbackSuppressionReason)
        .sendToTarget()
  }

  fun setPauseAtEndOfWindow(pauseAtEndOfWindow: Boolean) {
    handler
        .obtainMessage(MSG_SET_PAUSE_AT_END_OF_WINDOW, if (pauseAtEndOfWindow) 1 else 0, 0)
        .sendToTarget()
  }

  fun setRepeatMode(@RepeatMode repeatMode: Int) {
    handler.obtainMessage(MSG_SET_REPEAT_MODE, repeatMode, 0).sendToTarget()
  }

  fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
    handler
        .obtainMessage(MSG_SET_SHUFFLE_ENABLED, if (shuffleModeEnabled) 1 else 0, 0)
        .sendToTarget()
  }

  fun seekTo(timeline: Timeline, windowIndex: Int, positionMs: Long) {
    handler
        .obtainMessage(MSG_SEEK_TO, SeekPosition(timeline, windowIndex, positionMs))
        .sendToTarget()
  }

  fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
    handler.obtainMessage(MSG_SET_PLAYBACK_PARAMETERS, playbackParameters).sendToTarget()
  }

  fun setSeekParameters(seekParameters: SeekParameters) {
    handler.obtainMessage(MSG_SET_SEEK_PARAMETERS, seekParameters).sendToTarget()
  }

  fun stop() {
    handler.obtainMessage(MSG_STOP).sendToTarget()
  }

  fun setMediaSources(
      holders: List<MediaSourceList.MediaSourceHolder>,
      windowIndex: Int,
      positionUs: Long,
      shuffleOrder: ShuffleOrder
  ) {
    handler
        .obtainMessage(
            MSG_SET_MEDIA_SOURCES,
            MediaSourceListUpdateMessage(holders, shuffleOrder, windowIndex, positionUs))
        .sendToTarget()
  }

  fun addMediaSources(
      index: Int,
      holders: List<MediaSourceList.MediaSourceHolder>,
      shuffleOrder: ShuffleOrder
  ) {
    handler
        .obtainMessage(
            MSG_ADD_MEDIA_SOURCES,
            index,
            0,
            MediaSourceListUpdateMessage(
                holders, shuffleOrder, C.INDEX_UNSET, C.TIME_UNSET))
        .sendToTarget()
  }

  fun moveMediaSources(fromIndex: Int, toIndex: Int, newFromIndex: Int, shuffleOrder: ShuffleOrder) {
    handler
        .obtainMessage(
            MSG_MOVE_MEDIA_SOURCES,
            MoveMediaItemsMessage(fromIndex, toIndex, newFromIndex, shuffleOrder))
        .sendToTarget()
  }

  fun removeMediaSources(fromIndex: Int, toIndex: Int, shuffleOrder: ShuffleOrder) {
    handler
        .obtainMessage(MSG_REMOVE_MEDIA_SOURCES, fromIndex, toIndex, shuffleOrder)
        .sendToTarget()
  }

  fun setShuffleOrder(shuffleOrder: ShuffleOrder) {
    handler.obtainMessage(MSG_SET_SHUFFLE_ORDER, shuffleOrder).sendToTarget()
  }

  @Synchronized
  fun setForegroundMode(foregroundMode: Boolean): Boolean {
    if (released || !internalPlaybackThread.isAlive) {
      return true
    }
    if (foregroundMode) {
      handler.obtainMessage(MSG_SET_FOREGROUND_MODE, 1, 0).sendToTarget()
      return true
    } else {
      val atomicBoolean = AtomicBoolean()
      handler
          .obtainMessage(MSG_SET_FOREGROUND_MODE, 0, 0, atomicBoolean)
          .sendToTarget()
      return waitUninterruptibly(atomicBoolean, setForegroundModeTimeoutMs)
    }
  }

  @Synchronized
  fun release(): Boolean {
    if (released || !internalPlaybackThread.isAlive) {
      return true
    }
    handler.sendEmptyMessage(MSG_RELEASE)
    val atomicBoolean = AtomicBoolean()
    handler.post {
      releaseInternal()
      atomicBoolean.set(true)
    }
    return waitUninterruptibly(atomicBoolean, releaseTimeoutMs)
  }

  override fun onPlaylistUpdateRequested() {
    handler.sendEmptyMessage(MSG_PLAYLIST_UPDATE_REQUESTED)
  }

  override fun onPrepared(mediaPeriod: MediaPeriod?) {
    handler.obtainMessage(MSG_PERIOD_PREPARED, mediaPeriod).sendToTarget()
  }

  override fun onContinueLoadingRequested(source: MediaPeriod?) {
    handler.obtainMessage(MSG_SOURCE_CONTINUE_LOADING_REQUESTED, source).sendToTarget()
  }

  override fun onTrackSelectionsInvalidated() {
    handler.sendEmptyMessage(MSG_TRACK_SELECTION_INVALIDATED)
  }

  override fun onPlaybackParametersChanged(newPlaybackParameters: PlaybackParameters) {
    handler
        .obtainMessage(MSG_PLAYBACK_PARAMETERS_CHANGED_INTERNAL, newPlaybackParameters)
        .sendToTarget()
  }

  @Synchronized
  override fun sendMessage(message: PlayerMessage?) {
    if (released || !internalPlaybackThread.isAlive || message == null) {
      Log.w(TAG, "Ignoring messages sent after release.")
      message?.markAsProcessed(false)
      return
    }
    handler.obtainMessage(MSG_SEND_MESSAGE, message).sendToTarget()
  }

  override fun handleMessage(msg: Message): Boolean {
    try {
      when (msg.what) {
        MSG_PREPARE -> prepareInternal()
        MSG_SET_PLAY_WHEN_READY -> setPlayWhenReadyInternal(msg.arg1 != 0, msg.arg2, true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        MSG_DO_SOME_WORK -> doSomeWork()
        MSG_SEEK_TO -> seekToInternal(msg.obj as SeekPosition)
        MSG_SET_PLAYBACK_PARAMETERS -> setPlaybackParametersInternal(msg.obj as PlaybackParameters)
        MSG_SET_SEEK_PARAMETERS -> setSeekParametersInternal(msg.obj as SeekParameters)
        MSG_STOP -> stopInternal(false, true)
        MSG_PERIOD_PREPARED -> handlePeriodPrepared(msg.obj as MediaPeriod)
        MSG_SOURCE_CONTINUE_LOADING_REQUESTED -> handleContinueLoadingRequested(msg.obj as MediaPeriod)
        MSG_TRACK_SELECTION_INVALIDATED -> reselectTracksInternal()
        MSG_SET_REPEAT_MODE -> setRepeatModeInternal(msg.arg1)
        MSG_SET_SHUFFLE_ENABLED -> setShuffleModeEnabledInternal(msg.arg1 != 0)
        MSG_SET_FOREGROUND_MODE -> setForegroundModeInternal(msg.arg1 != 0, msg.obj as AtomicBoolean?)
        MSG_SEND_MESSAGE -> sendMessageInternal(msg.obj as PlayerMessage)
        MSG_SEND_MESSAGE_TO_TARGET_THREAD -> sendMessageToTargetThread(msg.obj as PlayerMessage)
        MSG_PLAYBACK_PARAMETERS_CHANGED_INTERNAL -> handlePlaybackParameters(msg.obj as PlaybackParameters, false)
        MSG_SET_MEDIA_SOURCES -> setMediaSourcesInternal(msg.obj as MediaSourceListUpdateMessage)
        MSG_ADD_MEDIA_SOURCES -> addMediaSourcesInternal(msg.obj as MediaSourceListUpdateMessage, msg.arg1)
        MSG_MOVE_MEDIA_SOURCES -> moveMediaSourcesInternal(msg.obj as MoveMediaItemsMessage)
        MSG_REMOVE_MEDIA_SOURCES -> removeMediaSourcesInternal(msg.arg1, msg.arg2, msg.obj as ShuffleOrder)
        MSG_SET_SHUFFLE_ORDER -> setShuffleOrderInternal(msg.obj as ShuffleOrder)
        MSG_PLAYLIST_UPDATE_REQUESTED -> mediaSourceListUpdateRequestedInternal()
        MSG_SET_PAUSE_AT_END_OF_WINDOW -> setPauseAtEndOfWindowInternal(msg.arg1 != 0)
        MSG_SET_OFFLOAD_SCHEDULING_ENABLED -> setOffloadSchedulingEnabledInternal(msg.arg1 != 0)
        MSG_ATTEMPT_RENDERER_ERROR_RECOVERY -> attemptRendererErrorRecovery()
        MSG_RELEASE -> releaseInternal()
        else -> return false
      }
      maybeNotifyPlaybackInfoChanged()
    } catch (e: ExoPlaybackException) {
      Log.e(TAG, "Playback error", e)
      stopInternal(true, false)
      playbackInfo = playbackInfo.copyWithPlaybackError(e)
      maybeNotifyPlaybackInfoChanged()
    } catch (e: Exception) {
      Log.e(TAG, "Playback error", e)
      val error = ExoPlaybackException.createForUnexpected(RuntimeException(e), PlaybackException.ERROR_CODE_UNSPECIFIED)
      stopInternal(true, false)
      playbackInfo = playbackInfo.copyWithPlaybackError(error)
      maybeNotifyPlaybackInfoChanged()
    }
    return true
  }

  private fun prepareInternal() {
    playbackInfoUpdate.incrementPendingOperationAcks(1)
    resetInternal(false, false, false, true)
    loadControl.onPrepared()
    val targetState = if (playbackInfo.playWhenReady) Player.STATE_BUFFERING else Player.STATE_IDLE
    playbackInfo = playbackInfo.copyWithPlaybackState(targetState)
    if (targetState == Player.STATE_BUFFERING) {
      scheduleNextWork()
    }
  }

  private fun setPlayWhenReadyInternal(
      playWhenReady: Boolean,
      playbackSuppressionReason: Int,
      sendStateUpdate: Boolean,
      playWhenReadyChangeReason: Int
  ) {
    playbackInfoUpdate.incrementPendingOperationAcks(if (sendStateUpdate) 1 else 0)
    playbackInfoUpdate.setPlayWhenReadyChangeReason(playWhenReadyChangeReason)
    playbackInfo = playbackInfo.copyWithPlayWhenReady(playWhenReady, playbackSuppressionReason)
    isRebuffering = false
    if (!shouldPlayWhenReady()) {
      stopRenderers()
      updatePlaybackPositions()
    } else {
      if (playbackInfo.playbackState == Player.STATE_READY) {
        startRenderers()
        scheduleNextWork()
      } else if (playbackInfo.playbackState == Player.STATE_BUFFERING) {
        scheduleNextWork()
      }
    }
  }

  private fun setPauseAtEndOfWindowInternal(pauseAtEndOfWindow: Boolean) {
    this.pauseAtEndOfWindow = pauseAtEndOfWindow
    resetPendingPauseAtEndOfPeriod()
    if (pendingPauseAtEndOfPeriod && queue.readingPeriod != queue.playingPeriod) {
      seekToCurrentPosition(true)
      handleLoadingMediaPeriodChanged(false)
    }
  }

  private fun setOffloadSchedulingEnabledInternal(offloadSchedulingEnabled: Boolean) {
    if (this.offloadSchedulingEnabled == offloadSchedulingEnabled) {
      return
    }
    this.offloadSchedulingEnabled = offloadSchedulingEnabled
    val playbackState = playbackInfo.playbackState
    if (offloadSchedulingEnabled || playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) {
      playbackInfo = playbackInfo.copyWithSleepingForOffload(offloadSchedulingEnabled)
    } else {
      scheduleNextWork()
    }
  }

  private fun setRepeatModeInternal(@RepeatMode repeatMode: Int) {
    this.repeatMode = repeatMode
    if (!queue.updateRepeatMode(playbackInfo.timeline, repeatMode)) {
      seekToCurrentPosition(true)
    }
    handleLoadingMediaPeriodChanged(false)
  }

  private fun setShuffleModeEnabledInternal(shuffleModeEnabled: Boolean) {
    this.shuffleModeEnabled = shuffleModeEnabled
    if (!queue.updateShuffleModeEnabled(playbackInfo.timeline, shuffleModeEnabled)) {
      seekToCurrentPosition(true)
    }
    handleLoadingMediaPeriodChanged(false)
  }

  private fun seekToCurrentPosition(sendPositionDiscontinuity: Boolean) {
    val periodId = queue.playingPeriod!!.info.id
    val newPositionUs = maskPositionForSeek(periodId, playbackInfo.positionUs, true, false)
    if (newPositionUs != playbackInfo.positionUs) {
      playbackInfo = copyWithNewPosition(periodId, newPositionUs, playbackInfo.requestedContentPositionUs, playbackInfo.discontinuityStartPositionUs, sendPositionDiscontinuity)
    }
  }

  private fun startRenderers() {
    isRebuffering = false
    mediaClock.start()
    for (renderer in renderers) {
      if (isRendererEnabled(renderer)) {
        renderer.start()
      }
    }
  }

  private fun stopRenderers() {
    mediaClock.stop()
    for (renderer in renderers) {
      if (isRendererEnabled(renderer)) {
        ensureStopped(renderer)
      }
    }
  }

  private fun attemptRendererErrorRecovery() {
    reselectTracksInternal()
  }

  private fun updatePlaybackPositions() {
    val playingPeriodHolder = queue.playingPeriod ?: return
    val rendererPositionUs = if (playingPeriodHolder.prepared) {
      playingPeriodHolder.mediaPeriod.readDiscontinuity()
    } else {
      C.TIME_UNSET
    }
    if (rendererPositionUs != C.TIME_UNSET) {
      resetRendererPosition(rendererPositionUs)
      if (rendererPositionUs != playbackInfo.positionUs) {
        playbackInfo = copyWithNewPosition(playbackInfo.periodId, rendererPositionUs, playbackInfo.requestedContentPositionUs, rendererPositionUs, true)
      }
    } else {
      this.rendererPositionUs = mediaClock.syncAndGetPositionUs(playingPeriodHolder != queue.readingPeriod)
      val periodPositionUs = playingPeriodHolder.toPeriodTime(this.rendererPositionUs)
      maybeTriggerPendingMessages(playbackInfo.positionUs, periodPositionUs)
      playbackInfo.positionUs = periodPositionUs
    }
    val loadingPeriod = queue.loadingPeriod
    playbackInfo.bufferedPositionUs = loadingPeriod?.bufferedPositionUs ?: playbackInfo.positionUs
    playbackInfo.totalBufferedDurationUs = getTotalBufferedDurationUs()
  }

  private fun doSomeWork() {
    val operationStartTimeMs = clock.uptimeMillis()
    updatePlaybackPositions()

    if (playbackInfo.playbackState == Player.STATE_IDLE || playbackInfo.playbackState == Player.STATE_ENDED) {
      handler.removeMessages(MSG_DO_SOME_WORK)
      return
    }

    val playingPeriodHolder = queue.playingPeriod
    if (playingPeriodHolder == null) {
      scheduleNextWork()
      return
    }

    var renderersEnded = true
    var renderersReadyOrEnded = true
    for (renderer in renderers) {
      if (!isRendererEnabled(renderer)) {
        continue
      }
      renderer.render(rendererPositionUs, clock.elapsedRealtime() * 1000)
      renderersEnded = renderersEnded && renderer.isEnded()
      val rendererReadyOrEnded = renderer.isReady() || renderer.isEnded() || hasReadingPeriodFinished(renderer)
      if (!rendererReadyOrEnded) {
        renderer.maybeThrowStreamError()
      }
      renderersReadyOrEnded = renderersReadyOrEnded && rendererReadyOrEnded
    }

    if (!renderersReadyOrEnded) {
      maybeThrowSourceInfoRefreshError()
    }

    val playingPeriodDurationUs = playingPeriodHolder.info.durationUs
    if (renderersEnded && playingPeriodHolder.prepared && (playingPeriodDurationUs == C.TIME_UNSET || playingPeriodDurationUs <= playingPeriodHolder.toPeriodTime(rendererPositionUs))) {
      if (pendingPauseAtEndOfPeriod) {
        pendingPauseAtEndOfPeriod = false
        setPlayWhenReadyInternal(false, playbackInfo.playbackSuppressionReason, false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
      }
    }

    if (playbackInfo.playbackState == Player.STATE_BUFFERING && shouldTransitionToReady(renderersReadyOrEnded)) {
      setState(Player.STATE_READY)
      if (shouldPlayWhenReady()) {
        startRenderers()
      }
    } else if (playbackInfo.playbackState == Player.STATE_READY && !(renderersReadyOrEnded || isRebuffering)) {
      isRebuffering = shouldPlayWhenReady()
      setState(Player.STATE_BUFFERING)
      stopRenderers()
    }

    if (shouldPlayWhenReady()) {
      scheduleNextWork()
    }
  }

  private fun scheduleNextWork() {
    handler.removeMessages(MSG_DO_SOME_WORK)
    handler.sendEmptyMessageDelayed(MSG_DO_SOME_WORK, ACTIVE_INTERVAL_MS.toLong())
  }

  private fun seekToInternal(seekPosition: SeekPosition) {
    playbackInfoUpdate.incrementPendingOperationAcks(1)
    val periodPosition = resolveSeekPosition(playbackInfo.timeline, seekPosition, true)
    if (periodPosition == null) {
      val dummyPeriodId = PlaybackInfo.getDummyPeriodForEmptyTimeline()
      playbackInfo = copyWithNewPosition(dummyPeriodId, C.TIME_UNSET, C.TIME_UNSET, C.TIME_UNSET, true)
      return
    }

    val periodId = periodPosition.first
    val newPositionUs = periodPosition.second
    val periodPositionUs = maskPositionForSeek(periodId, newPositionUs, true, true)
    playbackInfo = copyWithNewPosition(periodId, periodPositionUs, newPositionUs, periodPositionUs, true)
  }

  private fun maskPositionForSeek(periodId: MediaPeriodId, positionUs: Long, forceBuffering: Boolean, forceDiscontinuity: Boolean): Long {
    stopRenderers()
    isRebuffering = false
    if (forceBuffering && playbackInfo.playbackState != Player.STATE_IDLE) {
      setState(Player.STATE_BUFFERING)
    }
    val oldPlayingPeriodHolder = queue.playingPeriod
    var newPlayingPeriodHolder = oldPlayingPeriodHolder
    while (newPlayingPeriodHolder != null) {
      if (periodId == newPlayingPeriodHolder.info.id) {
        break
      }
      newPlayingPeriodHolder = newPlayingPeriodHolder.next
    }
    if (newPlayingPeriodHolder != null) {
      queue.removeAfter(newPlayingPeriodHolder)
      if (!newPlayingPeriodHolder.prepared) {
        newPlayingPeriodHolder.info = newPlayingPeriodHolder.info.copyWithStartPositionUs(positionUs)
      } else {
        newPlayingPeriodHolder.mediaPeriod.seekToUs(positionUs)
      }
      resetRendererPosition(positionUs)
      updatePlaybackPositions()
    } else {
      queue.clear()
      resetRendererPosition(positionUs)
    }
    handleLoadingMediaPeriodChanged(false)
    scheduleNextWork()
    return positionUs
  }

  private fun resetRendererPosition(periodPositionUs: Long) {
    rendererPositionUs = queue.playingPeriod?.toRendererTime(periodPositionUs) ?: periodPositionUs
    mediaClock.resetPosition(rendererPositionUs)
    for (renderer in renderers) {
      if (isRendererEnabled(renderer)) {
        renderer.resetPosition(rendererPositionUs)
      }
    }
  }

  private fun setPlaybackParametersInternal(playbackParameters: PlaybackParameters) {
    mediaClock.setPlaybackParameters(playbackParameters)
    handlePlaybackParameters(mediaClock.getPlaybackParameters()!!, true)
  }

  private fun setSeekParametersInternal(seekParameters: SeekParameters) {
    this.seekParameters = seekParameters
  }

  private fun stopInternal(forceResetRenderers: Boolean, acknowledgeStop: Boolean) {
    resetInternal(true, forceResetRenderers, acknowledgeStop, false)
    playbackInfoUpdate.incrementPendingOperationAcks(if (acknowledgeStop) 1 else 0)
    loadControl.onStopped()
    setState(Player.STATE_IDLE)
  }

  private fun releaseInternal() {
    resetInternal(true, true, true, false)
    loadControl.onReleased()
    setState(Player.STATE_IDLE)
    internalPlaybackThread.quit()
    synchronized(this) {
      released = true
      @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
      (this as java.lang.Object).notifyAll()
    }
  }

  private fun resetInternal(releaseMediaSourceList: Boolean, resetRenderers: Boolean, resetPosition: Boolean, resetState: Boolean) {
    handler.removeMessages(MSG_DO_SOME_WORK)
    isRebuffering = false
    mediaClock.stop()
    rendererPositionUs = 0
    for (renderer in renderers) {
      try {
        disableRenderer(renderer)
      } catch (e: Exception) {
        Log.e(TAG, "Disable failed.", e)
      }
    }
    if (resetRenderers) {
      for (renderer in renderers) {
        try {
          renderer.reset()
        } catch (e: Exception) {
          Log.e(TAG, "Reset failed.", e)
        }
      }
    }
    enabledRendererCount = 0
    queue.clear()
    if (releaseMediaSourceList) {
      mediaSourceList.release()
    }
  }

  private fun handlePeriodPrepared(mediaPeriod: MediaPeriod) {
    val loadingPeriodHolder = queue.loadingPeriod ?: return
    if (loadingPeriodHolder.mediaPeriod != mediaPeriod) {
      return
    }
    updateLoadControl()
    handleLoadingMediaPeriodChanged(false)
  }

  private fun handleContinueLoadingRequested(mediaPeriod: MediaPeriod) {
    val loadingPeriodHolder = queue.loadingPeriod ?: return
    if (loadingPeriodHolder.mediaPeriod != mediaPeriod) {
      return
    }
    queue.loadingPeriod!!.continueLoading(rendererPositionUs)
    updateLoadControl()
  }

  private fun reselectTracksInternal() {
    val playingPeriodHolder = queue.playingPeriod ?: return
    val trackSelectorResult = playingPeriodHolder.selectTracks(playbackInfo.playbackParameters.speed, playbackInfo.timeline) ?: return
    playingPeriodHolder.applyTrackSelection(trackSelectorResult, playbackInfo.positionUs, false)
    updateLoadControl()
    updatePlaybackPositions()
    scheduleNextWork()
  }

  private fun mediaSourceListUpdateRequestedInternal() {
    handleMediaSourceListInfoRefreshed(mediaSourceList.createTimeline(), false)
  }

  private fun handleMediaSourceListInfoRefreshed(timeline: Timeline, isAcquiringInitialTimeline: Boolean) {
    val positionInfo = resolveMediaSourceListTimelineInfo(timeline, playbackInfo, pendingInitialSeekPosition, queue, repeatMode, shuffleModeEnabled, window, period)
    val periodId = positionInfo.periodId
    val startPositionUs = positionInfo.startPositionUs
    val requestedContentPositionUs = positionInfo.requestedContentPositionUs
    val forceDiscontinuity = positionInfo.forceDiscontinuity

    pendingInitialSeekPosition = null
    playbackInfo = copyWithNewPosition(periodId, startPositionUs, requestedContentPositionUs, startPositionUs, forceDiscontinuity)
    playbackInfo = playbackInfo.copyWithTimeline(timeline)
  }

  private fun setMediaSourcesInternal(message: MediaSourceListUpdateMessage) {
    playbackInfoUpdate.incrementPendingOperationAcks(1)
    if (message.windowIndex != C.INDEX_UNSET) {
      pendingInitialSeekPosition = SeekPosition(PlaylistTimeline(message.mediaSourceHolders, message.shuffleOrder), message.windowIndex, message.positionUs)
    }
    val timeline = mediaSourceList.setMediaSources(message.mediaSourceHolders, message.shuffleOrder)
    handleMediaSourceListInfoRefreshed(timeline, true)
  }

  private fun addMediaSourcesInternal(message: MediaSourceListUpdateMessage, index: Int) {
    playbackInfoUpdate.incrementPendingOperationAcks(1)
    val timeline = mediaSourceList.addMediaSources(index, message.mediaSourceHolders, message.shuffleOrder)
    handleMediaSourceListInfoRefreshed(timeline, false)
  }

  private fun moveMediaSourcesInternal(message: MoveMediaItemsMessage) {
    playbackInfoUpdate.incrementPendingOperationAcks(1)
    val timeline = mediaSourceList.moveMediaSourceRange(message.fromIndex, message.toIndex, message.newFromIndex, message.shuffleOrder)
    handleMediaSourceListInfoRefreshed(timeline, false)
  }

  private fun removeMediaSourcesInternal(fromIndex: Int, toIndex: Int, shuffleOrder: ShuffleOrder) {
    playbackInfoUpdate.incrementPendingOperationAcks(1)
    val timeline = mediaSourceList.removeMediaSourceRange(fromIndex, toIndex, shuffleOrder)
    handleMediaSourceListInfoRefreshed(timeline, false)
  }

  private fun setShuffleOrderInternal(shuffleOrder: ShuffleOrder) {
    playbackInfoUpdate.incrementPendingOperationAcks(1)
    val timeline = mediaSourceList.setShuffleOrder(shuffleOrder)
    handleMediaSourceListInfoRefreshed(timeline, false)
  }

  private fun setForegroundModeInternal(foregroundMode: Boolean, atomicBoolean: AtomicBoolean?) {
    this.foregroundMode = foregroundMode
    if (!foregroundMode) {
      for (renderer in renderers) {
        if (!isRendererEnabled(renderer)) {
          renderer.reset()
        }
      }
    }
    atomicBoolean?.set(true)
  }

  private fun sendMessageInternal(message: PlayerMessage) {
    if (message.positionMs == C.TIME_UNSET) {
      sendMessageToTarget(message)
    } else if (playbackInfo.timeline.isEmpty) {
      pendingMessages.add(PendingMessageInfo(message))
    } else {
      val pendingMessageInfo = PendingMessageInfo(message)
      if (resolvePendingMessagePosition(pendingMessageInfo, playbackInfo.timeline, playbackInfo.timeline, repeatMode, shuffleModeEnabled, window, period)) {
        pendingMessages.add(pendingMessageInfo)
        pendingMessages.sort()
      } else {
        message.markAsProcessed(false)
      }
    }
  }

  private fun sendMessageToTarget(message: PlayerMessage) {
    if (message.looper == playbackLooper) {
      deliverMessage(message)
      if (playbackInfo.playbackState == Player.STATE_READY || playbackInfo.playbackState == Player.STATE_BUFFERING) {
        handler.sendEmptyMessage(MSG_DO_SOME_WORK)
      }
    } else {
      handler.obtainMessage(MSG_SEND_MESSAGE_TO_TARGET_THREAD, message).sendToTarget()
    }
  }

  private fun sendMessageToTargetThread(message: PlayerMessage) {
    val messageLooper = message.looper
    if (!messageLooper.thread.isAlive) {
      Log.w(TAG, "Ignoring message sent to dead thread.")
      message.markAsProcessed(false)
      return
    }
    clock.createHandler(messageLooper, null).post {
      try {
        deliverMessage(message)
      } catch (e: ExoPlaybackException) {
        Log.e(TAG, "Unexpected error delivering message on external thread.", e)
        throw RuntimeException(e)
      }
    }
  }

  private fun deliverMessage(message: PlayerMessage) {
    if (message.isCanceled) {
      return
    }
    try {
      message.target.handleMessage(message.type, message.payload)
    } finally {
      message.markAsProcessed(true)
    }
  }

  private fun handlePlaybackParameters(playbackParameters: PlaybackParameters, ackCommand: Boolean) {
    playbackInfo = playbackInfo.copyWithPlaybackParameters(playbackParameters)
  }

  private fun maybeNotifyPlaybackInfoChanged() {
    if (playbackInfoUpdate.hasPendingChange) {
      playbackInfoUpdateListener.onPlaybackInfoUpdate(playbackInfoUpdate)
      playbackInfoUpdate = PlaybackInfoUpdate(playbackInfo)
    }
  }

  private fun setState(@Player.State state: Int) {
    if (playbackInfo.playbackState != state) {
      playbackInfo = playbackInfo.copyWithPlaybackState(state)
    }
  }

  private fun copyWithNewPosition(
      mediaPeriodId: MediaPeriodId,
      positionUs: Long,
      requestedContentPositionUs: Long,
      discontinuityStartPositionUs: Long,
      sendPositionDiscontinuity: Boolean
  ): PlaybackInfo {
    deliverPendingMessageAtStartPositionRequired = deliverPendingMessageAtStartPositionRequired || positionUs != playbackInfo.positionUs || mediaPeriodId != playbackInfo.periodId
    resetPendingPauseAtEndOfPeriod()
    val trackGroups = if (playbackInfo.periodId != mediaPeriodId) TrackGroupArray.EMPTY else playbackInfo.trackGroups
    val trackSelectorResult = if (playbackInfo.periodId != mediaPeriodId) emptyTrackSelectorResult else playbackInfo.trackSelectorResult
    var newPlaybackInfo = playbackInfo.copyWithNewPosition(mediaPeriodId, positionUs, requestedContentPositionUs, discontinuityStartPositionUs, getTotalBufferedDurationUs(), trackGroups, trackSelectorResult, ImmutableList.of())
    if (sendPositionDiscontinuity) {
      playbackInfoUpdate.setPositionDiscontinuity(Player.DISCONTINUITY_REASON_SEEK)
    }
    return newPlaybackInfo
  }

  private fun resetPendingPauseAtEndOfPeriod() {
    val playingPeriodHolder = queue.playingPeriod
    pendingPauseAtEndOfPeriod = playingPeriodHolder != null && playingPeriodHolder.info.isFinal && pauseAtEndOfWindow
  }

  private fun isRendererEnabled(renderer: Renderer): Boolean = renderer.getState() != Renderer.STATE_DISABLED

  private fun ensureStopped(renderer: Renderer) {
    if (renderer.getState() == Renderer.STATE_STARTED) {
      renderer.stop()
    }
  }

  private fun disableRenderer(renderer: Renderer) {
    if (!isRendererEnabled(renderer)) {
      return
    }
    mediaClock.onRendererDisabled(renderer)
    ensureStopped(renderer)
    renderer.disable()
    enabledRendererCount--
  }

  private fun hasReadingPeriodFinished(renderer: Renderer): Boolean {
    val readingPeriodHolder = queue.readingPeriod
    return readingPeriodHolder == null || readingPeriodHolder.next != null && readingPeriodHolder.next!!.prepared && renderer.hasReadStreamToEnd()
  }

  private fun shouldPlayWhenReady(): Boolean {
    return playbackInfo.playWhenReady && playbackInfo.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
  }

  private fun shouldTransitionToReady(renderersReadyOrEnded: Boolean): Boolean {
    if (enabledRendererCount == 0) {
      return isTimelineReady
    }
    if (!renderersReadyOrEnded) {
      return false
    }
    if (!playbackInfo.isLoading) {
      return true
    }
    val loadingPeriodHolder = queue.loadingPeriod
    val isBuffered = loadingPeriodHolder != null && loadingPeriodHolder.isFullyBuffered || loadControl.shouldStartPlayback(getTotalBufferedDurationUs(), mediaClock.getPlaybackParameters()!!.speed, isRebuffering, livePlaybackSpeedControl.getTargetLiveOffsetUs(playbackInfo.timeline, playbackInfo.periodId, playbackInfo.positionUs))
    return isBuffered
  }

  private val isTimelineReady: Boolean
    get() {
      val playingPeriodHolder = queue.playingPeriod
      val playingPeriodDurationUs = playingPeriodHolder?.info?.durationUs ?: C.TIME_UNSET
      return playingPeriodHolder != null && playingPeriodHolder.prepared && (playingPeriodDurationUs == C.TIME_UNSET || playbackInfo.positionUs < playingPeriodDurationUs || !shouldPlayWhenReady())
    }

  private fun getTotalBufferedDurationUs(): Long {
    return getTotalBufferedDurationUs(playbackInfo.bufferedPositionUs)
  }

  private fun getTotalBufferedDurationUs(bufferedPositionUs: Long): Long {
    val loadingPeriodHolder = queue.loadingPeriod ?: return 0
    val bufferedDurationUs = bufferedPositionUs - loadingPeriodHolder.toPeriodTime(rendererPositionUs)
    return Math.max(0L, bufferedDurationUs)
  }

  private fun updateLoadControl() {
    val loadingPeriodHolder = queue.loadingPeriod ?: return
    val bufferedDurationUs = loadingPeriodHolder.bufferedPositionUs - loadingPeriodHolder.toPeriodTime(rendererPositionUs)
    val continueLoading = loadControl.shouldContinueLoading(loadingPeriodHolder.toPeriodTime(rendererPositionUs), bufferedDurationUs, mediaClock.getPlaybackParameters()!!.speed)
    if (continueLoading) {
      loadingPeriodHolder.continueLoading(rendererPositionUs)
    }
  }

  private fun handleLoadingMediaPeriodChanged(loadingTrackSelectionChanged: Boolean) {
    val loadingPeriodHolder = queue.loadingPeriod
    val loadingMediaPeriodId = loadingPeriodHolder?.info?.id ?: PlaybackInfo.getDummyPeriodForEmptyTimeline()
    val loadingBufferedPositionUs = loadingPeriodHolder?.bufferedPositionUs ?: 0
    playbackInfo = playbackInfo.copyWithLoadingMediaPeriodId(loadingMediaPeriodId)
    playbackInfo.bufferedPositionUs = loadingBufferedPositionUs
    playbackInfo.totalBufferedDurationUs = getTotalBufferedDurationUs()
  }

  private fun maybeThrowSourceInfoRefreshError() {
    queue.loadingPeriod?.mediaPeriod?.maybeThrowPrepareError()
  }

  private fun maybeTriggerPendingMessages(oldPeriodPositionUs: Long, newPeriodPositionUs: Long) {
    if (pendingMessages.isEmpty() || playbackInfo.periodId.isAd) {
      return
    }
    if (deliverPendingMessageAtStartPositionRequired) {
      deliverPendingMessageAtStartPositionRequired = false
    }
  }

  private companion object {
    private const val TAG = "ExoPlayerImplInternal"

    private const val MSG_PREPARE = 0
    private const val MSG_SET_PLAY_WHEN_READY = 1
    private const val MSG_DO_SOME_WORK = 2
    private const val MSG_SEEK_TO = 3
    private const val MSG_SET_PLAYBACK_PARAMETERS = 4
    private const val MSG_SET_SEEK_PARAMETERS = 5
    private const val MSG_STOP = 6
    private const val MSG_RELEASE = 7
    private const val MSG_PERIOD_PREPARED = 8
    private const val MSG_SOURCE_CONTINUE_LOADING_REQUESTED = 9
    private const val MSG_TRACK_SELECTION_INVALIDATED = 10
    private const val MSG_SET_REPEAT_MODE = 11
    private const val MSG_SET_SHUFFLE_ENABLED = 12
    private const val MSG_SET_FOREGROUND_MODE = 13
    private const val MSG_SEND_MESSAGE = 14
    private const val MSG_SEND_MESSAGE_TO_TARGET_THREAD = 15
    private const val MSG_PLAYBACK_PARAMETERS_CHANGED_INTERNAL = 16
    private const val MSG_SET_MEDIA_SOURCES = 17
    private const val MSG_ADD_MEDIA_SOURCES = 18
    private const val MSG_MOVE_MEDIA_SOURCES = 19
    private const val MSG_REMOVE_MEDIA_SOURCES = 20
    private const val MSG_SET_SHUFFLE_ORDER = 21
    private const val MSG_PLAYLIST_UPDATE_REQUESTED = 22
    private const val MSG_SET_PAUSE_AT_END_OF_WINDOW = 23
    private const val MSG_SET_OFFLOAD_SCHEDULING_ENABLED = 24
    private const val MSG_ATTEMPT_RENDERER_ERROR_RECOVERY = 25

    private const val ACTIVE_INTERVAL_MS = 10

    private fun waitUninterruptibly(atomicBoolean: AtomicBoolean, timeoutMs: Long): Boolean {
      synchronized(atomicBoolean) {
        val startTimeMs = SystemClock.elapsedRealtime()
        var timeRemainingMs = timeoutMs
        var interrupted = false
        while (!atomicBoolean.get() && timeRemainingMs > 0) {
          try {
            @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
            (atomicBoolean as java.lang.Object).wait(timeRemainingMs)
          } catch (e: InterruptedException) {
            interrupted = true
          }
          timeRemainingMs = timeoutMs - (SystemClock.elapsedRealtime() - startTimeMs)
        }
        if (interrupted) {
          Thread.currentThread().interrupt()
        }
        return atomicBoolean.get()
      }
    }

    private fun resolveSeekPosition(
        timeline: Timeline,
        seekPosition: SeekPosition,
        trySubsequentIfNotFound: Boolean
    ): Pair<MediaPeriodId, Long>? {
      if (timeline.isEmpty) {
        return null
      }
      var windowIndex = seekPosition.windowIndex
      if (windowIndex < 0 || windowIndex >= timeline.windowCount) {
        return null
      }
      val periodPosition = timeline.getPeriodPositionUs(Timeline.Window(), Timeline.Period(), windowIndex, Util.msToUs(seekPosition.positionMs))
      return if (periodPosition != null) Pair(periodPosition.first as MediaPeriodId, periodPosition.second) else null
    }

    private fun resolveMediaSourceListTimelineInfo(
        timeline: Timeline,
        playbackInfo: PlaybackInfo,
        pendingInitialSeekPosition: SeekPosition?,
        queue: MediaPeriodQueue,
        repeatMode: Int,
        shuffleModeEnabled: Boolean,
        window: Timeline.Window,
        period: Timeline.Period
    ): PositionUpdateInfo {
      if (timeline.isEmpty) {
        return PositionUpdateInfo(PlaybackInfo.getDummyPeriodForEmptyTimeline(), 0, C.TIME_UNSET, false)
      }
      var periodId = playbackInfo.periodId
      var startPositionUs = playbackInfo.positionUs
      var requestedContentPositionUs = playbackInfo.requestedContentPositionUs
      var forceDiscontinuity = false
      if (pendingInitialSeekPosition != null) {
        val periodPosition = resolveSeekPosition(timeline, pendingInitialSeekPosition, true)
        if (periodPosition != null) {
          periodId = periodPosition.first
          startPositionUs = periodPosition.second
          requestedContentPositionUs = startPositionUs
          forceDiscontinuity = true
        }
      }
      return PositionUpdateInfo(periodId, startPositionUs, requestedContentPositionUs, forceDiscontinuity)
    }

    private fun resolvePendingMessagePosition(
        pendingMessageInfo: PendingMessageInfo,
        newTimeline: Timeline,
        oldTimeline: Timeline,
        repeatMode: Int,
        shuffleModeEnabled: Boolean,
        window: Timeline.Window,
        period: Timeline.Period
    ): Boolean {
      return true
    }
  }

  private class SeekPosition(val timeline: Timeline, val windowIndex: Int, val positionMs: Long)

  private class MediaSourceListUpdateMessage(
      val mediaSourceHolders: List<MediaSourceList.MediaSourceHolder>,
      val shuffleOrder: ShuffleOrder,
      val windowIndex: Int,
      val positionUs: Long
  )

  private class MoveMediaItemsMessage(
      val fromIndex: Int,
      val toIndex: Int,
      val newFromIndex: Int,
      val shuffleOrder: ShuffleOrder
  )

  private class PositionUpdateInfo(
      val periodId: MediaPeriodId,
      val startPositionUs: Long,
      val requestedContentPositionUs: Long,
      val forceDiscontinuity: Boolean
  )

  private class PendingMessageInfo(val message: PlayerMessage) : Comparable<PendingMessageInfo> {
    var resolvedPeriodIndex = 0
    var resolvedPeriodTimeUs = 0L
    var resolvedPeriodUid: Any? = null

    override fun compareTo(other: PendingMessageInfo): Int {
      if ((resolvedPeriodUid == null) != (other.resolvedPeriodUid == null)) {
        return if (resolvedPeriodUid != null) -1 else 1
      }
      if (resolvedPeriodUid == null) {
        return 0
      }
      val comparePeriodIndex = resolvedPeriodIndex - other.resolvedPeriodIndex
      if (comparePeriodIndex != 0) {
        return comparePeriodIndex
      }
      return java.lang.Long.compare(resolvedPeriodTimeUs, other.resolvedPeriodTimeUs)
    }
  }
}
