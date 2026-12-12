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

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.Util
import com.google.errorprone.annotations.CanIgnoreReturnValue
import java.io.IOException
import java.util.ArrayList
import java.util.Collections

/**
 * A [DataSource] that supports multiple URI schemes.
 */
class DefaultDataSource : DataSource {

  /** [DataSource.Factory] for [DefaultDataSource] instances. */
  class Factory @JvmOverloads constructor(
      context: Context,
      private val baseDataSourceFactory: DataSource.Factory = DefaultHttpDataSource.Factory()
  ) : DataSource.Factory {

    private val context: Context = context.applicationContext
    private var transferListener: TransferListener? = null

    /**
     * Sets the [TransferListener] that will be used.
     *
     * <p>The default is null.
     *
     * <p>See [DataSource.addTransferListener].
     *
     * @param transferListener The listener that will be used.
     * @return This factory.
     */
    @CanIgnoreReturnValue
    fun setTransferListener(transferListener: TransferListener?): Factory {
      this.transferListener = transferListener
      return this
    }

    override fun createDataSource(): DefaultDataSource {
      val dataSource = DefaultDataSource(context, baseDataSourceFactory.createDataSource()!!)
      if (transferListener != null) {
        dataSource.addTransferListener(transferListener)
      }
      return dataSource
    }
  }

  private val context: Context
  private val transferListeners: MutableList<TransferListener>
  private val baseDataSource: DataSource

  // Lazily initialized.
  private var fileDataSource: DataSource? = null
  private var assetDataSource: DataSource? = null
  private var contentDataSource: DataSource? = null
  private var rtmpDataSource: DataSource? = null
  private var udpDataSource: DataSource? = null
  private var dataSchemeDataSource: DataSource? = null
  private var rawResourceDataSource: DataSource? = null

  private var dataSource: DataSource? = null

  /**
   * Constructs a new instance, optionally configured to follow cross-protocol redirects.
   *
   * @param context A context.
   * @param allowCrossProtocolRedirects Whether cross-protocol redirects are enabled.
   */
  constructor(context: Context, allowCrossProtocolRedirects: Boolean) : this(
      context,
      /* userAgent= */ null,
      DefaultHttpDataSource.DEFAULT_CONNECT_TIMEOUT_MILLIS,
      DefaultHttpDataSource.DEFAULT_READ_TIMEOUT_MILLIS,
      allowCrossProtocolRedirects
  )

  /**
   * Constructs a new instance, optionally configured to follow cross-protocol redirects.
   *
   * @param context A context.
   * @param userAgent The user agent.
   * @param allowCrossProtocolRedirects Whether cross-protocol redirects are enabled.
   */
  constructor(
      context: Context,
      userAgent: String?,
      allowCrossProtocolRedirects: Boolean
  ) : this(
      context,
      userAgent,
      DefaultHttpDataSource.DEFAULT_CONNECT_TIMEOUT_MILLIS,
      DefaultHttpDataSource.DEFAULT_READ_TIMEOUT_MILLIS,
      allowCrossProtocolRedirects
  )

  /**
   * Constructs a new instance, optionally configured to follow cross-protocol redirects.
   *
   * @param context A context.
   * @param userAgent The user agent.
   * @param connectTimeoutMillis Connection timeout in milliseconds.
   * @param readTimeoutMillis Read timeout in milliseconds.
   * @param allowCrossProtocolRedirects Whether cross-protocol redirects are enabled.
   */
  constructor(
      context: Context,
      userAgent: String?,
      connectTimeoutMillis: Int,
      readTimeoutMillis: Int,
      allowCrossProtocolRedirects: Boolean
  ) : this(
      context,
      DefaultHttpDataSource.Factory()
          .setUserAgent(userAgent)
          .setConnectTimeoutMs(connectTimeoutMillis)
          .setReadTimeoutMs(readTimeoutMillis)
          .setAllowCrossProtocolRedirects(allowCrossProtocolRedirects)
          .createDataSource()!!
  )

  /**
   * Constructs a new instance that delegates to a provided [DataSource] for URI schemes other
   * than file, asset and content.
   *
   * @param context A context.
   * @param baseDataSource A [DataSource] to use for URI schemes other than file, asset and content.
   */
  constructor(context: Context, baseDataSource: DataSource) {
    this.context = context.applicationContext
    this.baseDataSource = Assertions.checkNotNull(baseDataSource)!!
    this.transferListeners = ArrayList()
  }

  override fun addTransferListener(transferListener: TransferListener?) {
    Assertions.checkNotNull(transferListener)
    baseDataSource.addTransferListener(transferListener)
    transferListeners.add(transferListener!!)
    maybeAddListenerToDataSource(fileDataSource, transferListener)
    maybeAddListenerToDataSource(assetDataSource, transferListener)
    maybeAddListenerToDataSource(contentDataSource, transferListener)
    maybeAddListenerToDataSource(rtmpDataSource, transferListener)
    maybeAddListenerToDataSource(udpDataSource, transferListener)
    maybeAddListenerToDataSource(dataSchemeDataSource, transferListener)
    maybeAddListenerToDataSource(rawResourceDataSource, transferListener)
  }

