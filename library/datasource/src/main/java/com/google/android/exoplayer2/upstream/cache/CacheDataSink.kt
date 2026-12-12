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

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.upstream.DataSink
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.cache.Cache.CacheException
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.Util
import com.google.android.exoplayer2.util.Util.castNonNull
import com.google.errorprone.annotations.CanIgnoreReturnValue
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlin.math.min

/**
 * Writes data into a cache.
 *
 * <p>If the [DataSpec] passed to [open] has the `length` field set to
 * [C.LENGTH_UNSET] and [DataSpec.FLAG_DONT_CACHE_IF_LENGTH_UNKNOWN] set, then [write] calls are ignored.
 */
class CacheDataSink @JvmOverloads constructor(
    cache: Cache,
    fragmentSize: Long,
    private val bufferSize: Int = DEFAULT_BUFFER_SIZE
) : DataSink {

  /** [DataSink.Factory] for [CacheDataSink] instances. */
  class Factory : DataSink.Factory {

    private var cache: Cache? = null
    private var fragmentSize: Long = DEFAULT_FRAGMENT_SIZE
    private var bufferSize: Int = DEFAULT_BUFFER_SIZE

    /**
     * Sets the cache to which data will be written.
     *
     * <p>Must be called before the factory is used.
     *
     * @param cache The cache to which data will be written.
     * @return This factory.
     */
    @CanIgnoreReturnValue
    fun setCache(cache: Cache): Factory {
      this.cache = cache
      return this
    }

    /**
     * Sets the cache file fragment size. For requests that should be fragmented into multiple cache
     * files, this is the maximum size of a cache file in bytes. If set to [C.LENGTH_UNSET]
     * then no fragmentation will occur. Using a small value allows for finer-grained cache eviction
     * policies, at the cost of increased overhead both on the cache implementation and the file
     * system. Values under `(2 * 1024 * 1024)` are not recommended.
     *
     * <p>The default value is [DEFAULT_FRAGMENT_SIZE].
     *
     * @param fragmentSize The fragment size in bytes, or [C.LENGTH_UNSET] to disable
     *     fragmentation.
     * @return This factory.
     */
    @CanIgnoreReturnValue
    fun setFragmentSize(fragmentSize: Long): Factory {
      this.fragmentSize = fragmentSize
      return this
    }

    /**
     * Sets the size of an in-memory buffer used when writing to a cache file. A zero or negative
     * value disables buffering.
     *
     * <p>The default value is [DEFAULT_BUFFER_SIZE].
     *
     * @param bufferSize The buffer size in bytes.
     * @return This factory.
     */
    @CanIgnoreReturnValue
    fun setBufferSize(bufferSize: Int): Factory {
      this.bufferSize = bufferSize
      return this
    }

    override fun createDataSink(): DataSink {
      return CacheDataSink(checkNotNull(cache)!!, fragmentSize, bufferSize)
    }
  }

  /** Thrown when an [IOException] is encountered when writing data to the sink. */
  class CacheDataSinkException(cause: IOException) : CacheException(cause)

  private val cache: Cache = checkNotNull(cache)!!
  private val fragmentSize: Long = if (fragmentSize == C.LENGTH_UNSET.toLong()) Long.MAX_VALUE else fragmentSize

  private var dataSpec: DataSpec? = null
  private var dataSpecFragmentSize: Long = 0
  private var file: File? = null
  private var outputStream: OutputStream? = null
  private var outputStreamBytesWritten: Long = 0
  private var dataSpecBytesWritten: Long = 0
  private var bufferedOutputStream: ReusableBufferedOutputStream? = null

  init {
    Assertions.checkState(
        fragmentSize > 0 || fragmentSize == C.LENGTH_UNSET.toLong(),
        "fragmentSize must be positive or C.LENGTH_UNSET.")
    if (fragmentSize != C.LENGTH_UNSET.toLong() && fragmentSize < MIN_RECOMMENDED_FRAGMENT_SIZE) {
      Log.w(
          TAG,
          "fragmentSize is below the minimum recommended value of " +
              MIN_RECOMMENDED_FRAGMENT_SIZE +
              ". This may cause poor cache performance.")
    }
  }

  @Throws(CacheDataSinkException::class)
  override fun open(dataSpec: DataSpec?) {
    val spec = dataSpec!!
    checkNotNull(spec.key)
    if (spec.length == C.LENGTH_UNSET.toLong() &&
        spec.isFlagSet(DataSpec.FLAG_DONT_CACHE_IF_LENGTH_UNKNOWN)) {
      this.dataSpec = null
      return
    }
    this.dataSpec = spec
    this.dataSpecFragmentSize =
        if (spec.isFlagSet(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)) fragmentSize else Long.MAX_VALUE
    dataSpecBytesWritten = 0
    try {
      openNextOutputStream(spec)
    } catch (e: IOException) {
      throw CacheDataSinkException(e)
    }
  }

  @Throws(CacheDataSinkException::class)
  override fun write(buffer: ByteArray?, offset: Int, length: Int) {
    val spec = dataSpec ?: return
    val buf = checkNotNull(buffer)
    try {
      var bytesWritten = 0
      while (bytesWritten < length) {
        if (outputStreamBytesWritten == dataSpecFragmentSize) {
          closeCurrentOutputStream()
          openNextOutputStream(spec)
        }
        val bytesToWrite =
            min(length - bytesWritten.toLong(), dataSpecFragmentSize - outputStreamBytesWritten).toInt()
        castNonNull(outputStream)!!.write(buf, offset + bytesWritten, bytesToWrite)
        bytesWritten += bytesToWrite
        outputStreamBytesWritten += bytesToWrite.toLong()
        dataSpecBytesWritten += bytesToWrite.toLong()
      }
    } catch (e: IOException) {
      throw CacheDataSinkException(e)
    }
  }

  @Throws(CacheDataSinkException::class)
  override fun close() {
    if (dataSpec == null) {
      return
    }
    try {
      closeCurrentOutputStream()
    } catch (e: IOException) {
      throw CacheDataSinkException(e)
    }
  }

  @Throws(IOException::class)
  private fun openNextOutputStream(dataSpec: DataSpec) {
    val length =
        if (dataSpec.length == C.LENGTH_UNSET.toLong())
          C.LENGTH_UNSET.toLong()
        else
          min(dataSpec.length - dataSpecBytesWritten, dataSpecFragmentSize)
    val nextFile =
        cache.startFile(
            castNonNull(dataSpec.key)!!, dataSpec.position + dataSpecBytesWritten, length)
    file = nextFile
    val underlyingFileOutputStream = FileOutputStream(nextFile)
    if (bufferSize > 0) {
      val bufferedStream = bufferedOutputStream
      if (bufferedStream == null) {
        bufferedOutputStream = ReusableBufferedOutputStream(underlyingFileOutputStream, bufferSize)
      } else {
        bufferedStream.reset(underlyingFileOutputStream)
      }
      outputStream = bufferedOutputStream
    } else {
      outputStream = underlyingFileOutputStream
    }
    outputStreamBytesWritten = 0
  }

  @Throws(IOException::class)
  private fun closeCurrentOutputStream() {
    val stream = outputStream ?: return
    var success = false
    try {
      stream.flush()
      success = true
    } finally {
      Util.closeQuietly(stream)
      outputStream = null
      val fileToCommit = castNonNull(file)!!
      file = null
      if (success) {
        cache.commitFile(fileToCommit, outputStreamBytesWritten)
      } else {
        fileToCommit.delete()
      }
    }
  }

  companion object {
    /** Default `fragmentSize` recommended for caching use cases. */
    const val DEFAULT_FRAGMENT_SIZE: Long = 5 * 1024 * 1024

    /** Default buffer size in bytes. */
    const val DEFAULT_BUFFER_SIZE: Int = 20 * 1024

    private const val MIN_RECOMMENDED_FRAGMENT_SIZE: Long = 2 * 1024 * 1024
    private const val TAG = "CacheDataSink"
  }
}
