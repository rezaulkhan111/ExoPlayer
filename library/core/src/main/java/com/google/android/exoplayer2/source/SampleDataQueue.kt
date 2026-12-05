/*
 * Copyright (C) 2019 The Android Open Source Project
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
import com.google.android.exoplayer2.decoder.DecoderInputBuffer
import com.google.android.exoplayer2.source.SampleQueue.SampleExtrasHolder
import com.google.android.exoplayer2.upstream.Allocation
import com.google.android.exoplayer2.upstream.Allocator
import com.google.android.exoplayer2.upstream.DataReader
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.ParsableByteArray
import com.google.android.exoplayer2.util.Util
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Arrays
import kotlin.math.min

/** A queue of media sample data. */
internal class SampleDataQueue(private val allocator: Allocator) {

    private val allocationLength: Int = allocator.individualAllocationLength
    private val scratch: ParsableByteArray = ParsableByteArray(INITIAL_SCRATCH_SIZE)

    // References into the linked list of allocations.
    private var firstAllocationNode: AllocationNode = AllocationNode(/* startPosition= */ 0, allocationLength)
    private var readAllocationNode: AllocationNode = firstAllocationNode
    private var writeAllocationNode: AllocationNode = firstAllocationNode

    // Accessed only by the loading thread (or the consuming thread when there is no loading thread).
    var totalBytesWritten: Long = 0
        private set

    /** Clears all sample data. */
    fun reset() {
        clearAllocationNodes(firstAllocationNode)
        firstAllocationNode.reset(/* startPosition= */ 0, allocationLength)
        readAllocationNode = firstAllocationNode
        writeAllocationNode = firstAllocationNode
        totalBytesWritten = 0
        allocator.trim()
    }

    /**
     * Discards sample data bytes from the write side of the queue.
     *
     * @param totalBytesWritten The reduced total number of bytes written after the samples have been
     *     discarded, or 0 if the queue is now empty.
     */
    fun discardUpstreamSampleBytes(totalBytesWritten: Long) {
        Assertions.checkArgument(totalBytesWritten <= this.totalBytesWritten)
        this.totalBytesWritten = totalBytesWritten
        if ((this.totalBytesWritten == 0L) || (this.totalBytesWritten == firstAllocationNode.startPosition)) {
            clearAllocationNodes(firstAllocationNode)
            firstAllocationNode = AllocationNode(this.totalBytesWritten, allocationLength)
            readAllocationNode = firstAllocationNode
            writeAllocationNode = firstAllocationNode
        } else {
            // Find the last node containing at least 1 byte of data that we need to keep.
            var lastNodeToKeep = firstAllocationNode
            while (this.totalBytesWritten > lastNodeToKeep.endPosition) {
                lastNodeToKeep = lastNodeToKeep.next!!
            }
            // Discard all subsequent nodes. lastNodeToKeep is initialized, therefore next cannot be null.
            val firstNodeToDiscard = checkNotNull(lastNodeToKeep.next)!!
            clearAllocationNodes(firstNodeToDiscard)
            // Reset the successor of the last node to be an uninitialized node.
            lastNodeToKeep.next = AllocationNode(lastNodeToKeep.endPosition, allocationLength)
            // Update writeAllocationNode and readAllocationNode as necessary.
            writeAllocationNode =
                if (this.totalBytesWritten == lastNodeToKeep.endPosition) {
                    lastNodeToKeep.next!!
                } else {
                    lastNodeToKeep
                }
            if (readAllocationNode === firstNodeToDiscard) {
                readAllocationNode = lastNodeToKeep.next!!
            }
        }
    }

    /** Rewinds the read position to the first sample in the queue. */
    fun rewind() {
        readAllocationNode = firstAllocationNode
    }

    /**
     * Reads data from the rolling buffer to populate a decoder input buffer, and advances the read
     * position.
     *
     * @param buffer The buffer to populate.
     * @param extrasHolder The extras holder whose offset should be read and subsequently adjusted.
     */
    fun readToBuffer(buffer: DecoderInputBuffer, extrasHolder: SampleExtrasHolder) {
        readAllocationNode = readSampleData(readAllocationNode, buffer, extrasHolder, scratch)
    }

    /**
     * Peeks data from the rolling buffer to populate a decoder input buffer, without advancing the
     * read position.
     *
     * @param buffer The buffer to populate.
     * @param extrasHolder The extras holder whose offset should be read and subsequently adjusted.
     */
    fun peekToBuffer(buffer: DecoderInputBuffer, extrasHolder: SampleExtrasHolder) {
        readSampleData(readAllocationNode, buffer, extrasHolder, scratch)
    }

