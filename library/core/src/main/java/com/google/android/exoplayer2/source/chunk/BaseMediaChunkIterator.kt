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
package com.google.android.exoplayer2.source.chunk

import java.util.NoSuchElementException

/**
 * Base class for [MediaChunkIterator]s. Handles [next] and [isEnded], and
 * provides a bounds check for child classes.
 *
 * @param fromIndex The first available index.
 * @param toIndex The last available index.
 */
abstract class BaseMediaChunkIterator(
    private val fromIndex: Long,
    private val toIndex: Long,
) : MediaChunkIterator {

    private var currentIndex: Long = 0

    init {
        reset()
    }

    override fun isEnded(): Boolean {
        return currentIndex > toIndex
    }

    override fun next(): Boolean {
        currentIndex++
        return !isEnded()
    }

    override fun reset() {
        currentIndex = fromIndex - 1
    }

    /**
     * Verifies that the iterator points to a valid element.
     *
     * @throws NoSuchElementException If the iterator does not point to a valid element.
     */
    protected fun checkInBounds() {
        if (currentIndex < fromIndex || currentIndex > toIndex) {
            throw NoSuchElementException()
        }
    }

    /** Returns the current index this iterator is pointing to. */
    protected fun getCurrentIndex(): Long {
        return currentIndex
    }
}
