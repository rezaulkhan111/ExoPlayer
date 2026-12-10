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
package com.google.android.exoplayer2.video

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCrypto
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.Message
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import androidx.annotation.CallSuper
import androidx.annotation.DoNotInline
import androidx.annotation.RequiresApi
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.ExoPlaybackException
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.FormatHolder
import com.google.android.exoplayer2.Renderer
import com.google.android.exoplayer2.RendererCapabilities
import com.google.android.exoplayer2.RendererCapabilities.Companion.ADAPTIVE_NOT_SEAMLESS
import com.google.android.exoplayer2.RendererCapabilities.Companion.ADAPTIVE_SEAMLESS
import com.google.android.exoplayer2.RendererCapabilities.Companion.DECODER_SUPPORT_FALLBACK
import com.google.android.exoplayer2.RendererCapabilities.Companion.DECODER_SUPPORT_FALLBACK_MIMETYPE
import com.google.android.exoplayer2.RendererCapabilities.Companion.DECODER_SUPPORT_PRIMARY
import com.google.android.exoplayer2.RendererCapabilities.Companion.HARDWARE_ACCELERATION_NOT_SUPPORTED
import com.google.android.exoplayer2.RendererCapabilities.Companion.HARDWARE_ACCELERATION_SUPPORTED
import com.google.android.exoplayer2.RendererCapabilities.Companion.TUNNELING_NOT_SUPPORTED
import com.google.android.exoplayer2.RendererCapabilities.Companion.TUNNELING_SUPPORTED
import com.google.android.exoplayer2.decoder.DecoderInputBuffer
import com.google.android.exoplayer2.decoder.DecoderReuseEvaluation
import com.google.android.exoplayer2.decoder.DecoderReuseEvaluation.Companion.DISCARD_REASON_MAX_INPUT_SIZE_EXCEEDED
import com.google.android.exoplayer2.decoder.DecoderReuseEvaluation.Companion.DISCARD_REASON_VIDEO_MAX_RESOLUTION_EXCEEDED
import com.google.android.exoplayer2.decoder.DecoderReuseEvaluation.Companion.REUSE_RESULT_NO
import com.google.android.exoplayer2.drm.DrmInitData
import com.google.android.exoplayer2.mediacodec.MediaCodecAdapter
import com.google.android.exoplayer2.mediacodec.MediaCodecDecoderException
import com.google.android.exoplayer2.mediacodec.MediaCodecInfo
import com.google.android.exoplayer2.mediacodec.MediaCodecRenderer
import com.google.android.exoplayer2.mediacodec.MediaCodecSelector
import com.google.android.exoplayer2.mediacodec.MediaCodecUtil
import com.google.android.exoplayer2.mediacodec.MediaCodecUtil.DecoderQueryException
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Assertions.checkState
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.MediaFormatUtil
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.util.TraceUtil
import com.google.android.exoplayer2.util.Util
import com.google.android.exoplayer2.video.VideoRendererEventListener.EventDispatcher
import com.google.common.collect.ImmutableList
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * Decodes and renders video using [MediaCodec].
 *
 * <p>This renderer accepts the following messages sent via [ExoPlayer.createMessage]
 * on the playback thread:
 *
 * <ul>
 *   <li>Message with type [Renderer.MSG_SET_VIDEO_OUTPUT] to set the output. The message payload
 *       should be the target [Surface], or null to clear the output. Other non-null payloads
 *       have the effect of clearing the output.
 *   <li>Message with type [Renderer.MSG_SET_SCALING_MODE] to set the video scaling mode. The message
 *       payload should be one of the integer scaling modes in [C.VideoScalingMode]. Note that
 *       the scaling mode only applies if the [Surface] targeted by this renderer is owned by
 *       a [android.view.SurfaceView].
 *   <li>Message with type [Renderer.MSG_SET_CHANGE_FRAME_RATE_STRATEGY] to set the strategy used to
 *       call [Surface.setFrameRate].
 *   <li>Message with type [Renderer.MSG_SET_VIDEO_FRAME_METADATA_LISTENER] to set a listener for
 *       metadata associated with frames being rendered. The message payload should be the [ ] or null.
 * </ul>
 */
open class MediaCodecVideoRenderer : MediaCodecRenderer {

  private val context: Context
  private val frameReleaseHelper: VideoFrameReleaseHelper
  private val eventDispatcher: EventDispatcher
  private val allowedJoiningTimeMs: Long
  private val maxDroppedFramesToNotify: Int
  private val deviceNeedsNoPostProcessWorkaround: Boolean

  private var codecMaxValues: CodecMaxValues? = null
  private var codecNeedsSetOutputSurfaceWorkaround: Boolean = false
  private var codecHandlesHdr10PlusOutOfBandMetadata: Boolean = false

  private var surface: Surface? = null
  private var placeholderSurface: PlaceholderSurface? = null
  private var haveReportedFirstFrameRenderedForCurrentSurface: Boolean = false
  @C.VideoScalingMode private var scalingMode: Int = C.VIDEO_SCALING_MODE_DEFAULT
  private var renderedFirstFrameAfterReset: Boolean = false
  private var mayRenderFirstFrameAfterEnableIfNotStarted: Boolean = false
  private var renderedFirstFrameAfterEnable: Boolean = false
  private var initialPositionUs: Long = C.TIME_UNSET
  private var joiningDeadlineMs: Long = C.TIME_UNSET
  private var droppedFrameAccumulationStartTimeMs: Long = 0
  private var droppedFrames: Int = 0
  private var consecutiveDroppedFrameCount: Int = 0
  private var buffersInCodecCount: Int = 0
  private var lastBufferPresentationTimeUs: Long = C.TIME_UNSET
  private var lastRenderRealtimeUs: Long = 0
  private var totalVideoFrameProcessingOffsetUs: Long = 0
  private var videoFrameProcessingOffsetCount: Int = 0

  private var currentWidth: Int = Format.NO_VALUE
  private var currentHeight: Int = Format.NO_VALUE
  private var currentUnappliedRotationDegrees: Int = 0
  private var currentPixelWidthHeightRatio: Float = Format.NO_VALUE.toFloat()
  private var reportedVideoSize: VideoSize? = null

  private var tunneling: Boolean = false
  private var tunnelingAudioSessionId: Int = C.AUDIO_SESSION_ID_UNSET
  /* package */ internal var tunnelingOnFrameRenderedListener: OnFrameRenderedListenerV23? = null
  private var frameMetadataListener: VideoFrameMetadataListener? = null

  /**
   * @param context A context.
   * @param mediaCodecSelector A decoder selector.
   */
  constructor(context: Context, mediaCodecSelector: MediaCodecSelector) : this(
    context, mediaCodecSelector, 0
  )

  /**
   * @param context A context.
   * @param mediaCodecSelector A decoder selector.
   * @param allowedJoiningTimeMs The maximum duration in milliseconds for which this video renderer
   *     can attempt to seamlessly join an ongoing playback.
   */
  constructor(
    context: Context,
    mediaCodecSelector: MediaCodecSelector,
    allowedJoiningTimeMs: Long
  ) : this(
    context,
    mediaCodecSelector,
    allowedJoiningTimeMs,
    /* eventHandler= */ null,
    /* eventListener= */ null,
    /* maxDroppedFramesToNotify= */ 0
  )

  /**
   * @param context A context.
   * @param mediaCodecSelector A decoder selector.
   * @param allowedJoiningTimeMs The maximum duration in milliseconds for which this video renderer
   *     can attempt to seamlessly join an ongoing playback.
   * @param eventHandler A handler to use when delivering events to `eventListener`. May be
   *     null if delivery of events is not required.
   * @param eventListener A listener of events. May be null if delivery of events is not required.
   * @param maxDroppedFramesToNotify The maximum number of frames that can be dropped between
   *     invocations of [VideoRendererEventListener.onDroppedFrames].
   */
  constructor(
    context: Context,
    mediaCodecSelector: MediaCodecSelector,
    allowedJoiningTimeMs: Long,
    eventHandler: Handler?,
    eventListener: VideoRendererEventListener?,
    maxDroppedFramesToNotify: Int
  ) : this(
    context,
    MediaCodecAdapter.Factory.DEFAULT,
    mediaCodecSelector,
    allowedJoiningTimeMs,
    /* enableDecoderFallback= */ false,
    eventHandler,
    eventListener,
    maxDroppedFramesToNotify,
    /* assumedMinimumCodecOperatingRate= */ 30f
  )

  /**
   * @param context A context.
   * @param mediaCodecSelector A decoder selector.
   * @param allowedJoiningTimeMs The maximum duration in milliseconds for which this video renderer
   *     can attempt to seamlessly join an ongoing playback.
   * @param enableDecoderFallback Whether to enable fallback to lower-priority decoders if decoder
   *     initialization fails. This may result in using a decoder that is slower/less efficient than
   *     the primary decoder.
   * @param eventHandler A handler to use when delivering events to `eventListener`. May be
   *     null if delivery of events is not required.
   * @param eventListener A listener of events. May be null if delivery of events is not required.
   * @param maxDroppedFramesToNotify The maximum number of frames that can be dropped between
   *     invocations of [VideoRendererEventListener.onDroppedFrames].
   */
  constructor(
    context: Context,
    mediaCodecSelector: MediaCodecSelector,
    allowedJoiningTimeMs: Long,
    enableDecoderFallback: Boolean,
    eventHandler: Handler?,
    eventListener: VideoRendererEventListener?,
    maxDroppedFramesToNotify: Int
  ) : this(
    context,
    MediaCodecAdapter.Factory.DEFAULT,
    mediaCodecSelector,
    allowedJoiningTimeMs,
    enableDecoderFallback,
    eventHandler,
    eventListener,
    maxDroppedFramesToNotify,
    /* assumedMinimumCodecOperatingRate= */ 30f
  )

