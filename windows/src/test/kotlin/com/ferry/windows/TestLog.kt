package com.ferry.windows

import timber.log.Timber

/** Ferry's log, in the test report: where a failure on a machine nobody can log in to is diagnosed. */
internal object TestLog {
    private val tree = object : Timber.Tree() {
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            if (priority >= 4) println(message + (t?.let { "\n" + it.stackTraceToString() } ?: ""))
        }
    }

    fun plant() { if (tree !in Timber.forest()) Timber.plant(tree) }
}
