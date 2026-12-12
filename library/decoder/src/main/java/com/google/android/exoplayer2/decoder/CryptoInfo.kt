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
package com.google.android.exoplayer2.decoder

import android.os.Build
import androidx.annotation.RequiresApi
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.C.CryptoMode
import com.google.android.exoplayer2.util.Assertions.checkNotNull

/**
 * Metadata describing the structure of an encrypted input sample.
 *
 * <p>This class is a compatibility wrapper for [android.media.MediaCodec.CryptoInfo].
 */
class CryptoInfo {

  /**
   * The 16 byte initialization vector. If the initialization vector of the content is shorter than
   * 16 bytes, 0 byte padding is appended to extend the vector to the required 16 byte length.
   */
  @JvmField var iv: ByteArray? = null

  /** The 16 byte key id. */
  @JvmField var key: ByteArray? = null

  /**
   * The type of encryption that has been applied. Must be one of the [CryptoMode] values.
   */
  @JvmField @CryptoMode var mode: Int = 0

  /**
   * The number of leading unencrypted bytes in each sub-sample. If null, all bytes are treated as
   * encrypted and [numBytesOfEncryptedData] must be specified.
   */
  @JvmField var numBytesOfClearData: IntArray? = null

  /**
   * The number of trailing encrypted bytes in each sub-sample. If null, all bytes are treated as
   * clear and [numBytesOfClearData] must be specified.
   */
  @JvmField var numBytesOfEncryptedData: IntArray? = null

  /** The number of subSamples that make up the buffer's contents. */
  @JvmField var numSubSamples: Int = 0

  @JvmField var encryptedBlocks: Int = 0

  @JvmField var clearBlocks: Int = 0

  /** Returns an equivalent [android.media.MediaCodec.CryptoInfo] instance. */
  @get:JvmName("getFrameworkCryptoInfo")
  val frameworkCryptoInfo: android.media.MediaCodec.CryptoInfo =
      android.media.MediaCodec.CryptoInfo()

  private val patternHolder: PatternHolderV24? =
      if (Build.VERSION.SDK_INT >= 24) PatternHolderV24(frameworkCryptoInfo) else null

  /** Sets the metadata. */
  fun set(
      numSubSamples: Int,
      numBytesOfClearData: IntArray?,
      numBytesOfEncryptedData: IntArray?,
      key: ByteArray?,
      iv: ByteArray?,
      @CryptoMode mode: Int,
      encryptedBlocks: Int,
      clearBlocks: Int
  ) {
    this.numSubSamples = numSubSamples
    this.numBytesOfClearData = numBytesOfClearData
    this.numBytesOfEncryptedData = numBytesOfEncryptedData
    this.key = key
    this.iv = iv
    this.mode = mode
    this.encryptedBlocks = encryptedBlocks
    this.clearBlocks = clearBlocks

    frameworkCryptoInfo.numSubSamples = numSubSamples
    frameworkCryptoInfo.numBytesOfClearData = numBytesOfClearData
    frameworkCryptoInfo.numBytesOfEncryptedData = numBytesOfEncryptedData
    frameworkCryptoInfo.key = key
    frameworkCryptoInfo.iv = iv
    frameworkCryptoInfo.mode = mode
    if (Build.VERSION.SDK_INT >= 24) {
      checkNotNull(patternHolder)!!.set(encryptedBlocks, clearBlocks)
    }
  }

  /**
   * Increases the number of clear data for the first sub sample by `count`.
   *
   * <p>If `count` is 0, this method is a no-op. Otherwise, it adds `count` to `numBytesOfClearData[0]`.
   *
   * <p>If [numBytesOfClearData] is null (which is permitted), this method will instantiate
   * it to a new `IntArray(1)`.
   *
   * @param count The number of bytes to be added to the first subSample of [numBytesOfClearData].
   */
  fun increaseClearDataFirstSubSampleBy(count: Int) {
    if (count == 0) {
      return
    }
    var clearData = numBytesOfClearData
    if (clearData == null) {
      clearData = IntArray(1)
      numBytesOfClearData = clearData
      frameworkCryptoInfo.numBytesOfClearData = clearData
    }
    clearData[0] += count
  }

  @RequiresApi(24)
  private class PatternHolderV24(
      private val frameworkCryptoInfo: android.media.MediaCodec.CryptoInfo
  ) {
    private val pattern = android.media.MediaCodec.CryptoInfo.Pattern(0, 0)

    fun set(encryptedBlocks: Int, clearBlocks: Int) {
      pattern.set(encryptedBlocks, clearBlocks)
      frameworkCryptoInfo.setPattern(pattern)
    }
  }
}
