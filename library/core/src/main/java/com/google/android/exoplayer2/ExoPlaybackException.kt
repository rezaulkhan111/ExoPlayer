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

import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import androidx.annotation.CheckResult
import androidx.annotation.IntDef
import com.google.android.exoplayer2.C.FormatSupport
import com.google.android.exoplayer2.source.MediaPeriodId
import com.google.android.exoplayer2.source.MediaSource
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Util
import java.io.IOException

/** Thrown when a non locally recoverable playback failure occurs. */
class ExoPlaybackException : PlaybackException {

  /**
   * The type of source that produced the error. One of [TYPE_SOURCE], [TYPE_RENDERER],
   * [TYPE_UNEXPECTED] or [TYPE_REMOTE]. Note that new types may be added in the
   * future and error handling should handle unknown type values.
   */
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
  @IntDef(TYPE_SOURCE, TYPE_RENDERER, TYPE_UNEXPECTED, TYPE_REMOTE)
  annotation class Type

  /** The [Type] of the playback failure. */
  @Type @JvmField val type: Int

  /** If [type] is [TYPE_RENDERER], this is the name of the renderer. */
  @JvmField val rendererName: String?

  /** If [type] is [TYPE_RENDERER], this is the index of the renderer. */
  @JvmField val rendererIndex: Int

  /**
   * If [type] is [TYPE_RENDERER], this is the [Format] the renderer was using
   * at the time of the exception, or null if the renderer wasn't using a [Format].
   */
  @JvmField val rendererFormat: Format?

  /**
   * If [type] is [TYPE_RENDERER], this is the level of [FormatSupport] of the
   * renderer for [rendererFormat]. If [rendererFormat] is null, this is [C.FORMAT_HANDLED].
   */
  @FormatSupport @JvmField val rendererFormatSupport: Int

  /** The [MediaPeriodId] of the media associated with this error, or null if undetermined. */
  @JvmField val mediaPeriodId: MediaPeriodId?

  /**
   * If [type] is [TYPE_RENDERER], this field indicates whether the error may be
   * recoverable by disabling and re-enabling (but *not* resetting) the renderers. For other
   * [Type] types this field will always be `false`.
   */
  @JvmField internal val isRecoverable: Boolean

  private constructor(@Type type: Int, cause: Throwable, @ErrorCode errorCode: Int) : this(
      type,
      cause,
      /* customMessage= */ null,
      errorCode,
      /* rendererName= */ null,
      /* rendererIndex= */ C.INDEX_UNSET,
      /* rendererFormat= */ null,
      /* rendererFormatSupport= */ C.FORMAT_HANDLED,
      /* isRecoverable= */ false)

  private constructor(
      @Type type: Int,
      cause: Throwable?,
      customMessage: String?,
      @ErrorCode errorCode: Int,
      rendererName: String?,
      rendererIndex: Int,
      rendererFormat: Format?,
      @FormatSupport rendererFormatSupport: Int,
      isRecoverable: Boolean
  ) : this(
      deriveMessage(
          type,
          customMessage,
          rendererName,
          rendererIndex,
          rendererFormat,
          rendererFormatSupport),
      cause,
      errorCode,
      type,
      rendererName,
      rendererIndex,
      rendererFormat,
      rendererFormatSupport,
      /* mediaPeriodId= */ null,
      /* timestampMs= */ SystemClock.elapsedRealtime(),
      isRecoverable)

  internal constructor(bundle: Bundle) : super(bundle) {
    type = bundle.getInt(keyForField(FIELD_TYPE), /* defaultValue= */ TYPE_UNEXPECTED)
    rendererName = bundle.getString(keyForField(FIELD_RENDERER_NAME))
    rendererIndex =
        bundle.getInt(keyForField(FIELD_RENDERER_INDEX), /* defaultValue= */ C.INDEX_UNSET)
    val rendererFormatBundle = bundle.getBundle(keyForField(FIELD_RENDERER_FORMAT))
    rendererFormat =
        if (rendererFormatBundle == null) null else Format.CREATOR.fromBundle(rendererFormatBundle)
    rendererFormatSupport =
        bundle.getInt(
            keyForField(FIELD_RENDERER_FORMAT_SUPPORT), /* defaultValue= */ C.FORMAT_HANDLED)
    isRecoverable = bundle.getBoolean(keyForField(FIELD_IS_RECOVERABLE), /* defaultValue= */ false)
    mediaPeriodId = null
  }

