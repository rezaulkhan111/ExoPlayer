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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.PowerManager
import androidx.annotation.RequiresApi
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Util

/**
 * Watches whether the [Requirements] are met and notifies the [Listener] on changes.
 */
class RequirementsWatcher(
    context: Context,
    private val listener: Listener,
    /** Returns watched [Requirements]. */
    val requirements: Requirements,
) {

    /**
     * Notified when RequirementsWatcher instance first created and on changes whether the [Requirements]
     * are met.
     */
    fun interface Listener {
        /**
         * Called when there is a change on the met requirements.
         *
         * @param requirementsWatcher Calling instance.
         * @param notMetRequirements [Requirements.RequirementFlags] that are not met, or 0.
         */
        fun onRequirementsStateChanged(
            requirementsWatcher: RequirementsWatcher,
            @Requirements.RequirementFlags notMetRequirements: Int,
        )
    }

    private val context: Context = context.applicationContext
    private val handler: Handler = Util.createHandlerForCurrentOrMainLooper()

    private var receiver: DeviceStatusChangeReceiver? = null

    @Requirements.RequirementFlags
    private var notMetRequirements = 0
    private var networkCallback: NetworkCallback? = null

    /**
     * Starts watching for changes. Must be called from a thread that has an associated [Looper][android.os.Looper].
     * Listener methods are called on the caller thread.
     *
     * @return Initial [Requirements.RequirementFlags] that are not met, or 0.
     */
    @Requirements.RequirementFlags
    @Suppress("NewApi")
    fun start(): Int {
        notMetRequirements = requirements.getNotMetRequirements(context)

        val filter = IntentFilter()
        if (requirements.isNetworkRequired) {
            if (Util.SDK_INT >= 24) {
                registerNetworkCallbackV24()
            } else {
                @Suppress("DEPRECATION")
                filter.addAction(ConnectivityManager.CONNECTIVITY_ACTION)
            }
        }
        if (requirements.isChargingRequired) {
            filter.addAction(Intent.ACTION_POWER_CONNECTED)
            filter.addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        if (requirements.isIdleRequired) {
            if (Util.SDK_INT >= 23) {
                filter.addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            } else {
                filter.addAction(Intent.ACTION_SCREEN_ON)
                filter.addAction(Intent.ACTION_SCREEN_OFF)
            }
        }
        if (requirements.isStorageNotLowRequired) {
            @Suppress("DEPRECATION")
            filter.addAction(Intent.ACTION_DEVICE_STORAGE_LOW)
            @Suppress("DEPRECATION")
            filter.addAction(Intent.ACTION_DEVICE_STORAGE_OK)
        }
        val receiver = DeviceStatusChangeReceiver()
        this.receiver = receiver
        Util.registerReceiverNotExported(context, receiver, filter, handler)
        return notMetRequirements
    }

    /** Stops watching for changes. */
    @Suppress("NewApi")
    fun stop() {
        context.unregisterReceiver(checkNotNull(receiver))
        receiver = null
        if ((Util.SDK_INT >= 24) && networkCallback != null) {
            unregisterNetworkCallbackV24()
        }
    }

    @RequiresApi(24)
    private fun registerNetworkCallbackV24() {
        val connectivityManager =
            checkNotNull(context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager?)!!
        val networkCallback = NetworkCallback()
        this.networkCallback = networkCallback
        connectivityManager.registerDefaultNetworkCallback(networkCallback)
    }

    @RequiresApi(24)
    private fun unregisterNetworkCallbackV24() {
        val connectivityManager =
            checkNotNull(context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager?)!!
        connectivityManager.unregisterNetworkCallback(checkNotNull(networkCallback)!!)
        networkCallback = null
    }

    private fun checkRequirements() {
        val notMetRequirements = requirements.getNotMetRequirements(context)
        if (this.notMetRequirements != notMetRequirements) {
            this.notMetRequirements = notMetRequirements
            listener.onRequirementsStateChanged(this, notMetRequirements)
        }
    }

    private fun recheckNotMetNetworkRequirements() {
        if ((notMetRequirements and (Requirements.NETWORK or Requirements.NETWORK_UNMETERED)) == 0) {
            return
        }
        checkRequirements()
    }

    private inner class DeviceStatusChangeReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!isInitialStickyBroadcast) {
                checkRequirements()
            }
        }
    }

    @RequiresApi(24)
    private inner class NetworkCallback : ConnectivityManager.NetworkCallback() {

        private var receivedCapabilitiesChange = false
        private var networkValidated = false

        override fun onAvailable(network: Network) {
            postCheckRequirements()
        }

        override fun onLost(network: Network) {
            postCheckRequirements()
        }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            if (!blocked) {
                postRecheckNotMetNetworkRequirements()
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val networkValidated =
                networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (!receivedCapabilitiesChange || this.networkValidated != networkValidated) {
                receivedCapabilitiesChange = true
                this.networkValidated = networkValidated
                postCheckRequirements()
            } else if (networkValidated) {
                postRecheckNotMetNetworkRequirements()
            }
        }

        private fun postCheckRequirements() {
            handler.post {
                if (networkCallback != null) {
                    checkRequirements()
                }
            }
        }

        private fun postRecheckNotMetNetworkRequirements() {
            handler.post {
                if (networkCallback != null) {
                    recheckNotMetNetworkRequirements()
                }
            }
        }
    }
}
