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
package com.google.android.exoplayer2.util

import com.google.android.exoplayer2.util.Assertions.checkState

/**
 * Wraps a byte array, providing methods that allow it to be read as a NAL unit bitstream.
 *
 * <p>Whenever the byte sequence [0, 0, 3] appears in the wrapped byte array, it is treated as [0,
 * 0] for all reading/skipping operations, which makes the bitstream appear to be unescaped.
 */
class ParsableNalUnitBitArray(data: ByteArray, offset: Int, limit: Int) {

  private lateinit var data: ByteArray
  private var byteLimit = 0
  private var byteOffset = 0
  private var bitOffset = 0

  init {
    reset(data, offset, limit)
  }

  /**
   * Resets the wrapped data, limit and offset.
   *
   * @param data The data to wrap.
   * @param offset The byte offset in `data` to start reading from.
   * @param limit The byte offset of the end of the bitstream in `data`.
   */
  fun reset(data: ByteArray, offset: Int, limit: Int) {
    this.data = data
    byteOffset = offset
    byteLimit = limit
    bitOffset = 0
    assertValidOffset()
  }

  /** Skips a single bit. */
  fun skipBit() {
    if (++bitOffset == 8) {
      bitOffset = 0
      byteOffset += if (shouldSkipByte(byteOffset + 1)) 2 else 1
    }
    assertValidOffset()
  }

  /**
   * Skips bits and moves current reading position forward.
   *
   * @param numBits The number of bits to skip.
   */
  fun skipBits(numBits: Int) {
    val oldByteOffset = byteOffset
    val numBytes = numBits / 8
    byteOffset += numBytes
    bitOffset += numBits - (numBytes * 8)
    if (bitOffset > 7) {
      byteOffset++
      bitOffset -= 8
    }
    var i = oldByteOffset + 1
    while (i <= byteOffset) {
      if (shouldSkipByte(i)) {
        byteOffset++
        i += 2
      }
      i++
    }
    assertValidOffset()
  }

  /**
   * Returns whether it's possible to read `n` bits starting from the current offset.
   */
  fun canReadBits(numBits: Int): Boolean {
    val oldByteOffset = byteOffset
    val numBytes = numBits / 8
    var newByteOffset = byteOffset + numBytes
    var newBitOffset = bitOffset + numBits - (numBytes * 8)
    if (newBitOffset > 7) {
      newByteOffset++
      newBitOffset -= 8
    }
    var i = oldByteOffset + 1
    while (i <= newByteOffset && newByteOffset < byteLimit) {
      if (shouldSkipByte(i)) {
        newByteOffset++
        i += 2
      }
      i++
    }
    return newByteOffset < byteLimit || (newByteOffset == byteLimit && newBitOffset == 0)
  }

  /** Reads a single bit. */
  fun readBit(): Boolean {
    val returnValue = (data[byteOffset].toInt() and (0x80 ushr bitOffset)) != 0
    skipBit()
    return returnValue
  }

  /**
   * Reads up to 32 bits.
   *
   * @param numBits The number of bits to read.
   * @return An integer whose bottom n bits hold the read data.
   */
  fun readBits(numBits: Int): Int {
    var returnValue = 0
    bitOffset += numBits
    while (bitOffset > 8) {
      bitOffset -= 8
      returnValue = returnValue or ((data[byteOffset].toInt() and 0xFF) shl bitOffset)
      byteOffset += if (shouldSkipByte(byteOffset + 1)) 2 else 1
    }
    returnValue = returnValue or ((data[byteOffset].toInt() and 0xFF) ushr (8 - bitOffset))
    returnValue = returnValue and (-0x1 ushr (32 - numBits))
    if (bitOffset == 8) {
      bitOffset = 0
      byteOffset += if (shouldSkipByte(byteOffset + 1)) 2 else 1
    }
    assertValidOffset()
    return returnValue
  }

  /**
   * Returns whether it is possible to read an Exp-Golomb-coded integer starting from the current offset.
   */
  fun canReadExpGolombCodedNum(): Boolean {
    val initialByteOffset = byteOffset
    val initialBitOffset = bitOffset
    var leadingZeros = 0
    while (byteOffset < byteLimit && !readBit()) {
      leadingZeros++
    }
    val hitLimit = byteOffset == byteLimit
    byteOffset = initialByteOffset
    bitOffset = initialBitOffset
    return !hitLimit && canReadBits(leadingZeros * 2 + 1)
  }

  /** Reads an unsigned Exp-Golomb-coded format integer. */
  fun readUnsignedExpGolombCodedInt(): Int {
    return readExpGolombCodeNum()
  }

  /** Reads a signed Exp-Golomb-coded format integer. */
  fun readSignedExpGolombCodedInt(): Int {
    val codeNum = readExpGolombCodeNum()
    return (if (codeNum % 2 == 0) -1 else 1) * ((codeNum + 1) / 2)
  }

  private fun readExpGolombCodeNum(): Int {
    var leadingZeros = 0
    while (!readBit()) {
      leadingZeros++
    }
    return (1 shl leadingZeros) - 1 + if (leadingZeros > 0) readBits(leadingZeros) else 0
  }

  private fun shouldSkipByte(offset: Int): Boolean {
    return 2 <= offset &&
        offset < byteLimit &&
        data[offset] == 0x03.toByte() &&
        data[offset - 2] == 0x00.toByte() &&
        data[offset - 1] == 0x00.toByte()
  }

  private fun assertValidOffset() {
    checkState(
        byteOffset in 0..byteLimit && (byteOffset < byteLimit || bitOffset == 0))
  }
}
