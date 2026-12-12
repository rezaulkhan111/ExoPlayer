/*
 * Copyright (C) 2017 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.android.exoplayer2.upstream.cache

import androidx.annotation.WorkerThread
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.upstream.DataSourceUtil
import com.google.android.exoplayer2.upstream.DataSpec
import java.io.IOException
import java.io.InterruptedIOException

/** Caching related utility methods. */
class CacheWriter @JvmOverloads constructor(
    private val dataSource: CacheDataSource,
    private val dataSpec: DataSpec,
    temporaryBuffer: ByteArray? = null,
    private val progressListener: ProgressListener? = null
) {

  /** Receives progress updates during cache operations. */
  fun interface ProgressListener {
    /**
     * Called when progress is made during a cache operation.
     *
     * @param requestLength The length of the content being cached in bytes, or [C.LENGTH_UNSET] if unknown.
     * @param bytesCached The number of bytes that are cached.
     * @param newBytesCached The number of bytes that have been newly cached since the last progress update.
     */
    fun onProgress(requestLength: Long, bytesCached: Long, newBytesCached: Long)
  }

  private val cache: Cache = dataSource.cache
  private val cacheKey: String = dataSource.cacheKeyFactory.buildCacheKey(dataSpec)
  private val temporaryBuffer: ByteArray = temporaryBuffer ?: ByteArray(DEFAULT_BUFFER_SIZE_BYTES)

  private var nextPosition: Long = dataSpec.position
  private var endPosition: Long = 0
  private var bytesCached: Long = 0

  @Volatile
  private var isCanceled: Boolean = false

  /**
   * Cancels this writer's caching operation. [cache] checks for cancelation frequently
   * during execution, and throws an [InterruptedIOException] if it sees that the caching
   * operation has been canceled.
   */
  fun cancel() {
    isCanceled = true
  }

  /**
   * Caches the requested data, skipping any that's already cached.
   *
   * @throws IOException If an error occurs reading the data, or writing the data into the cache, or
   *     if the operation is canceled. If canceled, an [InterruptedIOException] is thrown.
   */
  @WorkerThread
  @Throws(IOException::class)
  fun cache() {
    throwIfCanceled()

    bytesCached = cache.getCachedBytes(cacheKey, dataSpec.position, dataSpec.length)
    if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
      endPosition = dataSpec.position + dataSpec.length
    } else {
      val contentLength = ContentMetadata.getContentLength(cache.getContentMetadata(cacheKey))
      endPosition = if (contentLength == C.LENGTH_UNSET.toLong()) C.POSITION_UNSET.toLong() else contentLength
    }
    progressListener?.onProgress(length, bytesCached, /* newBytesCached= */ 0)

    while (endPosition == C.POSITION_UNSET.toLong() || nextPosition < endPosition) {
      throwIfCanceled()
      val maxRemainingLength =
          if (endPosition == C.POSITION_UNSET.toLong()) Long.MAX_VALUE else endPosition - nextPosition
      val blockLength = cache.getCachedLength(cacheKey, nextPosition, maxRemainingLength)
      if (blockLength > 0) {
        nextPosition += blockLength
      } else {
        val nextRequestLength =
          if (-blockLength == Long.MAX_VALUE) C.LENGTH_UNSET.toLong() else -blockLength
        nextPosition += readBlockToCache(nextPosition, nextRequestLength)
      }
    }
  }

  @Throws(IOException::class)
  private fun readBlockToCache(position: Long, length: Long): Long {
    val isLastBlock = position + length == endPosition || length == C.LENGTH_UNSET.toLong()

    var resolvedLength = C.LENGTH_UNSET.toLong()
    var isDataSourceOpen = false
    if (length != C.LENGTH_UNSET.toLong()) {
      val boundedDataSpec =
          dataSpec.buildUpon().setPosition(position).setLength(length).build()
      try {
        resolvedLength = dataSource.open(boundedDataSpec)
        isDataSourceOpen = true
      } catch (e: IOException) {
        DataSourceUtil.closeQuietly(dataSource)
      }
    }

    if (!isDataSourceOpen) {
      throwIfCanceled()
      val unboundedDataSpec =
          dataSpec.buildUpon().setPosition(position).setLength(C.LENGTH_UNSET.toLong()).build()
      try {
        resolvedLength = dataSource.open(unboundedDataSpec)
      } catch (e: IOException) {
        DataSourceUtil.closeQuietly(dataSource)
        throw e
      }
    }

    var totalBytesRead: Long = 0
    try {
      if (isLastBlock && resolvedLength != C.LENGTH_UNSET.toLong()) {
        onRequestEndPosition(position + resolvedLength)
      }
      var bytesRead = 0
      while (bytesRead != C.RESULT_END_OF_INPUT) {
        throwIfCanceled()
        bytesRead = dataSource.read(temporaryBuffer, 0, temporaryBuffer.size)
        if (bytesRead != C.RESULT_END_OF_INPUT) {
          onNewBytesCached(bytesRead.toLong())
          totalBytesRead += bytesRead.toLong()
        }
      }
      if (isLastBlock) {
        onRequestEndPosition(position + totalBytesRead)
      }
    } catch (e: IOException) {
      DataSourceUtil.closeQuietly(dataSource)
      throw e
    }

    dataSource.close()
    return totalBytesRead
  }

  private fun onRequestEndPosition(endPosition: Long) {
    if (this.endPosition == endPosition) {
      return
    }
    this.endPosition = endPosition
    progressListener?.onProgress(length, bytesCached, /* newBytesCached= */ 0)
  }

  private fun onNewBytesCached(newBytesCached: Long) {
    bytesCached += newBytesCached
    progressListener?.onProgress(length, bytesCached, newBytesCached)
  }

  private val length: Long
    get() = if (endPosition == C.POSITION_UNSET.toLong()) C.LENGTH_UNSET.toLong() else endPosition - dataSpec.position

  @Throws(InterruptedIOException::class)
  private fun throwIfCanceled() {
    if (isCanceled) {
      throw InterruptedIOException()
    }
  }

  companion object {
    /** Default buffer size to be used while caching. */
    const val DEFAULT_BUFFER_SIZE_BYTES = 128 * 1024
  }
}
