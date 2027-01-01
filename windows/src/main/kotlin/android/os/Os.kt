package android.os

object Build {
    object VERSION { const val SDK_INT = 34 }
    object VERSION_CODES { const val O = 26 }
}

object SystemClock {
    fun elapsedRealtime(): Long = System.nanoTime() / 1_000_000
}

/** Android's thread priorities, as the closest thing Java offers. */
object Process {
    const val THREAD_PRIORITY_URGENT_AUDIO = -19
    const val THREAD_PRIORITY_URGENT_DISPLAY = -8

    fun setThreadPriority(priority: Int) {
        Thread.currentThread().priority =
            if (priority <= THREAD_PRIORITY_URGENT_AUDIO) Thread.MAX_PRIORITY else Thread.MAX_PRIORITY - 1
    }
}