    /**
     * Advances the read position to the specified absolute position.
     *
     * @param absolutePosition The new absolute read position. May be [C.POSITION_UNSET], in
     *     which case calling this method is a no-op.
     */
    fun discardDownstreamTo(absolutePosition: Long) {
        if (absolutePosition == C.POSITION_UNSET.toLong()) {
            return
        }
        while (absolutePosition >= firstAllocationNode.endPosition) {
            allocator.release(firstAllocationNode.allocation!!)
            firstAllocationNode = firstAllocationNode.clear()!!
        }
        if (readAllocationNode.startPosition < firstAllocationNode.startPosition) {
            readAllocationNode = firstAllocationNode
        }
    }

    @Throws(IOException::class)
    fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean): Int {
        val bytesToRead = preAppend(length)
        val bytesAppended =
            input.read(
                writeAllocationNode.allocation!!.data,
                writeAllocationNode.translateOffset(totalBytesWritten),
                bytesToRead,
            )
        if (bytesAppended == C.RESULT_END_OF_INPUT) {
            if (allowEndOfInput) {
                return C.RESULT_END_OF_INPUT
            }
            throw EOFException()
        }
        postAppend(bytesAppended)
        return bytesAppended
    }

    fun sampleData(buffer: ParsableByteArray, length: Int) {
        var bytesRemaining = length
        while (bytesRemaining > 0) {
            val bytesAppended = preAppend(bytesRemaining)
            buffer.readBytes(
                writeAllocationNode.allocation!!.data,
                writeAllocationNode.translateOffset(totalBytesWritten),
                bytesAppended,
            )
            bytesRemaining -= bytesAppended
            postAppend(bytesAppended)
        }
    }

    private fun clearAllocationNodes(fromNode: AllocationNode) {
        if (fromNode.allocation == null) {
            return
        }
        allocator.release(fromNode)
        fromNode.clear()
    }

    private fun preAppend(length: Int): Int {
        if (writeAllocationNode.allocation == null) {
            writeAllocationNode.initialize(
                allocator.allocate()!!,
                AllocationNode(writeAllocationNode.endPosition, allocationLength),
            )
        }
        return min(length.toLong(), writeAllocationNode.endPosition - totalBytesWritten).toInt()
    }

    private fun postAppend(length: Int) {
        totalBytesWritten += length
        if (totalBytesWritten == writeAllocationNode.endPosition) {
            writeAllocationNode = writeAllocationNode.next!!
        }
    }

    private class AllocationNode(
        startPosition: Long,
        allocationLength: Int,
    ) : Allocator.AllocationNode {

        var startPosition: Long = 0
        var endPosition: Long = 0
        var allocation: Allocation? = null
        var next: AllocationNode? = null

        init {
            reset(startPosition, allocationLength)
        }

        fun reset(startPosition: Long, allocationLength: Int) {
            Assertions.checkState(allocation == null)
            this.startPosition = startPosition
            this.endPosition = startPosition + allocationLength
        }

        fun initialize(allocation: Allocation, next: AllocationNode) {
            this.allocation = allocation
            this.next = next
        }

        fun translateOffset(absolutePosition: Long): Int {
            return (absolutePosition - startPosition).toInt() + allocation!!.offset
        }

        fun clear(): AllocationNode? {
            allocation = null
            val temp = next
            next = null
            return temp
        }

        override fun getAllocation(): Allocation {
            return checkNotNull(allocation)!!
        }

        override fun next(): Allocator.AllocationNode? {
            return if ((next == null) || (next!!.allocation == null)) {
                null
            } else {
                next
            }
        }
    }

    companion object {
        private const val INITIAL_SCRATCH_SIZE = 32

        private fun readSampleData(
            allocationNode: AllocationNode,
            buffer: DecoderInputBuffer,
            extrasHolder: SampleExtrasHolder,
            scratch: ParsableByteArray,
        ): AllocationNode {
            var node = allocationNode
            if (buffer.isEncrypted) {
                node = readEncryptionData(node, buffer, extrasHolder, scratch)
            }
            if (buffer.hasSupplementalData()) {
                scratch.reset(4)
                node = readData(node, extrasHolder.offset, scratch.data!!, 4)
                val sampleSize = scratch.readUnsignedIntToInt()
                extrasHolder.offset += 4
                extrasHolder.size -= 4

                buffer.ensureSpaceForWrite(sampleSize)
                node = readData(node, extrasHolder.offset, buffer.data!!, sampleSize)
                extrasHolder.offset += sampleSize
                extrasHolder.size -= sampleSize

                buffer.resetSupplementalData(extrasHolder.size)
                node = readData(node, extrasHolder.offset, buffer.supplementalData!!, extrasHolder.size)
            } else {
                buffer.ensureSpaceForWrite(extrasHolder.size)
                node = readData(node, extrasHolder.offset, buffer.data!!, extrasHolder.size)
            }
            return node
        }

        private fun readEncryptionData(
            allocationNode: AllocationNode,
            buffer: DecoderInputBuffer,
            extrasHolder: SampleExtrasHolder,
            scratch: ParsableByteArray,
        ): AllocationNode {
            var node = allocationNode
            var offset = extrasHolder.offset

            scratch.reset(1)
            node = readData(node, offset, scratch.data!!, 1)
            offset++
            val signalByte = scratch.data!![0]
            val subsampleEncryption = (signalByte.toInt() and 0x80) != 0
            val ivSize = signalByte.toInt() and 0x7F

            val cryptoInfo = buffer.cryptoInfo
            if (cryptoInfo.iv == null) {
                cryptoInfo.iv = ByteArray(16)
            } else {
                Arrays.fill(cryptoInfo.iv!!, 0.toByte())
            }
            node = readData(node, offset, cryptoInfo.iv!!, ivSize)
            offset += ivSize

            val subsampleCount: Int
            if (subsampleEncryption) {
                scratch.reset(2)
                node = readData(node, offset, scratch.data!!, 2)
                offset += 2
                subsampleCount = scratch.readUnsignedShort()
            } else {
                subsampleCount = 1
            }

            var clearDataSizes = cryptoInfo.numBytesOfClearData
            if ((clearDataSizes == null) || (clearDataSizes.size < subsampleCount)) {
                clearDataSizes = IntArray(subsampleCount)
            }
            var encryptedDataSizes = cryptoInfo.numBytesOfEncryptedData
            if ((encryptedDataSizes == null) || (encryptedDataSizes.size < subsampleCount)) {
                encryptedDataSizes = IntArray(subsampleCount)
            }
            if (subsampleEncryption) {
                val subsampleDataLength = 6 * subsampleCount
                scratch.reset(subsampleDataLength)
                node = readData(node, offset, scratch.data!!, subsampleDataLength)
                offset += subsampleDataLength
                scratch.setPosition(0)
                for (i in 0 until subsampleCount) {
                    clearDataSizes[i] = scratch.readUnsignedShort()
                    encryptedDataSizes[i] = scratch.readUnsignedIntToInt()
                }
            } else {
                clearDataSizes[0] = 0
                encryptedDataSizes[0] = extrasHolder.size - (offset - extrasHolder.offset).toInt()
            }

            val cryptoData = Util.castNonNull(extrasHolder.cryptoData)!!
            cryptoInfo.set(
                subsampleCount,
                clearDataSizes,
                encryptedDataSizes,
                cryptoData.encryptionKey,
                cryptoInfo.iv,
                cryptoData.cryptoMode,
                cryptoData.encryptedBlocks,
                cryptoData.clearBlocks,
            )

            val bytesRead = (offset - extrasHolder.offset).toInt()
            extrasHolder.offset += bytesRead
            extrasHolder.size -= bytesRead
            return node
        }

        private fun readData(
            allocationNode: AllocationNode,
            absolutePosition: Long,
            target: ByteBuffer,
            length: Int,
        ): AllocationNode {
            var node = getNodeContainingPosition(allocationNode, absolutePosition)
            var pos = absolutePosition
            var remaining = length
            while (remaining > 0) {
                val toCopy = min(remaining.toLong(), node.endPosition - pos).toInt()
                val allocation = node.allocation!!
                target.put(allocation.data, node.translateOffset(pos), toCopy)
                remaining -= toCopy
                pos += toCopy
                if (pos == node.endPosition) {
                    node = node.next!!
                }
            }
            return node
        }

        private fun readData(
            allocationNode: AllocationNode,
            absolutePosition: Long,
            target: ByteArray,
            length: Int,
        ): AllocationNode {
            var node = getNodeContainingPosition(allocationNode, absolutePosition)
            var pos = absolutePosition
            var remaining = length
            while (remaining > 0) {
                val toCopy = min(remaining.toLong(), node.endPosition - pos).toInt()
                val allocation = node.allocation!!
                System.arraycopy(
                    allocation.data,
                    node.translateOffset(pos),
                    target,
                    length - remaining,
                    toCopy,
                )
                remaining -= toCopy
                pos += toCopy
                if (pos == node.endPosition) {
                    node = node.next!!
                }
            }
            return node
        }

        private fun getNodeContainingPosition(
            allocationNode: AllocationNode,
            absolutePosition: Long,
        ): AllocationNode {
            var node = allocationNode
            while (absolutePosition >= node.endPosition) {
                node = node.next!!
            }
            return node
        }
    }
}
