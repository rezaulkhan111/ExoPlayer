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
package com.google.android.exoplayer2.util

import android.os.SystemClock
import androidx.annotation.GuardedBy
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.upstream.Loader
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Arrays
import java.util.ConcurrentModificationException

/**
 * Static utility to retrieve the device time offset using SNTP.
 *
 * Based on the <a
 * href="https://cs.android.com/android/_/android/platform/frameworks/base/+/ea1b85a5eb6e9dcddf7abc6c74479bfadf9017c7:core/java/android/net/SntpClient.java">Android
 * framework SntpClient</a>.
 */
object SntpClient {

    /** The default NTP host address used to retrieve [getElapsedRealtimeOffsetMs]. */
    const val DEFAULT_NTP_HOST = "time.android.com"

    /** Callback for calls to [initialize]. */
    interface InitializationCallback {
        /** Called when the device time offset has been initialized. */
        fun onInitialized()

        /**
         * Called when the device time offset failed to initialize.
         *
         * @param error The error that caused the initialization failure.
         */
        fun onInitializationFailed(error: IOException)
    }

    private const val TIMEOUT_MS = 10_000

    private const val ORIGINATE_TIME_OFFSET = 24
    private const val RECEIVE_TIME_OFFSET = 32
    private const val TRANSMIT_TIME_OFFSET = 40
    private const val NTP_PACKET_SIZE = 48

    private const val NTP_PORT = 123
    private const val NTP_MODE_CLIENT = 3
    private const val NTP_MODE_SERVER = 4
    private const val NTP_MODE_BROADCAST = 5
    private const val NTP_VERSION = 3

    private const val NTP_LEAP_NOSYNC = 3
    private const val NTP_STRATUM_DEATH = 0
    private const val NTP_STRATUM_MAX = 15

    private const val OFFSET_1900_TO_1970 = ((365L * 70L) + 17L) * 24L * 60L * 60L

    private val loaderLock = Any()
    private val valueLock = Any()

    @GuardedBy("valueLock")
    private var isInitializedInternal = false

    @GuardedBy("valueLock")
    private var elapsedRealtimeOffsetMsInternal = 0L

    @GuardedBy("valueLock")
    private var ntpHostInternal = DEFAULT_NTP_HOST

    /** Returns the NTP host address used to retrieve [getElapsedRealtimeOffsetMs]. */
    @JvmStatic
    var ntpHost: String
        get() = synchronized(valueLock) { ntpHostInternal }
        set(ntpHost) {
            synchronized(valueLock) {
                if (ntpHostInternal != ntpHost) {
                    ntpHostInternal = ntpHost
                    isInitializedInternal = false
                }
            }
        }

    /**
     * Returns whether the device time offset has already been loaded.
     *
     * If `false`, use [initialize] to start the initialization.
     */
    @JvmStatic
    fun isInitialized(): Boolean {
        synchronized(valueLock) {
            return isInitializedInternal
        }
    }

    /**
     * Returns the offset between [SystemClock.elapsedRealtime] and the NTP server time in
     * milliseconds, or [C.TIME_UNSET] if [isInitialized] returns false.
     *
     * The offset is calculated as `ntpServerTime - deviceElapsedRealTime`.
     */
    @JvmStatic
    fun getElapsedRealtimeOffsetMs(): Long {
        synchronized(valueLock) {
            return if (isInitializedInternal) elapsedRealtimeOffsetMsInternal else C.TIME_UNSET
        }
    }

    /**
     * Starts loading the device time offset.
     *
     * @param loader A [Loader] to use for loading the time offset, or null to create a new one.
     * @param callback An optional [InitializationCallback] to be notified when the time offset
     *     has been initialized or initialization failed.
     */
    @JvmStatic
    fun initialize(loader: Loader?, callback: InitializationCallback?) {
        if (isInitialized()) {
            callback?.onInitialized()
            return
        }
        val loaderToUse = loader ?: Loader("SntpClient")
        loaderToUse.startLoading(
            NtpTimeLoadable(), NtpTimeCallback(callback), /* defaultMinRetryCount= */ 1
        )
    }

    @Throws(IOException::class)
    private fun loadNtpTimeOffsetMs(): Long {
        val address = InetAddress.getByName(ntpHost)
        val socket = DatagramSocket()
        try {
            socket.soTimeout = TIMEOUT_MS
            val buffer = ByteArray(NTP_PACKET_SIZE)
            val request = DatagramPacket(buffer, buffer.size, address, NTP_PORT)

            // Set mode = 3 (client) and version = 3. Mode is in low 3 bits of the first byte and Version
            // is in bits 3-5 of the first byte.
            buffer[0] = (NTP_MODE_CLIENT or (NTP_VERSION shl 3)).toByte()

            // Get current time and write it to the request packet.
            val requestTime = System.currentTimeMillis()
            val requestTicks = SystemClock.elapsedRealtime()
            writeTimestamp(buffer, TRANSMIT_TIME_OFFSET, requestTime)

            socket.send(request)

            // Read the response.
            val response = DatagramPacket(buffer, buffer.size)
            socket.receive(response)
            val responseTicks = SystemClock.elapsedRealtime()
            val responseTime = requestTime + (responseTicks - requestTicks)

            // Extract the results.
            val leap = ((buffer[0].toInt() shr 6) and 0x3).toByte()
            val mode = (buffer[0].toInt() and 0x7).toByte()
            val stratum = buffer[1].toInt() and 0xff
            val originateTime = readTimestamp(buffer, ORIGINATE_TIME_OFFSET)
            val receiveTime = readTimestamp(buffer, RECEIVE_TIME_OFFSET)
            val transmitTime = readTimestamp(buffer, TRANSMIT_TIME_OFFSET)

            // Check server reply validity according to RFC.
            checkValidServerReply(leap, mode, stratum, transmitTime)

            val clockOffset = ((receiveTime - originateTime) + (transmitTime - responseTime)) / 2

            val ntpTime = responseTime + clockOffset
            val ntpTimeReference = responseTicks

            return ntpTime - ntpTimeReference
        } finally {
            socket.close()
        }
    }

