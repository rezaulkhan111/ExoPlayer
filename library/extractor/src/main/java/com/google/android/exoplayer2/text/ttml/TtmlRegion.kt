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
package com.google.android.exoplayer2.text.ttml

import com.google.android.exoplayer2.text.Cue

/** Represents a TTML Region. */
internal class TtmlRegion @JvmOverloads constructor(
    @JvmField val id: String,
    @JvmField val position: Float = Cue.DIMEN_UNSET,
    @JvmField val line: Float = Cue.DIMEN_UNSET,
    @Cue.LineType @JvmField val lineType: Int = Cue.TYPE_UNSET,
    @Cue.AnchorType @JvmField val lineAnchor: Int = Cue.TYPE_UNSET,
    @JvmField val width: Float = Cue.DIMEN_UNSET,
    @JvmField val height: Float = Cue.DIMEN_UNSET,
    @Cue.TextSizeType @JvmField val textSizeType: Int = Cue.TYPE_UNSET,
    @JvmField val textSize: Float = Cue.DIMEN_UNSET,
    @Cue.VerticalType @JvmField val verticalType: Int = Cue.TYPE_UNSET
)
