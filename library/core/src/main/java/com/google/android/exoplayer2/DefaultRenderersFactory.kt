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
package com.google.android.exoplayer2

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.IntDef
import com.google.android.exoplayer2.audio.AudioCapabilities
import com.google.android.exoplayer2.audio.AudioRendererEventListener
import com.google.android.exoplayer2.audio.AudioSink
import com.google.android.exoplayer2.audio.DefaultAudioSink
import com.google.android.exoplayer2.audio.MediaCodecAudioRenderer
import com.google.android.exoplayer2.mediacodec.DefaultMediaCodecAdapterFactory
import com.google.android.exoplayer2.mediacodec.MediaCodecAdapter
import com.google.android.exoplayer2.mediacodec.MediaCodecSelector
import com.google.android.exoplayer2.metadata.MetadataOutput
import com.google.android.exoplayer2.metadata.MetadataRenderer
import com.google.android.exoplayer2.text.TextOutput
import com.google.android.exoplayer2.text.TextRenderer
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.video.MediaCodecVideoRenderer
import com.google.android.exoplayer2.video.VideoRendererEventListener
import com.google.android.exoplayer2.video.spherical.CameraMotionRenderer
import com.google.errorprone.annotations.CanIgnoreReturnValue
import java.util.ArrayList

/** Default [RenderersFactory] implementation. */
open class DefaultRenderersFactory(private val context: Context) : RenderersFactory {

  /**
   * Modes for using extension renderers. One of [EXTENSION_RENDERER_MODE_OFF], [EXTENSION_RENDERER_MODE_ON] or [EXTENSION_RENDERER_MODE_PREFER].
   */
  @MustBeDocumented
  @Retention(AnnotationRetention.SOURCE)
  @Target(AnnotationTarget.TYPE, AnnotationTarget.PROPERTY, AnnotationTarget.VALUE_PARAMETER)
  @IntDef(EXTENSION_RENDERER_MODE_OFF, EXTENSION_RENDERER_MODE_ON, EXTENSION_RENDERER_MODE_PREFER)
  annotation class ExtensionRendererMode

  private val codecAdapterFactory: DefaultMediaCodecAdapterFactory = DefaultMediaCodecAdapterFactory()
  @ExtensionRendererMode private var extensionRendererMode: Int = EXTENSION_RENDERER_MODE_OFF
  private var allowedVideoJoiningTimeMs: Long = DEFAULT_ALLOWED_VIDEO_JOINING_TIME_MS
  private var enableDecoderFallback = false
  private var mediaCodecSelector: MediaCodecSelector = MediaCodecSelector.DEFAULT
  private var enableFloatOutput = false
  private var enableAudioTrackPlaybackParams = false
  private var enableOffload = false

  /**
   * Sets the extension renderer mode, which determines if and how available extension renderers are
   * used. Note that extensions must be included in the application build for them to be considered
   * available.
   *
   * <p>The default value is [EXTENSION_RENDERER_MODE_OFF].
   *
   * @param extensionRendererMode The extension renderer mode.
   * @return This factory, for convenience.
   */
  @CanIgnoreReturnValue
  open fun setExtensionRendererMode(
      @ExtensionRendererMode extensionRendererMode: Int
  ): DefaultRenderersFactory {
    this.extensionRendererMode = extensionRendererMode
    return this
  }

  /**
   * Enables [com.google.android.exoplayer2.mediacodec.MediaCodecRenderer] instances to
   * operate their [android.media.MediaCodec] in asynchronous mode and perform asynchronous queueing.
   *
   * <p>This feature can be enabled only on devices with API versions &gt;= 23. For devices with
   * older API versions, this method is a no-op.
   *
   * @return This factory, for convenience.
   */
  @CanIgnoreReturnValue
  open fun forceEnableMediaCodecAsynchronousQueueing(): DefaultRenderersFactory {
    codecAdapterFactory.forceEnableAsynchronous()
    return this
  }

