package com.palletpro.app

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/**
 * Background operation: a periodic JobScheduler job (every 15 min, persisted
 * across reboots) that checks for new listings / released orders / new offers
 * and posts Android system notifications — even while the app is closed.
 * When a real server is configured in [ApiConfig.BASE_URL], the same check
 * first pulls server deltas (see SyncManager.checkForUpdates).
 */
class SyncJobService : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        Thread {
            try {
                Store.init(applicationContext)
                Lang.code = Store.lang
                SyncManager.checkForUpdates(applicationContext)
            } catch (e: Exception) {
                // A background job must never crash.
            }
            jobFinished(params, false)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = false

    companion object {
        private const val JOB_ID = 1001

        fun schedule(ctx: Context) {
            try {
                val js = ctx.getSystemService(JobScheduler::class.java) ?: return
                if (js.allPendingJobs.any { it.id == JOB_ID }) return
                val serverOnline = !ApiConfig.BASE_URL.contains("example.com")
                val builder = JobInfo.Builder(JOB_ID, ComponentName(ctx, SyncJobService::class.java))
                    .setPeriodic(15 * 60 * 1000L)
                    .setPersisted(true)
                    .setRequiredNetworkType(
                        if (serverOnline) JobInfo.NETWORK_TYPE_ANY else JobInfo.NETWORK_TYPE_NONE
                    )
                js.schedule(builder.build())
            } catch (e: Exception) {
                // Scheduling is best-effort; the in-app notification center remains.
            }
        }
    }
}
