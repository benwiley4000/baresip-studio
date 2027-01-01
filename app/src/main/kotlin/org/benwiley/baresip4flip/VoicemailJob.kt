package org.benwiley.baresip4flip

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/**
 * With "run in background" off, registers briefly at about :00, :15, :30 and :45. Baresip's MWI
 * subscription reports the mailbox's current counts immediately; the job compares that snapshot
 * with the last saved counts and exits without waiting for a new message to arrive.
 */
class VoicemailJob : JobService() {

    override fun onStartJob(params: JobParameters): Boolean {
        if (params.jobId == OLD_ID || !wanted(this)) {
            schedule(this) // replaces the old repeating job, or cancels if no longer wanted
            return false
        }
        // Queue the following check first, so the chain survives if this one is cut short
        scheduleNext(this, if (params.jobId == ID_A) ID_B else ID_A)
        // A running service is registered already and hears about voicemail by itself
        if (BaresipService.instance != null) return false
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
        private const val OLD_ID = 1 // the former repeating job, timed from when it was first scheduled
        // One-shot jobs that take turns: scheduling an ID that is currently running would stop it
        private const val ID_A = 2
        private const val ID_B = 3
        private const val INTERVAL = 15 * 60 * 1000L

        private fun wanted(context: Context): Boolean {
            val store = Store(context)
            return !store.flag("background") && store.flag("vm_check") &&
                    store.hasAccount() && store.get("voicemail").isNotEmpty()
        }

        /** Schedules or cancels the check to match the settings. */
        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            scheduler.cancel(OLD_ID)
            if (!wanted(context)) {
                scheduler.cancel(ID_A)
                scheduler.cancel(ID_B)
            } else if (scheduler.getPendingJob(ID_A) == null &&
                scheduler.getPendingJob(ID_B) == null
            ) scheduleNext(context, ID_A)
        }

        /** Queues a check for the next :00, :15, :30 or :45. */
        private fun scheduleNext(context: Context, id: Int) {
            var delay = INTERVAL - System.currentTimeMillis() % INTERVAL
            if (delay < 60 * 1000L) delay += INTERVAL // don't run twice around one boundary
            context.getSystemService(JobScheduler::class.java).schedule(
                JobInfo.Builder(id, ComponentName(context, VoicemailJob::class.java))
                    .setMinimumLatency(delay)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .build()
            )
        }
    }
}
