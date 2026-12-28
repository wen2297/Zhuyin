package com.zhuyin9grid.ime

/**
 * 0ms conflated query scheduler:
 * - When idle, dispatches the incoming request immediately with ZERO artificial delay.
 * - While a query is already running, any subsequent requests overwrite [pendingRequest]
 *   so intermediate keystrokes are skipped and the latest state executes immediately
 *   once the in-flight query finishes.
 */
class ConflatedQueryScheduler<T>(
    private val dispatch: (request: T, onComplete: () -> Unit) -> Unit
) {
    private val lock = Any()
    private var queryRunning: Boolean = false
    private var pendingRequest: T? = null

    val isRunning: Boolean
        get() = synchronized(lock) { queryRunning }

    val hasPending: Boolean
        get() = synchronized(lock) { pendingRequest != null }

    fun submit(request: T) {
        val runNow = synchronized(lock) {
            if (queryRunning) {
                pendingRequest = request
                false
            } else {
                queryRunning = true
                true
            }
        }
        if (runNow) {
            runLoop(request)
        }
    }

    fun cancelPending() {
        synchronized(lock) {
            pendingRequest = null
        }
    }

    private fun runLoop(request: T) {
        dispatch(request) {
            val next = synchronized(lock) {
                val p = pendingRequest
                pendingRequest = null
                if (p == null) {
                    queryRunning = false
                }
                p
            }
            if (next != null) {
                runLoop(next)
            }
        }
    }
}