  @Throws(IOException::class)
  override fun open(dataSpec: DataSpec?): Long {
    val spec = checkNotNull(dataSpec)
    Assertions.checkState(dataSource == null)
    // Choose the correct source for the scheme.
    val scheme = spec.uri.scheme
    if (Util.isLocalFileUri(spec.uri)) {
      val uriPath = spec.uri.path
      if (uriPath != null && uriPath.startsWith("/android_asset/")) {
        dataSource = getAssetDataSource()
      } else {
        dataSource = getFileDataSource()
      }
    } else if (SCHEME_ASSET == scheme) {
      dataSource = getAssetDataSource()
    } else if (SCHEME_CONTENT == scheme) {
      dataSource = getContentDataSource()
    } else if (SCHEME_RTMP == scheme) {
      dataSource = getRtmpDataSource()
    } else if (SCHEME_UDP == scheme) {
      dataSource = getUdpDataSource()
    } else if (SCHEME_DATA == scheme) {
      dataSource = getDataSchemeDataSource()
    } else if (SCHEME_RAW == scheme || SCHEME_ANDROID_RESOURCE == scheme) {
      dataSource = getRawResourceDataSource()
    } else {
      dataSource = baseDataSource
    }
    // Open the source and return.
    return dataSource!!.open(spec)
  }

  @Throws(IOException::class)
  override fun read(buffer: ByteArray?, offset: Int, length: Int): Int {
    return Assertions.checkNotNull(dataSource)!!.read(buffer, offset, length)
  }

  override fun getUri(): Uri? {
    return dataSource?.getUri()
  }

  override fun getResponseHeaders(): Map<String?, List<String?>?> {
    return dataSource?.getResponseHeaders() ?: emptyMap()
  }

  @Throws(IOException::class)
  override fun close() {
    val activeDataSource = dataSource
    if (activeDataSource != null) {
      try {
        activeDataSource.close()
      } finally {
        dataSource = null
      }
    }
  }

  private fun getUdpDataSource(): DataSource {
    var source = udpDataSource
    if (source == null) {
      source = UdpDataSource()
      udpDataSource = source
      addListenersToDataSource(source)
    }
    return source
  }

  private fun getFileDataSource(): DataSource {
    var source = fileDataSource
    if (source == null) {
      source = FileDataSource()
      fileDataSource = source
      addListenersToDataSource(source)
    }
    return source
  }

  private fun getAssetDataSource(): DataSource {
    var source = assetDataSource
    if (source == null) {
      source = AssetDataSource(context)
      assetDataSource = source
      addListenersToDataSource(source)
    }
    return source
  }

  private fun getContentDataSource(): DataSource {
    var source = contentDataSource
    if (source == null) {
      source = ContentDataSource(context)
      contentDataSource = source
      addListenersToDataSource(source)
    }
    return source
  }

  private fun getRtmpDataSource(): DataSource {
    if (rtmpDataSource == null) {
      try {
        val clazz = Class.forName("com.google.android.exoplayer2.ext.rtmp.RtmpDataSource")
        val instance = clazz.getConstructor().newInstance() as DataSource
        rtmpDataSource = instance
        addListenersToDataSource(instance)
      } catch (e: ClassNotFoundException) {
        Log.w(TAG, "Attempting to play RTMP stream without depending on the RTMP extension")
      } catch (e: Exception) {
        throw RuntimeException("Error instantiating RTMP extension", e)
      }
      if (rtmpDataSource == null) {
        rtmpDataSource = baseDataSource
      }
    }
    return rtmpDataSource!!
  }

  private fun getDataSchemeDataSource(): DataSource {
    var source = dataSchemeDataSource
    if (source == null) {
      source = DataSchemeDataSource()
      dataSchemeDataSource = source
      addListenersToDataSource(source)
    }
    return source
  }

  private fun getRawResourceDataSource(): DataSource {
    var source = rawResourceDataSource
    if (source == null) {
      source = RawResourceDataSource(context)
      rawResourceDataSource = source
      addListenersToDataSource(source)
    }
    return source
  }

  private fun addListenersToDataSource(dataSource: DataSource) {
    for (i in 0 until transferListeners.size) {
      dataSource.addTransferListener(transferListeners[i])
    }
  }

  private fun maybeAddListenerToDataSource(
      dataSource: DataSource?,
      listener: TransferListener
  ) {
    dataSource?.addTransferListener(listener)
  }

  companion object {
    private const val TAG = "DefaultDataSource"

    private const val SCHEME_ASSET = "asset"
    private const val SCHEME_CONTENT = "content"
    private const val SCHEME_RTMP = "rtmp"
    private const val SCHEME_UDP = "udp"
    private const val SCHEME_DATA = DataSchemeDataSource.SCHEME_DATA
    private const val SCHEME_RAW = RawResourceDataSource.RAW_RESOURCE_SCHEME
    private const val SCHEME_ANDROID_RESOURCE = ContentResolver.SCHEME_ANDROID_RESOURCE
  }
}
