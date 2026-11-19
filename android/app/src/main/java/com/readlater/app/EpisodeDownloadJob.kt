package com.readlater.app

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Hark's background pass, on unmetered Wi-Fi only: sync, then download the
 * audio of every episode that finished processing since the last pass (see
 * Repository.episodesToAutoDownload). Android runs it roughly every half
 * hour at its own convenience; opening the app does the same pass at once.
 */
class EpisodeDownloadJob : JobService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as ReadLaterApp
        if (app.settings.serverUrl.isBlank()) return false
        work = scope.launch {
            try {
                val repo = app.repository
                repo.syncNow()
                if (!isMetered(app)) {
                    for (a in repo.episodesToAutoDownload(unmetered = true)) {
                        if (!isActive) break
                        repo.downloadEpisodeAudio(a)
                    }
                }
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return true // try again later
    }

    companion object {
        private const val JOB_ID = 4201

        /** Unknown counts as metered: better to wait than to spend a data allowance on a guess. */
        fun isMetered(context: Context): Boolean {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            return runCatching { cm.isActiveNetworkMetered }.getOrDefault(true)
        }

        /** Schedule the pass (once; it persists across reboots). */
        fun schedule(context: Context) {
            val js = context.getSystemService(JobScheduler::class.java) ?: return
            if (js.getPendingJob(JOB_ID) != null) return
            js.schedule(
                JobInfo.Builder(JOB_ID, ComponentName(context, EpisodeDownloadJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                    .setPeriodic(30 * 60 * 1000L)
                    .setPersisted(true)
                    .build()
            )
        }
    }
}
