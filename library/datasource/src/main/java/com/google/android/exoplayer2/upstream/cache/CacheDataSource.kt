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
package com.google.android.exoplayer2.upstream.cache

import android.net.Uri
import androidx.annotation.IntDef
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.upstream.DataSink
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DataSourceException
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.FileDataSource
import com.google.android.exoplayer2.upstream.PlaceholderDataSource
import com.google.android.exoplayer2.upstream.PriorityDataSource
import com.google.android.exoplayer2.upstream.TeeDataSource
import com.google.android.exoplayer2.upstream.TransferListener
import com.google.android.exoplayer2.upstream.cache.Cache.CacheException
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.PriorityTaskManager
import com.google.android.exoplayer2.util.Util.castNonNull
import com.google.errorprone.annotations.CanIgnoreReturnValue
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Collections
import kotlin.math.min

/**
 * A [DataSource] that reads and writes a [Cache]. Requests are fulfilled from the cache
 * when possible. When data is not cached it is requested from an upstream [DataSource] and
 * written into the cache.
 */
class CacheDataSource private constructor(
    /** Returns the [Cache] used by this instance. */
    val cache: Cache,
    upstreamDataSource: DataSource?,
    private val cacheReadDataSource: DataSource,
    cacheWriteDataSink: DataSink?,
    /** Returns the [CacheKeyFactory] used by this instance. */
    val cacheKeyFactory: CacheKeyFactory,
    flags: Int,
    upstreamPriorityTaskManager: PriorityTaskManager?,
    upstreamPriority: Int,
    private val eventListener: EventListener?
) : DataSource {

  /** [DataSource.Factory] for [CacheDataSource] instances. */
  class Factory : DataSource.Factory {

    /** Returns the cache that will be used, or `null` if [setCache] has yet to be called. */
    var cache: Cache? = null
      private set

    private var cacheReadDataSourceFactory: DataSource.Factory = FileDataSource.Factory()
    private var cacheWriteDataSinkFactory: DataSink.Factory? = null
    /** Returns the [CacheKeyFactory] that will be used. */
    var cacheKeyFactory: CacheKeyFactory = CacheKeyFactory.DEFAULT
      private set
    private var cacheIsReadOnly = false
    private var upstreamDataSourceFactory: DataSource.Factory? = null
    /** Returns the [PriorityTaskManager] that will be used when requesting data from upstream, or `null` if there is none. */
    var upstreamPriorityTaskManager: PriorityTaskManager? = null
      private set
    private var upstreamPriority = 0
    private var flags = 0
    private var eventListener: EventListener? = null

    /** Sets the cache that will be used. */
    @CanIgnoreReturnValue
    fun setCache(cache: Cache): Factory {
      this.cache = cache
      return this
    }

    /** Sets the [DataSource.Factory] for reading from the cache. */
    @CanIgnoreReturnValue
    fun setCacheReadDataSourceFactory(cacheReadDataSourceFactory: DataSource.Factory): Factory {
      this.cacheReadDataSourceFactory = cacheReadDataSourceFactory
      return this
    }

    /** Sets the [DataSink.Factory] for writing to the cache. */
    @CanIgnoreReturnValue
    fun setCacheWriteDataSinkFactory(cacheWriteDataSinkFactory: DataSink.Factory?): Factory {
      this.cacheWriteDataSinkFactory = cacheWriteDataSinkFactory
      this.cacheIsReadOnly = cacheWriteDataSinkFactory == null
      return this
    }

    /** Sets the [CacheKeyFactory]. */
    @CanIgnoreReturnValue
    fun setCacheKeyFactory(cacheKeyFactory: CacheKeyFactory): Factory {
      this.cacheKeyFactory = cacheKeyFactory
      return this
    }

    /** Sets the upstream [DataSource.Factory]. */
    @CanIgnoreReturnValue
    fun setUpstreamDataSourceFactory(upstreamDataSourceFactory: DataSource.Factory?): Factory {
      this.upstreamDataSourceFactory = upstreamDataSourceFactory
      return this
    }

    /** Sets an optional [PriorityTaskManager] to use when requesting data from upstream. */
    @CanIgnoreReturnValue
    fun setUpstreamPriorityTaskManager(upstreamPriorityTaskManager: PriorityTaskManager?): Factory {
      this.upstreamPriorityTaskManager = upstreamPriorityTaskManager
      return this
    }

    /** Sets the priority to use when requesting data from upstream. */
    @CanIgnoreReturnValue
    fun setUpstreamPriority(upstreamPriority: Int): Factory {
      this.upstreamPriority = upstreamPriority
      return this
    }

    /** Sets the [Flags]. */
    @CanIgnoreReturnValue
    fun setFlags(flags: Int): Factory {
      this.flags = flags
      return this
    }

    /** Sets the [EventListener] to which events are delivered. */
    @CanIgnoreReturnValue
    fun setEventListener(eventListener: EventListener?): Factory {
      this.eventListener = eventListener
      return this
    }

    override fun createDataSource(): CacheDataSource {
      return createDataSourceInternal(
          upstreamDataSourceFactory?.createDataSource(),
          flags,
          upstreamPriority
      )
    }

    /** Returns an instance suitable for downloading content. */
    fun createDataSourceForDownloading(): CacheDataSource {
      return createDataSourceInternal(
          upstreamDataSourceFactory?.createDataSource(),
          flags or FLAG_BLOCK_ON_CACHE,
          C.PRIORITY_DOWNLOAD
      )
    }

    /** Returns an instance suitable for reading cached content as part of removing a download. */
    fun createDataSourceForRemovingDownload(): CacheDataSource {
      return createDataSourceInternal(
          /* upstreamDataSource= */ null,
          flags or FLAG_BLOCK_ON_CACHE,
          C.PRIORITY_DOWNLOAD
      )
    }

    private fun createDataSourceInternal(
        upstreamDataSource: DataSource?,
        flags: Int,
        upstreamPriority: Int
    ): CacheDataSource {
      val c = checkNotNull(cache)!!
      val cacheWriteDataSink: DataSink? =
          if (cacheIsReadOnly || upstreamDataSource == null) {
            null
          } else if (cacheWriteDataSinkFactory != null) {
            cacheWriteDataSinkFactory!!.createDataSink()
          } else {
            CacheDataSink.Factory().setCache(c).createDataSink()
          }
      return CacheDataSource(
          c,
          upstreamDataSource,
          cacheReadDataSourceFactory.createDataSource()!!,
          cacheWriteDataSink,
          cacheKeyFactory,
          flags,
          upstreamPriorityTaskManager,
          upstreamPriority,
          eventListener
      )
    }
  }

  /** Listener of [CacheDataSource] events. */
  interface EventListener {
    fun onCachedBytesRead(cacheSizeBytes: Long, cachedBytesRead: Long)
    fun onCacheIgnored(@CacheIgnoredReason reason: Int)
  }

  @MustBeDocumented
  @Retention(AnnotationRetention.SOURCE)
  @Target(AnnotationTarget.TYPE)
  @IntDef(
      flag = true,
      value = [
        FLAG_BLOCK_ON_CACHE,
        FLAG_IGNORE_CACHE_ON_ERROR,
        FLAG_IGNORE_CACHE_FOR_UNSET_LENGTH_REQUESTS
      ]
  )
  annotation class Flags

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
  @IntDef(CACHE_IGNORED_REASON_ERROR, CACHE_IGNORED_REASON_UNSET_LENGTH)
  annotation class CacheIgnoredReason

  private val cacheWriteDataSource: DataSource?
  private val upstreamDataSource: DataSource

  private val blockOnCache: Boolean = (flags and FLAG_BLOCK_ON_CACHE) != 0
  private val ignoreCacheOnError: Boolean = (flags and FLAG_IGNORE_CACHE_ON_ERROR) != 0
  private val ignoreCacheForUnsetLengthRequests: Boolean =
      (flags and FLAG_IGNORE_CACHE_FOR_UNSET_LENGTH_REQUESTS) != 0

  private var actualUri: Uri? = null
  private var requestDataSpec: DataSpec? = null
  private var currentDataSpec: DataSpec? = null
  private var currentDataSource: DataSource? = null
  private var currentDataSourceBytesRead: Long = 0
  private var readPosition: Long = 0
  private var bytesRemaining: Long = 0
  private var currentHoleSpan: CacheSpan? = null
  private var seenCacheError = false
  private var currentRequestIgnoresCache = false
  private var totalCachedBytesRead: Long = 0
  private var checkCachePosition: Long = 0

  init {
    var upstream = upstreamDataSource
    if (upstream != null) {
      if (upstreamPriorityTaskManager != null) {
        upstream = PriorityDataSource(upstream, upstreamPriorityTaskManager, upstreamPriority)
      }
      this.upstreamDataSource = upstream
      this.cacheWriteDataSource =
          if (cacheWriteDataSink != null) TeeDataSource(upstream, cacheWriteDataSink) else null
    } else {
      this.upstreamDataSource = PlaceholderDataSource.INSTANCE
      this.cacheWriteDataSource = null
    }
  }

  @JvmOverloads
  constructor(
      cache: Cache,
      upstreamDataSource: DataSource?,
      flags: Int = 0
  ) : this(
      cache,
      upstreamDataSource,
      FileDataSource(),
      CacheDataSink(cache, CacheDataSink.DEFAULT_FRAGMENT_SIZE),
      flags,
      /* eventListener= */ null
  )

  @JvmOverloads
  constructor(
      cache: Cache,
      upstreamDataSource: DataSource?,
      cacheReadDataSource: DataSource,
      cacheWriteDataSink: DataSink?,
      flags: Int,
      eventListener: EventListener?,
      cacheKeyFactory: CacheKeyFactory? = null
  ) : this(
      cache,
      upstreamDataSource,
      cacheReadDataSource,
      cacheWriteDataSink,
      cacheKeyFactory ?: CacheKeyFactory.DEFAULT,
      flags,
      /* upstreamPriorityTaskManager= */ null,
      /* upstreamPriority= */ C.PRIORITY_PLAYBACK,
      eventListener
  )

  override fun addTransferListener(transferListener: TransferListener?) {
    checkNotNull(transferListener)
    cacheReadDataSource.addTransferListener(transferListener)
    upstreamDataSource.addTransferListener(transferListener)
  }

  @Throws(IOException::class)
  override fun open(dataSpec: DataSpec?): Long {
    val spec = dataSpec!!
    try {
      val key = cacheKeyFactory.buildCacheKey(spec)
      val reqDataSpec = spec.buildUpon().setKey(key).build()
      this.requestDataSpec = reqDataSpec
      actualUri = getRedirectedUriOrDefault(cache, key, /* defaultUri= */ reqDataSpec.uri)
      readPosition = spec.position

      val reason = shouldIgnoreCacheForRequest(spec)
      currentRequestIgnoresCache = reason != CACHE_NOT_IGNORED
      if (currentRequestIgnoresCache) {
        notifyCacheIgnored(reason)
      }

      if (currentRequestIgnoresCache) {
        bytesRemaining = C.LENGTH_UNSET.toLong()
      } else {
        bytesRemaining = ContentMetadata.getContentLength(cache.getContentMetadata(key))
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
          bytesRemaining -= spec.position
          if (bytesRemaining < 0) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
          }
        }
      }
      if (spec.length != C.LENGTH_UNSET.toLong()) {
        bytesRemaining =
            if (bytesRemaining == C.LENGTH_UNSET.toLong())
              spec.length
            else
              min(bytesRemaining, spec.length)
      }
      if (bytesRemaining > 0 || bytesRemaining == C.LENGTH_UNSET.toLong()) {
        openNextSource(reqDataSpec, false)
      }
      return if (spec.length != C.LENGTH_UNSET.toLong()) spec.length else bytesRemaining
    } catch (e: Throwable) {
      handleBeforeThrow(e)
      throw e
    }
  }

  @Throws(IOException::class)
  override fun read(buffer: ByteArray?, offset: Int, length: Int): Int {
    if (length == 0) {
      return 0
    }
    if (bytesRemaining == 0L) {
      return C.RESULT_END_OF_INPUT
    }
    val reqDataSpec = requestDataSpec!!
    val curDataSpec = currentDataSpec!!
    try {
      if (readPosition >= checkCachePosition) {
        openNextSource(reqDataSpec, true)
      }
      val bytesRead = checkNotNull(currentDataSource)!!.read(buffer, offset, length)
      if (bytesRead != C.RESULT_END_OF_INPUT) {
        if (isReadingFromCache()) {
          totalCachedBytesRead += bytesRead.toLong()
        }
        readPosition += bytesRead.toLong()
        currentDataSourceBytesRead += bytesRead.toLong()
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
          bytesRemaining -= bytesRead.toLong()
        }
      } else if (isReadingFromUpstream() &&
          (curDataSpec.length == C.LENGTH_UNSET.toLong() ||
              currentDataSourceBytesRead < curDataSpec.length)) {
        setNoBytesRemainingAndMaybeStoreLength(castNonNull(reqDataSpec.key)!!)
      } else if (bytesRemaining > 0 || bytesRemaining == C.LENGTH_UNSET.toLong()) {
        closeCurrentSource()
        openNextSource(reqDataSpec, false)
        return read(buffer, offset, length)
      }
      return bytesRead
    } catch (e: Throwable) {
      handleBeforeThrow(e)
      throw e
    }
  }

  override fun getUri(): Uri? {
    return actualUri
  }

  override fun getResponseHeaders(): Map<String, List<String>> {
    return if (isReadingFromUpstream()) {
      upstreamDataSource.getResponseHeaders()
    } else {
      Collections.emptyMap()
    }
  }

  @Throws(IOException::class)
  override fun close() {
    requestDataSpec = null
    actualUri = null
    readPosition = 0
    notifyBytesRead()
    try {
      closeCurrentSource()
    } catch (e: Throwable) {
      handleBeforeThrow(e)
      throw e
    }
  }

  @Throws(IOException::class)
  private fun openNextSource(requestDataSpec: DataSpec, checkCache: Boolean) {
    var nextSpan: CacheSpan?
    val key = castNonNull(requestDataSpec.key)!!
    if (currentRequestIgnoresCache) {
      nextSpan = null
    } else if (blockOnCache) {
      try {
        nextSpan = cache.startReadWrite(key, readPosition, bytesRemaining)
      } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw InterruptedIOException()
      }
    } else {
      nextSpan = cache.startReadWriteNonBlocking(key, readPosition, bytesRemaining)
    }

    val nextDataSpec: DataSpec
    val nextDataSource: DataSource
    if (nextSpan == null) {
      nextDataSource = upstreamDataSource
      nextDataSpec =
          requestDataSpec.buildUpon().setPosition(readPosition).setLength(bytesRemaining).build()
    } else if (nextSpan.isCached) {
      val fileUri = Uri.fromFile(castNonNull(nextSpan.file)!!)
      val filePositionOffset = nextSpan.position
      val positionInFile = readPosition - filePositionOffset
      var length = nextSpan.length - positionInFile
      if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
        length = min(length, bytesRemaining)
      }
      nextDataSpec =
          requestDataSpec
              .buildUpon()
              .setUri(fileUri)
              .setUriPositionOffset(filePositionOffset)
              .setPosition(positionInFile)
              .setLength(length)
              .build()
      nextDataSource = cacheReadDataSource
    } else {
      val length: Long =
          if (nextSpan.isOpenEnded) {
            bytesRemaining
          } else {
            var l = nextSpan.length
            if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
              l = min(l, bytesRemaining)
            }
            l
          }
      nextDataSpec =
          requestDataSpec.buildUpon().setPosition(readPosition).setLength(length).build()
      if (cacheWriteDataSource != null) {
        nextDataSource = cacheWriteDataSource
      } else {
        nextDataSource = upstreamDataSource
        cache.releaseHoleSpan(nextSpan)
        nextSpan = null
      }
    }

    checkCachePosition =
        if (!currentRequestIgnoresCache && nextDataSource === upstreamDataSource)
          readPosition + MIN_READ_BEFORE_CHECKING_CACHE
        else
          Long.MAX_VALUE
    if (checkCache) {
      Assertions.checkState(isBypassingCache())
      if (nextDataSource === upstreamDataSource) {
        return
      }
      try {
        closeCurrentSource()
      } catch (e: Throwable) {
        if (castNonNull(nextSpan)!!.isHoleSpan) {
          cache.releaseHoleSpan(nextSpan!!)
        }
        throw e
      }
    }

    if (nextSpan != null && nextSpan.isHoleSpan) {
      currentHoleSpan = nextSpan
    }
    currentDataSource = nextDataSource
    currentDataSpec = nextDataSpec
    currentDataSourceBytesRead = 0
    val resolvedLength = nextDataSource.open(nextDataSpec)

    val mutations = ContentMetadataMutations()
    if (nextDataSpec.length == C.LENGTH_UNSET.toLong() && resolvedLength != C.LENGTH_UNSET.toLong()) {
      bytesRemaining = resolvedLength
      ContentMetadataMutations.setContentLength(mutations, readPosition + bytesRemaining)
    }
    if (isReadingFromUpstream()) {
      actualUri = nextDataSource.getUri()
      val isRedirected = requestDataSpec.uri != actualUri
      ContentMetadataMutations.setRedirectedUri(mutations, if (isRedirected) actualUri else null)
    }
    if (isWritingToCache()) {
      cache.applyContentMetadataMutations(key, mutations)
    }
  }

  @Throws(IOException::class)
  private fun setNoBytesRemainingAndMaybeStoreLength(key: String) {
    bytesRemaining = 0
    if (isWritingToCache()) {
      val mutations = ContentMetadataMutations()
      ContentMetadataMutations.setContentLength(mutations, readPosition)
      cache.applyContentMetadataMutations(key, mutations)
    }
  }

  private fun isReadingFromUpstream(): Boolean {
    return !isReadingFromCache()
  }

  private fun isBypassingCache(): Boolean {
    return currentDataSource === upstreamDataSource
  }

  private fun isReadingFromCache(): Boolean {
    return currentDataSource === cacheReadDataSource
  }

  private fun isWritingToCache(): Boolean {
    return currentDataSource === cacheWriteDataSource
  }

  @Throws(IOException::class)
  private fun closeCurrentSource() {
    val current = currentDataSource ?: return
    try {
      current.close()
    } finally {
      currentDataSpec = null
      currentDataSource = null
      val holeSpan = currentHoleSpan
      if (holeSpan != null) {
        cache.releaseHoleSpan(holeSpan)
        currentHoleSpan = null
      }
    }
  }

  private fun handleBeforeThrow(exception: Throwable) {
    if (isReadingFromCache() || exception is CacheException) {
      seenCacheError = true
    }
  }

  private fun shouldIgnoreCacheForRequest(dataSpec: DataSpec): Int {
    return if (ignoreCacheOnError && seenCacheError) {
      CACHE_IGNORED_REASON_ERROR
    } else if (ignoreCacheForUnsetLengthRequests && dataSpec.length == C.LENGTH_UNSET.toLong()) {
      CACHE_IGNORED_REASON_UNSET_LENGTH
    } else {
      CACHE_NOT_IGNORED
    }
  }

  private fun notifyCacheIgnored(@CacheIgnoredReason reason: Int) {
    eventListener?.onCacheIgnored(reason)
  }

  private fun notifyBytesRead() {
    val listener = eventListener
    if (listener != null && totalCachedBytesRead > 0) {
      listener.onCachedBytesRead(cache.getCacheSpace(), totalCachedBytesRead)
      totalCachedBytesRead = 0
    }
  }

  companion object {
    /** A flag indicating whether we will block reads if the cache key is locked. */
    const val FLAG_BLOCK_ON_CACHE = 1

    /** A flag indicating whether the cache is bypassed following any cache related error. */
    const val FLAG_IGNORE_CACHE_ON_ERROR = 1 shl 1

    /** A flag indicating that the cache should be bypassed for requests whose lengths are unset. */
    const val FLAG_IGNORE_CACHE_FOR_UNSET_LENGTH_REQUESTS = 1 shl 2

    private const val CACHE_NOT_IGNORED = -1

    /** Cache ignored due to a cache related error. */
    const val CACHE_IGNORED_REASON_ERROR = 0

    /** Cache ignored due to a request with an unset length. */
    const val CACHE_IGNORED_REASON_UNSET_LENGTH = 1

    private const val MIN_READ_BEFORE_CHECKING_CACHE = (100 * 1024).toLong()

    private fun getRedirectedUriOrDefault(cache: Cache, key: String, defaultUri: Uri): Uri {
      val redirectedUri = ContentMetadata.getRedirectedUri(cache.getContentMetadata(key))
      return redirectedUri ?: defaultUri
    }
  }
}