  private constructor(
      message: String?,
      cause: Throwable?,
      @ErrorCode errorCode: Int,
      @Type type: Int,
      rendererName: String?,
      rendererIndex: Int,
      rendererFormat: Format?,
      @FormatSupport rendererFormatSupport: Int,
      mediaPeriodId: MediaPeriodId?,
      timestampMs: Long,
      isRecoverable: Boolean
  ) : super(message, cause, errorCode, timestampMs) {
    Assertions.checkArgument(!isRecoverable || type == TYPE_RENDERER)
    Assertions.checkArgument(cause != null || type == TYPE_REMOTE)
    this.type = type
    this.rendererName = rendererName
    this.rendererIndex = rendererIndex
    this.rendererFormat = rendererFormat
    this.rendererFormatSupport = rendererFormatSupport
    this.mediaPeriodId = mediaPeriodId
    this.isRecoverable = isRecoverable
  }

  /**
   * Retrieves the underlying error when [type] is [TYPE_SOURCE].
   *
   * @throws IllegalStateException If [type] is not [TYPE_SOURCE].
   */
  fun getSourceException(): IOException {
    Assertions.checkState(type == TYPE_SOURCE)
    return Assertions.checkNotNull(cause) as IOException
  }

  /**
   * Retrieves the underlying error when [type] is [TYPE_RENDERER].
   *
   * @throws IllegalStateException If [type] is not [TYPE_RENDERER].
   */
  fun getRendererException(): Exception {
    Assertions.checkState(type == TYPE_RENDERER)
    return Assertions.checkNotNull(cause) as Exception
  }

  /**
   * Retrieves the underlying error when [type] is [TYPE_UNEXPECTED].
   *
   * @throws IllegalStateException If [type] is not [TYPE_UNEXPECTED].
   */
  fun getUnexpectedException(): RuntimeException {
    Assertions.checkState(type == TYPE_UNEXPECTED)
    return Assertions.checkNotNull(cause) as RuntimeException
  }

  override fun errorInfoEquals(other: PlaybackException?): Boolean {
    if (!super.errorInfoEquals(other)) {
      return false
    }
    // We know that is not null and is an ExoPlaybackException because of the super call returning
    // true.
    val that = Util.castNonNull(other) as ExoPlaybackException
    return type == that.type &&
        Util.areEqual(rendererName, that.rendererName) &&
        rendererIndex == that.rendererIndex &&
        Util.areEqual(rendererFormat, that.rendererFormat) &&
        rendererFormatSupport == that.rendererFormatSupport &&
        Util.areEqual(mediaPeriodId, that.mediaPeriodId) &&
        isRecoverable == that.isRecoverable
  }

  /**
   * Returns a copy of this exception with the provided [MediaPeriodId].
   *
   * @param mediaPeriodId The [MediaPeriodId].
   * @return The copied exception.
   */
  @CheckResult
  internal fun copyWithMediaPeriodId(mediaPeriodId: MediaPeriodId?): ExoPlaybackException {
    return ExoPlaybackException(
        Util.castNonNull(message),
        cause,
        errorCode,
        type,
        rendererName,
        rendererIndex,
        rendererFormat,
        rendererFormatSupport,
        mediaPeriodId,
        timestampMs,
        isRecoverable)
  }

  override fun toBundle(): Bundle {
    val bundle = super.toBundle()
    bundle.putInt(keyForField(FIELD_TYPE), type)
    bundle.putString(keyForField(FIELD_RENDERER_NAME), rendererName)
    bundle.putInt(keyForField(FIELD_RENDERER_INDEX), rendererIndex)
    if (rendererFormat != null) {
      bundle.putBundle(keyForField(FIELD_RENDERER_FORMAT), rendererFormat.toBundle())
    }
    bundle.putInt(keyForField(FIELD_RENDERER_FORMAT_SUPPORT), rendererFormatSupport)
    bundle.putBoolean(keyForField(FIELD_IS_RECOVERABLE), isRecoverable)
    return bundle
  }

