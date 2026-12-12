/*
 * Copyright (C) 2019 The Android Open Source Project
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
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import java.io.IOException

/** [DataSource] wrapper allowing just-in-time resolution of [DataSpec DataSpecs]. */
class ResolvingDataSource(
    private val upstreamDataSource: DataSource,
    private val resolver: Resolver
) : DataSource {

  /** Resolves [DataSpec DataSpecs]. */
  fun interface Resolver {

    /**
     * Resolves a [DataSpec] before forwarding it to the wrapped [DataSource]. This
     * method is allowed to block until the [DataSpec] has been resolved.
     *
     * <p>Note that this method is called for every new connection, so caching of results is
     * recommended, especially if network operations are involved.
     *
     * @param dataSpec The original [DataSpec].
     * @return The resolved [DataSpec].
     * @throws IOException If an [IOException] occurred while resolving the [DataSpec].
     */
    @Throws(IOException::class)
    fun resolveDataSpec(dataSpec: DataSpec): DataSpec

    /**
     * Resolves a URI reported by [DataSource.getUri] for event reporting and caching
     * purposes.
     *
     * <p>Implementations do not need to overwrite this method unless they want to change the
     * reported URI.
     *
     * <p>This method is *not* allowed to block.
     *
     * @param uri The URI as reported by [DataSource.getUri].
     * @return The resolved URI used for event reporting and caching.
     */
    fun resolveReportedUri(uri: Uri): Uri {
      return uri
    }
  }

  /** [DataSource.Factory] for [ResolvingDataSource] instances. */
  class Factory(
      private val upstreamFactory: DataSource.Factory,
      private val resolver: Resolver
  ) : DataSource.Factory {

    override fun createDataSource(): ResolvingDataSource {
      return ResolvingDataSource(upstreamFactory.createDataSource()!!, resolver)
    }
  }

  private var upstreamOpened = false

  override fun addTransferListener(transferListener: TransferListener?) {
    checkNotNull(transferListener)
    upstreamDataSource.addTransferListener(transferListener)
  }

  @Throws(IOException::class)
  override fun open(dataSpec: DataSpec?): Long {
    val spec = dataSpec!!
    val resolvedDataSpec = resolver.resolveDataSpec(spec)
    upstreamOpened = true
    return upstreamDataSource.open(resolvedDataSpec)
  }

  @Throws(IOException::class)
  override fun read(buffer: ByteArray?, offset: Int, length: Int): Int {
    return upstreamDataSource.read(buffer, offset, length)
  }

  override fun getUri(): Uri? {
    val reportedUri = upstreamDataSource.getUri()
    return if (reportedUri == null) null else resolver.resolveReportedUri(reportedUri)
  }

  override fun getResponseHeaders(): Map<String, List<String>> {
    return upstreamDataSource.getResponseHeaders()
  }

  @Throws(IOException::class)
  override fun close() {
    if (upstreamOpened) {
      upstreamOpened = false
      upstreamDataSource.close()
    }
  }
}