  /**
   * @param context A context.
   * @param codecAdapterFactory The [MediaCodecAdapter.Factory] used to create [MediaCodecAdapter] instances.
   * @param mediaCodecSelector A decoder selector.
   * @param allowedJoiningTimeMs The maximum duration in milliseconds for which this video renderer
   *     can attempt to seamlessly join an ongoing playback.
   * @param enableDecoderFallback Whether to enable fallback to lower-priority decoders if decoder
   *     initialization fails. This may result in using a decoder that is slower/less efficient than
   *     the primary decoder.
   * @param eventHandler A handler to use when delivering events to `eventListener`. May be
   *     null if delivery of events is not required.
   * @param eventListener A listener of events. May be null if delivery of events is not required.
   * @param maxDroppedFramesToNotify The maximum number of frames that can be dropped between
   *     invocations of [VideoRendererEventListener.onDroppedFrames].
   */
  constructor(
    context: Context,
    codecAdapterFactory: MediaCodecAdapter.Factory,
    mediaCodecSelector: MediaCodecSelector,
    allowedJoiningTimeMs: Long,
    enableDecoderFallback: Boolean,
    eventHandler: Handler?,
    eventListener: VideoRendererEventListener?,
    maxDroppedFramesToNotify: Int
  ) : this(
    context,
    codecAdapterFactory,
    mediaCodecSelector,
    allowedJoiningTimeMs,
    enableDecoderFallback,
    eventHandler,
    eventListener,
    maxDroppedFramesToNotify,
    /* assumedMinimumCodecOperatingRate= */ 30f
  )

  /**
   * Creates a new instance.
   *
   * @param context A context.
   * @param codecAdapterFactory The [MediaCodecAdapter.Factory] used to create [MediaCodecAdapter] instances.
   * @param mediaCodecSelector A decoder selector.
   * @param allowedJoiningTimeMs The maximum duration in milliseconds for which this video renderer
   *     can attempt to seamlessly join an ongoing playback.
   * @param enableDecoderFallback Whether to enable fallback to lower-priority decoders if decoder
   *     initialization fails. This may result in using a decoder that is slower/less efficient than
   *     the primary decoder.
   * @param eventHandler A handler to use when delivering events to `eventListener`. May be
   *     null if delivery of events is not required.
   * @param eventListener A listener of events. May be null if delivery of events is not required.
   * @param maxDroppedFramesToNotify The maximum number of frames that can be dropped between
   *     invocations of [VideoRendererEventListener.onDroppedFrames].
   * @param assumedMinimumCodecOperatingRate A codec operating rate that all codecs instantiated by
   *     this renderer are assumed to meet implicitly (i.e. without the operating rate being set
   *     explicitly using [MediaFormat.KEY_OPERATING_RATE]).
   */
  constructor(
    context: Context,
    codecAdapterFactory: MediaCodecAdapter.Factory,
    mediaCodecSelector: MediaCodecSelector,
    allowedJoiningTimeMs: Long,
    enableDecoderFallback: Boolean,
    eventHandler: Handler?,
    eventListener: VideoRendererEventListener?,
    maxDroppedFramesToNotify: Int,
    assumedMinimumCodecOperatingRate: Float
  ) : super(
    C.TRACK_TYPE_VIDEO,
    codecAdapterFactory,
    mediaCodecSelector,
    enableDecoderFallback,
    assumedMinimumCodecOperatingRate
  ) {
    this.allowedJoiningTimeMs = allowedJoiningTimeMs
    this.maxDroppedFramesToNotify = maxDroppedFramesToNotify
    this.context = context.applicationContext
    frameReleaseHelper = VideoFrameReleaseHelper(this.context)
    eventDispatcher = EventDispatcher(eventHandler, eventListener)
    deviceNeedsNoPostProcessWorkaround = deviceNeedsNoPostProcessWorkaround()
    joiningDeadlineMs = C.TIME_UNSET
    currentWidth = Format.NO_VALUE
    currentHeight = Format.NO_VALUE
    currentPixelWidthHeightRatio = Format.NO_VALUE.toFloat()
    scalingMode = C.VIDEO_SCALING_MODE_DEFAULT
    tunnelingAudioSessionId = C.AUDIO_SESSION_ID_UNSET
    clearReportedVideoSize()
  }

  override fun getName(): String {
    return TAG
  }

  @SuppressLint("NewApi")
  @Throws(DecoderQueryException::class)
  override fun supportsFormat(
    mediaCodecSelector: MediaCodecSelector,
    format: Format
  ): Int {
    val mimeType = format.sampleMimeType
    if (!MimeTypes.isVideo(mimeType)) {
      return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
    }
    val drmInitData = format.drmInitData
    // Assume encrypted content requires secure decoders.
    val requiresSecureDecryption = drmInitData != null
    var decoderInfos = getDecoderInfosForFormat(
      context,
      mediaCodecSelector,
      format,
      requiresSecureDecryption,
      /* requiresTunnelingDecoder= */ false
    )
    if (requiresSecureDecryption && decoderInfos.isEmpty()) {
      // No secure decoders are available. Fall back to non-secure decoders.
      decoderInfos = getDecoderInfosForFormat(
        context,
        mediaCodecSelector,
        format,
        /* requiresSecureDecoder= */ false,
        /* requiresTunnelingDecoder= */ false
      )
    }
    if (decoderInfos.isEmpty()) {
      return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
    }
    if (!supportsFormatDrm(format)) {
      return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_DRM)
    }
    // Check whether the first decoder supports the format. This is the preferred decoder for the
    // format's MIME type, according to the MediaCodecSelector.
    var decoderInfo = decoderInfos[0]
    var isFormatSupported = decoderInfo.isFormatSupported(format)
    var isPreferredDecoder = true
    if (!isFormatSupported) {
      // Check whether any of the other decoders support the format.
      for (i in 1 until decoderInfos.size) {
        val otherDecoderInfo = decoderInfos[i]
        if (otherDecoderInfo.isFormatSupported(format)) {
          decoderInfo = otherDecoderInfo
          isFormatSupported = true
          isPreferredDecoder = false
          break
        }
      }
    }
    val formatSupport = if (isFormatSupported) C.FORMAT_HANDLED else C.FORMAT_EXCEEDS_CAPABILITIES
    val adaptiveSupport =
      if (decoderInfo.isSeamlessAdaptationSupported(format)) {
        ADAPTIVE_SEAMLESS
      } else {
        ADAPTIVE_NOT_SEAMLESS
      }
    val hardwareAccelerationSupport =
      if (decoderInfo.hardwareAccelerated) {
        HARDWARE_ACCELERATION_SUPPORTED
      } else {
        HARDWARE_ACCELERATION_NOT_SUPPORTED
      }
    var decoderSupport =
      if (isPreferredDecoder) DECODER_SUPPORT_PRIMARY else DECODER_SUPPORT_FALLBACK

    if (Util.SDK_INT >= 26 &&
      MimeTypes.VIDEO_DOLBY_VISION == format.sampleMimeType &&
      !Api26.doesDisplaySupportDolbyVision(context)
    ) {
      decoderSupport = DECODER_SUPPORT_FALLBACK_MIMETYPE
    }

    var tunnelingSupport = TUNNELING_NOT_SUPPORTED
    if (isFormatSupported) {
      val tunnelingDecoderInfos = getDecoderInfosForFormat(
        context,
        mediaCodecSelector,
        format,
        requiresSecureDecryption,
        /* requiresTunnelingDecoder= */ true
      )
      if (tunnelingDecoderInfos.isNotEmpty()) {
        val tunnelingDecoderInfo =
          MediaCodecUtil.getDecoderInfosSortedByFormatSupport(tunnelingDecoderInfos, format)[0]
        if (tunnelingDecoderInfo.isFormatSupported(format) &&
          tunnelingDecoderInfo.isSeamlessAdaptationSupported(format)
        ) {
          tunnelingSupport = TUNNELING_SUPPORTED
        }
      }
    }

