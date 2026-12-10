/*
 * Copyright (C) 2017 The Android Open Source Project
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

import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.Timeline

/** An overridable [Timeline] implementation forwarding all methods to another timeline. */
abstract class ForwardingTimeline(
    @JvmField val timeline: Timeline,
) : Timeline() {

    override val windowCount: Int
        get() = timeline.windowCount

    override fun getNextWindowIndex(
        windowIndex: Int,
        @Player.RepeatMode repeatMode: Int,
        shuffleModeEnabled: Boolean,
    ): Int {
        return timeline.getNextWindowIndex(windowIndex, repeatMode, shuffleModeEnabled)
    }

    override fun getPreviousWindowIndex(
        windowIndex: Int,
        @Player.RepeatMode repeatMode: Int,
        shuffleModeEnabled: Boolean,
    ): Int {
        return timeline.getPreviousWindowIndex(windowIndex, repeatMode, shuffleModeEnabled)
    }

    override fun getLastWindowIndex(shuffleModeEnabled: Boolean): Int {
        return timeline.getLastWindowIndex(shuffleModeEnabled)
    }

    override fun getFirstWindowIndex(shuffleModeEnabled: Boolean): Int {
        return timeline.getFirstWindowIndex(shuffleModeEnabled)
    }

    override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window {
        return timeline.getWindow(windowIndex, window, defaultPositionProjectionUs)
    }

    override val periodCount: Int
        get() = timeline.periodCount

    override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
        return timeline.getPeriod(periodIndex, period, setIds)
    }

    override fun getIndexOfPeriod(uid: Any?): Int {
        return timeline.getIndexOfPeriod(uid)
    }

    override fun getUidOfPeriod(periodIndex: Int): Any {
        return timeline.getUidOfPeriod(periodIndex)!!
    }
}
