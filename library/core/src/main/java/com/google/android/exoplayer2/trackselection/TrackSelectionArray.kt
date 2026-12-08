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
package com.google.android.exoplayer2.trackselection

/** An array of [TrackSelection]s. */
class TrackSelectionArray(private vararg val trackSelections: TrackSelection?) {

    /** The length of this array. */
    @JvmField
    val length: Int = this.trackSelections.size

    // Lazily initialized hashcode.
    private var hashCode: Int = 0

    /**
     * Returns the selection at a given index.
     *
     * @param index The index of the selection.
     * @return The selection.
     */
    operator fun get(index: Int): TrackSelection? {
        return trackSelections[index]
    }

    /** Returns the selections in a newly allocated array. */
    fun getAll(): Array<TrackSelection?> {
        @Suppress("UNCHECKED_CAST")
        return trackSelections.clone() as Array<TrackSelection?>
    }

    override fun hashCode(): Int {
        if (hashCode == 0) {
            var result = 17
            result = (31 * result) + trackSelections.contentHashCode()
            hashCode = result
        }
        return hashCode
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) {
            return true
        }
        if (other == null || (javaClass != other.javaClass)) {
            return false
        }
        val otherArray = other as TrackSelectionArray
        return trackSelections.contentEquals(otherArray.trackSelections)
    }
}