    private fun readTimestamp(buffer: ByteArray, offset: Int): Long {
        val seconds = read32(buffer, offset)
        val fraction = read32(buffer, offset + 4)
        // Special case: zero means zero.
        if (seconds == 0L && fraction == 0L) {
            return 0
        }
        return ((seconds - OFFSET_1900_TO_1970) * 1000) + ((fraction * 1000L) / 0x100000000L)
    }

    private fun writeTimestamp(buffer: ByteArray, offset: Int, time: Long) {
        var offsetVar = offset
        // Special case: zero means zero.
        if (time == 0L) {
            Arrays.fill(buffer, offsetVar, offsetVar + 8, 0x00.toByte())
            return
        }

        var seconds = time / 1000L
        val milliseconds = time - seconds * 1000L
        seconds += OFFSET_1900_TO_1970

        // Write seconds in big endian format.
        buffer[offsetVar++] = (seconds shr 24).toByte()
        buffer[offsetVar++] = (seconds shr 16).toByte()
        buffer[offsetVar++] = (seconds shr 8).toByte()
        buffer[offsetVar++] = (seconds shr 0).toByte()

        val fraction = milliseconds * 0x100000000L / 1000L
        // Write fraction in big endian format.
        buffer[offsetVar++] = (fraction shr 24).toByte()
        buffer[offsetVar++] = (fraction shr 16).toByte()
        buffer[offsetVar++] = (fraction shr 8).toByte()
        // Low order bits should be random data.
        buffer[offsetVar] = (Math.random() * 255.0).toInt().toByte()
    }

    private fun read32(buffer: ByteArray, offset: Int): Long {
        val b0 = buffer[offset]
        val b1 = buffer[offset + 1]
        val b2 = buffer[offset + 2]
        val b3 = buffer[offset + 3]

        // Convert signed bytes to unsigned values.
        val i0 = if ((b0.toInt() and 0x80) == 0x80) (b0.toInt() and 0x7F) + 0x80 else b0.toInt()
        val i1 = if ((b1.toInt() and 0x80) == 0x80) (b1.toInt() and 0x7F) + 0x80 else b1.toInt()
        val i2 = if ((b2.toInt() and 0x80) == 0x80) (b2.toInt() and 0x7F) + 0x80 else b2.toInt()
        val i3 = if ((b3.toInt() and 0x80) == 0x80) (b3.toInt() and 0x7F) + 0x80 else b3.toInt()

        return (i0.toLong() shl 24) + (i1.toLong() shl 16) + (i2.toLong() shl 8) + i3.toLong()
    }

    @Throws(IOException::class)
    private fun checkValidServerReply(leap: Byte, mode: Byte, stratum: Int, transmitTime: Long) {
        if (leap.toInt() == NTP_LEAP_NOSYNC) {
            throw IOException("SNTP: Unsynchronized server")
        }
        if (mode.toInt() != NTP_MODE_SERVER && mode.toInt() != NTP_MODE_BROADCAST) {
            throw IOException("SNTP: Untrusted mode: $mode")
        }
        if (stratum == NTP_STRATUM_DEATH || stratum > NTP_STRATUM_MAX) {
            throw IOException("SNTP: Untrusted stratum: $stratum")
        }
        if (transmitTime == 0L) {
            throw IOException("SNTP: Zero transmitTime")
        }
    }

    private class NtpTimeLoadable : Loader.Loadable {

        override fun cancelLoad() {}

        @Throws(IOException::class)
        override fun load() {
            // Synchronized to prevent redundant parallel requests.
            synchronized(loaderLock) {
                synchronized(valueLock) {
                    if (isInitializedInternal) {
                        return
                    }
                }
                val offsetMs = loadNtpTimeOffsetMs()
                synchronized(valueLock) {
                    elapsedRealtimeOffsetMsInternal = offsetMs
                    isInitializedInternal = true
                }
            }
        }
    }

    private class NtpTimeCallback(
        private val callback: InitializationCallback?
    ) : Loader.Callback<Loader.Loadable> {

        override fun onLoadCompleted(
            loadable: Loader.Loadable,
            elapsedRealtimeMs: Long,
            loadDurationMs: Long
        ) {
            if (callback != null) {
                if (!isInitialized()) {
                    // This may happen in the unlikely edge case of someone calling setNtpHost between the end
                    // of the load method and this callback.
                    callback.onInitializationFailed(IOException(ConcurrentModificationException()))
                } else {
                    callback.onInitialized()
                }
            }
        }

        override fun onLoadCanceled(
            loadable: Loader.Loadable,
            elapsedRealtimeMs: Long,
            loadDurationMs: Long,
            released: Boolean
        ) {
            // Ignore.
        }

        override fun onLoadError(
            loadable: Loader.Loadable,
            elapsedRealtimeMs: Long,
            loadDurationMs: Long,
            error: IOException,
            errorCount: Int
        ): Loader.LoadErrorAction {
            callback?.onInitializationFailed(error)
            return Loader.DONT_RETRY
        }
    }
}
