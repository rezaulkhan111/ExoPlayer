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
package com.google.android.exoplayer2.source

import com.google.android.exoplayer2.C
import kotlin.math.min

/** A [SequenceableLoader] that encapsulates multiple other [SequenceableLoader]s. */
open class CompositeSequenceableLoader(
    @JvmField protected val loaders: Array<out SequenceableLoader>,
) : SequenceableLoader {

    override fun getBufferedPositionUs(): Long {
        var bufferedPositionUs = Long.MAX_VALUE
        for (loader in loaders) {
            val loaderBufferedPositionUs = loader.getBufferedPositionUs()
            if (loaderBufferedPositionUs != C.TIME_END_OF_SOURCE) {
                bufferedPositionUs = min(bufferedPositionUs, loaderBufferedPositionUs)
            }
        }
        return if (bufferedPositionUs == Long.MAX_VALUE) C.TIME_END_OF_SOURCE else bufferedPositionUs
    }

    override fun getNextLoadPositionUs(): Long {
        var nextLoadPositionUs = Long.MAX_VALUE
        for (loader in loaders) {
            val loaderNextLoadPositionUs = loader.getNextLoadPositionUs()
            if (loaderNextLoadPositionUs != C.TIME_END_OF_SOURCE) {
                nextLoadPositionUs = min(nextLoadPositionUs, loaderNextLoadPositionUs)
            }
        }
        return if (nextLoadPositionUs == Long.MAX_VALUE) C.TIME_END_OF_SOURCE else nextLoadPositionUs
    }

    override fun reevaluateBuffer(positionUs: Long) {
        for (loader in loaders) {
            loader.reevaluateBuffer(positionUs)
        }
    }

    override fun continueLoading(positionUs: Long): Boolean {
        var madeProgress = false
        var madeProgressThisIteration: Boolean
        do {
            madeProgressThisIteration = false
            val nextLoadPositionUs = getNextLoadPositionUs()
            if (nextLoadPositionUs == C.TIME_END_OF_SOURCE) {
                break
            }
            for (loader in loaders) {
                val loaderNextLoadPositionUs = loader.getNextLoadPositionUs()
                val isLoaderBehind =
                    (loaderNextLoadPositionUs != C.TIME_END_OF_SOURCE) && (loaderNextLoadPositionUs <= positionUs)
                if ((loaderNextLoadPositionUs == nextLoadPositionUs) || isLoaderBehind) {
                    madeProgressThisIteration = madeProgressThisIteration or loader.continueLoading(positionUs)
                }
            }
            madeProgress = madeProgress or madeProgressThisIteration
        } while (madeProgressThisIteration)
        return madeProgress
    }

    override fun isLoading(): Boolean {
        for (loader in loaders) {
            if (loader.isLoading()) {
                return true
            }
        }
        return false
    }
}