  /**
   * Disables [com.google.android.exoplayer2.mediacodec.MediaCodecRenderer] instances from
   * operating their [android.media.MediaCodec] in asynchronous mode and perform asynchronous queueing.
   * [android.media.MediaCodec] instances will be operated synchronous mode.
   *
   * @return This factory, for convenience.
   */
  @CanIgnoreReturnValue
  open fun forceDisableMediaCodecAsynchronousQueueing(): DefaultRenderersFactory {
    codecAdapterFactory.forceDisableAsynchronous()
    return this
  }

  /**
   * Enable synchronizing codec interactions with asynchronous buffer queueing.
   *
   * <p>This method is experimental, and will be renamed or removed in a future release.
   *
   * @param enabled Whether codec interactions will be synchronized with asynchronous buffer
   *     queueing.
   * @return This factory, for convenience.
   */
  @CanIgnoreReturnValue
  open fun experimentalSetSynchronizeCodecInteractionsWithQueueingEnabled(
      enabled: Boolean
  ): DefaultRenderersFactory {
    codecAdapterFactory.experimentalSetSynchronizeCodecInteractionsWithQueueingEnabled(enabled)
    return this
  }

  /**
   * Sets whether to enable fallback to lower-priority decoders if decoder initialization fails.
   * This may result in using a decoder that is less efficient or slower than the primary decoder.
   *
   * @param enableDecoderFallback Whether to enable fallback to lower-priority decoders if decoder
   *     initialization fails.
   * @return This factory, for convenience.
   */
  @CanIgnoreReturnValue
  open fun setEnableDecoderFallback(enableDecoderFallback: Boolean): DefaultRenderersFactory {
    this.enableDecoderFallback = enableDecoderFallback
    return this
  }

  /**
   * Sets a [MediaCodecSelector] for use by [android.media.MediaCodec] based renderers.
   *
   * <p>The default value is [MediaCodecSelector.DEFAULT].
   *
   * @param mediaCodecSelector The [MediaCodecSelector].
   * @return This factory, for convenience.
   */
  @CanIgnoreReturnValue
  open fun setMediaCodecSelector(mediaCodecSelector: MediaCodecSelector): DefaultRenderersFactory {
    this.mediaCodecSelector = mediaCodecSelector
    return this
  }

  /**
   * Sets whether floating point audio should be output when possible.
   *
   * <p>Enabling floating point output disables audio processing, but may allow for higher quality
   * audio output.
   *
   * <p>The default value is `false`.
   *
   * @param enableFloatOutput Whether to enable use of floating point audio output, if available.
   * @return This factory, for convenience.
   */
  @CanIgnoreReturnValue
  open fun setEnableAudioFloatOutput(enableFloatOutput: Boolean): DefaultRenderersFactory {
    this.enableFloatOutput = enableFloatOutput
    return this
  }

  /**
   * Sets whether audio should be played using the offload path.
   *
   * <p>Audio offload disables ExoPlayer audio processing, but significantly reduces the energy
   * consumption of the playback when [ExoPlayer.experimentalSetOffloadSchedulingEnabled] is enabled.
   *
   * <p>Most Android devices can only support one offload [android.media.AudioTrack] at a time
   * and can invalidate it at any time. Thus an app can never be guaranteed that it will be able to
   * play in offload.
   *
   * <p>The default value is `false`.
   *
   * @param enableOffload Whether to enable use of audio offload for supported formats, if
   *     available.
   * @return This factory, for convenience.
   */
  @CanIgnoreReturnValue
  open fun setEnableAudioOffload(enableOffload: Boolean): DefaultRenderersFactory {
    this.enableOffload = enableOffload
    return this
  }

