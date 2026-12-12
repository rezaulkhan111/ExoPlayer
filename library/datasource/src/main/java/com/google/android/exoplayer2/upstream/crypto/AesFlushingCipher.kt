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
package com.google.android.exoplayer2.upstream.crypto

import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Util
import java.nio.ByteBuffer
import java.security.InvalidAlgorithmParameterException
import java.security.InvalidKeyException
import java.security.NoSuchAlgorithmException
import javax.crypto.Cipher
import javax.crypto.NoSuchPaddingException
import javax.crypto.ShortBufferException
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * A flushing variant of a AES/CTR/NoPadding [Cipher].
 *
 * <p>Unlike a regular [Cipher], the update methods of this class are guaranteed to process
 * all of the bytes input (and hence output the same number of bytes).
 */
class AesFlushingCipher constructor(
    mode: Int,
    secretKey: ByteArray,
    nonce: String?,
    offset: Long
) {

  private val cipher: Cipher
  private val blockSize: Int
  private val zerosBlock: ByteArray
  private val flushedBlock: ByteArray

  private var pendingXorBytes: Int = 0

  init {
    this.cipher = try {
      Cipher.getInstance("AES/CTR/NoPadding")
    } catch (e: NoSuchAlgorithmException) {
      throw RuntimeException(e)
    } catch (e: NoSuchPaddingException) {
      throw RuntimeException(e)
    }
    blockSize = cipher.blockSize
    zerosBlock = ByteArray(blockSize)
    flushedBlock = ByteArray(blockSize)
    val counter = offset / blockSize
    val startPadding = (offset % blockSize).toInt()
    try {
      cipher.init(
          mode,
          SecretKeySpec(secretKey, Util.splitAtFirst(cipher.algorithm, "/")[0]),
          IvParameterSpec(getInitializationVector(getFNV64Hash(nonce), counter))
      )
    } catch (e: InvalidKeyException) {
      throw RuntimeException(e)
    } catch (e: InvalidAlgorithmParameterException) {
      throw RuntimeException(e)
    }
    if (startPadding != 0) {
      updateInPlace(ByteArray(startPadding), 0, startPadding)
    }
  }

  constructor(mode: Int, secretKey: ByteArray, nonce: Long, offset: Long) : this(
      mode,
      secretKey,
      /* nonce= */ null,
      offset
  ) {
    // Re-init with long nonce
    val counter = offset / blockSize
    val startPadding = (offset % blockSize).toInt()
    try {
      cipher.init(
          mode,
          SecretKeySpec(secretKey, Util.splitAtFirst(cipher.algorithm, "/")[0]),
          IvParameterSpec(getInitializationVector(nonce, counter))
      )
    } catch (e: InvalidKeyException) {
      throw RuntimeException(e)
    } catch (e: InvalidAlgorithmParameterException) {
      throw RuntimeException(e)
    }
    if (startPadding != 0) {
      updateInPlace(ByteArray(startPadding), 0, startPadding)
    }
  }

  fun updateInPlace(data: ByteArray, offset: Int, length: Int) {
    update(data, offset, length, data, offset)
  }

  fun update(inBuffer: ByteArray, inOffset: Int, length: Int, outBuffer: ByteArray, outOffset: Int) {
    var inOff = inOffset
    var outOff = outOffset
    var len = length
    while (pendingXorBytes > 0) {
      outBuffer[outOff] = (inBuffer[inOff].toInt() xor flushedBlock[blockSize - pendingXorBytes].toInt()).toByte()
      outOff++
      inOff++
      pendingXorBytes--
      len--
      if (len == 0) {
        return
      }
    }

    val written = nonFlushingUpdate(inBuffer, inOff, len, outBuffer, outOff)
    if (len == written) {
      return
    }

    val bytesToFlush = len - written
    Assertions.checkState(bytesToFlush < blockSize)
    outOff += written
    pendingXorBytes = blockSize - bytesToFlush
    val flushWritten = nonFlushingUpdate(zerosBlock, 0, pendingXorBytes, flushedBlock, 0)
    Assertions.checkState(flushWritten == blockSize)
    for (i in 0 until bytesToFlush) {
      outBuffer[outOff++] = flushedBlock[i]
    }
  }

  private fun nonFlushingUpdate(
      inBuffer: ByteArray,
      inOffset: Int,
      length: Int,
      outBuffer: ByteArray,
      outOffset: Int
  ): Int {
    return try {
      cipher.update(inBuffer, inOffset, length, outBuffer, outOffset)
    } catch (e: ShortBufferException) {
      throw RuntimeException(e)
    }
  }

  private fun getInitializationVector(nonce: Long, counter: Long): ByteArray {
    return ByteBuffer.allocate(16).putLong(nonce).putLong(counter).array()
  }

  companion object {
    private fun getFNV64Hash(input: String?): Long {
      if (input == null) {
        return 0
      }

      var hash: Long = 0
      for (i in 0 until input.length) {
        hash = hash xor input[i].code.toLong()
        hash += (hash shl 1) + (hash shl 4) + (hash shl 5) + (hash shl 7) + (hash shl 8) + (hash shl 40)
      }
      return hash
    }
  }
}