    return RendererCapabilities.create(
      formatSupport,
      adaptiveSupport,
      tunnelingSupport,
      hardwareAccelerationSupport,
      decoderSupport
    )
  }

  @Throws(DecoderQueryException::class)
  override fun getDecoderInfos(
    mediaCodecSelector: MediaCodecSelector,
    format: Format,
    requiresSecureDecoder: Boolean
  ): List<MediaCodecInfo> {
    return MediaCodecUtil.getDecoderInfosSortedByFormatSupport(
      getDecoderInfosForFormat(context, mediaCodecSelector, format, requiresSecureDecoder, tunneling),
      format
    )
  }

  @Throws(ExoPlaybackException::class)
  override fun onEnabled(joining: Boolean, mayRenderStartOfStream: Boolean) {
    super.onEnabled(joining, mayRenderStartOfStream)
    val tunneling = getConfiguration().tunneling
    checkState(!tunneling || tunnelingAudioSessionId != C.AUDIO_SESSION_ID_UNSET)
    if (this.tunneling != tunneling) {
      this.tunneling = tunneling
      releaseCodec()
    }
    eventDispatcher.enabled(decoderCounters)
    mayRenderFirstFrameAfterEnableIfNotStarted = mayRenderStartOfStream
    renderedFirstFrameAfterEnable = false
  }

  @Throws(ExoPlaybackException::class)
  override fun onPositionReset(positionUs: Long, joining: Boolean) {
    super.onPositionReset(positionUs, joining)
    clearRenderedFirstFrame()
    frameReleaseHelper.onPositionReset()
    lastBufferPresentationTimeUs = C.TIME_UNSET
    initialPositionUs = C.TIME_UNSET
    consecutiveDroppedFrameCount = 0
    if (joining) {
      setJoiningDeadlineMs()
    } else {
      joiningDeadlineMs = C.TIME_UNSET
    }
  }

  override fun isReady(): Boolean {
    if (super.isReady() &&
      (renderedFirstFrameAfterReset ||
        (placeholderSurface != null && surface == placeholderSurface) ||
        getCodec() == null ||
        tunneling)
    ) {
      // Ready. If we were joining then we've now joined, so clear the joining deadline.
      joiningDeadlineMs = C.TIME_UNSET
      return true
    } else if (joiningDeadlineMs == C.TIME_UNSET) {
      // Not joining.
      return false
    } else if (SystemClock.elapsedRealtime() < joiningDeadlineMs) {
      // Joining and still within the joining deadline.
      return true
    } else {
      // The joining deadline has been exceeded. Give up and clear the deadline.
      joiningDeadlineMs = C.TIME_UNSET
      return false
    }
  }

  override fun onStarted() {
    super.onStarted()
    droppedFrames = 0
    droppedFrameAccumulationStartTimeMs = SystemClock.elapsedRealtime()
    lastRenderRealtimeUs = SystemClock.elapsedRealtime() * 1000
    totalVideoFrameProcessingOffsetUs = 0
    videoFrameProcessingOffsetCount = 0
    frameReleaseHelper.onStarted()
  }

  override fun onStopped() {
    joiningDeadlineMs = C.TIME_UNSET
    maybeNotifyDroppedFrames()
    maybeNotifyVideoFrameProcessingOffset()
    frameReleaseHelper.onStopped()
    super.onStopped()
  }

  override fun onDisabled() {
    clearReportedVideoSize()
    clearRenderedFirstFrame()
    haveReportedFirstFrameRenderedForCurrentSurface = false
    tunnelingOnFrameRenderedListener = null
    try {
      super.onDisabled()
    } finally {
      eventDispatcher.disabled(decoderCounters)
    }
  }

  override fun onReset() {
    try {
      super.onReset()
    } finally {
      if (placeholderSurface != null) {
        releasePlaceholderSurface()
      }
    }
  }

  @Throws(ExoPlaybackException::class)
  override fun handleMessage(messageType: Int, message: Any?) {
    when (messageType) {
      Renderer.MSG_SET_VIDEO_OUTPUT -> setOutput(message)
      Renderer.MSG_SET_SCALING_MODE -> {
        scalingMode = message as Int
        val codec = getCodec()
        if (codec != null) {
          codec.setVideoScalingMode(scalingMode)
        }
      }
      Renderer.MSG_SET_CHANGE_FRAME_RATE_STRATEGY -> {
        frameReleaseHelper.setChangeFrameRateStrategy(message as Int)
      }
      Renderer.MSG_SET_VIDEO_FRAME_METADATA_LISTENER -> {
        frameMetadataListener = message as VideoFrameMetadataListener?
      }
      Renderer.MSG_SET_AUDIO_SESSION_ID -> {
        val tunnelingAudioSessionId = message as Int
        if (this.tunnelingAudioSessionId != tunnelingAudioSessionId) {
          this.tunnelingAudioSessionId = tunnelingAudioSessionId
          if (tunneling) {
            releaseCodec()
          }
        }
      }
      else -> super.handleMessage(messageType, message)
    }
  }

  @Throws(ExoPlaybackException::class)
  private fun setOutput(output: Any?) {
    // Handle unsupported (i.e., non-Surface) outputs by clearing the surface.
    var surface = if (output is Surface) output else null

    if (surface == null) {
      // Use a placeholder surface if possible.
      if (placeholderSurface != null) {
        surface = placeholderSurface
      } else {
        val codecInfo = getCodecInfo()
        if (codecInfo != null && shouldUsePlaceholderSurface(codecInfo)) {
          placeholderSurface = PlaceholderSurface.newInstanceV17(context, codecInfo.secure)
          surface = placeholderSurface
        }
      }
    }

    // We only need to update the codec if the surface has changed.
    if (this.surface != surface) {
      this.surface = surface
      frameReleaseHelper.onSurfaceChanged(surface)
      haveReportedFirstFrameRenderedForCurrentSurface = false

      val state = getState()
      val codec = getCodec()
      if (codec != null) {
        if (Util.SDK_INT >= 23 && surface != null && !codecNeedsSetOutputSurfaceWorkaround) {
          setOutputSurfaceV23(codec, surface)
        } else {
          releaseCodec()
          maybeInitCodecOrBypass()
        }
      }
      if (surface != null && surface != placeholderSurface) {
        // If we know the video size, report it again immediately.
        maybeRenotifyVideoSizeChanged()
        // We haven't rendered to the new surface yet.
        clearRenderedFirstFrame()
        if (state == Renderer.STATE_STARTED) {
          setJoiningDeadlineMs()
        }
      } else {
        // The surface has been removed.
        clearReportedVideoSize()
        clearRenderedFirstFrame()
      }
    } else if (surface != null && surface != placeholderSurface) {
      // The surface is set and unchanged. If we know the video size and/or have already rendered to
      // the surface, report these again immediately.
      maybeRenotifyVideoSizeChanged()
      maybeRenotifyRenderedFirstFrame()
    }
  }

  override fun shouldInitCodec(codecInfo: MediaCodecInfo): Boolean {
    return surface != null || shouldUsePlaceholderSurface(codecInfo)
  }

  override fun getCodecNeedsEosPropagation(): Boolean {
    // Since API 23, onFrameRenderedListener allows for detection of the renderer EOS.
    return tunneling && Util.SDK_INT < 23
  }

  override fun getMediaCodecConfiguration(
    codecInfo: MediaCodecInfo,
    format: Format,
    crypto: MediaCrypto?,
    codecOperatingRate: Float
  ): MediaCodecAdapter.Configuration {
    val currentPlaceholderSurface = placeholderSurface
    if (currentPlaceholderSurface != null && currentPlaceholderSurface.secure != codecInfo.secure) {
      // We can't re-use the current DummySurface instance with the new decoder.
      releasePlaceholderSurface()
    }
    val codecMimeType = codecInfo.codecMimeType
    val maxValues = getCodecMaxValues(codecInfo, format, getStreamFormats())
    codecMaxValues = maxValues
    val mediaFormat = getMediaFormat(
      format,
      codecMimeType,
      maxValues,
      codecOperatingRate,
      deviceNeedsNoPostProcessWorkaround,
      if (tunneling) tunnelingAudioSessionId else C.AUDIO_SESSION_ID_UNSET
    )
    if (surface == null) {
      if (!shouldUsePlaceholderSurface(codecInfo)) {
        throw IllegalStateException()
      }
      if (placeholderSurface == null) {
        placeholderSurface = PlaceholderSurface.newInstanceV17(context, codecInfo.secure)
      }
      surface = placeholderSurface
    }
    return MediaCodecAdapter.Configuration.createForVideoDecoding(
      codecInfo, mediaFormat, format, surface, crypto
    )
  }

  override fun canReuseCodec(
    codecInfo: MediaCodecInfo,
    oldFormat: Format,
    newFormat: Format
  ): DecoderReuseEvaluation {
    val evaluation = codecInfo.canReuseCodec(oldFormat, newFormat)
    val maxValues = codecMaxValues!!

    var discardReasons = evaluation.discardReasons
    if (newFormat.width > maxValues.width || newFormat.height > maxValues.height) {
      discardReasons = discardReasons or DISCARD_REASON_VIDEO_MAX_RESOLUTION_EXCEEDED
    }
    if (getMaxInputSize(codecInfo, newFormat) > maxValues.inputSize) {
      discardReasons = discardReasons or DISCARD_REASON_MAX_INPUT_SIZE_EXCEEDED
    }

    return DecoderReuseEvaluation(
      codecInfo.name,
      oldFormat,
      newFormat,
      if (discardReasons != 0) REUSE_RESULT_NO else evaluation.result,
      discardReasons
    )
  }

  @CallSuper
  override fun resetCodecStateForFlush() {
    super.resetCodecStateForFlush()
    buffersInCodecCount = 0
  }

  @Throws(ExoPlaybackException::class)
  override fun setPlaybackSpeed(currentPlaybackSpeed: Float, targetPlaybackSpeed: Float) {
    super.setPlaybackSpeed(currentPlaybackSpeed, targetPlaybackSpeed)
    frameReleaseHelper.onPlaybackSpeed(currentPlaybackSpeed)
  }

  override fun getCodecOperatingRateV23(
    targetPlaybackSpeed: Float,
    format: Format,
    streamFormats: Array<out Format>
  ): Float {
    // Use the highest known stream frame-rate up front, to avoid having to reconfigure the codec
    // should an adaptive switch to that stream occur.
    var maxFrameRate = -1f
    for (streamFormat in streamFormats) {
      val streamFrameRate = streamFormat.frameRate
      if (streamFrameRate != Format.NO_VALUE.toFloat()) {
        maxFrameRate = max(maxFrameRate, streamFrameRate)
      }
    }
    return if (maxFrameRate == -1f) CODEC_OPERATING_RATE_UNSET else maxFrameRate * targetPlaybackSpeed
  }

  override fun onCodecInitialized(
    name: String,
    configuration: MediaCodecAdapter.Configuration,
    initializedTimestampMs: Long,
    initializationDurationMs: Long
  ) {
    eventDispatcher.decoderInitialized(name, initializedTimestampMs, initializationDurationMs)
    codecNeedsSetOutputSurfaceWorkaround = codecNeedsSetOutputSurfaceWorkaround(name)
    codecHandlesHdr10PlusOutOfBandMetadata =
      checkNotNull(getCodecInfo())!!.isHdr10PlusOutOfBandMetadataSupported()
    if (Util.SDK_INT >= 23 && tunneling) {
      tunnelingOnFrameRenderedListener = OnFrameRenderedListenerV23(checkNotNull(getCodec())!!)
    }
  }

  override fun onCodecReleased(name: String) {
    eventDispatcher.decoderReleased(name)
  }

  override fun onCodecError(codecError: Exception) {
    Log.e(TAG, "Video codec error", codecError)
    eventDispatcher.videoCodecError(codecError)
  }

  @Throws(ExoPlaybackException::class)
  override fun onInputFormatChanged(formatHolder: FormatHolder): DecoderReuseEvaluation? {
    val evaluation = super.onInputFormatChanged(formatHolder)
    eventDispatcher.inputFormatChanged(formatHolder.format!!, evaluation)
    return evaluation
  }

  @CallSuper
  @Throws(ExoPlaybackException::class)
  override fun onQueueInputBuffer(buffer: DecoderInputBuffer) {
    // In tunneling mode the device may do frame rate conversion, so in general we can't keep track
    // of the number of buffers in the codec.
    if (!tunneling) {
      buffersInCodecCount++
    }
    if (Util.SDK_INT < 23 && tunneling) {
      // In tunneled mode before API 23 we don't have a way to know when the buffer is output, so
      // treat it as if it were output immediately.
      onProcessedTunneledBuffer(buffer.timeUs)
    }
  }

  override fun onOutputFormatChanged(format: Format, mediaFormat: MediaFormat?) {
    val codec = getCodec()
    if (codec != null) {
      // Must be applied each time the output format changes.
      codec.setVideoScalingMode(scalingMode)
    }
    if (tunneling) {
      currentWidth = format.width
      currentHeight = format.height
    } else {
      checkNotNull(mediaFormat)
      val hasCrop =
        mediaFormat!!.containsKey(KEY_CROP_RIGHT) &&
          mediaFormat.containsKey(KEY_CROP_LEFT) &&
          mediaFormat.containsKey(KEY_CROP_BOTTOM) &&
          mediaFormat.containsKey(KEY_CROP_TOP)
      currentWidth =
        if (hasCrop) {
          mediaFormat.getInteger(KEY_CROP_RIGHT) - mediaFormat.getInteger(KEY_CROP_LEFT) + 1
        } else {
          mediaFormat.getInteger(MediaFormat.KEY_WIDTH)
        }
      currentHeight =
        if (hasCrop) {
          mediaFormat.getInteger(KEY_CROP_BOTTOM) - mediaFormat.getInteger(KEY_CROP_TOP) + 1
        } else {
          mediaFormat.getInteger(MediaFormat.KEY_HEIGHT)
        }
    }
    currentPixelWidthHeightRatio = format.pixelWidthHeightRatio
    if (Util.SDK_INT >= 21) {
      // On API level 21 and above the decoder applies the rotation when rendering to the surface.
      // Hence currentUnappliedRotation should always be 0. For 90 and 270 degree rotations, we need
      // to flip the width, height and pixel aspect ratio to reflect the rotation that was applied.
      if (format.rotationDegrees == 90 || format.rotationDegrees == 270) {
        val rotatedHeight = currentWidth
        currentWidth = currentHeight
        currentHeight = rotatedHeight
        currentPixelWidthHeightRatio = 1 / currentPixelWidthHeightRatio
      }
    } else {
      // On API level 20 and below the decoder does not apply the rotation.
      currentUnappliedRotationDegrees = format.rotationDegrees
    }
    frameReleaseHelper.onFormatChanged(format.frameRate)
  }

  @Throws(ExoPlaybackException::class)
  override fun handleInputBufferSupplementalData(buffer: DecoderInputBuffer) {
    if (!codecHandlesHdr10PlusOutOfBandMetadata) {
      return
    }
    val data = checkNotNull(buffer.supplementalData)!!
    if (data.remaining() >= 7) {
      // Check for HDR10+ out-of-band metadata. See User_data_registered_itu_t_t35 in ST 2094-40.
      val ituTT35CountryCode = data.get()
      val ituTT35TerminalProviderCode = data.short
      val ituTT35TerminalProviderOrientedCode = data.short
      val applicationIdentifier = data.get()
      val applicationVersion = data.get()
      data.position(0)
      if (ituTT35CountryCode == 0xB5.toByte() &&
        ituTT35TerminalProviderCode.toInt() == 0x003C &&
        ituTT35TerminalProviderOrientedCode.toInt() == 0x0001 &&
        applicationIdentifier.toInt() == 4 &&
        (applicationVersion.toInt() == 0 || applicationVersion.toInt() == 1)
      ) {
        // The metadata size may vary so allocate a new array every time. This is not too
        // inefficient because the metadata is only a few tens of bytes.
        val hdr10PlusInfo = ByteArray(data.remaining())
        data.get(hdr10PlusInfo)
        data.position(0)
        setHdr10PlusInfoV29(getCodec()!!, hdr10PlusInfo)
      }
    }
  }

  @Throws(ExoPlaybackException::class)
  override fun processOutputBuffer(
    positionUs: Long,
    elapsedRealtimeUs: Long,
    codec: MediaCodecAdapter?,
    buffer: ByteBuffer?,
    bufferIndex: Int,
    bufferFlags: Int,
    sampleCount: Int,
    bufferPresentationTimeUs: Long,
    isDecodeOnlyBuffer: Boolean,
    isLastBuffer: Boolean,
    format: Format?
  ): Boolean {
    val codecAdapter: MediaCodecAdapter = checkNotNull(codec)!! // Can not render video without codec
    val formatFormat: Format = checkNotNull(format)!!

    if (initialPositionUs == C.TIME_UNSET) {
      initialPositionUs = positionUs
    }

    if (bufferPresentationTimeUs != lastBufferPresentationTimeUs) {
      frameReleaseHelper.onNextFrame(bufferPresentationTimeUs)
      lastBufferPresentationTimeUs = bufferPresentationTimeUs
    }

    val outputStreamOffsetUs = getOutputStreamOffsetUs()
    val presentationTimeUs = bufferPresentationTimeUs - outputStreamOffsetUs

    if (isDecodeOnlyBuffer && !isLastBuffer) {
      skipOutputBuffer(codecAdapter, bufferIndex, presentationTimeUs)
      return true
    }

    // Note: Use of double rather than float is intentional for accuracy in the calculations below.
    val playbackSpeed = getPlaybackSpeed().toDouble()
    val isStarted = getState() == Renderer.STATE_STARTED
    val elapsedRealtimeNowUs = SystemClock.elapsedRealtime() * 1000

    // Calculate how early we are. In other words, the realtime duration that needs to elapse whilst
    // the renderer is started before the frame should be rendered. A negative value means that
    // we're already late.
    var earlyUs = ((bufferPresentationTimeUs - positionUs) / playbackSpeed).toLong()
    if (isStarted) {
      // Account for the elapsed time since the start of this iteration of the rendering loop.
      earlyUs -= elapsedRealtimeNowUs - elapsedRealtimeUs
    }

    if (surface == placeholderSurface) {
      // Skip frames in sync with playback, so we'll be at the right frame if the mode changes.
      if (isBufferLate(earlyUs)) {
        skipOutputBuffer(codecAdapter, bufferIndex, presentationTimeUs)
        updateVideoFrameProcessingOffsetCounters(earlyUs)
        return true
      }
      return false
    }

    val elapsedSinceLastRenderUs = elapsedRealtimeNowUs - lastRenderRealtimeUs
    val shouldRenderFirstFrame =
      if (!renderedFirstFrameAfterEnable) {
        isStarted || mayRenderFirstFrameAfterEnableIfNotStarted
      } else {
        !renderedFirstFrameAfterReset
      }
    // Don't force output until we joined and the position reached the current stream.
    val forceRenderOutputBuffer =
      joiningDeadlineMs == C.TIME_UNSET &&
        positionUs >= outputStreamOffsetUs &&
        (shouldRenderFirstFrame ||
          (isStarted && shouldForceRenderOutputBuffer(earlyUs, elapsedSinceLastRenderUs)))
    if (forceRenderOutputBuffer) {
      val releaseTimeNs = System.nanoTime()
      notifyFrameMetadataListener(presentationTimeUs, releaseTimeNs, formatFormat)
      if (Util.SDK_INT >= 21) {
        renderOutputBufferV21(codecAdapter, bufferIndex, presentationTimeUs, releaseTimeNs)
      } else {
        renderOutputBuffer(codecAdapter, bufferIndex, presentationTimeUs)
      }
      updateVideoFrameProcessingOffsetCounters(earlyUs)
      return true
    }

    if (!isStarted || positionUs == initialPositionUs) {
      return false
    }

    // Compute the buffer's desired release time in nanoseconds.
    val systemTimeNs = System.nanoTime()
    val unadjustedFrameReleaseTimeNs = systemTimeNs + earlyUs * 1000

    // Apply a timestamp adjustment, if there is one.
    val adjustedReleaseTimeNs = frameReleaseHelper.adjustReleaseTime(unadjustedFrameReleaseTimeNs)
    earlyUs = (adjustedReleaseTimeNs - systemTimeNs) / 1000

    val treatDroppedBuffersAsSkipped = joiningDeadlineMs != C.TIME_UNSET
    if (shouldDropBuffersToKeyframe(earlyUs, elapsedRealtimeUs, isLastBuffer) &&
      maybeDropBuffersToKeyframe(positionUs, treatDroppedBuffersAsSkipped)
    ) {
      return false
    } else if (shouldDropOutputBuffer(earlyUs, elapsedRealtimeUs, isLastBuffer)) {
      if (treatDroppedBuffersAsSkipped) {
        skipOutputBuffer(codecAdapter, bufferIndex, presentationTimeUs)
      } else {
        dropOutputBuffer(codecAdapter, bufferIndex, presentationTimeUs)
      }
      updateVideoFrameProcessingOffsetCounters(earlyUs)
      return true
    }

    if (Util.SDK_INT >= 21) {
      // Let the underlying framework time the release.
      if (earlyUs < 50000) {
        notifyFrameMetadataListener(presentationTimeUs, adjustedReleaseTimeNs, formatFormat)
        renderOutputBufferV21(codecAdapter, bufferIndex, presentationTimeUs, adjustedReleaseTimeNs)
        updateVideoFrameProcessingOffsetCounters(earlyUs)
        return true
      }
    } else {
      // We need to time the release ourselves.
      if (earlyUs < 30000) {
        if (earlyUs > 11000) {
          // We're a little too early to render the frame. Sleep until the frame can be rendered.
          // Note: The 11ms threshold was chosen fairly arbitrarily.
          try {
            // Subtracting 10000 rather than 11000 ensures the sleep time will be at least 1ms.
            Thread.sleep((earlyUs - 10000) / 1000)
          } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
          }
        }
        notifyFrameMetadataListener(presentationTimeUs, adjustedReleaseTimeNs, formatFormat)
        renderOutputBuffer(codecAdapter, bufferIndex, presentationTimeUs)
        updateVideoFrameProcessingOffsetCounters(earlyUs)
        return true
      }
    }

    // We're either not playing, or it's not time to render the frame yet.
    return false
  }

  private fun notifyFrameMetadataListener(
    presentationTimeUs: Long, releaseTimeNs: Long, format: Format
  ) {
    frameMetadataListener?.onVideoFrameAboutToBeRendered(
      presentationTimeUs, releaseTimeNs, format, getCodecOutputMediaFormat()
    )
  }

  /** Called when a buffer was processed in tunneling mode. */
  @Throws(ExoPlaybackException::class)
  protected fun onProcessedTunneledBuffer(presentationTimeUs: Long) {
    updateOutputFormatForTime(presentationTimeUs)
    maybeNotifyVideoSizeChanged()
    decoderCounters.renderedOutputBufferCount++
    maybeNotifyRenderedFirstFrame()
    onProcessedOutputBuffer(presentationTimeUs)
  }

  /** Called when a output EOS was received in tunneling mode. */
  private fun onProcessedTunneledEndOfStream() {
    setPendingOutputEndOfStream()
  }

  @CallSuper
  override fun onProcessedOutputBuffer(presentationTimeUs: Long) {
    super.onProcessedOutputBuffer(presentationTimeUs)
    if (!tunneling) {
      buffersInCodecCount--
    }
  }

  override fun onProcessedStreamChange() {
    super.onProcessedStreamChange()
    clearRenderedFirstFrame()
  }

  /**
   * Returns whether the buffer being processed should be dropped.
   *
   * @param earlyUs The time until the buffer should be presented in microseconds. A negative value
   *     indicates that the buffer is late.
   * @param elapsedRealtimeUs [android.os.SystemClock.elapsedRealtime] in microseconds,
   *     measured at the start of the current iteration of the rendering loop.
   * @param isLastBuffer Whether the buffer is the last buffer in the current stream.
   */
  protected open fun shouldDropOutputBuffer(
    earlyUs: Long, elapsedRealtimeUs: Long, isLastBuffer: Boolean
  ): Boolean {
    return isBufferLate(earlyUs) && !isLastBuffer
  }

  /**
   * Returns whether to drop all buffers from the buffer being processed to the keyframe at or after
   * the current playback position, if possible.
   *
   * @param earlyUs The time until the current buffer should be presented in microseconds. A
   *     negative value indicates that the buffer is late.
   * @param elapsedRealtimeUs [android.os.SystemClock.elapsedRealtime] in microseconds,
   *     measured at the start of the current iteration of the rendering loop.
   * @param isLastBuffer Whether the buffer is the last buffer in the current stream.
   */
  protected open fun shouldDropBuffersToKeyframe(
    earlyUs: Long, elapsedRealtimeUs: Long, isLastBuffer: Boolean
  ): Boolean {
    return isBufferVeryLate(earlyUs) && !isLastBuffer
  }

  /**
   * Returns whether to force rendering an output buffer.
   *
   * @param earlyUs The time until the current buffer should be presented in microseconds. A
   *     negative value indicates that the buffer is late.
   * @param elapsedSinceLastRenderUs The elapsed time since the last output buffer was rendered, in
   *     microseconds.
   * @return Returns whether to force rendering an output buffer.
   */
  protected open fun shouldForceRenderOutputBuffer(earlyUs: Long, elapsedSinceLastRenderUs: Long): Boolean {
    // Force render late buffers every 100ms to avoid frozen video effect.
    return isBufferLate(earlyUs) && elapsedSinceLastRenderUs > 100000
  }

  /**
   * Skips the output buffer with the specified index.
   *
   * @param codec The codec that owns the output buffer.
   * @param index The index of the output buffer to skip.
   * @param presentationTimeUs The presentation time of the output buffer, in microseconds.
   */
  protected open fun skipOutputBuffer(codec: MediaCodecAdapter, index: Int, presentationTimeUs: Long) {
    TraceUtil.beginSection("skipVideoBuffer")
    codec.releaseOutputBuffer(index, false)
    TraceUtil.endSection()
    decoderCounters.skippedOutputBufferCount++
  }

  /**
   * Drops the output buffer with the specified index.
   *
   * @param codec The codec that owns the output buffer.
   * @param index The index of the output buffer to drop.
   * @param presentationTimeUs The presentation time of the output buffer, in microseconds.
   */
  protected open fun dropOutputBuffer(codec: MediaCodecAdapter, index: Int, presentationTimeUs: Long) {
    TraceUtil.beginSection("dropVideoBuffer")
    codec.releaseOutputBuffer(index, false)
    TraceUtil.endSection()
    updateDroppedBufferCounters(
      /* droppedInputBufferCount= */ 0, /* droppedDecoderBufferCount= */ 1
    )
  }

  /**
   * Drops frames from the current output buffer to the next keyframe at or before the playback
   * position. If no such keyframe exists, as the playback position is inside the same group of
   * pictures as the buffer being processed, returns `false`. Returns `true` otherwise.
   *
   * @param positionUs The current playback position, in microseconds.
   * @param treatDroppedBuffersAsSkipped Whether dropped buffers should be treated as intentionally
   *     skipped.
   * @return Whether any buffers were dropped.
   * @throws ExoPlaybackException If an error occurs flushing the codec.
   */
  @Throws(ExoPlaybackException::class)
  protected open fun maybeDropBuffersToKeyframe(
    positionUs: Long, treatDroppedBuffersAsSkipped: Boolean
  ): Boolean {
    val droppedSourceBufferCount = skipSource(positionUs)
    if (droppedSourceBufferCount == 0) {
      return false
    }
    // We dropped some buffers to catch up, so update the decoder counters and flush the codec,
    // which releases all pending buffers buffers including the current output buffer.
    if (treatDroppedBuffersAsSkipped) {
      decoderCounters.skippedInputBufferCount += droppedSourceBufferCount
      decoderCounters.skippedOutputBufferCount += buffersInCodecCount
    } else {
      decoderCounters.droppedToKeyframeCount++
      updateDroppedBufferCounters(
        droppedSourceBufferCount, /* droppedDecoderBufferCount= */ buffersInCodecCount
      )
    }
    flushOrReinitializeCodec()
    return true
  }

  /**
   * Updates local counters and [decoderCounters] to reflect that buffers were dropped.
   *
   * @param droppedInputBufferCount The number of buffers dropped from the source before being
   *     passed to the decoder.
   * @param droppedDecoderBufferCount The number of buffers dropped after being passed to the
   *     decoder.
   */
  protected open fun updateDroppedBufferCounters(
    droppedInputBufferCount: Int, droppedDecoderBufferCount: Int
  ) {
    decoderCounters.droppedInputBufferCount += droppedInputBufferCount
    val totalDroppedBufferCount = droppedInputBufferCount + droppedDecoderBufferCount
    decoderCounters.droppedBufferCount += totalDroppedBufferCount
    droppedFrames += totalDroppedBufferCount
    consecutiveDroppedFrameCount += totalDroppedBufferCount
    decoderCounters.maxConsecutiveDroppedBufferCount =
      max(consecutiveDroppedFrameCount, decoderCounters.maxConsecutiveDroppedBufferCount)
    if (maxDroppedFramesToNotify > 0 && droppedFrames >= maxDroppedFramesToNotify) {
      maybeNotifyDroppedFrames()
    }
  }

  /**
   * Updates local counters and [DecoderCounters] with a new video frame processing offset.
   *
   * @param processingOffsetUs The video frame processing offset.
   */
  protected open fun updateVideoFrameProcessingOffsetCounters(processingOffsetUs: Long) {
    decoderCounters.addVideoFrameProcessingOffset(processingOffsetUs)
    totalVideoFrameProcessingOffsetUs += processingOffsetUs
    videoFrameProcessingOffsetCount++
  }

  /**
   * Renders the output buffer with the specified index. This method is only called if the platform
   * API version of the device is less than 21.
   *
   * @param codec The codec that owns the output buffer.
   * @param index The index of the output buffer to drop.
   * @param presentationTimeUs The presentation time of the output buffer, in microseconds.
   */
  protected open fun renderOutputBuffer(codec: MediaCodecAdapter, index: Int, presentationTimeUs: Long) {
    maybeNotifyVideoSizeChanged()
    TraceUtil.beginSection("releaseOutputBuffer")
    codec.releaseOutputBuffer(index, true)
    TraceUtil.endSection()
    lastRenderRealtimeUs = SystemClock.elapsedRealtime() * 1000
    decoderCounters.renderedOutputBufferCount++
    consecutiveDroppedFrameCount = 0
    maybeNotifyRenderedFirstFrame()
  }

  /**
   * Renders the output buffer with the specified index. This method is only called if the platform
   * API version of the device is 21 or later.
   *
   * @param codec The codec that owns the output buffer.
   * @param index The index of the output buffer to drop.
   * @param presentationTimeUs The presentation time of the output buffer, in microseconds.
   * @param releaseTimeNs The wallclock time at which the frame should be displayed, in nanoseconds.
   */
  @RequiresApi(21)
  protected open fun renderOutputBufferV21(
    codec: MediaCodecAdapter, index: Int, presentationTimeUs: Long, releaseTimeNs: Long
  ) {
    maybeNotifyVideoSizeChanged()
    TraceUtil.beginSection("releaseOutputBuffer")
    codec.releaseOutputBuffer(index, releaseTimeNs)
    TraceUtil.endSection()
    lastRenderRealtimeUs = SystemClock.elapsedRealtime() * 1000
    decoderCounters.renderedOutputBufferCount++
    consecutiveDroppedFrameCount = 0
    maybeNotifyRenderedFirstFrame()
  }

  private fun shouldUsePlaceholderSurface(codecInfo: MediaCodecInfo): Boolean {
    return Util.SDK_INT >= 23 &&
      !tunneling &&
      !codecNeedsSetOutputSurfaceWorkaround(codecInfo.name) &&
      (!codecInfo.secure || PlaceholderSurface.isSecureSupported(context))
  }

  private fun releasePlaceholderSurface() {
    if (surface == placeholderSurface) {
      surface = null
    }
    placeholderSurface!!.release()
    placeholderSurface = null
  }

  private fun setJoiningDeadlineMs() {
    joiningDeadlineMs =
      if (allowedJoiningTimeMs > 0) {
        SystemClock.elapsedRealtime() + allowedJoiningTimeMs
      } else {
        C.TIME_UNSET
      }
  }

  private fun clearRenderedFirstFrame() {
    renderedFirstFrameAfterReset = false
    // The first frame notification is triggered by renderOutputBuffer or renderOutputBufferV21 for
    // non-tunneled playback, onQueueInputBuffer for tunneled playback prior to API level 23, and
    // OnFrameRenderedListenerV23.onFrameRenderedListener for tunneled playback on API level 23 and
    // above.
    if (Util.SDK_INT >= 23 && tunneling) {
      val codec = getCodec()
      // If codec is null then the listener will be instantiated in configureCodec.
      if (codec != null) {
        tunnelingOnFrameRenderedListener = OnFrameRenderedListenerV23(codec)
      }
    }
  }

  /* package */ internal fun maybeNotifyRenderedFirstFrame() {
    renderedFirstFrameAfterEnable = true
    if (!renderedFirstFrameAfterReset) {
      renderedFirstFrameAfterReset = true
      eventDispatcher.renderedFirstFrame(surface)
      haveReportedFirstFrameRenderedForCurrentSurface = true
    }
  }

  private fun maybeRenotifyRenderedFirstFrame() {
    if (haveReportedFirstFrameRenderedForCurrentSurface) {
      eventDispatcher.renderedFirstFrame(surface)
    }
  }

  private fun clearReportedVideoSize() {
    reportedVideoSize = null
  }

  private fun maybeNotifyVideoSizeChanged() {
    val currentReportedVideoSize = reportedVideoSize
    if ((currentWidth != Format.NO_VALUE || currentHeight != Format.NO_VALUE) &&
      (currentReportedVideoSize == null ||
        currentReportedVideoSize.width != currentWidth ||
        currentReportedVideoSize.height != currentHeight ||
        currentReportedVideoSize.unappliedRotationDegrees != currentUnappliedRotationDegrees ||
        currentReportedVideoSize.pixelWidthHeightRatio != currentPixelWidthHeightRatio)
    ) {
      val newVideoSize = VideoSize(
        currentWidth,
        currentHeight,
        currentUnappliedRotationDegrees,
        currentPixelWidthHeightRatio
      )
      reportedVideoSize = newVideoSize
      eventDispatcher.videoSizeChanged(newVideoSize)
    }
  }

  private fun maybeRenotifyVideoSizeChanged() {
    val currentReportedVideoSize = reportedVideoSize
    if (currentReportedVideoSize != null) {
      eventDispatcher.videoSizeChanged(currentReportedVideoSize)
    }
  }

  private fun maybeNotifyDroppedFrames() {
    if (droppedFrames > 0) {
      val now = SystemClock.elapsedRealtime()
      val elapsedMs = now - droppedFrameAccumulationStartTimeMs
      eventDispatcher.droppedFrames(droppedFrames, elapsedMs)
      droppedFrames = 0
      droppedFrameAccumulationStartTimeMs = now
    }
  }

  private fun maybeNotifyVideoFrameProcessingOffset() {
    if (videoFrameProcessingOffsetCount != 0) {
      eventDispatcher.reportVideoFrameProcessingOffset(
        totalVideoFrameProcessingOffsetUs, videoFrameProcessingOffsetCount
      )
      totalVideoFrameProcessingOffsetUs = 0
      videoFrameProcessingOffsetCount = 0
    }
  }

  @RequiresApi(23)
  protected open fun setOutputSurfaceV23(codec: MediaCodecAdapter, surface: Surface) {
    codec.setOutputSurface(surface)
  }

  /**
   * Returns the framework [MediaFormat] that should be used to configure the decoder.
   *
   * @param format The [Format] of media.
   * @param codecMimeType The MIME type handled by the codec.
   * @param codecMaxValues Codec max values that should be used when configuring the decoder.
   * @param codecOperatingRate The codec operating rate, or [CODEC_OPERATING_RATE_UNSET] if
   *     no codec operating rate should be set.
   * @param deviceNeedsNoPostProcessWorkaround Whether the device is known to do post processing by
   *     default that isn't compatible with ExoPlayer.
   * @param tunnelingAudioSessionId The audio session id to use for tunneling, or [C.AUDIO_SESSION_ID_UNSET]
   *     if tunneling should not be enabled.
   * @return The framework [MediaFormat] that should be used to configure the decoder.
   */
  @SuppressLint("InlinedApi")
  protected open fun getMediaFormat(
    format: Format,
    codecMimeType: String,
    codecMaxValues: CodecMaxValues,
    codecOperatingRate: Float,
    deviceNeedsNoPostProcessWorkaround: Boolean,
    tunnelingAudioSessionId: Int
  ): MediaFormat {
    val mediaFormat = MediaFormat()
    // Set format parameters that should always be set.
    mediaFormat.setString(MediaFormat.KEY_MIME, codecMimeType)
    mediaFormat.setInteger(MediaFormat.KEY_WIDTH, format.width)
    mediaFormat.setInteger(MediaFormat.KEY_HEIGHT, format.height)
    MediaFormatUtil.setCsdBuffers(mediaFormat, format.initializationData)
    // Set format parameters that may be unset.
    MediaFormatUtil.maybeSetFloat(mediaFormat, MediaFormat.KEY_FRAME_RATE, format.frameRate)
    MediaFormatUtil.maybeSetInteger(mediaFormat, MediaFormat.KEY_ROTATION, format.rotationDegrees)
    MediaFormatUtil.maybeSetColorInfo(mediaFormat, format.colorInfo)
    if (MimeTypes.VIDEO_DOLBY_VISION == format.sampleMimeType) {
      // Some phones require the profile to be set on the codec.
      // See https://github.com/google/ExoPlayer/pull/5438.
      val codecProfileAndLevel = MediaCodecUtil.getCodecProfileAndLevel(format)
      if (codecProfileAndLevel != null) {
        MediaFormatUtil.maybeSetInteger(
          mediaFormat, MediaFormat.KEY_PROFILE, codecProfileAndLevel.first
        )
      }
    }
    // Set codec max values.
    mediaFormat.setInteger(MediaFormat.KEY_MAX_WIDTH, codecMaxValues.width)
    mediaFormat.setInteger(MediaFormat.KEY_MAX_HEIGHT, codecMaxValues.height)
    MediaFormatUtil.maybeSetInteger(
      mediaFormat, MediaFormat.KEY_MAX_INPUT_SIZE, codecMaxValues.inputSize
    )
    // Set codec configuration values.
    if (Util.SDK_INT >= 23) {
      mediaFormat.setInteger(MediaFormat.KEY_PRIORITY, 0 /* realtime priority */)
      if (codecOperatingRate != CODEC_OPERATING_RATE_UNSET) {
        mediaFormat.setFloat(MediaFormat.KEY_OPERATING_RATE, codecOperatingRate)
      }
    }
    if (deviceNeedsNoPostProcessWorkaround) {
      mediaFormat.setInteger("no-post-process", 1)
      mediaFormat.setInteger("auto-frc", 0)
    }
    if (tunnelingAudioSessionId != C.AUDIO_SESSION_ID_UNSET) {
      configureTunnelingV21(mediaFormat, tunnelingAudioSessionId)
    }
    return mediaFormat
  }

  /**
   * Returns [CodecMaxValues] suitable for configuring a codec for `format` in a way
   * that will allow possible adaptation to other compatible formats in `streamFormats`.
   *
   * @param codecInfo Information about the [MediaCodec] being configured.
   * @param format The [Format] for which the codec is being configured.
   * @param streamFormats The possible stream formats.
   * @return Suitable [CodecMaxValues].
   */
  protected open fun getCodecMaxValues(
    codecInfo: MediaCodecInfo, format: Format, streamFormats: Array<out Format>
  ): CodecMaxValues {
    var maxWidth = format.width
    var maxHeight = format.height
    var maxInputSize = getMaxInputSize(codecInfo, format)
    if (streamFormats.size == 1) {
      // The single entry in streamFormats must correspond to the format for which the codec is
      // being configured.
      if (maxInputSize != Format.NO_VALUE) {
        val codecMaxInputSize = getCodecMaxInputSize(codecInfo, format)
        if (codecMaxInputSize != Format.NO_VALUE) {
          // Scale up the initial video decoder maximum input size so playlist item transitions with
          // small increases in maximum sample size don't require reinitialization. This only makes
          // a difference if the exact maximum sample sizes are known from the container.
          val scaledMaxInputSize =
            (maxInputSize * INITIAL_FORMAT_MAX_INPUT_SIZE_SCALE_FACTOR).toInt()
          // Avoid exceeding the maximum expected for the codec.
          maxInputSize = min(scaledMaxInputSize, codecMaxInputSize)
        }
      }
      return CodecMaxValues(maxWidth, maxHeight, maxInputSize)
    }
    var haveUnknownDimensions = false
    for (streamFormat in streamFormats) {
      var formatToUse = streamFormat
      if (format.colorInfo != null && formatToUse.colorInfo == null) {
        // formatToUse likely has incomplete color information. Copy the complete color information
        // from format to avoid codec re-use being ruled out for only this reason.
        formatToUse = formatToUse.buildUpon().setColorInfo(format.colorInfo).build()
      }
      if (codecInfo.canReuseCodec(format, formatToUse).result != REUSE_RESULT_NO) {
        haveUnknownDimensions = haveUnknownDimensions or
          (formatToUse.width == Format.NO_VALUE || formatToUse.height == Format.NO_VALUE)
        maxWidth = max(maxWidth, formatToUse.width)
        maxHeight = max(maxHeight, formatToUse.height)
        maxInputSize = max(maxInputSize, getMaxInputSize(codecInfo, formatToUse))
      }
    }
    if (haveUnknownDimensions) {
      Log.w(TAG, "Resolutions unknown. Codec max resolution: " + maxWidth + "x" + maxHeight)
      val codecMaxSize = getCodecMaxSize(codecInfo, format)
      if (codecMaxSize != null) {
        maxWidth = max(maxWidth, codecMaxSize.x)
        maxHeight = max(maxHeight, codecMaxSize.y)
        maxInputSize = max(
          maxInputSize,
          getCodecMaxInputSize(
            codecInfo, format.buildUpon().setWidth(maxWidth).setHeight(maxHeight).build()
          )
        )
        Log.w(TAG, "Codec max resolution adjusted to: " + maxWidth + "x" + maxHeight)
      }
    }
    return CodecMaxValues(maxWidth, maxHeight, maxInputSize)
  }

  override fun createDecoderException(
    cause: Throwable, codecInfo: MediaCodecInfo?
  ): MediaCodecDecoderException {
    return MediaCodecVideoDecoderException(cause, codecInfo, surface)
  }

  /**
   * Returns whether the codec is known to implement [MediaCodec.setOutputSurface]
   * incorrectly.
   *
   * <p>If true is returned then we fall back to releasing and re-instantiating the codec instead.
   *
   * @param name The name of the codec.
   * @return True if the device is known to implement [MediaCodec.setOutputSurface]
   *     incorrectly.
   */
  protected open fun codecNeedsSetOutputSurfaceWorkaround(name: String): Boolean {
    if (name.startsWith("OMX.google")) {
      // Google OMX decoders are not known to have this issue on any API level.
      return false
    }
    synchronized(MediaCodecVideoRenderer::class.java) {
      if (!evaluatedDeviceNeedsSetOutputSurfaceWorkaround) {
        deviceNeedsSetOutputSurfaceWorkaround = evaluateDeviceNeedsSetOutputSurfaceWorkaround()
        evaluatedDeviceNeedsSetOutputSurfaceWorkaround = true
      }
    }
    return deviceNeedsSetOutputSurfaceWorkaround
  }

  protected fun getSurface(): Surface? {
    return surface
  }

  protected class CodecMaxValues(
    @JvmField val width: Int,
    @JvmField val height: Int,
    @JvmField val inputSize: Int
  )

  @RequiresApi(23)
  internal inner class OnFrameRenderedListenerV23(codec: MediaCodecAdapter) :
    MediaCodecAdapter.OnFrameRenderedListener, Handler.Callback {

    private val handler: Handler = Util.createHandlerForCurrentLooper(/* callback= */ this)

    init {
      codec.setOnFrameRenderedListener(/* listener= */ this, handler)
    }

    override fun onFrameRendered(codec: MediaCodecAdapter?, presentationTimeUs: Long, nanoTime: Long) {
      if (Util.SDK_INT < 30) {
        val message = Message.obtain(
          handler,
          /* what= */ HANDLE_FRAME_RENDERED,
          /* arg1= */ (presentationTimeUs ushr 32).toInt(),
          /* arg2= */ presentationTimeUs.toInt()
        )
        handler.sendMessageAtFrontOfQueue(message)
      } else {
        handleFrameRendered(presentationTimeUs)
      }
    }

    override fun handleMessage(message: Message): Boolean {
      return when (message.what) {
        HANDLE_FRAME_RENDERED -> {
          handleFrameRendered(Util.toLong(message.arg1, message.arg2))
          true
        }
        else -> false
      }
    }

    private fun handleFrameRendered(presentationTimeUs: Long) {
      if (this != tunnelingOnFrameRenderedListener) {
        // Stale event.
        return
      }
      if (presentationTimeUs == TUNNELING_EOS_PRESENTATION_TIME_US) {
        onProcessedTunneledEndOfStream()
      } else {
        try {
          onProcessedTunneledBuffer(presentationTimeUs)
        } catch (e: ExoPlaybackException) {
          setPendingPlaybackException(e)
        }
      }
    }
  }

  @RequiresApi(26)
  private object Api26 {
    @DoNotInline
    fun doesDisplaySupportDolbyVision(context: Context): Boolean {
      var supportsDolbyVision = false
      val displayManager =
        context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager?
      val display =
        displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
      if (display != null && display.isHdr) {
        val supportedHdrTypes = display.hdrCapabilities.supportedHdrTypes
        for (hdrType in supportedHdrTypes) {
          if (hdrType == Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION) {
            supportsDolbyVision = true
            break
          }
        }
      }
      return supportsDolbyVision
    }
  }

  companion object {
    private const val TAG = "MediaCodecVideoRenderer"
    private const val KEY_CROP_LEFT = "crop-left"
    private const val KEY_CROP_RIGHT = "crop-right"
    private const val KEY_CROP_BOTTOM = "crop-bottom"
    private const val KEY_CROP_TOP = "crop-top"

    // Long edge length in pixels for standard video formats, in decreasing in order.
    private val STANDARD_LONG_EDGE_VIDEO_PX = intArrayOf(1920, 1600, 1440, 1280, 960, 854, 640, 540, 480)

    private const val INITIAL_FORMAT_MAX_INPUT_SIZE_SCALE_FACTOR = 1.5f
    private const val TUNNELING_EOS_PRESENTATION_TIME_US = Long.MAX_VALUE
    private const val HEVC_MAX_INPUT_SIZE_THRESHOLD = 2 * 1024 * 1024

    private var evaluatedDeviceNeedsSetOutputSurfaceWorkaround = false
    private var deviceNeedsSetOutputSurfaceWorkaround = false

    private const val HANDLE_FRAME_RENDERED = 0

    /**
     * Returns a maximum input size for a given codec and format.
     *
     * @param codecInfo Information about the [MediaCodec] being configured.
     * @param format The format.
     * @return A maximum input size in bytes, or [Format.NO_VALUE] if a maximum could not be
     *     determined.
     */
    @JvmStatic
    fun getCodecMaxInputSize(codecInfo: MediaCodecInfo, format: Format): Int {
      val width = format.width
      val height = format.height
      if (width == Format.NO_VALUE || height == Format.NO_VALUE) {
        // We can't infer a maximum input size without video dimensions.
        return Format.NO_VALUE
      }

      var sampleMimeType = format.sampleMimeType
      if (MimeTypes.VIDEO_DOLBY_VISION == sampleMimeType) {
        sampleMimeType = MimeTypes.VIDEO_H265
        val codecProfileAndLevel = MediaCodecUtil.getCodecProfileAndLevel(format)
        if (codecProfileAndLevel != null) {
          val profile = codecProfileAndLevel.first
          if (profile == CodecProfileLevel.DolbyVisionProfileDvavSe ||
            profile == CodecProfileLevel.DolbyVisionProfileDvavPer ||
            profile == CodecProfileLevel.DolbyVisionProfileDvavPen
          ) {
            sampleMimeType = MimeTypes.VIDEO_H264
          }
        }
      }

      // Attempt to infer a maximum input size from the format.
      return when (sampleMimeType) {
        MimeTypes.VIDEO_H263, MimeTypes.VIDEO_MP4V, MimeTypes.VIDEO_AV1, MimeTypes.VIDEO_VP8 ->
          getMaxSampleSize(/* pixelCount= */ width * height, /* minCompressionRatio= */ 2)
        MimeTypes.VIDEO_H265 ->
          max(
            HEVC_MAX_INPUT_SIZE_THRESHOLD,
            getMaxSampleSize(/* pixelCount= */ width * height, /* minCompressionRatio= */ 2)
          )
        MimeTypes.VIDEO_H264 -> {
          if ("BRAVIA 4K 2015" == Util.MODEL ||
            ("Amazon" == Util.MANUFACTURER &&
              ("KFSOWI" == Util.MODEL || ("AFTS" == Util.MODEL && codecInfo.secure)))
          ) {
            return Format.NO_VALUE
          }
          val maxPixels = Util.ceilDivide(width, 16) * Util.ceilDivide(height, 16) * 16 * 16
          getMaxSampleSize(maxPixels, /* minCompressionRatio= */ 2)
        }
        MimeTypes.VIDEO_VP9 ->
          getMaxSampleSize(/* pixelCount= */ width * height, /* minCompressionRatio= */ 4)
        else -> Format.NO_VALUE
      }
    }

    @Throws(DecoderQueryException::class)
    private fun getDecoderInfosForFormat(
      context: Context,
      mediaCodecSelector: MediaCodecSelector,
      format: Format,
      requiresSecureDecoder: Boolean,
      requiresTunnelingDecoder: Boolean
    ): List<MediaCodecInfo> {
      val mimeType = format.sampleMimeType ?: return ImmutableList.of()
      val decoderInfos =
        mediaCodecSelector.getDecoderInfos(
          mimeType, requiresSecureDecoder, requiresTunnelingDecoder
        )?.filterNotNull() ?: emptyList()
      val alternativeMimeType = MediaCodecUtil.getAlternativeCodecMimeType(format)
        ?: return ImmutableList.copyOf(decoderInfos)
      val alternativeDecoderInfos =
        mediaCodecSelector.getDecoderInfos(
          alternativeMimeType, requiresSecureDecoder, requiresTunnelingDecoder
        )?.filterNotNull() ?: emptyList()
      if (Util.SDK_INT >= 26 &&
        MimeTypes.VIDEO_DOLBY_VISION == format.sampleMimeType &&
        alternativeDecoderInfos.isNotEmpty() &&
        !Api26.doesDisplaySupportDolbyVision(context)
      ) {
        return ImmutableList.copyOf(alternativeDecoderInfos)
      }
      return ImmutableList.builder<MediaCodecInfo>()
        .addAll(decoderInfos)
        .addAll(alternativeDecoderInfos)
        .build()
    }

    /**
     * Returns a maximum input buffer size for a given [MediaCodec] and [Format].
     *
     * @param codecInfo Information about the [MediaCodec] being configured.
     * @param format The format.
     * @return A maximum input buffer size in bytes, or [Format.NO_VALUE] if a maximum could not
     *     be determined.
     */
    @JvmStatic
    protected fun getMaxInputSize(codecInfo: MediaCodecInfo, format: Format): Int {
      if (format.maxInputSize != Format.NO_VALUE) {
        var totalInitializationDataSize = 0
        val initializationDataCount = format.initializationData.size
        for (i in 0 until initializationDataCount) {
          totalInitializationDataSize += format.initializationData[i].size
        }
        return format.maxInputSize + totalInitializationDataSize
      } else {
        return getCodecMaxInputSize(codecInfo, format)
      }
    }

    private fun getCodecMaxSize(codecInfo: MediaCodecInfo, format: Format): Point? {
      val isVerticalVideo = format.height > format.width
      val formatLongEdgePx = if (isVerticalVideo) format.height else format.width
      val formatShortEdgePx = if (isVerticalVideo) format.width else format.height
      val aspectRatio = formatShortEdgePx.toFloat() / formatLongEdgePx
      for (longEdgePxVal in STANDARD_LONG_EDGE_VIDEO_PX) {
        var longEdgePx = longEdgePxVal
        var shortEdgePx = (longEdgePx * aspectRatio).toInt()
        if (longEdgePx <= formatLongEdgePx || shortEdgePx <= formatShortEdgePx) {
          return null
        } else if (Util.SDK_INT >= 21) {
          val alignedSize = codecInfo.alignVideoSizeV21(
            if (isVerticalVideo) shortEdgePx else longEdgePx,
            if (isVerticalVideo) longEdgePx else shortEdgePx
          )
          val frameRate = format.frameRate
          if (alignedSize != null && codecInfo.isVideoSizeAndRateSupportedV21(alignedSize.x, alignedSize.y, frameRate.toDouble())) {
            return alignedSize
          }
        } else {
          try {
            longEdgePx = Util.ceilDivide(longEdgePx, 16) * 16
            shortEdgePx = Util.ceilDivide(shortEdgePx, 16) * 16
            if (longEdgePx * shortEdgePx <= MediaCodecUtil.maxH264DecodableFrameSize()) {
              return Point(
                if (isVerticalVideo) shortEdgePx else longEdgePx,
                if (isVerticalVideo) longEdgePx else shortEdgePx
              )
            }
          } catch (e: DecoderQueryException) {
            return null
          }
        }
      }
      return null
    }

    private fun deviceNeedsNoPostProcessWorkaround(): Boolean {
      return "NVIDIA" == Util.MANUFACTURER
    }

    private fun getMaxSampleSize(pixelCount: Int, minCompressionRatio: Int): Int {
      return (pixelCount * 3) / (2 * minCompressionRatio)
    }

    private fun evaluateDeviceNeedsSetOutputSurfaceWorkaround(): Boolean {
      if (Util.SDK_INT <= 28) {
        when (Util.DEVICE) {
          "aquaman", "dangal", "dangalUHD", "dangalFHD", "magnolia", "machuca", "once", "oneday" -> return true
          else -> {}
        }
      }
      if (Util.SDK_INT <= 27 && "HWEML" == Util.DEVICE) {
        return true
      }
      when (Util.MODEL) {
        "AFTA", "AFTN", "AFTR", "AFTEU011", "AFTEU014", "AFTEUFF014", "AFTJMST12", "AFTKMST12", "AFTSO001" -> return true
        else -> {}
      }
      if (Util.SDK_INT <= 26) {
        when (Util.DEVICE) {
          "1601", "1713", "1714", "601LV", "602LV", "A10-70F", "A10-70L", "A1601", "A2016a40",
          "A7000-a", "A7000plus", "A7010a48", "A7020a48", "AquaPowerM", "ASUS_X00AD_2", "Aura_Note_2",
          "b5", "BLACK-1X", "BRAVIA_ATV2", "BRAVIA_ATV3_4K", "C1", "ComioS1", "CP8676_I02",
          "CPH1609", "CPH1715", "CPY83_I00", "cv1", "cv3", "deb", "DM-01K", "E5643", "ELUGA_A3_Pro",
          "ELUGA_Note", "ELUGA_Prim", "ELUGA_Ray_X", "EverStar_S", "F01H", "F01J", "F02H", "F03H",
          "F04H", "F04J", "F3111", "F3113", "F3116", "F3211", "F3213", "F3215", "F3311", "flo",
          "fugu", "GiONEE_CBL7513", "GiONEE_GBL7319", "GIONEE_GBL7360", "GIONEE_SWW1609", "GIONEE_SWW1627",
          "GIONEE_SWW1631", "GIONEE_WBL5708", "GIONEE_WBL7365", "GIONEE_WBL7519", "griffin",
          "htc_e56ml_dtul", "hwALE-H", "HWBLN-H", "HWCAM-H", "HWVNS-H", "HWWAS-H", "i9031",
          "iball8735_9806", "Infinix-X572", "iris60", "itel_S41", "j2xlteins", "JGZ", "K50a40",
          "kate", "l5460", "le_x6", "LS-5017", "M04", "M5c", "manning", "marino_f", "MEIZU_M5",
          "mh", "mido", "MX6", "namath", "nicklaus_f", "NX541J", "NX573J", "OnePlus5T", "p212",
          "P681", "P85", "pacificrim", "panell_d", "panell_dl", "panell_ds", "panell_dt", "PB2-670M",
          "PGN528", "PGN610", "PGN611", "Phantom6", "Pixi4-7_3G", "Pixi5-10_4G", "PLE", "PRO7S",
          "Q350", "Q4260", "Q427", "Q4310", "Q5", "QM16XE_U", "QX1", "RAIJIN", "santoni", "Slate_Pro",
          "SVP-DTV15", "s905x018", "taido_row", "TB3-730F", "TB3-730X", "TB3-850F", "TB3-850M",
          "tcl_eu", "V1", "V23GB", "V5", "vernee_M5", "watson", "whyred", "woods_f", "woods_fn",
          "X3_HK", "XE2X", "XT1663", "Z12_PRO", "Z80" -> return true
          else -> {}
        }
        when (Util.MODEL) {
          "JSN-L21" -> return true
          else -> {}
        }
      }
      return false
    }

    @RequiresApi(21)
    private fun configureTunnelingV21(mediaFormat: MediaFormat, tunnelingAudioSessionId: Int) {
      mediaFormat.setFeatureEnabled(CodecCapabilities.FEATURE_TunneledPlayback, true)
      mediaFormat.setInteger(MediaFormat.KEY_AUDIO_SESSION_ID, tunnelingAudioSessionId)
    }

    @RequiresApi(29)
    private fun setHdr10PlusInfoV29(codec: MediaCodecAdapter, hdr10PlusInfo: ByteArray) {
      val codecParameters = Bundle()
      codecParameters.putByteArray(MediaCodec.PARAMETER_KEY_HDR10_PLUS_INFO, hdr10PlusInfo)
      codec.setParameters(codecParameters)
    }

    private fun isBufferLate(earlyUs: Long): Boolean {
      // Class a buffer as late if it should have been presented more than 30 ms ago.
      return earlyUs < -30000
    }

    private fun isBufferVeryLate(earlyUs: Long): Boolean {
      // Class a buffer as very late if it should have been presented more than 500 ms ago.
      return earlyUs < -500000
    }
  }
}
