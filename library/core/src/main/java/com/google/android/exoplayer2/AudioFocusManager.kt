/*
 * Copyright (C) 2018 The Android Open Source Project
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
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import androidx.annotation.IntDef
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import com.google.android.exoplayer2.audio.AudioAttributes
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.Util
import java.lang.annotation.Documented
import java.lang.annotation.Retention
import java.lang.annotation.RetentionPolicy

/** Manages requesting and responding to changes in audio focus. */
internal class AudioFocusManager(
  context: Context,
  eventHandler: Handler,
  private var playerControl: PlayerControl?,
) {

  /** Interface to allow AudioFocusManager to give commands to a player. */
  interface PlayerControl {
    /**
     * Called when the volume multiplier on the player should be changed.
     *
     * @param volumeMultiplier The new volume multiplier.
     */
    fun setVolumeMultiplier(volumeMultiplier: Float)

    /**
     * Called when a command must be executed on the player.
     *
     * @param playerCommand The command that must be executed.
     */
    fun executePlayerCommand(@PlayerCommand playerCommand: Int)
  }

  /**
   * Player commands. One of [PLAYER_COMMAND_DO_NOT_PLAY], [PLAYER_COMMAND_WAIT_FOR_CALLBACK] or [PLAYER_COMMAND_PLAY_WHEN_READY].
   */
  @Documented
  @Retention(RetentionPolicy.SOURCE)
  @Target(
    AnnotationTarget.TYPE,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.VALUE_PARAMETER,
    AnnotationTarget.FUNCTION,
  )
  @IntDef(
    PLAYER_COMMAND_DO_NOT_PLAY,
    PLAYER_COMMAND_WAIT_FOR_CALLBACK,
    PLAYER_COMMAND_PLAY_WHEN_READY
  )
  annotation class PlayerCommand

  /** Audio focus state. */
  @Documented
  @Retention(RetentionPolicy.SOURCE)
  @Target(
    AnnotationTarget.TYPE,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.VALUE_PARAMETER,
    AnnotationTarget.FUNCTION,
  )
  @IntDef(
    AUDIO_FOCUS_STATE_NO_FOCUS,
    AUDIO_FOCUS_STATE_HAVE_FOCUS,
    AUDIO_FOCUS_STATE_LOSS_TRANSIENT,
    AUDIO_FOCUS_STATE_LOSS_TRANSIENT_DUCK
  )
  private annotation class AudioFocusState

  /** Audio focus types. One of [AUDIOFOCUS_NONE], [AUDIOFOCUS_GAIN], [AUDIOFOCUS_GAIN_TRANSIENT], [AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK] or [AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE]. */
  @Documented
  @Retention(RetentionPolicy.SOURCE)
  @Target(
    AnnotationTarget.TYPE,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.VALUE_PARAMETER,
    AnnotationTarget.FUNCTION,
  )
  @IntDef(
    AUDIOFOCUS_NONE,
    AUDIOFOCUS_GAIN,
    AUDIOFOCUS_GAIN_TRANSIENT,
    AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
    AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
  )
  private annotation class AudioFocusGain

  private val audioManager: AudioManager =
    checkNotNull(context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager?)!!
  private val focusListener: AudioFocusListener = AudioFocusListener(eventHandler)
  private var audioAttributes: AudioAttributes? = null

  @AudioFocusState private var audioFocusState: Int = AUDIO_FOCUS_STATE_NO_FOCUS
  @AudioFocusGain private var focusGainToRequest: Int = AUDIOFOCUS_NONE

  /** Gets the current player volume multiplier. */
  var volumeMultiplier: Float = VOLUME_MULTIPLIER_DEFAULT
    private set

  private var audioFocusRequest: AudioFocusRequest? = null
  private var rebuildAudioFocusRequest: Boolean = false

  /**
   * Sets audio attributes that should be used to manage audio focus.
   *
   * <p>Call [updateAudioFocus] to update the audio focus based on these attributes.
   *
   * @param audioAttributes The audio attributes or `null` if audio focus should not be
   *     managed automatically.
   */
  fun setAudioAttributes(audioAttributes: AudioAttributes?) {
    if (!Util.areEqual(this.audioAttributes, audioAttributes)) {
      this.audioAttributes = audioAttributes
      focusGainToRequest = convertAudioAttributesToFocusGain(audioAttributes)
      Assertions.checkArgument(
        focusGainToRequest == AUDIOFOCUS_GAIN || focusGainToRequest == AUDIOFOCUS_NONE,
        "Automatic handling of audio focus is only available for USAGE_MEDIA and USAGE_GAME."
      )
    }
  }

  /**
   * Called by the player to abandon or request audio focus based on the desired player state.
   *
   * @param playWhenReady The desired value of playWhenReady.
   * @param playbackState The desired playback state.
   * @return A [PlayerCommand] to execute on the player.
   */
  @PlayerCommand
  fun updateAudioFocus(
    playWhenReady: Boolean,
    @Player.State playbackState: Int
  ): Int {
    if (shouldAbandonAudioFocusIfHeld(playbackState)) {
      abandonAudioFocusIfHeld()
      return if (playWhenReady) PLAYER_COMMAND_PLAY_WHEN_READY else PLAYER_COMMAND_DO_NOT_PLAY
    }
    return if (playWhenReady) requestAudioFocus() else PLAYER_COMMAND_DO_NOT_PLAY
  }

  /**
   * Called when the manager is no longer required. Audio focus will be released without making any
   * calls to the [PlayerControl].
   */
  fun release() {
    playerControl = null
    abandonAudioFocusIfHeld()
  }

  // Internal methods.

  @VisibleForTesting
  internal fun getFocusListener(): AudioManager.OnAudioFocusChangeListener {
    return focusListener
  }

  private fun shouldAbandonAudioFocusIfHeld(@Player.State playbackState: Int): Boolean {
    return playbackState == Player.STATE_IDLE || focusGainToRequest != AUDIOFOCUS_GAIN
  }

  @Suppress("NewApi")
  @PlayerCommand
  private fun requestAudioFocus(): Int {
    if (audioFocusState == AUDIO_FOCUS_STATE_HAVE_FOCUS) {
      return PLAYER_COMMAND_PLAY_WHEN_READY
    }
    val requestResult = if (Util.SDK_INT >= 26) requestAudioFocusV26() else requestAudioFocusDefault()
    return if (requestResult == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
      setAudioFocusState(AUDIO_FOCUS_STATE_HAVE_FOCUS)
      PLAYER_COMMAND_PLAY_WHEN_READY
    } else {
      setAudioFocusState(AUDIO_FOCUS_STATE_NO_FOCUS)
      PLAYER_COMMAND_DO_NOT_PLAY
    }
  }

  @Suppress("NewApi")
  private fun abandonAudioFocusIfHeld() {
    if (audioFocusState == AUDIO_FOCUS_STATE_NO_FOCUS) {
      return
    }
    if (Util.SDK_INT >= 26) {
      abandonAudioFocusV26()
    } else {
      abandonAudioFocusDefault()
    }
    setAudioFocusState(AUDIO_FOCUS_STATE_NO_FOCUS)
  }

  @Suppress("DEPRECATION")
  private fun requestAudioFocusDefault(): Int {
    return audioManager.requestAudioFocus(
      focusListener,
      Util.getStreamTypeForAudioUsage(checkNotNull(audioAttributes)!!.usage),
      focusGainToRequest
    )
  }

  @RequiresApi(26)
  private fun requestAudioFocusV26(): Int {
    if (audioFocusRequest == null || rebuildAudioFocusRequest) {
      val builder =
        if (audioFocusRequest == null) {
          AudioFocusRequest.Builder(focusGainToRequest)
        } else {
          AudioFocusRequest.Builder(audioFocusRequest!!)
        }

      val willPauseWhenDucked = willPauseWhenDucked()
      audioFocusRequest =
        builder
          .setAudioAttributes(
            checkNotNull(audioAttributes)!!.audioAttributesV21!!.audioAttributes
          )
          .setWillPauseWhenDucked(willPauseWhenDucked)
          .setOnAudioFocusChangeListener(focusListener)
          .build()

      rebuildAudioFocusRequest = false
    }
    return audioManager.requestAudioFocus(audioFocusRequest!!)
  }

  @Suppress("DEPRECATION")
  private fun abandonAudioFocusDefault() {
    audioManager.abandonAudioFocus(focusListener)
  }

  @RequiresApi(26)
  private fun abandonAudioFocusV26() {
    if (audioFocusRequest != null) {
      audioManager.abandonAudioFocusRequest(audioFocusRequest!!)
    }
  }

  private fun willPauseWhenDucked(): Boolean {
    return audioAttributes != null && audioAttributes!!.contentType == C.AUDIO_CONTENT_TYPE_SPEECH
  }

  private fun setAudioFocusState(@AudioFocusState audioFocusState: Int) {
    if (this.audioFocusState == audioFocusState) {
      return
    }
    this.audioFocusState = audioFocusState

    val volumeMultiplier =
      if (audioFocusState == AUDIO_FOCUS_STATE_LOSS_TRANSIENT_DUCK) {
        VOLUME_MULTIPLIER_DUCK
      } else {
        VOLUME_MULTIPLIER_DEFAULT
      }
    if (this.volumeMultiplier == volumeMultiplier) {
      return
    }
    this.volumeMultiplier = volumeMultiplier
    playerControl?.setVolumeMultiplier(volumeMultiplier)
  }

  private fun handlePlatformAudioFocusChange(focusChange: Int) {
    when (focusChange) {
      AudioManager.AUDIOFOCUS_GAIN -> {
        setAudioFocusState(AUDIO_FOCUS_STATE_HAVE_FOCUS)
        executePlayerCommand(PLAYER_COMMAND_PLAY_WHEN_READY)
      }
      AudioManager.AUDIOFOCUS_LOSS -> {
        executePlayerCommand(PLAYER_COMMAND_DO_NOT_PLAY)
        abandonAudioFocusIfHeld()
      }
      AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT || willPauseWhenDucked()) {
          executePlayerCommand(PLAYER_COMMAND_WAIT_FOR_CALLBACK)
          setAudioFocusState(AUDIO_FOCUS_STATE_LOSS_TRANSIENT)
        } else {
          setAudioFocusState(AUDIO_FOCUS_STATE_LOSS_TRANSIENT_DUCK)
        }
      }
      else -> Log.w(TAG, "Unknown focus change type: $focusChange")
    }
  }

  private fun executePlayerCommand(@PlayerCommand playerCommand: Int) {
    playerControl?.executePlayerCommand(playerCommand)
  }

  // Internal audio focus listener.

  private inner class AudioFocusListener(
    private val eventHandler: Handler
  ) : AudioManager.OnAudioFocusChangeListener {
    override fun onAudioFocusChange(focusChange: Int) {
      eventHandler.post { handlePlatformAudioFocusChange(focusChange) }
    }
  }

  companion object {
    /** Do not play. */
    const val PLAYER_COMMAND_DO_NOT_PLAY: Int = -1

    /** Do not play now. Wait for callback to play. */
    const val PLAYER_COMMAND_WAIT_FOR_CALLBACK: Int = 0

    /** Play freely. */
    const val PLAYER_COMMAND_PLAY_WHEN_READY: Int = 1

    /** No audio focus is currently being held. */
    private const val AUDIO_FOCUS_STATE_NO_FOCUS = 0

    /** The requested audio focus is currently held. */
    private const val AUDIO_FOCUS_STATE_HAVE_FOCUS = 1

    /** Audio focus has been temporarily lost. */
    private const val AUDIO_FOCUS_STATE_LOSS_TRANSIENT = 2

    /** Audio focus has been temporarily lost, but playback may continue with reduced volume. */
    private const val AUDIO_FOCUS_STATE_LOSS_TRANSIENT_DUCK = 3

    @Suppress("InlinedApi")
    private const val AUDIOFOCUS_NONE = AudioManager.AUDIOFOCUS_NONE

    private const val AUDIOFOCUS_GAIN = AudioManager.AUDIOFOCUS_GAIN
    private const val AUDIOFOCUS_GAIN_TRANSIENT = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
    private const val AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK =
      AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK

    @Suppress("InlinedApi")
    private const val AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE =
      AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE

    private const val TAG = "AudioFocusManager"

    private const val VOLUME_MULTIPLIER_DUCK = 0.2f
    private const val VOLUME_MULTIPLIER_DEFAULT = 1.0f

    /**
     * Converts [AudioAttributes] to one of the audio focus request.
     *
     * <p>This follows the class Javadoc of [AudioFocusRequest].
     *
     * @param audioAttributes The audio attributes associated with this focus request.
     * @return The type of audio focus gain that should be requested.
     */
    private fun convertAudioAttributesToFocusGain(
      audioAttributes: AudioAttributes?
    ): Int {
      if (audioAttributes == null) {
        // Don't handle audio focus. It may be either video only contents or developers
        // want to have more finer grained control. (e.g. adding audio focus listener)
        return AUDIOFOCUS_NONE
      }

      return when (audioAttributes.usage) {
        // USAGE_VOICE_COMMUNICATION_SIGNALLING is for DTMF that may happen multiple times
        // during the phone call when AUDIOFOCUS_GAIN_TRANSIENT is requested for that.
        // Don't request audio focus here.
        C.USAGE_VOICE_COMMUNICATION_SIGNALLING -> AUDIOFOCUS_NONE

        // Javadoc says 'AUDIOFOCUS_GAIN: Examples of uses of this focus gain are for music
        // playback, for a game or a video player'
        C.USAGE_GAME, C.USAGE_MEDIA -> AUDIOFOCUS_GAIN

        // Special usages: USAGE_UNKNOWN shouldn't be used. Request audio focus to prevent
        // multiple media playback happen at the same time.
        C.USAGE_UNKNOWN -> {
          Log.w(
            TAG,
            "Specify a proper usage in the audio attributes for audio focus handling. Using AUDIOFOCUS_GAIN by default."
          )
          AUDIOFOCUS_GAIN
        }

        // Javadoc says 'AUDIOFOCUS_GAIN_TRANSIENT: An example is for playing an alarm, or
        // during a VoIP call'
        C.USAGE_ALARM, C.USAGE_VOICE_COMMUNICATION -> AUDIOFOCUS_GAIN_TRANSIENT

        // Javadoc says 'AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK: Examples are when playing
        // driving directions or notifications'
        C.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
        C.USAGE_ASSISTANCE_SONIFICATION,
        C.USAGE_NOTIFICATION,
        C.USAGE_NOTIFICATION_COMMUNICATION_DELAYED,
        C.USAGE_NOTIFICATION_COMMUNICATION_INSTANT,
        C.USAGE_NOTIFICATION_COMMUNICATION_REQUEST,
        C.USAGE_NOTIFICATION_EVENT,
        C.USAGE_NOTIFICATION_RINGTONE -> AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK

        // Javadoc says 'AUDIOFOCUS_GAIN_EXCLUSIVE: This is typically used if you are doing
        // audio recording or speech recognition'.
        // Assistant is considered as both recording and notifying developer
        C.USAGE_ASSISTANT -> {
          if (Util.SDK_INT >= 19) {
            AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
          } else {
            AUDIOFOCUS_GAIN_TRANSIENT
          }
        }

        // Special usages:
        C.USAGE_ASSISTANCE_ACCESSIBILITY -> {
          if (audioAttributes.contentType == C.AUDIO_CONTENT_TYPE_SPEECH) {
            // Voice shouldn't be interrupted by other playback.
            AUDIOFOCUS_GAIN_TRANSIENT
          } else {
            AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
          }
        }

        else -> {
          Log.w(TAG, "Unidentified audio usage: " + audioAttributes.usage)
          AUDIOFOCUS_NONE
        }
      }
    }
  }
}
