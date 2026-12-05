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
package com.google.android.exoplayer2.scheduler

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Parcel
import android.os.Parcelable
import android.os.PowerManager
import androidx.annotation.IntDef
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Util

/** Defines a set of device state requirements. */
class Requirements(@RequirementFlags requirements: Int) : Parcelable {

    /**
     * Requirement flags. Possible flag values are [NETWORK], [NETWORK_UNMETERED],
     * [DEVICE_IDLE], [DEVICE_CHARGING] and [DEVICE_STORAGE_NOT_LOW].
     */
    // @Target list includes both 'default' targets and TYPE_USE, to ensure backwards compatibility
    // with Kotlin usages from before TYPE_USE was added.
    @MustBeDocumented
    @Retention(AnnotationRetention.SOURCE)
    @Target(
        AnnotationTarget.FIELD,
        AnnotationTarget.FUNCTION,
        AnnotationTarget.PROPERTY_GETTER,
        AnnotationTarget.PROPERTY_SETTER,
        AnnotationTarget.VALUE_PARAMETER,
        AnnotationTarget.LOCAL_VARIABLE,
        AnnotationTarget.TYPE,
    )
    @IntDef(
        flag = true,
        value = [NETWORK, NETWORK_UNMETERED, DEVICE_IDLE, DEVICE_CHARGING, DEVICE_STORAGE_NOT_LOW],
    )
    annotation class RequirementFlags

    /** Returns the requirements. */
    val requirements: Int =
        if ((requirements and NETWORK_UNMETERED) != 0) {
            // Make sure network requirement flags are consistent.
            requirements or NETWORK
        } else {
            requirements
        }

    /** Returns whether network connectivity is required. */
    val isNetworkRequired: Boolean
        get() = (requirements and NETWORK) != 0

    /** Returns whether un-metered network connectivity is required. */
    val isUnmeteredNetworkRequired: Boolean
        get() = (requirements and NETWORK_UNMETERED) != 0

    /** Returns whether the device is required to be charging. */
    val isChargingRequired: Boolean
        get() = (requirements and DEVICE_CHARGING) != 0

    /** Returns whether the device is required to be idle. */
    val isIdleRequired: Boolean
        get() = (requirements and DEVICE_IDLE) != 0

    /** Returns whether the device is required to not be low on *internal* storage. */
    val isStorageNotLowRequired: Boolean
        get() = (requirements and DEVICE_STORAGE_NOT_LOW) != 0

    /**
     * Filters the requirements, returning the subset that are enabled by the provided filter.
     *
     * @param requirementsFilter The enabled [RequirementFlags].
     * @return The filtered requirements. If the filter does not cause a change in the requirements
     *     then this instance will be returned.
     */
    fun filterRequirements(requirementsFilter: Int): Requirements {
        val filteredRequirements = requirements and requirementsFilter
        return if (filteredRequirements == requirements) this else Requirements(filteredRequirements)
    }

    /**
     * Returns whether the requirements are met.
     *
     * @param context Any context.
     * @return Whether the requirements are met.
     */
    fun checkRequirements(context: Context): Boolean {
        return getNotMetRequirements(context) == 0
    }

    /**
     * Returns requirements that are not met, or 0.
     *
     * @param context Any context.
     * @return The requirements that are not met, or 0.
     */
    @RequirementFlags
    fun getNotMetRequirements(context: Context): Int {
        var notMetRequirements = getNotMetNetworkRequirements(context)
        if (isChargingRequired && !isDeviceCharging(context)) {
            notMetRequirements = notMetRequirements or DEVICE_CHARGING
        }
        if (isIdleRequired && !isDeviceIdle(context)) {
            notMetRequirements = notMetRequirements or DEVICE_IDLE
        }
        if (isStorageNotLowRequired && !isStorageNotLow(context)) {
            notMetRequirements = notMetRequirements or DEVICE_STORAGE_NOT_LOW
        }
        return notMetRequirements
    }

    private fun getNotMetNetworkRequirements(context: Context): Int {
        if (!isNetworkRequired) {
            return 0
        }

        val connectivityManager =
            checkNotNull(context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager?)!!
        @Suppress("DEPRECATION")
        val networkInfo = connectivityManager.activeNetworkInfo
        if (networkInfo == null || (!networkInfo.isConnected) || (!isInternetConnectivityValidated(connectivityManager))) {
            return requirements and (NETWORK or NETWORK_UNMETERED)
        }

        if (isUnmeteredNetworkRequired && connectivityManager.isActiveNetworkMetered) {
            return NETWORK_UNMETERED
        }

        return 0
    }

    private fun isDeviceCharging(context: Context): Boolean {
        val batteryStatus =
            Util.registerReceiverNotExported(
                context, /* receiver= */ null, IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ) ?: return false
        val status = batteryStatus.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    }

    @Suppress("NewApi")
    private fun isDeviceIdle(context: Context): Boolean {
        val powerManager = checkNotNull(context.getSystemService(Context.POWER_SERVICE) as PowerManager?)!!
        return if (Util.SDK_INT >= 23) {
            powerManager.isDeviceIdleMode
        } else if (Util.SDK_INT >= 20) {
            !powerManager.isInteractive
        } else {
            @Suppress("DEPRECATION")
            !powerManager.isScreenOn
        }
    }

    private fun isStorageNotLow(context: Context): Boolean {
        return Util.registerReceiverNotExported(
            context, /* receiver= */ null, IntentFilter(Intent.ACTION_DEVICE_STORAGE_LOW),
        ) == null
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) {
            return true
        }
        if (other == null || javaClass != other.javaClass) {
            return false
        }
        return requirements == (other as Requirements).requirements
    }

    override fun hashCode(): Int {
        return requirements
    }

    // Parcelable implementation.

    override fun describeContents(): Int {
        return 0
    }

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeInt(requirements)
    }

    companion object {
        /** Requirement that the device has network connectivity. */
        const val NETWORK = 1

        /** Requirement that the device has a network connection that is unmetered. */
        const val NETWORK_UNMETERED = 1 shl 1

        /** Requirement that the device is idle. */
        const val DEVICE_IDLE = 1 shl 2

        /** Requirement that the device is charging. */
        const val DEVICE_CHARGING = 1 shl 3

        /**
         * Requirement that the device's *internal* storage is not low. Note that this requirement
         * is not affected by the status of external storage.
         */
        const val DEVICE_STORAGE_NOT_LOW = 1 shl 4

        @JvmField
        val CREATOR: Parcelable.Creator<Requirements> =
            object : Parcelable.Creator<Requirements> {
                override fun createFromParcel(inParcel: Parcel): Requirements {
                    return Requirements(inParcel.readInt())
                }

                override fun newArray(size: Int): Array<Requirements?> {
                    return arrayOfNulls(size)
                }
            }

        @Suppress("NewApi")
        private fun isInternetConnectivityValidated(connectivityManager: ConnectivityManager): Boolean {
            if (Util.SDK_INT < 24) {
                return true
            }

            val activeNetwork = connectivityManager.activeNetwork ?: return false

            return try {
                val networkCapabilities = connectivityManager.getNetworkCapabilities(activeNetwork)
                networkCapabilities != null && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            } catch (_: SecurityException) {
                // Workaround for https://issuetracker.google.com/issues/175055271.
                true
            }
        }
    }
}
