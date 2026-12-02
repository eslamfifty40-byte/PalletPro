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
            var ok = true
            try {
                Store.init(applicationContext)
                Lang.code = Store.lang
                SyncManager.checkForUpdates(applicationContext)
            } catch (e: Exception) {
                // Never crash — but never fail SILENTLY either
                // (v1.0.18, audit item J): log the failure (including a
                // Store.init failure, which the old catch-all hid) and
                // ask the scheduler to retry the job.
                ok = false
                android.util.Log.e("PalletProSync", "background sync check failed", e)
            }
            jobFinished(params, !ok)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = false

    companion object {
        private const val JOB_ID = 1001

        /**
         * Bumped whenever the job's parameters change (v1.0.18, audit
         * item J): the old schedule() returned early whenever ANY job
         * with this id existed, so a parameter change (e.g. the network
         * requirement when a server goes live) would never take effect
         * on existing installs. A version mismatch now cancels and
         * re-schedules the job with the current parameters.
         */
        private const val PARAMS_VERSION = 2
        private const val PARAMS_PREFS = "palletpro_sync"

        fun schedule(ctx: Context) {
            try {
                val js = ctx.getSystemService(JobScheduler::class.java) ?: return
                val prefs = ctx.getSharedPreferences(PARAMS_PREFS, Context.MODE_PRIVATE)
                val existing = js.allPendingJobs.firstOrNull { it.id == JOB_ID }
                if (existing != null &&
                    prefs.getInt("job_params_version", 0) == PARAMS_VERSION) return
                if (existing != null) js.cancel(JOB_ID)
                val serverOnline = !ApiConfig.BASE_URL.contains("example.com")
                val builder = JobInfo.Builder(JOB_ID, ComponentName(ctx, SyncJobService::class.java))
                    .setPeriodic(15 * 60 * 1000L)
                    .setPersisted(true)
                    .setRequiredNetworkType(
                        if (serverOnline) JobInfo.NETWORK_TYPE_ANY else JobInfo.NETWORK_TYPE_NONE
                    )
                if (js.schedule(builder.build()) == JobScheduler.RESULT_SUCCESS) {
                    prefs.edit().putInt("job_params_version", PARAMS_VERSION).apply()
                }
            } catch (e: Exception) {
                // Scheduling is best-effort; the in-app notification center remains.
            }
        }
    }
}
