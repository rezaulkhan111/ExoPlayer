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
package com.google.android.exoplayer2.metadata.scte35

import android.os.Parcel
import android.os.Parcelable
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.ParsableByteArray

/** Represents a private command as defined in SCTE35, Section 9.3.6. */
class PrivateCommand : SpliceCommand {

  /** The `pts_adjustment` as defined in SCTE35, Section 9.2. */
  @JvmField val ptsAdjustment: Long
  /** The identifier as defined in SCTE35, Section 9.3.6. */
  @JvmField val identifier: Long
  /** The private bytes as defined in SCTE35, Section 9.3.6. */
  @JvmField val commandBytes: ByteArray

  private constructor(identifier: Long, commandBytes: ByteArray, ptsAdjustment: Long) {
    this.ptsAdjustment = ptsAdjustment
    this.identifier = identifier
    this.commandBytes = commandBytes
  }

  private constructor(`in`: Parcel) {
    ptsAdjustment = `in`.readLong()
    identifier = `in`.readLong()
    commandBytes = checkNotNull(`in`.createByteArray())!!
  }

  override fun writeToParcel(dest: Parcel, flags: Int) {
    dest.writeLong(ptsAdjustment)
    dest.writeLong(identifier)
    dest.writeByteArray(commandBytes)
  }

  companion object {

    @JvmStatic
    internal fun parseFromSection(
        sectionData: ParsableByteArray, commandLength: Int, ptsAdjustment: Long
    ): PrivateCommand {
      val identifier = sectionData.readUnsignedInt()
      val privateBytes = ByteArray(commandLength - 4)
      sectionData.readBytes(privateBytes, 0, privateBytes.size)
      return PrivateCommand(identifier, privateBytes, ptsAdjustment)
    }

    @JvmField
    val CREATOR: Parcelable.Creator<PrivateCommand> =
        object : Parcelable.Creator<PrivateCommand> {
          override fun createFromParcel(`in`: Parcel): PrivateCommand {
            return PrivateCommand(`in`)
          }

          override fun newArray(size: Int): Array<PrivateCommand?> {
            return arrayOfNulls(size)
          }
        }
  }
}
