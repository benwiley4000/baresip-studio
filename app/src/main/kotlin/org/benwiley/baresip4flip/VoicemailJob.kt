package org.benwiley.baresip4flip

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/**
 * With "run in background" off, registers briefly about every 15 minutes. Baresip's MWI
 * subscription reports the mailbox's current counts immediately; the job compares that snapshot
 * with the last saved counts and exits without waiting for a new message to arrive.
 */
class VoicemailJob : JobService() {

    override fun onStartJob(params: JobParameters): Boolean {
        // A running service is registered already and hears about voicemail by itself
        if (!wanted(this) || BaresipService.instance != null) return false
        BaresipService.checkDone = { jobFinished(params, false) }
        return try {
            BaresipService.checkVoicemail(this)
            true
        } catch (e: IllegalStateException) {
            android.util.Log.w("Baresip4Flip", "Voicemail check not started: $e")
            BaresipService.checkDone = null
            false
        }
    }

    override fun onStopJob(params: JobParameters): Boolean {
        BaresipService.checkDone = null
        BaresipService.instance?.finishCheck()
        return false
    }

    companion object {
        private const val ID = 1
        private const val PERIOD = 15 * 60 * 1000L

        private fun wanted(context: Context): Boolean {
            val store = Store(context)
            return !store.flag("background") && store.flag("vm_check") &&
                    store.hasAccount() && store.get("voicemail").isNotEmpty()
        }

        /** Schedules or cancels the check to match the settings. */
        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (!wanted(context)) scheduler.cancel(ID)
            // Scheduling again would restart the period
            else if (scheduler.getPendingJob(ID) == null)
                scheduler.schedule(
                    JobInfo.Builder(ID, ComponentName(context, VoicemailJob::class.java))
                        .setPeriodic(PERIOD)
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setPersisted(true)
                        .build()
                )
        }
    }
}