  companion object {
    /**
     * The error occurred loading data from a [MediaSource].
     *
     * <p>Call [getSourceException] to retrieve the underlying cause.
     */
    const val TYPE_SOURCE = 0

    /**
     * The error occurred in a [Renderer].
     *
     * <p>Call [getRendererException] to retrieve the underlying cause.
     */
    const val TYPE_RENDERER = 1

    /**
     * The error was an unexpected [RuntimeException].
     *
     * <p>Call [getUnexpectedException] to retrieve the underlying cause.
     */
    const val TYPE_UNEXPECTED = 2

    /**
     * The error occurred in a remote component.
     *
     * <p>Call [message] to retrieve the message associated with the error.
     */
    const val TYPE_REMOTE = 3

    /**
     * Creates an instance of type [TYPE_SOURCE].
     *
     * @param cause The cause of the failure.
     * @param errorCode See [errorCode].
     * @return The created instance.
     */
    @JvmStatic
    fun createForSource(cause: IOException, errorCode: Int): ExoPlaybackException {
      return ExoPlaybackException(TYPE_SOURCE, cause, errorCode)
    }

    /**
     * Creates an instance of type [TYPE_RENDERER].
     *
     * @param cause The cause of the failure.
     * @param rendererIndex The index of the renderer in which the failure occurred.
     * @param rendererFormat The [Format] the renderer was using at the time of the exception,
     *     or null if the renderer wasn't using a [Format].
     * @param rendererFormatSupport The [FormatSupport] of the renderer for `rendererFormat`.
     *     Ignored if `rendererFormat` is null.
     * @param isRecoverable If the failure can be recovered by disabling and re-enabling the renderer.
     * @param errorCode See [errorCode].
     * @return The created instance.
     */
    @JvmStatic
    fun createForRenderer(
        cause: Throwable,
        rendererName: String,
        rendererIndex: Int,
        rendererFormat: Format?,
        @FormatSupport rendererFormatSupport: Int,
        isRecoverable: Boolean,
        @ErrorCode errorCode: Int
    ): ExoPlaybackException {
      return ExoPlaybackException(
          TYPE_RENDERER,
          cause,
          /* customMessage= */ null,
          errorCode,
          rendererName,
          rendererIndex,
          rendererFormat,
          if (rendererFormat == null) C.FORMAT_HANDLED else rendererFormatSupport,
          isRecoverable)
    }

    /**
     * @deprecated Use [createForUnexpected] instead.
     */
    @Deprecated(
        "Use createForUnexpected(cause, ERROR_CODE_UNSPECIFIED) instead.",
        replaceWith = ReplaceWith("createForUnexpected(cause, ERROR_CODE_UNSPECIFIED)"))
    @JvmStatic
    fun createForUnexpected(cause: RuntimeException): ExoPlaybackException {
      return createForUnexpected(cause, ERROR_CODE_UNSPECIFIED)
    }

    /**
     * Creates an instance of type [TYPE_UNEXPECTED].
     *
     * @param cause The cause of the failure.
     * @param errorCode See [errorCode].
     * @return The created instance.
     */
    @JvmStatic
    fun createForUnexpected(
        cause: RuntimeException,
        @ErrorCode errorCode: Int
    ): ExoPlaybackException {
      return ExoPlaybackException(TYPE_UNEXPECTED, cause, errorCode)
    }

    /**
     * Creates an instance of type [TYPE_REMOTE].
     *
     * @param message The message associated with the error.
     * @return The created instance.
     */
    @JvmStatic
    fun createForRemote(message: String): ExoPlaybackException {
      return ExoPlaybackException(
          TYPE_REMOTE,
          /* cause= */ null,
          /* customMessage= */ message,
          ERROR_CODE_REMOTE_ERROR,
          /* rendererName= */ null,
          /* rendererIndex= */ C.INDEX_UNSET,
          /* rendererFormat= */ null,
          /* rendererFormatSupport= */ C.FORMAT_HANDLED,
          /* isRecoverable= */ false)
    }

    /** Object that can restore [ExoPlaybackException] from a [Bundle]. */
    @JvmField
    val CREATOR: Bundleable.Creator<ExoPlaybackException> =
        object : Bundleable.Creator<ExoPlaybackException> {
          override fun fromBundle(bundle: Bundle?): ExoPlaybackException {
            return ExoPlaybackException(bundle!!)
          }
        }

    private const val FIELD_CUSTOM_ID_BASE = 1000
    private val FIELD_TYPE = FIELD_CUSTOM_ID_BASE + 1
    private val FIELD_RENDERER_NAME = FIELD_CUSTOM_ID_BASE + 2
    private val FIELD_RENDERER_INDEX = FIELD_CUSTOM_ID_BASE + 3
    private val FIELD_RENDERER_FORMAT = FIELD_CUSTOM_ID_BASE + 4
    private val FIELD_RENDERER_FORMAT_SUPPORT = FIELD_CUSTOM_ID_BASE + 5
    private val FIELD_IS_RECOVERABLE = FIELD_CUSTOM_ID_BASE + 6

    private fun keyForField(field: Int): String {
      return field.toString(Character.MAX_RADIX)
    }

    private fun deriveMessage(
        @Type type: Int,
        customMessage: String?,
        rendererName: String?,
        rendererIndex: Int,
        rendererFormat: Format?,
        @FormatSupport rendererFormatSupport: Int
    ): String {
      var message: String = when (type) {
        TYPE_SOURCE -> "Source error"
        TYPE_RENDERER ->
            "$rendererName error, index=$rendererIndex, format=$rendererFormat, format_supported=${Util.getFormatSupportString(rendererFormatSupport)}"
        TYPE_REMOTE -> "Remote error"
        TYPE_UNEXPECTED -> "Unexpected runtime error"
        else -> "Unexpected runtime error"
      }
      if (!TextUtils.isEmpty(customMessage)) {
        message += ": $customMessage"
      }
      return message
    }
  }
}
