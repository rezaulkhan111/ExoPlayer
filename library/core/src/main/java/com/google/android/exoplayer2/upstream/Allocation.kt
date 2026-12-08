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
package com.google.android.exoplayer2.upstream

/**
 * An allocation within a byte array.
 *
 * The allocation's length is obtained by calling [Allocator.getIndividualAllocationLength]
 * on the [Allocator] from which it was obtained.
 *
 * @property data The array containing the allocated space. The allocated space might not be at the start of the
 *     array, and so [offset] must be used when indexing into it.
 * @property offset The offset of the allocated space in [data].
 */
class Allocation(
    @JvmField val data: ByteArray,
    @JvmField val offset: Int,
)
