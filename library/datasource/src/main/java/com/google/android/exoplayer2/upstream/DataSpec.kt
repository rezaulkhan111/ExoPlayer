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
package com.google.android.exoplayer2.upstream

import android.net.Uri
import androidx.annotation.IntDef
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.ExoPlayerLibraryInfo
import com.google.android.exoplayer2.util.Assertions
import com.google.errorprone.annotations.CanIgnoreReturnValue
import java.util.Collections
import java.util.HashMap

/** Defines a region of data in a resource. */
class DataSpec private constructor(
    /** A [Uri] from which data belonging to the resource can be read. */
    @JvmField val uri: Uri,
    /**
     * The offset of the data located at [uri] within the resource.
     *
     * Equal to 0 unless [uri] provides access to a subset of the resource.
     */
    @JvmField val uriPositionOffset: Long,
    /**
     * The HTTP method to use when requesting the data. This value will be ignored by non-HTTP [DataSource] implementations.
     */
    @JvmField @HttpMethod val httpMethod: Int,
    /**
     * The HTTP request body, null otherwise. If the body is non-null, then `httpBody.length` will be non-zero.
     */
    @JvmField val httpBody: ByteArray?,
    httpRequestHeaders: Map<String, String>,
    /** The position of the data when read from [uri]. */
    @JvmField val position: Long,
    /** The length of the data, or [C.LENGTH_UNSET]. */
    @JvmField val length: Long,
    /**
     * A key that uniquely identifies the resource. Used for cache indexing. May be null if the data spec is not intended to be used in conjunction with a cache.
     */
    @JvmField val key: String?,
    /** Request [Flags flags]. */
    @JvmField @Flags val flags: Int,
    /** Application specific data. */
    @JvmField val customData: Any?
) {

  /**
   * Additional HTTP headers to use when requesting the data.
   */
  @JvmField val httpRequestHeaders: Map<String, String> =
      Collections.unmodifiableMap(HashMap(httpRequestHeaders))

  /**
   * The absolute position of the data in the resource.
   *
   * @deprecated Use [position] except for specific use cases where the absolute position within the resource is required.
   */
  @Deprecated("Use position or uriPositionOffset + position.")
  @JvmField val absoluteStreamPosition: Long = uriPositionOffset + position

  init {
    Assertions.checkArgument(uriPositionOffset + position >= 0)
    Assertions.checkArgument(position >= 0)
    Assertions.checkArgument(length > 0 || length == C.LENGTH_UNSET.toLong())
  }

  /**
   * Constructs an instance.
   *
   * @param uri [uri].
   */
  constructor(uri: Uri) : this(uri, /* position= */ 0, /* length= */ C.LENGTH_UNSET.toLong())

  /**
   * Constructs an instance.
   *
   * @param uri [uri].
   * @param position [position].
   * @param length [length].
   */
  constructor(
      uri: Uri,
      position: Long,
      length: Long
  ) : this(
      uri,
      /* uriPositionOffset= */ 0,
      HTTP_METHOD_GET,
      /* httpBody= */ null,
      /* httpRequestHeaders= */ Collections.emptyMap(),
      position,
      length,
      /* key= */ null,
      /* flags= */ 0,
      /* customData= */ null
  )

  /**
   * Constructs an instance.
   *
   * @deprecated Use [Builder].
   */
  @Deprecated("Use Builder.")
  @Suppress("DEPRECATION")
  constructor(uri: Uri, @Flags flags: Int) : this(uri, /* position= */ 0, C.LENGTH_UNSET.toLong(), /* key= */ null, flags)

  /**
   * Constructs an instance.
   *
   * @deprecated Use [Builder].
   */
  @Deprecated("Use Builder.")
  @Suppress("DEPRECATION")
  constructor(
      uri: Uri,
      position: Long,
      length: Long,
      key: String?
  ) : this(uri, position, position, length, key, /* flags= */ 0)

  /**
   * Constructs an instance.
   *
   * @deprecated Use [Builder].
   */
  @Deprecated("Use Builder.")
  @Suppress("DEPRECATION")
  constructor(
      uri: Uri,
      position: Long,
      length: Long,
      key: String?,
      @Flags flags: Int
  ) : this(uri, position, position, length, key, flags)

  /**
   * Constructs an instance.
   *
   * @deprecated Use [Builder].
   */
  @Deprecated("Use Builder.")
  @Suppress("DEPRECATION")
  constructor(
      uri: Uri,
      position: Long,
      length: Long,
      key: String?,
      @Flags flags: Int,
      httpRequestHeaders: Map<String, String>
  ) : this(
      uri,
      HTTP_METHOD_GET,
      /* httpBody= */ null,
      position,
      position,
      length,
      key,
      flags,
      httpRequestHeaders
  )

  /**
   * Constructs an instance.
   *
   * @deprecated Use [Builder].
   */
  @Deprecated("Use Builder.")
  @Suppress("DEPRECATION")
  constructor(
      uri: Uri,
      absoluteStreamPosition: Long,
      position: Long,
      length: Long,
      key: String?,
      @Flags flags: Int
  ) : this(uri, /* postBody= */ null, absoluteStreamPosition, position, length, key, flags)

  /**
   * Constructs an instance.
   *
   * @deprecated Use [Builder].
   */
  @Deprecated("Use Builder.")
  @Suppress("DEPRECATION")
  constructor(
      uri: Uri,
      postBody: ByteArray?,
      absoluteStreamPosition: Long,
      position: Long,
      length: Long,
      key: String?,
      @Flags flags: Int
  ) : this(
      uri,
      if (postBody != null) HTTP_METHOD_POST else HTTP_METHOD_GET,
      postBody,
      absoluteStreamPosition,
      position,
      length,
      key,
      flags
  )

  /**
   * Constructs an instance.
   *
   * @deprecated Use [Builder].
   */
  @Deprecated("Use Builder.")
  @Suppress("DEPRECATION")
  constructor(
      uri: Uri,
      @HttpMethod httpMethod: Int,
      httpBody: ByteArray?,
      absoluteStreamPosition: Long,
      position: Long,
      length: Long,
      key: String?,
      @Flags flags: Int
  ) : this(
      uri,
      httpMethod,
      httpBody,
      absoluteStreamPosition,
      position,
      length,
      key,
      flags,
      /* httpRequestHeaders= */ Collections.emptyMap()
  )

  /**
   * Constructs an instance.
   *
   * @deprecated Use [Builder].
   */
  @Deprecated("Use Builder.")
  constructor(
      uri: Uri,
      @HttpMethod httpMethod: Int,
      httpBody: ByteArray?,
      absoluteStreamPosition: Long,
      position: Long,
      length: Long,
      key: String?,
      @Flags flags: Int,
      httpRequestHeaders: Map<String, String>
  ) : this(
      uri,
      /* uriPositionOffset= */ absoluteStreamPosition - position,
      httpMethod,
      if (httpBody != null && httpBody.isNotEmpty()) httpBody else null,
      httpRequestHeaders,
      position,
      length,
      key,
      flags,
      /* customData= */ null
  )

  /** Returns whether the given flag is set. */
  fun isFlagSet(@Flags flag: Int): Boolean {
    return (this.flags and flag) == flag
  }

  /**
   * Returns the uppercase HTTP method name (e.g., "GET", "POST", "HEAD") corresponding to the
   * [httpMethod].
   */
  val httpMethodString: String
    get() = getStringForHttpMethod(httpMethod)

  /** Returns a [DataSpec.Builder] initialized with the values of this instance. */
  fun buildUpon(): Builder {
    return Builder(this)
  }

  /**
   * Returns a data spec that represents a subrange of the data defined by this DataSpec.
   */
  fun subrange(offset: Long): DataSpec {
    return subrange(offset, if (length == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else length - offset)
  }

  /**
   * Returns a data spec that represents a subrange of the data defined by this DataSpec.
   */
  fun subrange(offset: Long, length: Long): DataSpec {
    return if (offset == 0L && this.length == length) {
      this
    } else {
      DataSpec(
          uri,
          uriPositionOffset,
          httpMethod,
          httpBody,
          httpRequestHeaders,
          position + offset,
          length,
          key,
          flags,
          customData
      )
    }
  }

  /** Returns a copy of this data spec with the specified Uri. */
  fun withUri(uri: Uri): DataSpec {
    return DataSpec(
        uri,
        uriPositionOffset,
        httpMethod,
        httpBody,
        httpRequestHeaders,
        position,
        length,
        key,
        flags,
        customData
    )
  }

  /** Returns a copy of this data spec with the specified HTTP request headers. */
  fun withRequestHeaders(httpRequestHeaders: Map<String, String>): DataSpec {
    return DataSpec(
        uri,
        uriPositionOffset,
        httpMethod,
        httpBody,
        httpRequestHeaders,
        position,
        length,
        key,
        flags,
        customData
    )
  }

  /** Returns a copy this data spec with additional HTTP request headers. */
  fun withAdditionalHeaders(additionalHttpRequestHeaders: Map<String, String>): DataSpec {
    val headers = HashMap(this.httpRequestHeaders)
    headers.putAll(additionalHttpRequestHeaders)
    return DataSpec(
        uri,
        uriPositionOffset,
        httpMethod,
        httpBody,
        headers,
        position,
        length,
        key,
        flags,
        customData
    )
  }

  override fun toString(): String {
    return "DataSpec[$httpMethodString $uri, $position, $length, $key, $flags]"
  }

  /**
   * Builds [DataSpec] instances.
   */
  class Builder {

    private var uri: Uri? = null
    private var uriPositionOffset: Long = 0
    private @HttpMethod var httpMethod: Int = HTTP_METHOD_GET
    private var httpBody: ByteArray? = null
    private var httpRequestHeaders: Map<String, String> = Collections.emptyMap()
    private var position: Long = 0
    private var length: Long = C.LENGTH_UNSET.toLong()
    private var key: String? = null
    private @Flags var flags: Int = 0
    private var customData: Any? = null

    constructor()

    internal constructor(dataSpec: DataSpec) {
      uri = dataSpec.uri
      uriPositionOffset = dataSpec.uriPositionOffset
      httpMethod = dataSpec.httpMethod
      httpBody = dataSpec.httpBody
      httpRequestHeaders = dataSpec.httpRequestHeaders
      position = dataSpec.position
      length = dataSpec.length
      key = dataSpec.key
      flags = dataSpec.flags
      customData = dataSpec.customData
    }

    @CanIgnoreReturnValue
    fun setUri(uriString: String): Builder {
      this.uri = Uri.parse(uriString)
      return this
    }

    @CanIgnoreReturnValue
    fun setUri(uri: Uri?): Builder {
      this.uri = uri
      return this
    }

    @CanIgnoreReturnValue
    fun setUriPositionOffset(uriPositionOffset: Long): Builder {
      this.uriPositionOffset = uriPositionOffset
      return this
    }

    @CanIgnoreReturnValue
    fun setHttpMethod(@HttpMethod httpMethod: Int): Builder {
      this.httpMethod = httpMethod
      return this
    }

    @CanIgnoreReturnValue
    fun setHttpBody(httpBody: ByteArray?): Builder {
      this.httpBody = httpBody
      return this
    }

    @CanIgnoreReturnValue
    fun setHttpRequestHeaders(httpRequestHeaders: Map<String, String>): Builder {
      this.httpRequestHeaders = httpRequestHeaders
      return this
    }

    @CanIgnoreReturnValue
    fun setPosition(position: Long): Builder {
      this.position = position
      return this
    }

    @CanIgnoreReturnValue
    fun setLength(length: Long): Builder {
      this.length = length
      return this
    }

    @CanIgnoreReturnValue
    fun setKey(key: String?): Builder {
      this.key = key
      return this
    }

    @CanIgnoreReturnValue
    fun setFlags(@Flags flags: Int): Builder {
      this.flags = flags
      return this
    }

    @CanIgnoreReturnValue
    fun setCustomData(customData: Any?): Builder {
      this.customData = customData
      return this
    }

    fun build(): DataSpec {
      Assertions.checkStateNotNull(uri, "The uri must be set.")
      return DataSpec(
          uri!!,
          uriPositionOffset,
          httpMethod,
          httpBody,
          httpRequestHeaders,
          position,
          length,
          key,
          flags,
          customData
      )
    }
  }

  @MustBeDocumented
  @Retention(AnnotationRetention.SOURCE)
  @Target(AnnotationTarget.FIELD, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.PROPERTY_SETTER, AnnotationTarget.VALUE_PARAMETER, AnnotationTarget.LOCAL_VARIABLE, AnnotationTarget.TYPE)
  @IntDef(
      flag = true,
      value = [
        FLAG_ALLOW_GZIP,
        FLAG_DONT_CACHE_IF_LENGTH_UNKNOWN,
        FLAG_ALLOW_CACHE_FRAGMENTATION,
        FLAG_MIGHT_NOT_USE_FULL_NETWORK_SPEED
      ]
  )
  annotation class Flags

  @MustBeDocumented
  @Retention(AnnotationRetention.SOURCE)
  @Target(AnnotationTarget.FIELD, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.PROPERTY_SETTER, AnnotationTarget.VALUE_PARAMETER, AnnotationTarget.LOCAL_VARIABLE, AnnotationTarget.TYPE)
  @IntDef(HTTP_METHOD_GET, HTTP_METHOD_POST, HTTP_METHOD_HEAD)
  annotation class HttpMethod

  companion object {

    init {
      ExoPlayerLibraryInfo.registerModule("goog.exo.datasource")
    }

    /** Allows an underlying network stack to request that the server use gzip compression. */
    const val FLAG_ALLOW_GZIP = 1

    /** Prevents caching if the length cannot be resolved when the [DataSource] is opened. */
    const val FLAG_DONT_CACHE_IF_LENGTH_UNKNOWN = 1 shl 1

    /** Allows fragmentation of this request into multiple cache files. */
    const val FLAG_ALLOW_CACHE_FRAGMENTATION = 1 shl 2

    /** Indicates there are known external factors that might prevent the data from being loaded at full network speed. */
    const val FLAG_MIGHT_NOT_USE_FULL_NETWORK_SPEED = 1 shl 3

    /** HTTP GET method. */
    const val HTTP_METHOD_GET = 1

    /** HTTP POST method. */
    const val HTTP_METHOD_POST = 2

    /** HTTP HEAD method. */
    const val HTTP_METHOD_HEAD = 3

    /**
     * Returns an uppercase HTTP method name (e.g., "GET", "POST", "HEAD") corresponding to the given
     * [HttpMethod].
     */
    @JvmStatic
    fun getStringForHttpMethod(@HttpMethod httpMethod: Int): String {
      return when (httpMethod) {
        HTTP_METHOD_GET -> "GET"
        HTTP_METHOD_POST -> "POST"
        HTTP_METHOD_HEAD -> "HEAD"
        else -> throw IllegalStateException()
      }
    }
  }
}
