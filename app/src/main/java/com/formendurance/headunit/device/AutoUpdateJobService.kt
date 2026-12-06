package com.formendurance.headunit.device

import android.app.job.JobParameters
import android.app.job.JobService

/** Android starts this only while the unit is charging (see [AutoUpdater.ensureScheduled]). */
class AutoUpdateJobService : JobService() {
    @Volatile private var stopped = false

    override fun onStartJob(params: JobParameters): Boolean {
        stopped = false
        val app = applicationContext
        // A JobService runs on the main thread; a check waits on the network, so it gets its own.
        Thread({
            runCatching { AutoUpdater.runCheck(app) { stopped } }
            if (!stopped) jobFinished(params, false)
        }, "auto-update").start()
        return true
    }

    /** Charger unplugged or Android needs the slot. The check notices and puts Wi-Fi back. */
    override fun onStopJob(params: JobParameters): Boolean {
        stopped = true
        return false
    }
}
