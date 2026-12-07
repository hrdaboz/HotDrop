package com.hotdrop.android.core

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Serial background dispatcher used by HotDropService so UI/Main-Thread actions
 * (Accept, Reject, Pause, Resume, Cancel, Send, Refresh, Server start) never execute
 * socket/network/disk I/O on the Android Main Thread and never die on uncaught exceptions.
 */
class BackgroundControlQueue(
    threadName: String = "HotDropControlThread"
) {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, threadName).apply { isDaemon = true }
    }

    fun submit(task: () -> Unit) {
        if (executor.isShutdown) return
        executor.execute {
            try {
                task()
            } catch (_: Throwable) {
                // Keep control thread and app process alive on transient socket/IO errors
            }
        }
    }

    fun shutdownNow() {
        executor.shutdownNow()
    }
}
