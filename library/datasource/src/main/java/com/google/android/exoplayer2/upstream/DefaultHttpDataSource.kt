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
import androidx.annotation.VisibleForTesting
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.upstream.DataSpec.HttpMethod
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.Util
import com.google.android.exoplayer2.util.Util.castNonNull
import com.google.common.base.Predicate
import com.google.common.collect.ForwardingMap
import com.google.common.collect.ImmutableMap
import com.google.common.collect.Sets
import com.google.common.net.HttpHeaders
import com.google.errorprone.annotations.CanIgnoreReturnValue
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.NoRouteToHostException
import java.net.URL
import java.util.HashMap
import java.util.zip.GZIPInputStream
import kotlin.math.min

/**
 * An [HttpDataSource] that uses Android's [HttpURLConnection].
 */
open class DefaultHttpDataSource private constructor(
    private val userAgent: String?,
    private val connectTimeoutMillis: Int,
    private val readTimeoutMillis: Int,
    private val allowCrossProtocolRedirects: Boolean,
    private val defaultRequestProperties: HttpDataSource.RequestProperties?,
    private var contentTypePredicate: Predicate<String>?,
    private val keepPostFor302Redirects: Boolean
) : BaseDataSource(/* isNetwork= */ true), HttpDataSource {

  /** [DataSource.Factory] for [DefaultHttpDataSource] instances. */
  class Factory : HttpDataSource.Factory {

    private val defaultRequestProperties = HttpDataSource.RequestProperties()
    private var transferListener: TransferListener? = null
    private var contentTypePredicate: Predicate<String>? = null
    private var userAgent: String? = null
    private var connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MILLIS
    private var readTimeoutMs = DEFAULT_READ_TIMEOUT_MILLIS
    private var allowCrossProtocolRedirects = false
    private var keepPostFor302Redirects = false

    @CanIgnoreReturnValue
    override fun setDefaultRequestProperties(
        defaultRequestProperties: Map<String, String>?
    ): Factory {
      this.defaultRequestProperties.clearAndSet(defaultRequestProperties)
      return this
    }

    @CanIgnoreReturnValue
    fun setUserAgent(userAgent: String?): Factory {
      this.userAgent = userAgent
      return this
    }

    @CanIgnoreReturnValue
    fun setConnectTimeoutMs(connectTimeoutMs: Int): Factory {
      this.connectTimeoutMs = connectTimeoutMs
      return this
    }

    @CanIgnoreReturnValue
    fun setReadTimeoutMs(readTimeoutMs: Int): Factory {
      this.readTimeoutMs = readTimeoutMs
      return this
    }

    @CanIgnoreReturnValue
    fun setAllowCrossProtocolRedirects(allowCrossProtocolRedirects: Boolean): Factory {
      this.allowCrossProtocolRedirects = allowCrossProtocolRedirects
      return this
    }

    @CanIgnoreReturnValue
    fun setContentTypePredicate(contentTypePredicate: Predicate<String>?): Factory {
      this.contentTypePredicate = contentTypePredicate
      return this
    }

    @CanIgnoreReturnValue
    fun setTransferListener(transferListener: TransferListener?): Factory {
      this.transferListener = transferListener
      return this
    }

    @CanIgnoreReturnValue
    fun setKeepPostFor302Redirects(keepPostFor302Redirects: Boolean): Factory {
      this.keepPostFor302Redirects = keepPostFor302Redirects
      return this
    }

    override fun createDataSource(): DefaultHttpDataSource {
      val dataSource =
          DefaultHttpDataSource(
              userAgent,
              connectTimeoutMs,
              readTimeoutMs,
              allowCrossProtocolRedirects,
              defaultRequestProperties,
              contentTypePredicate,
              keepPostFor302Redirects
          )
      if (transferListener != null) {
        dataSource.addTransferListener(transferListener)
      }
      return dataSource
    }
  }

  private val requestProperties = HttpDataSource.RequestProperties()

  private var dataSpec: DataSpec? = null
  private var connection: HttpURLConnection? = null
  private var inputStream: InputStream? = null
  private var opened = false
  private var responseCode = 0
  private var bytesToRead: Long = 0
  private var bytesRead: Long = 0

  @Deprecated("Use DefaultHttpDataSource.Factory instead.")
  @Suppress("DEPRECATION")
  constructor() : this(/* userAgent= */ null, DEFAULT_CONNECT_TIMEOUT_MILLIS, DEFAULT_READ_TIMEOUT_MILLIS)

  @Deprecated("Use DefaultHttpDataSource.Factory instead.")
  @Suppress("DEPRECATION")
  constructor(userAgent: String?) : this(
      userAgent,
      DEFAULT_CONNECT_TIMEOUT_MILLIS,
      DEFAULT_READ_TIMEOUT_MILLIS
  )

  @Deprecated("Use DefaultHttpDataSource.Factory instead.")
  @Suppress("DEPRECATION")
  constructor(
      userAgent: String?,
      connectTimeoutMillis: Int,
      readTimeoutMillis: Int
  ) : this(
      userAgent,
      connectTimeoutMillis,
      readTimeoutMillis,
      /* allowCrossProtocolRedirects= */ false,
      /* defaultRequestProperties= */ null
  )

  @Deprecated("Use DefaultHttpDataSource.Factory instead.")
  @Suppress("DEPRECATION")
  constructor(
      userAgent: String?,
      connectTimeoutMillis: Int,
      readTimeoutMillis: Int,
      allowCrossProtocolRedirects: Boolean,
      defaultRequestProperties: HttpDataSource.RequestProperties?
  ) : this(
      userAgent,
      connectTimeoutMillis,
      readTimeoutMillis,
      allowCrossProtocolRedirects,
      defaultRequestProperties,
      /* contentTypePredicate= */ null,
      /* keepPostFor302Redirects= */ false
  )

  @Deprecated("Use DefaultHttpDataSource.Factory.setContentTypePredicate(Predicate) instead.")
  fun setContentTypePredicate(contentTypePredicate: Predicate<String>?) {
    this.contentTypePredicate = contentTypePredicate
  }

  override fun getUri(): Uri? {
    return connection?.let { Uri.parse(it.url.toString()) }
  }

  override fun getResponseCode(): Int {
    return if (connection == null || responseCode <= 0) -1 else responseCode
  }

  override fun getResponseHeaders(): Map<String, List<String>> {
    val conn = connection ?: return ImmutableMap.of()
    @Suppress("UNCHECKED_CAST")
    return NullFilteringHeadersMap(conn.headerFields as Map<String?, List<String>>) as Map<String, List<String>>
  }

  override fun setRequestProperty(name: String?, value: String?) {
    checkNotNull(name)
    checkNotNull(value)
    requestProperties[name!!] = value!!
  }

  override fun clearRequestProperty(name: String?) {
    checkNotNull(name)
    requestProperties.remove(name!!)
  }

  override fun clearAllRequestProperties() {
    requestProperties.clear()
  }

  @Throws(HttpDataSource.HttpDataSourceException::class)
  override fun open(dataSpec: DataSpec?): Long {
    val spec = dataSpec!!
    this.dataSpec = spec
    bytesRead = 0
    bytesToRead = 0
    transferInitializing(spec)

    val responseMessage: String
    val connection: HttpURLConnection
    try {
      connection = makeConnection(spec)
      this.connection = connection
      responseCode = connection.responseCode
      responseMessage = connection.responseMessage
    } catch (e: IOException) {
      closeConnectionQuietly()
      throw HttpDataSource.HttpDataSourceException.createForIOException(
          e, spec, HttpDataSource.HttpDataSourceException.TYPE_OPEN)
    }

    if (responseCode < 200 || responseCode > 299) {
      val headers = connection.headerFields
      if (responseCode == 416) {
        val documentSize =
            HttpUtil.getDocumentSize(connection.getHeaderField(HttpHeaders.CONTENT_RANGE))
        if (spec.position == documentSize) {
          opened = true
          transferStarted(spec)
          return if (spec.length != C.LENGTH_UNSET.toLong()) spec.length else 0
        }
      }

      val errorStream = connection.errorStream
      val errorResponseBody: ByteArray =
          try {
            if (errorStream != null) Util.toByteArray(errorStream) else Util.EMPTY_BYTE_ARRAY
          } catch (e: IOException) {
            Util.EMPTY_BYTE_ARRAY
          }
      closeConnectionQuietly()
      val cause: IOException? =
          if (responseCode == 416)
            DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
          else null
      throw HttpDataSource.InvalidResponseCodeException(
          responseCode, responseMessage, cause, headers, spec, errorResponseBody)
    }

    val contentType = connection.contentType
    if (contentTypePredicate != null && !contentTypePredicate!!.apply(contentType)) {
      closeConnectionQuietly()
      throw HttpDataSource.InvalidContentTypeException(contentType ?: "", spec)
    }

    val bytesToSkip = if (responseCode == 200 && spec.position != 0L) spec.position else 0L

    val isCompressed = isCompressed(connection)
    if (!isCompressed) {
      if (spec.length != C.LENGTH_UNSET.toLong()) {
        bytesToRead = spec.length
      } else {
        val contentLength =
            HttpUtil.getContentLength(
                connection.getHeaderField(HttpHeaders.CONTENT_LENGTH),
                connection.getHeaderField(HttpHeaders.CONTENT_RANGE))
        bytesToRead =
            if (contentLength != C.LENGTH_UNSET.toLong()) contentLength - bytesToSkip else C.LENGTH_UNSET.toLong()
      }
    } else {
      bytesToRead = spec.length
    }

    try {
      var stream = connection.inputStream
      if (isCompressed) {
        stream = GZIPInputStream(stream)
      }
      inputStream = stream
    } catch (e: IOException) {
      closeConnectionQuietly()
      throw HttpDataSource.HttpDataSourceException(
          e,
          spec,
          PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
          HttpDataSource.HttpDataSourceException.TYPE_OPEN)
    }

    opened = true
    transferStarted(spec)

    try {
      skipFully(bytesToSkip, spec)
    } catch (e: IOException) {
      closeConnectionQuietly()
      if (e is HttpDataSource.HttpDataSourceException) {
        throw e
      }
      throw HttpDataSource.HttpDataSourceException(
          e,
          spec,
          PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
          HttpDataSource.HttpDataSourceException.TYPE_OPEN)
    }

    return bytesToRead
  }

  @Throws(HttpDataSource.HttpDataSourceException::class)
  override fun read(buffer: ByteArray?, offset: Int, length: Int): Int {
    return try {
      readInternal(buffer!!, offset, length)
    } catch (e: IOException) {
      throw HttpDataSource.HttpDataSourceException.createForIOException(
          e, castNonNull(dataSpec), HttpDataSource.HttpDataSourceException.TYPE_READ)
    }
  }

  @Throws(HttpDataSource.HttpDataSourceException::class)
  override fun close() {
    try {
      val stream = inputStream
      if (stream != null) {
        val bytesRemaining =
            if (bytesToRead == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else bytesToRead - bytesRead
        maybeTerminateInputStream(connection, bytesRemaining)
        try {
          stream.close()
        } catch (e: IOException) {
          throw HttpDataSource.HttpDataSourceException(
              e,
              castNonNull(dataSpec),
              PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
              HttpDataSource.HttpDataSourceException.TYPE_CLOSE)
        }
      }
    } finally {
      inputStream = null
      closeConnectionQuietly()
      if (opened) {
        opened = false
        transferEnded()
      }
    }
  }

  @Throws(IOException::class)
  private fun makeConnection(dataSpec: DataSpec): HttpURLConnection {
    var url = URL(dataSpec.uri.toString())
    var httpMethod = dataSpec.httpMethod
    var httpBody = dataSpec.httpBody
    val position = dataSpec.position
    val length = dataSpec.length
    val allowGzip = dataSpec.isFlagSet(DataSpec.FLAG_ALLOW_GZIP)

    if (!allowCrossProtocolRedirects && !keepPostFor302Redirects) {
      return makeConnection(
          url,
          httpMethod,
          httpBody,
          position,
          length,
          allowGzip,
          /* followRedirects= */ true,
          dataSpec.httpRequestHeaders)
    }

    var redirectCount = 0
    while (redirectCount++ <= MAX_REDIRECTS) {
      val connection =
          makeConnection(
              url,
              httpMethod,
              httpBody,
              position,
              length,
              allowGzip,
              /* followRedirects= */ false,
              dataSpec.httpRequestHeaders)
      val responseCode = connection.responseCode
      val location = connection.getHeaderField("Location")
      if ((httpMethod == DataSpec.HTTP_METHOD_GET || httpMethod == DataSpec.HTTP_METHOD_HEAD) &&
          (responseCode == HttpURLConnection.HTTP_MULT_CHOICE ||
              responseCode == HttpURLConnection.HTTP_MOVED_PERM ||
              responseCode == HttpURLConnection.HTTP_MOVED_TEMP ||
              responseCode == HttpURLConnection.HTTP_SEE_OTHER ||
              responseCode == HTTP_STATUS_TEMPORARY_REDIRECT ||
              responseCode == HTTP_STATUS_PERMANENT_REDIRECT)) {
        connection.disconnect()
        url = handleRedirect(url, location, dataSpec)
      } else if (httpMethod == DataSpec.HTTP_METHOD_POST &&
          (responseCode == HttpURLConnection.HTTP_MULT_CHOICE ||
              responseCode == HttpURLConnection.HTTP_MOVED_PERM ||
              responseCode == HttpURLConnection.HTTP_MOVED_TEMP ||
              responseCode == HttpURLConnection.HTTP_SEE_OTHER)) {
        connection.disconnect()
        val shouldKeepPost =
            keepPostFor302Redirects && responseCode == HttpURLConnection.HTTP_MOVED_TEMP
        if (!shouldKeepPost) {
          httpMethod = DataSpec.HTTP_METHOD_GET
          httpBody = null
        }
        url = handleRedirect(url, location, dataSpec)
      } else {
        return connection
      }
    }

    throw HttpDataSource.HttpDataSourceException(
        NoRouteToHostException("Too many redirects: $redirectCount"),
        dataSpec,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        HttpDataSource.HttpDataSourceException.TYPE_OPEN)
  }

  @Throws(IOException::class)
  private fun makeConnection(
      url: URL,
      @HttpMethod httpMethod: Int,
      httpBody: ByteArray?,
      position: Long,
      length: Long,
      allowGzip: Boolean,
      followRedirects: Boolean,
      requestParameters: Map<String, String>
  ): HttpURLConnection {
    val connection = openConnection(url)
    connection.connectTimeout = connectTimeoutMillis
    connection.readTimeout = readTimeoutMillis

    val requestHeaders = HashMap<String, String>()
    if (defaultRequestProperties != null) {
      defaultRequestProperties.snapshot?.let { requestHeaders.putAll(it) }
    }
    requestProperties.snapshot?.let { requestHeaders.putAll(it) }
    requestHeaders.putAll(requestParameters)

    for ((key, value) in requestHeaders) {
      connection.setRequestProperty(key, value)
    }

    val rangeHeader = HttpUtil.buildRangeRequestHeader(position, length)
    if (rangeHeader != null) {
      connection.setRequestProperty(HttpHeaders.RANGE, rangeHeader)
    }
    if (userAgent != null) {
      connection.setRequestProperty(HttpHeaders.USER_AGENT, userAgent)
    }
    connection.setRequestProperty(HttpHeaders.ACCEPT_ENCODING, if (allowGzip) "gzip" else "identity")
    connection.instanceFollowRedirects = followRedirects
    connection.doOutput = httpBody != null
    connection.requestMethod = DataSpec.getStringForHttpMethod(httpMethod)

    if (httpBody != null) {
      connection.setFixedLengthStreamingMode(httpBody.size)
      connection.connect()
      val os = connection.outputStream
      os.write(httpBody)
      os.close()
    } else {
      connection.connect()
    }
    return connection
  }

  @VisibleForTesting
  @Throws(IOException::class)
  /* package */ open fun openConnection(url: URL): HttpURLConnection {
    return url.openConnection() as HttpURLConnection
  }

  @Throws(HttpDataSource.HttpDataSourceException::class)
  private fun handleRedirect(originalUrl: URL, location: String?, dataSpec: DataSpec): URL {
    if (location == null) {
      throw HttpDataSource.HttpDataSourceException(
          "Null location redirect",
          dataSpec,
          PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
          HttpDataSource.HttpDataSourceException.TYPE_OPEN)
    }
    val url: URL
    try {
      url = URL(originalUrl, location)
    } catch (e: MalformedURLException) {
      throw HttpDataSource.HttpDataSourceException(
          e,
          dataSpec,
          PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
          HttpDataSource.HttpDataSourceException.TYPE_OPEN)
    }

    val protocol = url.protocol
    if ("https" != protocol && "http" != protocol) {
      throw HttpDataSource.HttpDataSourceException(
          "Unsupported protocol redirect: $protocol",
          dataSpec,
          PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
          HttpDataSource.HttpDataSourceException.TYPE_OPEN)
    }
    if (!allowCrossProtocolRedirects && protocol != originalUrl.protocol) {
      throw HttpDataSource.HttpDataSourceException(
          "Disallowed cross-protocol redirect (" + originalUrl.protocol + " to " + protocol + ")",
          dataSpec,
          PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
          HttpDataSource.HttpDataSourceException.TYPE_OPEN)
    }
    return url
  }

  @Throws(IOException::class)
  private fun skipFully(bytesToSkip: Long, dataSpec: DataSpec) {
    var remainingToSkip = bytesToSkip
    if (remainingToSkip == 0L) {
      return
    }
    val skipBuffer = ByteArray(4096)
    while (remainingToSkip > 0) {
      val readLength = min(remainingToSkip, skipBuffer.size.toLong()).toInt()
      val read = castNonNull(inputStream)!!.read(skipBuffer, 0, readLength)
      if (Thread.currentThread().isInterrupted) {
        throw HttpDataSource.HttpDataSourceException(
            InterruptedIOException(),
            dataSpec,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            HttpDataSource.HttpDataSourceException.TYPE_OPEN)
      }
      if (read == -1) {
        throw HttpDataSource.HttpDataSourceException(
            dataSpec,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
            HttpDataSource.HttpDataSourceException.TYPE_OPEN)
      }
      remainingToSkip -= read.toLong()
      bytesTransferred(read)
    }
  }

  @Throws(IOException::class)
  private fun readInternal(buffer: ByteArray, offset: Int, readLength: Int): Int {
    var lengthToRead = readLength
    if (lengthToRead == 0) {
      return 0
    }
    if (bytesToRead != C.LENGTH_UNSET.toLong()) {
      val bytesRemaining = bytesToRead - bytesRead
      if (bytesRemaining == 0L) {
        return C.RESULT_END_OF_INPUT
      }
      lengthToRead = min(lengthToRead.toLong(), bytesRemaining).toInt()
    }

    val read = castNonNull(inputStream)!!.read(buffer, offset, lengthToRead)
    if (read == -1) {
      return C.RESULT_END_OF_INPUT
    }

    bytesRead += read.toLong()
    bytesTransferred(read)
    return read
  }

  private class NullFilteringHeadersMap(
      private val headers: Map<String?, List<String>>
  ) : ForwardingMap<String?, List<String>>() {

    override fun delegate(): Map<String?, List<String>> {
      return headers
    }

    override fun containsKey(key: String?): Boolean {
      return key != null && super.containsKey(key)
    }

    override fun get(key: String?): List<String>? {
      return if (key == null) null else super.get(key)
    }

    override val keys: MutableSet<String?>
      get() = Sets.filter(super.keys) { it != null }

    override val entries: MutableSet<MutableMap.MutableEntry<String?, List<String>>>
      get() = Sets.filter(super.entries) { it.key != null }

    override val size: Int
      get() = super.size - if (super.containsKey(null)) 1 else 0

    override fun isEmpty(): Boolean {
      return super.isEmpty() || (super.size == 1 && super.containsKey(null))
    }

    override fun containsValue(value: List<String>?): Boolean {
      return super.standardContainsValue(value)
    }

    override fun equals(other: Any?): Boolean {
      return other != null && super.standardEquals(other)
    }

    override fun hashCode(): Int {
      return super.standardHashCode()
    }
  }

  companion object {
    /** The default connection timeout, in milliseconds. */
    const val DEFAULT_CONNECT_TIMEOUT_MILLIS = 8 * 1000

    /** The default read timeout, in milliseconds. */
    const val DEFAULT_READ_TIMEOUT_MILLIS = 8 * 1000

    private const val TAG = "DefaultHttpDataSource"
    private const val MAX_REDIRECTS = 20
    private const val HTTP_STATUS_TEMPORARY_REDIRECT = 307
    private const val HTTP_STATUS_PERMANENT_REDIRECT = 308
    private const val MAX_BYTES_TO_DRAIN = 2048L

    private fun maybeTerminateInputStream(
        connection: HttpURLConnection?,
        bytesRemaining: Long
    ) {
      if (connection == null || Util.SDK_INT < 19 || Util.SDK_INT > 20) {
        return
      }

      try {
        val inputStream = connection.inputStream
        if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
          if (inputStream.read() == -1) {
            return
          }
        } else if (bytesRemaining <= MAX_BYTES_TO_DRAIN) {
          return
        }
        val className = inputStream.javaClass.name
        if ("com.android.okhttp.internal.http.HttpTransport\$ChunkedInputStream" == className ||
            "com.android.okhttp.internal.http.HttpTransport\$FixedLengthInputStream" == className) {
          val superclass = inputStream.javaClass.superclass
          val unexpectedEndOfInput =
              checkNotNull(superclass)!!.getDeclaredMethod("unexpectedEndOfInput")
          unexpectedEndOfInput.isAccessible = true
          unexpectedEndOfInput.invoke(inputStream)
        }
      } catch (e: Exception) {
        // Ignore
      }
    }

    private fun isCompressed(connection: HttpURLConnection): Boolean {
      val contentEncoding = connection.getHeaderField("Content-Encoding")
      return "gzip".equals(contentEncoding, ignoreCase = true)
    }
  }

  private fun closeConnectionQuietly() {
    val conn = connection
    if (conn != null) {
      try {
        conn.disconnect()
      } catch (e: Exception) {
        Log.e(TAG, "Unexpected error while disconnecting", e)
      }
      connection = null
    }
  }
}