  /**
   * Sets whether to enable setting playback speed using [android.media.AudioTrack.setPlaybackParams],
   * which is supported from API level 23, rather than using application-level audio speed adjustment.
   * This setting has no effect on builds before API level 23 (application-level speed adjustment will be used in all cases).
   *
   * <p>If enabled and supported, new playback speed settings will take effect more quickly because
   * they are applied at the audio mixer, rather than at the point of writing data to the track.
   *
   * <p>When using this mode, the maximum supported playback speed is limited by the size of the
   * audio track's buffer. If the requested speed is not supported the player's event listener will
   * be notified twice on setting playback speed, once with the requested speed, then again with the
   * old playback speed reflecting the fact that the requested speed was not supported.
   *
   * @param enableAudioTrackPlaybackParams Whether to enable setting playback speed using [android.media.AudioTrack.setPlaybackParams].
   * @return This factory, for convenience.
   */
  @CanIgnoreReturnValue
  open fun setEnableAudioTrackPlaybackParams(
      enableAudioTrackPlaybackParams: Boolean
  ): DefaultRenderersFactory {
    this.enableAudioTrackPlaybackParams = enableAudioTrackPlaybackParams
    return this
  }

  /**
   * Sets the maximum duration for which video renderers can attempt to seamlessly join an ongoing
   * playback.
   *
   * <p>The default value is [DEFAULT_ALLOWED_VIDEO_JOINING_TIME_MS].
   *
   * @param allowedVideoJoiningTimeMs The maximum duration for which video renderers can attempt to
   *     seamlessly join an ongoing playback, in milliseconds.
   * @return This factory, for convenience.
   */
  @CanIgnoreReturnValue
  open fun setAllowedVideoJoiningTimeMs(allowedVideoJoiningTimeMs: Long): DefaultRenderersFactory {
    this.allowedVideoJoiningTimeMs = allowedVideoJoiningTimeMs
    return this
  }

