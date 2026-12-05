/*
 * Copyright 2020 The Android Open Source Project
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
package com.google.android.exoplayer2.source.mediaparser

import android.annotation.SuppressLint
import android.media.MediaParser
import androidx.annotation.RequiresApi
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.upstream.DataReader
import java.io.IOException

/** [MediaParser.SeekableInputReader] implementation wrapping a [DataReader]. */
@RequiresApi(30)
@SuppressLint("Override") // TODO: Remove once the SDK becomes stable.
class InputReaderAdapterV30 : MediaParser.SeekableInputReader {

    private var dataReader: DataReader? = null
    private var resourceLength: Long = 0
    private var currentPosition: Long = 0
    private var lastSeekPosition: Long = 0

    /**
     * Sets the wrapped [DataReader].
     *
     * @param dataReader The [DataReader] to wrap.
     * @param length The length of the resource from which `dataReader` reads.
     */
    fun setDataReader(dataReader: DataReader, length: Long) {
        this.dataReader = dataReader
        resourceLength = length
        lastSeekPosition = C.POSITION_UNSET.toLong()
    }

    /** Sets the absolute position in the resource from which the wrapped [DataReader] reads. */
    fun setCurrentPosition(position: Long) {
        currentPosition = position
    }

    /**
     * Returns the last value passed to [seekToPosition] and sets the stored value to
     * [C.POSITION_UNSET].
     */
    fun getAndResetSeekPosition(): Long {
        val lastSeekPosition = this.lastSeekPosition
        this.lastSeekPosition = C.POSITION_UNSET.toLong()
        return lastSeekPosition
    }

    // SeekableInputReader implementation.

    override fun seekToPosition(position: Long) {
        lastSeekPosition = position
    }

    @Throws(IOException::class)
    override fun read(bytes: ByteArray, offset: Int, readLength: Int): Int {
        val bytesRead = dataReader!!.read(bytes, offset, readLength)
        currentPosition += bytesRead
        return bytesRead
    }

    override fun getPosition(): Long {
        return currentPosition
    }

    override fun getLength(): Long {
        return resourceLength
    }
}
