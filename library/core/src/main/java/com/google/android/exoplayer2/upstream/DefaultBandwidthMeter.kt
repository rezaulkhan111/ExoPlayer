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

import android.content.Context
import android.os.Handler
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.upstream.BandwidthMeter.EventListener
import com.google.android.exoplayer2.upstream.BandwidthMeter.EventListener.EventDispatcher
import com.google.android.exoplayer2.util.Assertions
import com.google.android.exoplayer2.util.Clock
import com.google.android.exoplayer2.util.NetworkTypeObserver
import com.google.android.exoplayer2.util.Util
import com.google.common.base.Ascii
import com.google.common.collect.ImmutableList
import com.google.common.collect.ImmutableMap
import com.google.errorprone.annotations.CanIgnoreReturnValue
import java.util.HashMap
import kotlin.math.sqrt

/**
 * Estimates bandwidth by listening to data transfers.
 *
 * The bandwidth estimate is calculated using a [SlidingPercentile] and is updated each
 * time a transfer ends. The initial estimate is based on the current operator's network country
 * code or the locale of the user, as well as the network connection type. This can be configured in
 * the [Builder].
 */
class DefaultBandwidthMeter private constructor(
    context: Context?,
    initialBitrateEstimates: Map<Int, Long>,
    maxWeight: Int,
    private val clock: Clock,
    private val resetOnNetworkTypeChange: Boolean,
) : BandwidthMeter, TransferListener {

    /** Builder for a bandwidth meter. */
    class Builder(context: Context?) {

        private val context: Context? = context?.applicationContext
        private var initialBitrateEstimates: Map<Int, Long>
        private var slidingWindowMaxWeight: Int
        private var clock: Clock
        private var resetOnNetworkTypeChange: Boolean

        /**
         * Creates a builder with default parameters and without listener.
         *
         * @param context A context.
         */
        init {
            this.initialBitrateEstimates = getInitialBitrateEstimatesForCountry(Util.getCountryCode(context))
            this.slidingWindowMaxWeight = DEFAULT_SLIDING_WINDOW_MAX_WEIGHT
            this.clock = Clock.DEFAULT
            this.resetOnNetworkTypeChange = true
        }

        /**
         * Sets the maximum weight for the sliding window.
         *
         * @param slidingWindowMaxWeight The maximum weight for the sliding window.
         * @return This builder.
         */
        @CanIgnoreReturnValue
        fun setSlidingWindowMaxWeight(slidingWindowMaxWeight: Int): Builder {
            this.slidingWindowMaxWeight = slidingWindowMaxWeight
            return this
        }

        /**
         * Sets the initial bitrate estimate in bits per second that should be assumed when a bandwidth
         * estimate is unavailable.
         *
         * @param initialBitrateEstimate The initial bitrate estimate in bits per second.
         * @return This builder.
         */
        @CanIgnoreReturnValue
        fun setInitialBitrateEstimate(initialBitrateEstimate: Long): Builder {
            for (networkType in initialBitrateEstimates.keys) {
                setInitialBitrateEstimate(networkType, initialBitrateEstimate)
            }
            return this
        }

        /**
         * Sets the initial bitrate estimate in bits per second that should be assumed when a bandwidth
         * estimate is unavailable and the current network connection is of the specified type.
         *
         * @param networkType The [C.NetworkType] this initial estimate is for.
         * @param initialBitrateEstimate The initial bitrate estimate in bits per second.
         * @return This builder.
         */
        @CanIgnoreReturnValue
        fun setInitialBitrateEstimate(
            @C.NetworkType networkType: Int,
            initialBitrateEstimate: Long,
        ): Builder {
            (initialBitrateEstimates as MutableMap<Int, Long>)[networkType] = initialBitrateEstimate
            return this
        }

        /**
         * Sets the initial bitrate estimates to the default values of the specified country. The
         * initial estimates are used when a bandwidth estimate is unavailable.
         *
         * @param countryCode The ISO 3166-1 alpha-2 country code of the country whose default bitrate
         *     estimates should be used.
         * @return This builder.
         */
        @CanIgnoreReturnValue
        fun setInitialBitrateEstimate(countryCode: String): Builder {
            initialBitrateEstimates =
                getInitialBitrateEstimatesForCountry(Ascii.toUpperCase(countryCode))
            return this
        }

        /**
         * Sets the clock used to estimate bandwidth from data transfers. Should only be set for testing
         * purposes.
         *
         * @param clock The clock used to estimate bandwidth from data transfers.
         * @return This builder.
         */
        @CanIgnoreReturnValue
        fun setClock(clock: Clock): Builder {
            this.clock = clock
            return this
        }

        /**
         * Sets whether to reset if the network type changes. The default value is `true`.
         *
         * @param resetOnNetworkTypeChange Whether to reset if the network type changes.
         * @return This builder.
         */
        @CanIgnoreReturnValue
        fun setResetOnNetworkTypeChange(resetOnNetworkTypeChange: Boolean): Builder {
            this.resetOnNetworkTypeChange = resetOnNetworkTypeChange
            return this
        }

        /**
         * Builds the bandwidth meter.
         *
         * @return A bandwidth meter with the configured properties.
         */
        fun build(): DefaultBandwidthMeter {
            return DefaultBandwidthMeter(
                context,
                initialBitrateEstimates,
                slidingWindowMaxWeight,
                clock,
                resetOnNetworkTypeChange,
            )
        }

        companion object {
            private fun getInitialBitrateEstimatesForCountry(countryCode: String): MutableMap<Int, Long> {
                val groupIndices = getInitialBitrateCountryGroupAssignment(countryCode)
                val result = HashMap<Int, Long>(/* initialCapacity= */ 8)
                result[C.NETWORK_TYPE_UNKNOWN] = DEFAULT_INITIAL_BITRATE_ESTIMATE
                result[C.NETWORK_TYPE_WIFI] =
                    DEFAULT_INITIAL_BITRATE_ESTIMATES_WIFI[groupIndices[COUNTRY_GROUP_INDEX_WIFI]]
                result[C.NETWORK_TYPE_2G] =
                    DEFAULT_INITIAL_BITRATE_ESTIMATES_2G[groupIndices[COUNTRY_GROUP_INDEX_2G]]
                result[C.NETWORK_TYPE_3G] =
                    DEFAULT_INITIAL_BITRATE_ESTIMATES_3G[groupIndices[COUNTRY_GROUP_INDEX_3G]]
                result[C.NETWORK_TYPE_4G] =
                    DEFAULT_INITIAL_BITRATE_ESTIMATES_4G[groupIndices[COUNTRY_GROUP_INDEX_4G]]
                result[C.NETWORK_TYPE_5G_NSA] =
                    DEFAULT_INITIAL_BITRATE_ESTIMATES_5G_NSA[groupIndices[COUNTRY_GROUP_INDEX_5G_NSA]]
                result[C.NETWORK_TYPE_5G_SA] =
                    DEFAULT_INITIAL_BITRATE_ESTIMATES_5G_SA[groupIndices[COUNTRY_GROUP_INDEX_5G_SA]]
                // Assume default Wifi speed for Ethernet to prevent using the slower fallback.
                result[C.NETWORK_TYPE_ETHERNET] =
                    DEFAULT_INITIAL_BITRATE_ESTIMATES_WIFI[groupIndices[COUNTRY_GROUP_INDEX_WIFI]]
                return result
            }
        }
    }

    private val initialBitrateEstimates: ImmutableMap<Int, Long> = ImmutableMap.copyOf(initialBitrateEstimates)
    private val eventDispatcher: EventDispatcher = EventDispatcher()
    private val slidingPercentile: SlidingPercentile = SlidingPercentile(maxWeight)

    private var streamCount: Int = 0
    private var sampleStartTimeMs: Long = 0
    private var sampleBytesTransferred: Long = 0

    @C.NetworkType private var networkType: Int = C.NETWORK_TYPE_UNKNOWN
    private var totalElapsedTimeMs: Long = 0
    private var totalBytesTransferred: Long = 0
    private var bitrateEstimate: Long = 0
    private var lastReportedBitrateEstimate: Long = 0

    private var networkTypeOverrideSet: Boolean = false
    @C.NetworkType private var networkTypeOverride: Int = C.NETWORK_TYPE_UNKNOWN

    /**
     * @deprecated Use [Builder] instead.
     */
    @Deprecated("Use Builder instead.")
    constructor() : this(
        /* context= */ null,
        /* initialBitrateEstimates= */ ImmutableMap.of(),
        DEFAULT_SLIDING_WINDOW_MAX_WEIGHT,
        Clock.DEFAULT,
        /* resetOnNetworkTypeChange= */ false,
    )

    init {
        if (context != null) {
            val networkTypeObserver = NetworkTypeObserver.getInstance(context)
            networkType = networkTypeObserver?.getNetworkType() ?: C.NETWORK_TYPE_UNKNOWN
            bitrateEstimate = getInitialBitrateEstimateForNetworkType(networkType)
            networkTypeObserver?.register(object : NetworkTypeObserver.Listener {
                override fun onNetworkTypeChanged(networkType: Int) {
                    this@DefaultBandwidthMeter.onNetworkTypeChanged(networkType)
                }
            })
        } else {
            networkType = C.NETWORK_TYPE_UNKNOWN
            bitrateEstimate = getInitialBitrateEstimateForNetworkType(C.NETWORK_TYPE_UNKNOWN)
        }
    }

    /**
     * Overrides the network type. Handled in the same way as if the meter had detected a change from
     * the current network type to the specified network type internally.
     *
     * Applications should not normally call this method. It is intended for testing purposes.
     *
     * @param networkType The overriding network type.
     */
    @Synchronized
    fun setNetworkTypeOverride(@C.NetworkType networkType: Int) {
        networkTypeOverride = networkType
        networkTypeOverrideSet = true
        onNetworkTypeChanged(networkType)
    }

    @Synchronized
    override fun getBitrateEstimate(): Long {
        return bitrateEstimate
    }

    override fun getTransferListener(): TransferListener {
        return this
    }

    override fun addEventListener(eventHandler: Handler?, eventListener: EventListener?) {
        Assertions.checkNotNull(eventHandler)
        Assertions.checkNotNull(eventListener)
        eventDispatcher.addListener(eventHandler!!, eventListener!!)
    }

    override fun removeEventListener(eventListener: EventListener?) {
        if (eventListener != null) {
            eventDispatcher.removeListener(eventListener)
        }
    }

    override fun onTransferInitializing(source: DataSource?, dataSpec: DataSpec?, isNetwork: Boolean) {
        // Do nothing.
    }

    @Synchronized
    override fun onTransferStart(source: DataSource?, dataSpec: DataSpec?, isNetwork: Boolean) {
        if (dataSpec == null || !isTransferAtFullNetworkSpeed(dataSpec, isNetwork)) {
            return
        }
        if (streamCount == 0) {
            sampleStartTimeMs = clock.elapsedRealtime()
        }
        streamCount++
    }

    @Synchronized
    override fun onBytesTransferred(
        source: DataSource?,
        dataSpec: DataSpec?,
        isNetwork: Boolean,
        bytesTransferred: Int,
    ) {
        if (dataSpec == null || !isTransferAtFullNetworkSpeed(dataSpec, isNetwork)) {
            return
        }
        sampleBytesTransferred += bytesTransferred.toLong()
    }

    @Synchronized
    override fun onTransferEnd(source: DataSource?, dataSpec: DataSpec?, isNetwork: Boolean) {
        if (dataSpec == null || !isTransferAtFullNetworkSpeed(dataSpec, isNetwork)) {
            return
        }
        Assertions.checkState(streamCount > 0)
        val nowMs = clock.elapsedRealtime()
        val sampleElapsedTimeMs = (nowMs - sampleStartTimeMs).toInt()
        totalElapsedTimeMs += sampleElapsedTimeMs.toLong()
        totalBytesTransferred += sampleBytesTransferred
        if (sampleElapsedTimeMs > 0) {
            val bitsPerSecond = (sampleBytesTransferred * 8000f) / sampleElapsedTimeMs
            slidingPercentile.addSample(sqrt(sampleBytesTransferred.toDouble()).toInt(), bitsPerSecond)
            if (totalElapsedTimeMs >= ELAPSED_MILLIS_FOR_ESTIMATE ||
                totalBytesTransferred >= BYTES_TRANSFERRED_FOR_ESTIMATE
            ) {
                bitrateEstimate = slidingPercentile.getPercentile(0.5f).toLong()
            }
            maybeNotifyBandwidthSample(sampleElapsedTimeMs, sampleBytesTransferred, bitrateEstimate)
            sampleStartTimeMs = nowMs
            sampleBytesTransferred = 0
        } // Else any sample bytes transferred will be carried forward into the next sample.
        streamCount--
    }

    @Synchronized
    private fun onNetworkTypeChanged(@C.NetworkType networkType: Int) {
        var networkTypeVar = networkType
        if (this.networkType != C.NETWORK_TYPE_UNKNOWN && !resetOnNetworkTypeChange) {
            // Reset on network change disabled. Ignore all updates except the initial one.
            return
        }

        if (networkTypeOverrideSet) {
            networkTypeVar = networkTypeOverride
        }
        if (this.networkType == networkTypeVar) {
            return
        }

        this.networkType = networkTypeVar
        if (networkTypeVar == C.NETWORK_TYPE_OFFLINE ||
            networkTypeVar == C.NETWORK_TYPE_UNKNOWN ||
            networkTypeVar == C.NETWORK_TYPE_OTHER
        ) {
            // It's better not to reset the bandwidth meter for these network types.
            return
        }

        // Reset the bitrate estimate and report it, along with any bytes transferred.
        this.bitrateEstimate = getInitialBitrateEstimateForNetworkType(networkTypeVar)
        val nowMs = clock.elapsedRealtime()
        val sampleElapsedTimeMs = if (streamCount > 0) (nowMs - sampleStartTimeMs).toInt() else 0
        maybeNotifyBandwidthSample(sampleElapsedTimeMs, sampleBytesTransferred, bitrateEstimate)

        // Reset the remainder of the state.
        sampleStartTimeMs = nowMs
        sampleBytesTransferred = 0
        totalBytesTransferred = 0
        totalElapsedTimeMs = 0
        slidingPercentile.reset()
    }

    private fun maybeNotifyBandwidthSample(
        elapsedMs: Int,
        bytesTransferred: Long,
        bitrateEstimate: Long,
    ) {
        if (elapsedMs == 0 && bytesTransferred == 0L && bitrateEstimate == lastReportedBitrateEstimate) {
            return
        }
        lastReportedBitrateEstimate = bitrateEstimate
        eventDispatcher.bandwidthSample(elapsedMs, bytesTransferred, bitrateEstimate)
    }

    private fun getInitialBitrateEstimateForNetworkType(@C.NetworkType networkType: Int): Long {
        var initialBitrateEstimate = initialBitrateEstimates[networkType]
        if (initialBitrateEstimate == null) {
            initialBitrateEstimate = initialBitrateEstimates[C.NETWORK_TYPE_UNKNOWN]
        }
        if (initialBitrateEstimate == null) {
            initialBitrateEstimate = DEFAULT_INITIAL_BITRATE_ESTIMATE
        }
        return initialBitrateEstimate
    }

    companion object {
        /** Default initial Wifi bitrate estimate in bits per second. */
        @JvmField
        val DEFAULT_INITIAL_BITRATE_ESTIMATES_WIFI: ImmutableList<Long> =
            ImmutableList.of(4_800_000L, 3_100_000L, 2_100_000L, 1_500_000L, 800_000L)

        /** Default initial 2G bitrate estimates in bits per second. */
        @JvmField
        val DEFAULT_INITIAL_BITRATE_ESTIMATES_2G: ImmutableList<Long> =
            ImmutableList.of(1_500_000L, 1_000_000L, 730_000L, 440_000L, 170_000L)

        /** Default initial 3G bitrate estimates in bits per second. */
        @JvmField
        val DEFAULT_INITIAL_BITRATE_ESTIMATES_3G: ImmutableList<Long> =
            ImmutableList.of(2_200_000L, 1_400_000L, 1_100_000L, 910_000L, 620_000L)

        /** Default initial 4G bitrate estimates in bits per second. */
        @JvmField
        val DEFAULT_INITIAL_BITRATE_ESTIMATES_4G: ImmutableList<Long> =
            ImmutableList.of(3_000_000L, 1_900_000L, 1_400_000L, 1_000_000L, 660_000L)

        /** Default initial 5G-NSA bitrate estimates in bits per second. */
        @JvmField
        val DEFAULT_INITIAL_BITRATE_ESTIMATES_5G_NSA: ImmutableList<Long> =
            ImmutableList.of(6_000_000L, 4_100_000L, 3_200_000L, 1_800_000L, 1_000_000L)

        /** Default initial 5G-SA bitrate estimates in bits per second. */
        @JvmField
        val DEFAULT_INITIAL_BITRATE_ESTIMATES_5G_SA: ImmutableList<Long> =
            ImmutableList.of(2_800_000L, 2_400_000L, 1_600_000L, 1_100_000L, 950_000L)

        /**
         * Default initial bitrate estimate used when the device is offline or the network type cannot be
         * determined, in bits per second.
         */
        const val DEFAULT_INITIAL_BITRATE_ESTIMATE = 1_000_000L

        /** Default maximum weight for the sliding window. */
        const val DEFAULT_SLIDING_WINDOW_MAX_WEIGHT = 2000

        /**
         * Index for the Wifi group index in the array returned by [getInitialBitrateCountryGroupAssignment].
         */
        private const val COUNTRY_GROUP_INDEX_WIFI = 0

        /**
         * Index for the 2G group index in the array returned by [getInitialBitrateCountryGroupAssignment].
         */
        private const val COUNTRY_GROUP_INDEX_2G = 1

        /**
         * Index for the 3G group index in the array returned by [getInitialBitrateCountryGroupAssignment].
         */
        private const val COUNTRY_GROUP_INDEX_3G = 2

        /**
         * Index for the 4G group index in the array returned by [getInitialBitrateCountryGroupAssignment].
         */
        private const val COUNTRY_GROUP_INDEX_4G = 3

        /**
         * Index for the 5G-NSA group index in the array returned by [getInitialBitrateCountryGroupAssignment].
         */
        private const val COUNTRY_GROUP_INDEX_5G_NSA = 4

        /**
         * Index for the 5G-SA group index in the array returned by [getInitialBitrateCountryGroupAssignment].
         */
        private const val COUNTRY_GROUP_INDEX_5G_SA = 5

        @Volatile
        private var singletonInstance: DefaultBandwidthMeter? = null

        /**
         * Returns a singleton instance of a [DefaultBandwidthMeter] with default configuration.
         *
         * @param context A [Context].
         * @return The singleton instance.
         */
        @JvmStatic
        @Synchronized
        fun getSingletonInstance(context: Context): DefaultBandwidthMeter {
            if (singletonInstance == null) {
                singletonInstance = Builder(context).build()
            }
            return singletonInstance!!
        }

        private const val ELAPSED_MILLIS_FOR_ESTIMATE = 2000
        private const val BYTES_TRANSFERRED_FOR_ESTIMATE = 512 * 1024

        private fun isTransferAtFullNetworkSpeed(dataSpec: DataSpec, isNetwork: Boolean): Boolean {
            return isNetwork && !dataSpec.isFlagSet(DataSpec.FLAG_MIGHT_NOT_USE_FULL_NETWORK_SPEED)
        }

        /**
         * Returns initial bitrate group assignments for a `country`. The initial bitrate is a list
         * of indices for [Wifi, 2G, 3G, 4G, 5G_NSA, 5G_SA].
         */
        private fun getInitialBitrateCountryGroupAssignment(country: String): IntArray {
            return when (country) {
                "AE" -> intArrayOf(1, 4, 4, 4, 4, 0)
                "AG" -> intArrayOf(2, 4, 1, 2, 2, 2)
                "AI" -> intArrayOf(0, 2, 0, 3, 2, 2)
                "AM" -> intArrayOf(2, 3, 2, 3, 2, 2)
                "AO" -> intArrayOf(4, 4, 3, 2, 2, 2)
                "AS" -> intArrayOf(2, 2, 3, 3, 2, 2)
                "AT" -> intArrayOf(1, 0, 1, 1, 0, 0)
                "AU" -> intArrayOf(0, 1, 1, 1, 2, 0)
                "AW" -> intArrayOf(1, 3, 4, 4, 2, 2)
                "BA" -> intArrayOf(1, 2, 1, 1, 2, 2)
                "BD" -> intArrayOf(2, 1, 3, 3, 2, 2)
                "BE" -> intArrayOf(0, 1, 4, 4, 3, 2)
                "BF" -> intArrayOf(4, 3, 4, 3, 2, 2)
                "BH" -> intArrayOf(1, 2, 1, 3, 4, 2)
                "BJ" -> intArrayOf(4, 4, 3, 3, 2, 2)
                "BO" -> intArrayOf(1, 2, 3, 2, 2, 2)
                "BS" -> intArrayOf(4, 4, 2, 2, 2, 2)
                "BT" -> intArrayOf(3, 1, 3, 2, 2, 2)
                "BW" -> intArrayOf(3, 2, 1, 0, 2, 2)
                "BY" -> intArrayOf(0, 1, 2, 3, 2, 2)
                "BZ" -> intArrayOf(2, 4, 2, 1, 2, 2)
                "CA" -> intArrayOf(0, 2, 2, 2, 3, 2)
                "CD" -> intArrayOf(4, 2, 3, 2, 2, 2)
                "CH" -> intArrayOf(0, 0, 0, 1, 0, 2)
                "CM" -> intArrayOf(3, 3, 3, 3, 2, 2)
                "CN" -> intArrayOf(2, 0, 1, 1, 3, 2)
                "CO" -> intArrayOf(2, 3, 4, 3, 2, 2)
                "CR" -> intArrayOf(2, 3, 4, 4, 2, 2)
                "CV" -> intArrayOf(2, 1, 0, 0, 2, 2)
                "BN", "CW" -> intArrayOf(2, 2, 0, 0, 2, 2)
                "DE" -> intArrayOf(0, 1, 2, 2, 2, 3)
                "DK" -> intArrayOf(0, 0, 3, 2, 0, 2)
                "DO" -> intArrayOf(3, 4, 4, 4, 4, 2)
                "EC" -> intArrayOf(2, 3, 2, 1, 2, 2)
                "ET" -> intArrayOf(4, 3, 3, 1, 2, 2)
                "FI" -> intArrayOf(0, 0, 0, 3, 0, 2)
                "FJ" -> intArrayOf(3, 1, 2, 2, 2, 2)
                "FM" -> intArrayOf(4, 2, 4, 1, 2, 2)
                "FR" -> intArrayOf(1, 2, 3, 1, 0, 2)
                "GB" -> intArrayOf(0, 0, 1, 1, 1, 1)
                "GE" -> intArrayOf(1, 1, 1, 2, 2, 2)
                "BB", "DM", "FO", "GI" -> intArrayOf(0, 2, 0, 0, 2, 2)
                "AF", "GM" -> intArrayOf(4, 3, 3, 4, 2, 2)
                "GN" -> intArrayOf(4, 3, 4, 2, 2, 2)
                "GQ" -> intArrayOf(4, 2, 1, 4, 2, 2)
                "GT" -> intArrayOf(2, 3, 2, 2, 2, 2)
                "CG", "EG", "GW" -> intArrayOf(3, 4, 3, 3, 2, 2)
                "GY" -> intArrayOf(3, 2, 2, 1, 2, 2)
                "HK" -> intArrayOf(0, 1, 2, 3, 2, 0)
                "HU" -> intArrayOf(0, 0, 0, 1, 3, 2)
                "ID" -> intArrayOf(3, 1, 2, 2, 3, 2)
                "ES", "IE" -> intArrayOf(0, 1, 1, 1, 2, 2)
                "CL", "IL" -> intArrayOf(1, 2, 2, 2, 3, 2)
                "IN" -> intArrayOf(1, 1, 3, 2, 3, 3)
                "IQ" -> intArrayOf(3, 2, 2, 3, 2, 2)
                "IR" -> intArrayOf(3, 0, 1, 1, 4, 1)
                "IT" -> intArrayOf(0, 0, 0, 1, 1, 2)
                "JM" -> intArrayOf(2, 4, 3, 2, 2, 2)
                "JO" -> intArrayOf(2, 1, 1, 2, 2, 2)
                "JP" -> intArrayOf(0, 1, 1, 2, 2, 4)
                "KH" -> intArrayOf(2, 1, 4, 2, 2, 2)
                "CF", "KI" -> intArrayOf(4, 2, 4, 2, 2, 2)
                "FK", "KE", "KP" -> intArrayOf(3, 2, 2, 2, 2, 2)
                "KR" -> intArrayOf(0, 1, 1, 3, 4, 4)
                "CY", "KW" -> intArrayOf(1, 0, 0, 0, 0, 2)
                "KZ" -> intArrayOf(2, 1, 2, 2, 2, 2)
                "LA" -> intArrayOf(1, 2, 1, 3, 2, 2)
                "LB" -> intArrayOf(3, 3, 2, 4, 2, 2)
                "LK" -> intArrayOf(3, 1, 3, 3, 4, 2)
                "CI", "DZ", "LR" -> intArrayOf(3, 4, 4, 4, 2, 2)
                "LS" -> intArrayOf(3, 3, 2, 2, 2, 2)
                "LT" -> intArrayOf(0, 0, 0, 0, 2, 2)
                "LU" -> intArrayOf(1, 0, 3, 2, 1, 4)
                "MA" -> intArrayOf(3, 3, 1, 1, 2, 2)
                "MC" -> intArrayOf(0, 2, 2, 0, 2, 2)
                "ME" -> intArrayOf(2, 0, 0, 1, 2, 2)
                "MK" -> intArrayOf(1, 0, 0, 1, 3, 2)
                "MM" -> intArrayOf(2, 4, 2, 3, 2, 2)
                "MN" -> intArrayOf(2, 0, 1, 2, 2, 2)
                "MO", "MP" -> intArrayOf(0, 2, 4, 4, 2, 2)
                "GP", "MQ" -> intArrayOf(2, 1, 2, 3, 2, 2)
                "MU" -> intArrayOf(3, 1, 1, 2, 2, 2)
                "MV" -> intArrayOf(3, 4, 1, 4, 2, 2)
                "MW" -> intArrayOf(4, 2, 3, 3, 2, 2)
                "MX" -> intArrayOf(2, 4, 3, 4, 2, 2)
                "MY" -> intArrayOf(1, 0, 3, 1, 3, 2)
                "MZ" -> intArrayOf(3, 1, 2, 1, 2, 2)
                "NC" -> intArrayOf(3, 3, 4, 4, 2, 2)
                "NG" -> intArrayOf(3, 4, 2, 1, 2, 2)
                "NL" -> intArrayOf(0, 2, 2, 3, 0, 3)
                "CZ", "NO" -> intArrayOf(0, 0, 2, 0, 1, 2)
                "NP" -> intArrayOf(2, 2, 4, 3, 2, 2)
                "NR", "NU" -> intArrayOf(4, 2, 2, 1, 2, 2)
                "OM" -> intArrayOf(2, 3, 1, 3, 4, 2)
                "GU", "PE" -> intArrayOf(1, 2, 4, 4, 4, 2)
                "CK", "PF" -> intArrayOf(2, 2, 2, 1, 2, 2)
                "ML", "PG" -> intArrayOf(4, 3, 3, 2, 2, 2)
                "PH" -> intArrayOf(2, 1, 3, 3, 3, 0)
                "NZ", "PL" -> intArrayOf(1, 1, 2, 2, 4, 2)
                "PR" -> intArrayOf(2, 0, 2, 1, 2, 1)
                "PS" -> intArrayOf(3, 4, 1, 2, 2, 2)
                "PW" -> intArrayOf(2, 2, 4, 1, 2, 2)
                "QA" -> intArrayOf(2, 4, 4, 4, 4, 2)
                "MF", "RE" -> intArrayOf(1, 2, 1, 2, 2, 2)
                "RO" -> intArrayOf(0, 0, 1, 2, 1, 2)
                "MD", "RS" -> intArrayOf(1, 0, 0, 0, 2, 2)
                "RU" -> intArrayOf(1, 0, 0, 0, 4, 3)
                "RW" -> intArrayOf(3, 4, 2, 0, 2, 2)
                "SA" -> intArrayOf(3, 1, 1, 1, 2, 2)
                "SB" -> intArrayOf(4, 2, 4, 3, 2, 2)
                "SG" -> intArrayOf(1, 1, 2, 2, 2, 1)
                "AQ", "ER", "SH" -> intArrayOf(4, 2, 2, 2, 2, 2)
                "GR", "HR", "SI" -> intArrayOf(1, 0, 0, 0, 1, 2)
                "BG", "MT", "SK" -> intArrayOf(0, 0, 0, 0, 1, 2)
                "AX", "LI", "MS", "PM", "SM" -> intArrayOf(0, 2, 2, 2, 2, 2)
                "SN" -> intArrayOf(4, 4, 4, 3, 2, 2)
                "SR" -> intArrayOf(2, 4, 3, 0, 2, 2)
                "SS" -> intArrayOf(4, 3, 2, 3, 2, 2)
                "ST" -> intArrayOf(2, 2, 1, 2, 2, 2)
                "NI", "PA", "SV" -> intArrayOf(2, 3, 3, 3, 2, 2)
                "SZ" -> intArrayOf(3, 3, 3, 4, 2, 2)
                "SX", "TC" -> intArrayOf(1, 2, 1, 0, 2, 2)
                "GA", "TG" -> intArrayOf(3, 4, 1, 0, 2, 2)
                "TH" -> intArrayOf(0, 2, 2, 3, 3, 4)
                "TK" -> intArrayOf(2, 2, 2, 4, 2, 2)
                "CU", "DJ", "SY", "TJ", "TL" -> intArrayOf(4, 3, 4, 4, 2, 2)
                "SC", "TM" -> intArrayOf(4, 2, 1, 1, 2, 2)
                "AZ", "GF", "LY", "PK", "SO", "TO" -> intArrayOf(3, 2, 3, 3, 2, 2)
                "TR" -> intArrayOf(1, 1, 0, 0, 2, 2)
                "TT" -> intArrayOf(1, 4, 1, 3, 2, 2)
                "EE", "IS", "LV", "PT", "SE", "TW" -> intArrayOf(0, 0, 0, 0, 0, 2)
                "TZ" -> intArrayOf(3, 4, 3, 2, 2, 2)
                "IM", "UA" -> intArrayOf(0, 2, 1, 1, 2, 2)
                "SL", "UG" -> intArrayOf(3, 3, 4, 3, 2, 2)
                "US" -> intArrayOf(1, 0, 2, 2, 3, 1)
                "AR", "KG", "TN", "UY" -> intArrayOf(2, 1, 1, 1, 2, 2)
                "UZ" -> intArrayOf(2, 2, 3, 4, 2, 2)
                "BL", "CX", "VA" -> intArrayOf(1, 2, 2, 2, 2, 2)
                "AD", "BM", "BQ", "GD", "GL", "KN", "KY", "LC", "VC" -> intArrayOf(1, 2, 0, 0, 2, 2)
                "VG" -> intArrayOf(2, 2, 1, 1, 2, 2)
                "GG", "VI" -> intArrayOf(0, 2, 0, 1, 2, 2)
                "VN" -> intArrayOf(0, 3, 3, 4, 2, 2)
                "GH", "NA", "VU" -> intArrayOf(3, 3, 3, 2, 2, 2)
                "IO", "MH", "TV", "WF" -> intArrayOf(4, 2, 2, 4, 2, 2)
                "WS" -> intArrayOf(3, 1, 3, 1, 2, 2)
                "AL", "XK" -> intArrayOf(1, 1, 1, 1, 2, 2)
                "BI", "HT", "KM", "MG", "NE", "SD", "TD", "VE", "YE" -> intArrayOf(4, 4, 4, 4, 2, 2)
                "JE", "YT" -> intArrayOf(4, 2, 2, 3, 2, 2)
                "ZA" -> intArrayOf(3, 2, 2, 1, 1, 2)
                "ZM" -> intArrayOf(3, 3, 4, 2, 2, 2)
                "MR", "ZW" -> intArrayOf(4, 2, 4, 4, 2, 2)
                else -> intArrayOf(2, 2, 2, 2, 2, 2)
            }
        }
    }
}
