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

import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Util
import java.util.Arrays
import kotlin.math.max

/** Default implementation of [Allocator]. */
class DefaultAllocator @JvmOverloads constructor(
    private val trimOnReset: Boolean,
    private val individualAllocationSize: Int,
    initialAllocationCount: Int = 0,
) : Allocator {

    private val initialAllocationBlock: ByteArray?
    private var targetBufferSize: Int = 0
    private var allocatedCount: Int = 0
    private var availableCount: Int = initialAllocationCount
    private var availableAllocations: Array<Allocation?>

    init {
        Assertions.checkArgument(individualAllocationSize > 0)
        Assertions.checkArgument(initialAllocationCount >= 0)
        availableAllocations = arrayOfNulls(initialAllocationCount + AVAILABLE_EXTRA_CAPACITY)
        if (initialAllocationCount > 0) {
            val block = ByteArray(initialAllocationCount * individualAllocationSize)
            initialAllocationBlock = block
            for (i in 0 until initialAllocationCount) {
                val allocationOffset = i * individualAllocationSize
                availableAllocations[i] = Allocation(block, allocationOffset)
            }
        } else {
            initialAllocationBlock = null
        }
    }

    @Synchronized
    fun reset() {
        if (trimOnReset) {
            setTargetBufferSize(0)
        }
    }

    @Synchronized
    fun setTargetBufferSize(targetBufferSize: Int) {
        val targetBufferSizeReduced = targetBufferSize < this.targetBufferSize
        this.targetBufferSize = targetBufferSize
        if (targetBufferSizeReduced) {
            trim()
        }
    }

    @Synchronized
    override fun allocate(): Allocation {
        allocatedCount++
        val allocation: Allocation
        if (availableCount > 0) {
            allocation = Assertions.checkNotNull(availableAllocations[--availableCount])!!
            availableAllocations[availableCount] = null
        } else {
            allocation = Allocation(ByteArray(individualAllocationSize), 0)
            if (allocatedCount > availableAllocations.size) {
                // Make availableAllocations be large enough to contain all allocations made by this
                // allocator so that release() does not need to grow the availableAllocations array. See
                // [Internal ref: b/209801945].
                availableAllocations = availableAllocations.copyOf(availableAllocations.size * 2)
            }
        }
        return allocation
    }

    @Synchronized
    override fun release(allocation: Allocation?) {
        if (allocation != null) {
            availableAllocations[availableCount++] = allocation
            allocatedCount--
            // Wake up threads waiting for the allocated size to drop.
            @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
            (this as Object).notifyAll()
        }
    }

    @Synchronized
    override fun release(allocationNode: Allocator.AllocationNode?) {
        var node = allocationNode
        while (node != null) {
            availableAllocations[availableCount++] = node.getAllocation()
            allocatedCount--
            node = node.next()
        }
        // Wake up threads waiting for the allocated size to drop.
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        (this as Object).notifyAll()
    }

    @Synchronized
    override fun trim() {
        val targetAllocationCount = Util.ceilDivide(targetBufferSize, individualAllocationSize)
        var targetAvailableCount = max(0, targetAllocationCount - allocatedCount)
        if (targetAvailableCount >= availableCount) {
            // We're already at or below the target.
            return
        }

        if (initialAllocationBlock != null) {
            // Some allocations are backed by an initial block. We need to make sure that we hold onto all
            // such allocations. Re-order the available allocations so that the ones backed by the initial
            // block come first.
            var lowIndex = 0
            var highIndex = availableCount - 1
            while (lowIndex <= highIndex) {
                val lowAllocation = Assertions.checkNotNull(availableAllocations[lowIndex])!!
                if (lowAllocation.data === initialAllocationBlock) {
                    lowIndex++
                } else {
                    val highAllocation = Assertions.checkNotNull(availableAllocations[highIndex])!!
                    if (highAllocation.data !== initialAllocationBlock) {
                        highIndex--
                    } else {
                        availableAllocations[lowIndex++] = highAllocation
                        availableAllocations[highIndex--] = lowAllocation
                    }
                }
            }
            // lowIndex is the index of the first allocation not backed by an initial block.
            targetAvailableCount = max(targetAvailableCount, lowIndex)
            if (targetAvailableCount >= availableCount) {
                // We're already at or below the target.
                return
            }
        }

        // Discard allocations beyond the target.
        Arrays.fill(availableAllocations, targetAvailableCount, availableCount, null)
        availableCount = targetAvailableCount
    }

    @Synchronized
    override fun getTotalBytesAllocated(): Int {
        return allocatedCount * individualAllocationSize
    }

    override fun getIndividualAllocationLength(): Int {
        return individualAllocationSize
    }

    companion object {
        private const val AVAILABLE_EXTRA_CAPACITY = 100
    }
}
