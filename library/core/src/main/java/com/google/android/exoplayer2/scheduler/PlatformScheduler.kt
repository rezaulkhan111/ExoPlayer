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

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresPermission
import com.google.android.exoplayer2.util.Assertions.checkNotNull
import com.google.android.exoplayer2.util.Log
import com.google.android.exoplayer2.util.Util

/**
 * A [Scheduler] that uses [JobScheduler]. To use this scheduler, you must add [PlatformSchedulerService]
 * to your manifest:
 *
 * <pre>{@literal
 * <uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED"/>
 * <uses-permission android:name="android.permission.FOREGROUND_SERVICE"/>
 *
 * <service android:name="com.google.android.exoplayer2.scheduler.PlatformScheduler$PlatformSchedulerService"
 *     android:permission="android.permission.BIND_JOB_SERVICE"
 *     android:exported="true"/>
 * }</pre>
 */
@RequiresApi(21)
class PlatformScheduler
@RequiresPermission(android.Manifest.permission.RECEIVE_BOOT_COMPLETED)
constructor(
    context: Context,
    private val jobId: Int,
) : Scheduler {

    private val jobServiceComponentName: ComponentName
    private val jobScheduler: JobScheduler

    /**
     * @param context Any context.
     * @param jobId An identifier for the jobs scheduled by this instance. If the same identifier was
     *     used by a previous instance, anything scheduled by the previous instance will be canceled
     *     by this instance if [schedule] or [cancel] are called.
     */
    init {
        val applicationContext = context.applicationContext
        jobServiceComponentName = ComponentName(applicationContext, PlatformSchedulerService::class.java)
        jobScheduler = checkNotNull(applicationContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler?)!!
    }

    override fun schedule(
        requirements: Requirements?,
        servicePackage: String?,
        serviceAction: String?,
    ): Boolean {
        val jobInfo =
            buildJobInfo(
                jobId,
                jobServiceComponentName,
                checkNotNull(requirements)!!,
                checkNotNull(serviceAction)!!,
                checkNotNull(servicePackage)!!,
            )
        val result = jobScheduler.schedule(jobInfo)
        return result == JobScheduler.RESULT_SUCCESS
    }

    override fun cancel(): Boolean {
        jobScheduler.cancel(jobId)
        return true
    }

    override fun getSupportedRequirements(requirements: Requirements?): Requirements {
        return checkNotNull(requirements)!!.filterRequirements(SUPPORTED_REQUIREMENTS)
    }

    /** A [JobService] that starts the target service if the requirements are met. */
    class PlatformSchedulerService : JobService() {
        override fun onStartJob(params: JobParameters): Boolean {
            val extras = params.extras
            val requirements = Requirements(extras.getInt(KEY_REQUIREMENTS))
            val notMetRequirements = requirements.getNotMetRequirements(this)
            if (notMetRequirements == 0) {
                val serviceAction = checkNotNull(extras.getString(KEY_SERVICE_ACTION))!!
                val servicePackage = checkNotNull(extras.getString(KEY_SERVICE_PACKAGE))!!
                val intent = Intent(serviceAction).setPackage(servicePackage)
                Util.startForegroundService(this, intent)
            } else {
                Log.w(TAG, "Requirements not met: $notMetRequirements")
                jobFinished(params, /* wantsReschedule= */ true)
            }
            return false
        }

        override fun onStopJob(params: JobParameters): Boolean {
            return false
        }
    }

    companion object {
        private const val TAG = "PlatformScheduler"
        private const val KEY_SERVICE_ACTION = "service_action"
        private const val KEY_SERVICE_PACKAGE = "service_package"
        private const val KEY_REQUIREMENTS = "requirements"
        private val SUPPORTED_REQUIREMENTS =
            Requirements.NETWORK or
                Requirements.NETWORK_UNMETERED or
                Requirements.DEVICE_IDLE or
                Requirements.DEVICE_CHARGING or
                (if (Util.SDK_INT >= 26) Requirements.DEVICE_STORAGE_NOT_LOW else 0)

        // @RequiresPermission constructor annotation should ensure the permission is present.
        @Suppress("MissingPermission", "NewApi")
        private fun buildJobInfo(
            jobId: Int,
            jobServiceComponentName: ComponentName,
            requirements: Requirements,
            serviceAction: String,
            servicePackage: String,
        ): JobInfo {
            val filteredRequirements = requirements.filterRequirements(SUPPORTED_REQUIREMENTS)
            if (filteredRequirements != requirements) {
                Log.w(
                    TAG,
                    "Ignoring unsupported requirements: " +
                        (filteredRequirements.requirements xor requirements.requirements),
                )
            }

            val builder = JobInfo.Builder(jobId, jobServiceComponentName)
            if (requirements.isUnmeteredNetworkRequired) {
                builder.setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            } else if (requirements.isNetworkRequired) {
                builder.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            }
            builder.setRequiresDeviceIdle(requirements.isIdleRequired)
            builder.setRequiresCharging(requirements.isChargingRequired)
            if ((Util.SDK_INT >= 26) && requirements.isStorageNotLowRequired) {
                builder.setRequiresStorageNotLow(true)
            }
            builder.setPersisted(true)

            val extras = PersistableBundle()
            extras.putString(KEY_SERVICE_ACTION, serviceAction)
            extras.putString(KEY_SERVICE_PACKAGE, servicePackage)
            extras.putInt(KEY_REQUIREMENTS, requirements.requirements)
            builder.setExtras(extras)

            return builder.build()
        }
    }
}
