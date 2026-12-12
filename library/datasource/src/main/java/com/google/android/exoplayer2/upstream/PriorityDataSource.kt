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
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.PriorityTaskManager
import java.io.IOException

/**
 * A [DataSource] that can be used as part of a task registered with a [PriorityTaskManager].
 */
class PriorityDataSource(
    upstream: DataSource,
    priorityTaskManager: PriorityTaskManager,
    private val priority: Int
) : DataSource {

  /** [DataSource.Factory] for [PriorityDataSource] instances. */
  class Factory(
      private val upstreamFactory: DataSource.Factory,
      private val priorityTaskManager: PriorityTaskManager,
      private val priority: Int
  ) : DataSource.Factory {

    override fun createDataSource(): PriorityDataSource {
      return PriorityDataSource(
          upstreamFactory.createDataSource()!!, priorityTaskManager, priority)
    }
  }

  private val upstream: DataSource = checkNotNull(upstream)!!
  private val priorityTaskManager: PriorityTaskManager = checkNotNull(priorityTaskManager)!!

  override fun addTransferListener(transferListener: TransferListener?) {
    checkNotNull(transferListener)
    upstream.addTransferListener(transferListener)
  }

  @Throws(IOException::class)
  override fun open(dataSpec: DataSpec?): Long {
    priorityTaskManager.proceedOrThrow(priority)
    return upstream.open(dataSpec)
  }

  @Throws(IOException::class)
  override fun read(buffer: ByteArray?, offset: Int, length: Int): Int {
    priorityTaskManager.proceedOrThrow(priority)
    return upstream.read(buffer, offset, length)
  }

  override fun getUri(): Uri? {
    return upstream.getUri()
  }

  override fun getResponseHeaders(): Map<String, List<String>> {
    return upstream.getResponseHeaders()
  }

  @Throws(IOException::class)
  override fun close() {
    upstream.close()
  }
}