  override fun createRenderers(
      eventHandler: Handler?,
      videoRendererEventListener: VideoRendererEventListener?,
      audioRendererEventListener: AudioRendererEventListener?,
      textRendererOutput: TextOutput?,
      metadataRendererOutput: MetadataOutput?
  ): Array<Renderer?>? {
    val renderersList = ArrayList<Renderer>()
    buildVideoRenderers(
        context,
        extensionRendererMode,
        mediaCodecSelector,
        enableDecoderFallback,
        eventHandler,
        videoRendererEventListener,
        allowedVideoJoiningTimeMs,
        renderersList)
    val audioSink =
        buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams, enableOffload)
    if (audioSink != null) {
      buildAudioRenderers(
          context,
          extensionRendererMode,
          mediaCodecSelector,
          enableDecoderFallback,
          audioSink,
          eventHandler,
          audioRendererEventListener,
          renderersList)
    }
    if (eventHandler != null) {
      val looper = eventHandler.looper
      if (textRendererOutput != null) {
        buildTextRenderers(
            context,
            textRendererOutput,
            looper,
            extensionRendererMode,
            renderersList)
      }
      if (metadataRendererOutput != null) {
        buildMetadataRenderers(
            context,
            metadataRendererOutput,
            looper,
            extensionRendererMode,
            renderersList)
      }
    }
    buildCameraMotionRenderers(context, extensionRendererMode, renderersList)
    buildMiscellaneousRenderers(context, eventHandler, extensionRendererMode, renderersList)
    return renderersList.toArray(arrayOfNulls(0))
  }

  /**
   * Builds video renderers for use by the player.
   *
   * @param context The [Context] associated with the player.
   * @param extensionRendererMode The extension renderer mode.
   * @param mediaCodecSelector A decoder selector.
   * @param enableDecoderFallback Whether to enable fallback to lower-priority decoders if decoder
   *     initialization fails. This may result in using a decoder that is slower/less efficient than
   *     the primary decoder.
   * @param eventHandler A handler associated with the main thread's looper.
   * @param eventListener An event listener.
   * @param allowedVideoJoiningTimeMs The maximum duration for which video renderers can attempt to
   *     seamlessly join an ongoing playback, in milliseconds.
   * @param out An array to which the built renderers should be appended.
   */
  protected open fun buildVideoRenderers(
      context: Context,
      @ExtensionRendererMode extensionRendererMode: Int,
      mediaCodecSelector: MediaCodecSelector,
      enableDecoderFallback: Boolean,
      eventHandler: Handler?,
      eventListener: VideoRendererEventListener?,
      allowedVideoJoiningTimeMs: Long,
      out: ArrayList<Renderer>
  ) {
    val videoRenderer =
        MediaCodecVideoRenderer(
            context,
            getCodecAdapterFactory(),
            mediaCodecSelector,
            allowedVideoJoiningTimeMs,
            enableDecoderFallback,
            eventHandler,
            eventListener,
            MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY)
    out.add(videoRenderer)

    if (extensionRendererMode == EXTENSION_RENDERER_MODE_OFF) {
      return
    }
    var extensionRendererIndex = out.size
    if (extensionRendererMode == EXTENSION_RENDERER_MODE_PREFER) {
      extensionRendererIndex--
    }

    try {
      // Full class names used for constructor args so the LINT rule triggers if any of them move.
      val clazz = Class.forName("com.google.android.exoplayer2.ext.vp9.LibvpxVideoRenderer")
      val constructor =
          clazz.getConstructor(
              Long::class.javaPrimitiveType,
              Handler::class.java,
              VideoRendererEventListener::class.java,
              Int::class.javaPrimitiveType)
      val renderer =
          constructor.newInstance(
              allowedVideoJoiningTimeMs,
              eventHandler,
              eventListener,
              MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY) as Renderer
      out.add(extensionRendererIndex++, renderer)
      Log.i(TAG, "Loaded LibvpxVideoRenderer.")
    } catch (e: ClassNotFoundException) {
      // Expected if the app was built without the extension.
    } catch (e: Exception) {
      // The extension is present, but instantiation failed.
      throw RuntimeException("Error instantiating VP9 extension", e)
    }

    try {
      // Full class names used for constructor args so the LINT rule triggers if any of them move.
      val clazz = Class.forName("com.google.android.exoplayer2.ext.av1.Libgav1VideoRenderer")
      val constructor =
          clazz.getConstructor(
              Long::class.javaPrimitiveType,
              Handler::class.java,
              VideoRendererEventListener::class.java,
              Int::class.javaPrimitiveType)
      val renderer =
          constructor.newInstance(
              allowedVideoJoiningTimeMs,
              eventHandler,
              eventListener,
              MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY) as Renderer
      out.add(extensionRendererIndex++, renderer)
      Log.i(TAG, "Loaded Libgav1VideoRenderer.")
    } catch (e: ClassNotFoundException) {
      // Expected if the app was built without the extension.
    } catch (e: Exception) {
      // The extension is present, but instantiation failed.
      throw RuntimeException("Error instantiating AV1 extension", e)
    }
  }

  /**
   * Builds audio renderers for use by the player.
   *
   * @param context The [Context] associated with the player.
   * @param extensionRendererMode The extension renderer mode.
   * @param mediaCodecSelector A decoder selector.
   * @param enableDecoderFallback Whether to enable fallback to lower-priority decoders if decoder
   *     initialization fails. This may result in using a decoder that is slower/less efficient than
   *     the primary decoder.
   * @param audioSink A sink to which the renderers will output.
   * @param eventHandler A handler to use when invoking event listeners and outputs.
   * @param eventListener An event listener.
   * @param out An array to which the built renderers should be appended.
   */
  protected open fun buildAudioRenderers(
      context: Context,
      @ExtensionRendererMode extensionRendererMode: Int,
      mediaCodecSelector: MediaCodecSelector,
      enableDecoderFallback: Boolean,
      audioSink: AudioSink,
      eventHandler: Handler?,
      eventListener: AudioRendererEventListener?,
      out: ArrayList<Renderer>
  ) {
    val audioRenderer =
        MediaCodecAudioRenderer(
            context,
            getCodecAdapterFactory(),
            mediaCodecSelector,
            enableDecoderFallback,
            eventHandler,
            eventListener,
            audioSink)
    out.add(audioRenderer)

    if (extensionRendererMode == EXTENSION_RENDERER_MODE_OFF) {
      return
    }
    var extensionRendererIndex = out.size
    if (extensionRendererMode == EXTENSION_RENDERER_MODE_PREFER) {
      extensionRendererIndex--
    }

    try {
      val clazz = Class.forName("com.google.android.exoplayer2.decoder.midi.MidiRenderer")
      val constructor = clazz.getConstructor()
      val renderer = constructor.newInstance() as Renderer
      out.add(extensionRendererIndex++, renderer)
      Log.i(TAG, "Loaded MidiRenderer.")
    } catch (e: ClassNotFoundException) {
      // Expected if the app was built without the extension.
    } catch (e: Exception) {
      // The extension is present, but instantiation failed.
      throw RuntimeException("Error instantiating MIDI extension", e)
    }

    try {
      // Full class names used for constructor args so the LINT rule triggers if any of them move.
      val clazz = Class.forName("com.google.android.exoplayer2.ext.opus.LibopusAudioRenderer")
      val constructor =
          clazz.getConstructor(
              Handler::class.java,
              AudioRendererEventListener::class.java,
              AudioSink::class.java)
      val renderer = constructor.newInstance(eventHandler, eventListener, audioSink) as Renderer
      out.add(extensionRendererIndex++, renderer)
      Log.i(TAG, "Loaded LibopusAudioRenderer.")
    } catch (e: ClassNotFoundException) {
      // Expected if the app was built without the extension.
    } catch (e: Exception) {
      // The extension is present, but instantiation failed.
      throw RuntimeException("Error instantiating Opus extension", e)
    }

    try {
      // Full class names used for constructor args so the LINT rule triggers if any of them move.
      val clazz = Class.forName("com.google.android.exoplayer2.ext.flac.LibflacAudioRenderer")
      val constructor =
          clazz.getConstructor(
              Handler::class.java,
              AudioRendererEventListener::class.java,
              AudioSink::class.java)
      val renderer = constructor.newInstance(eventHandler, eventListener, audioSink) as Renderer
      out.add(extensionRendererIndex++, renderer)
      Log.i(TAG, "Loaded LibflacAudioRenderer.")
    } catch (e: ClassNotFoundException) {
      // Expected if the app was built without the extension.
    } catch (e: Exception) {
      // The extension is present, but instantiation failed.
      throw RuntimeException("Error instantiating FLAC extension", e)
    }

    try {
      // Full class names used for constructor args so the LINT rule triggers if any of them move.
      val clazz = Class.forName("com.google.android.exoplayer2.ext.ffmpeg.FfmpegAudioRenderer")
      val constructor =
          clazz.getConstructor(
              Handler::class.java,
              AudioRendererEventListener::class.java,
              AudioSink::class.java)
      val renderer = constructor.newInstance(eventHandler, eventListener, audioSink) as Renderer
      out.add(extensionRendererIndex++, renderer)
      Log.i(TAG, "Loaded FfmpegAudioRenderer.")
    } catch (e: ClassNotFoundException) {
      // Expected if the app was built without the extension.
    } catch (e: Exception) {
      // The extension is present, but instantiation failed.
      throw RuntimeException("Error instantiating FFmpeg extension", e)
    }
  }

  /**
   * Builds text renderers for use by the player.
   *
   * @param context The [Context] associated with the player.
   * @param output An output for the renderers.
   * @param outputLooper The looper associated with the thread on which the output should be called.
   * @param extensionRendererMode The extension renderer mode.
   * @param out An array to which the built renderers should be appended.
   */
  protected open fun buildTextRenderers(
      context: Context,
      output: TextOutput,
      outputLooper: Looper,
      @ExtensionRendererMode extensionRendererMode: Int,
      out: ArrayList<Renderer>
  ) {
    out.add(TextRenderer(output, outputLooper))
  }

  /**
   * Builds metadata renderers for use by the player.
   *
   * @param context The [Context] associated with the player.
   * @param output An output for the renderers.
   * @param outputLooper The looper associated with the thread on which the output should be called.
   * @param extensionRendererMode The extension renderer mode.
   * @param out An array to which the built renderers should be appended.
   */
  protected open fun buildMetadataRenderers(
      context: Context,
      output: MetadataOutput,
      outputLooper: Looper,
      @ExtensionRendererMode extensionRendererMode: Int,
      out: ArrayList<Renderer>
  ) {
    out.add(MetadataRenderer(output, outputLooper))
  }

  /**
   * Builds camera motion renderers for use by the player.
   *
   * @param context The [Context] associated with the player.
   * @param extensionRendererMode The extension renderer mode.
   * @param out An array to which the built renderers should be appended.
   */
  protected open fun buildCameraMotionRenderers(
      context: Context,
      @ExtensionRendererMode extensionRendererMode: Int,
      out: ArrayList<Renderer>
  ) {
    out.add(CameraMotionRenderer())
  }

  /**
   * Builds any miscellaneous renderers used by the player.
   *
   * @param context The [Context] associated with the player.
   * @param eventHandler A handler to use when invoking event listeners and outputs.
   * @param extensionRendererMode The extension renderer mode.
   * @param out An array to which the built renderers should be appended.
   */
  protected open fun buildMiscellaneousRenderers(
      context: Context,
      eventHandler: Handler?,
      @ExtensionRendererMode extensionRendererMode: Int,
      out: ArrayList<Renderer>
  ) {
    // Do nothing.
  }

  /**
   * Builds an [AudioSink] to which the audio renderers will output.
   *
   * @param context The [Context] associated with the player.
   * @param enableFloatOutput Whether to enable use of floating point audio output, if available.
   * @param enableAudioTrackPlaybackParams Whether to enable setting playback speed using [android.media.AudioTrack.setPlaybackParams], if supported.
   * @param enableOffload Whether to enable use of audio offload for supported formats, if
   *     available.
   * @return The [AudioSink] to which the audio renderers will output. May be `null` if
   *     no audio renderers are required. If `null` is returned then [buildAudioRenderers] will not be called.
   */
  protected open fun buildAudioSink(
      context: Context,
      enableFloatOutput: Boolean,
      enableAudioTrackPlaybackParams: Boolean,
      enableOffload: Boolean
  ): AudioSink? {
    return DefaultAudioSink.Builder()
        .setAudioCapabilities(AudioCapabilities.getCapabilities(context))
        .setEnableFloatOutput(enableFloatOutput)
        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
        .setOffloadMode(
            if (enableOffload)
              DefaultAudioSink.OFFLOAD_MODE_ENABLED_GAPLESS_REQUIRED
            else
              DefaultAudioSink.OFFLOAD_MODE_DISABLED)
        .build()
  }

  /**
   * Returns the [MediaCodecAdapter.Factory] that will be used when creating [com.google.android.exoplayer2.mediacodec.MediaCodecRenderer] instances.
   */
  protected open fun getCodecAdapterFactory(): MediaCodecAdapter.Factory {
    return codecAdapterFactory
  }

  companion object {
    /**
     * The default maximum duration for which a video renderer can attempt to seamlessly join an
     * ongoing playback.
     */
    const val DEFAULT_ALLOWED_VIDEO_JOINING_TIME_MS: Long = 5000

    /** Do not allow use of extension renderers. */
    const val EXTENSION_RENDERER_MODE_OFF = 0

    /**
     * Allow use of extension renderers. Extension renderers are indexed after core renderers of the
     * same type. A [com.google.android.exoplayer2.trackselection.TrackSelector] that prefers the first suitable renderer will therefore
     * prefer to use a core renderer to an extension renderer in the case that both are able to play a
     * given track.
     */
    const val EXTENSION_RENDERER_MODE_ON = 1

    /**
     * Allow use of extension renderers. Extension renderers are indexed before core renderers of the
     * same type. A [com.google.android.exoplayer2.trackselection.TrackSelector] that prefers the first suitable renderer will therefore
     * prefer to use an extension renderer to a core renderer in the case that both are able to play a
     * given track.
     */
    const val EXTENSION_RENDERER_MODE_PREFER = 2

    /**
     * The maximum number of frames that can be dropped between invocations of [VideoRendererEventListener.onDroppedFrames].
     */
    const val MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY = 50

    private const val TAG = "DefaultRenderersFactory"
  }
}
