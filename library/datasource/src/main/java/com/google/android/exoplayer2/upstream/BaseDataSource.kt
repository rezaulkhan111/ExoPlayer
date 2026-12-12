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
package com.google.android.exoplayer2.upstream

import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Util.castNonNull
import java.util.ArrayList

/**
 * Base [DataSource] implementation to keep a list of [TransferListener]s.
 *
 * <p>Subclasses must call [transferInitializing], [transferStarted], [bytesTransferred], and [transferEnded] to
 * inform listeners of data transfers.
 */
abstract class BaseDataSource protected constructor(private val isNetwork: Boolean) : DataSource {

  private val listeners: ArrayList<TransferListener> = ArrayList(1)
  private var listenerCount: Int = 0
  private var dataSpec: DataSpec? = null

  override fun addTransferListener(transferListener: TransferListener?) {
    checkNotNull(transferListener)
    if (!listeners.contains(transferListener)) {
      listeners.add(transferListener!!)
      listenerCount++
    }
  }

  /**
   * Notifies listeners that data transfer for the specified [DataSpec] is being initialized.
   *
   * @param dataSpec [DataSpec] describing the data for initializing transfer.
   */
  protected fun transferInitializing(dataSpec: DataSpec) {
    for (i in 0 until listenerCount) {
      listeners[i].onTransferInitializing(/* source= */ this, dataSpec, isNetwork)
    }
  }

  /**
   * Notifies listeners that data transfer for the specified [DataSpec] started.
   *
   * @param dataSpec [DataSpec] describing the data being transferred.
   */
  protected fun transferStarted(dataSpec: DataSpec) {
    this.dataSpec = dataSpec
    for (i in 0 until listenerCount) {
      listeners[i].onTransferStart(/* source= */ this, dataSpec, isNetwork)
    }
  }

  /**
   * Notifies listeners that bytes were transferred.
   *
   * @param bytesTransferred The number of bytes transferred since the previous call to this method
   *     (or if the first call, since the transfer was started).
   */
  protected fun bytesTransferred(bytesTransferred: Int) {
    val spec = castNonNull(dataSpec)
    for (i in 0 until listenerCount) {
      listeners[i].onBytesTransferred(/* source= */ this, spec, isNetwork, bytesTransferred)
    }
  }

  /** Notifies listeners that a transfer ended. */
  protected fun transferEnded() {
    val spec = castNonNull(dataSpec)
    for (i in 0 until listenerCount) {
      listeners[i].onTransferEnd(/* source= */ this, spec, isNetwork)
    }
    this.dataSpec = null
  }
}
