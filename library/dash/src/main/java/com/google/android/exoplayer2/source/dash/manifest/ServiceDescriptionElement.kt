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
package com.google.android.exoplayer2.source.dash.manifest

import com.google.android.exoplayer2.C

/** Represents a service description element. */
class ServiceDescriptionElement(
    /** The target live offset in milliseconds, or [C.TIME_UNSET] if undefined. */
    @JvmField val targetOffsetMs: Long,
    /** The minimum live offset in milliseconds, or [C.TIME_UNSET] if undefined. */
    @JvmField val minOffsetMs: Long,
    /** The maximum live offset in milliseconds, or [C.TIME_UNSET] if undefined. */
    @JvmField val maxOffsetMs: Long,
    /**
     * The minimum factor by which playback can be sped up for live speed adjustment, or [C.RATE_UNSET] if undefined.
     */
    @JvmField val minPlaybackSpeed: Float,
    /**
     * The maximum factor by which playback can be sped up for live speed adjustment, or [C.RATE_UNSET] if undefined.
     */
    @JvmField val maxPlaybackSpeed: Float
)
