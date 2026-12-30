package io.github.meow.android

/**
 * Process-scoped state machine for the Quick Settings tile.
 *
 * Every transition reconciles against the authoritative in-process service flags
 * ([ServiceSnapshot]) so stale tile states after app updates, process kills,
 * or silently dropped service starts never wedge the tile.
 */
internal class TileStateMachine(
    private val clickDebounceMs: Long = CLICK_DEBOUNCE_MS,
    private val startTimeoutMs: Long = START_TIMEOUT_MS,
    private val stopTimeoutMs: Long = STOP_TIMEOUT_MS,
) {
    enum class State(val tileActive: Boolean) {
        Stopped(false),
        Starting(true),
        Running(true),
        Stopping(false),
        // User requested a start while a previous stop is still tearing down;
        // start once teardown finishes.
        Restarting(true),
    }

    data class ServiceSnapshot(
        val running: Boolean,
        val stopping: Boolean,
        val currentProfile: String? = null,
    )

    data class TilePresentation(
        val state: State,
        val profile: String,
    )

    sealed class ClickAction {
        object IgnoreDebounced : ClickAction()
        object Start : ClickAction()
        object Stop : ClickAction()
        object None : ClickAction()
    }

    sealed class ServiceEventAction {
        object None : ServiceEventAction()
        object Start : ServiceEventAction()
        object Stop : ServiceEventAction()
    }

    private var lastClickAt: Long = NO_TIMESTAMP
    private var startDeadline: Long = NO_TIMESTAMP
    private var stopDeadline: Long = NO_TIMESTAMP
    private var pendingRestart: Boolean = false

    fun resolve(snapshot: ServiceSnapshot, now: Long): TilePresentation {
        return when {
            snapshot.stopping -> {
                if (pendingRestart) {
                    TilePresentation(State.Restarting, "")
                } else {
                    TilePresentation(State.Stopping, "")
                }
            }
            snapshot.running -> {
                if (stopDeadline != NO_TIMESTAMP && now < stopDeadline) {
                    if (pendingRestart) {
                        TilePresentation(State.Restarting, "")
                    } else {
                        TilePresentation(State.Stopping, "")
                    }
                } else {
                    TilePresentation(State.Running, snapshot.currentProfile ?: "")
                }
            }
            stopDeadline != NO_TIMESTAMP && now < stopDeadline -> {
                TilePresentation(State.Stopping, "")
            }
            startDeadline != NO_TIMESTAMP && now < startDeadline -> {
                TilePresentation(State.Starting, "")
            }
            else -> {
                TilePresentation(State.Stopped, "")
            }
        }
    }

    fun onClick(snapshot: ServiceSnapshot, now: Long): ClickAction {
        if (lastClickAt != NO_TIMESTAMP && now - lastClickAt < clickDebounceMs) {
            return ClickAction.IgnoreDebounced
        }
        lastClickAt = now

        return when (resolve(snapshot, now).state) {
            State.Stopped -> {
                stopDeadline = NO_TIMESTAMP
                pendingRestart = false
                ClickAction.Start
            }
            State.Starting, State.Running -> {
                startDeadline = NO_TIMESTAMP
                pendingRestart = false
                // Guard against an in-flight start that has not reached Service.onCreate()
                // yet or an async stop broadcast when CloseModule wasn't registered yet.
                stopDeadline = now + stopTimeoutMs
                ClickAction.Stop
            }
            State.Stopping -> {
                when {
                    snapshot.stopping -> {
                        stopDeadline = NO_TIMESTAMP
                        pendingRestart = true
                        ClickAction.None
                    }
                    snapshot.running -> {
                        // Keep stopDeadline armed so the watchdog still recovers if an
                        // async stop broadcast was lost.
                        pendingRestart = true
                        ClickAction.None
                    }
                    else -> {
                        // Nothing is actually running or tearing down (e.g. a prior start
                        // was cancelled before Service.onCreate() or dropped by the OS);
                        // start now instead of deadlocking waiting for onServiceStopped().
                        stopDeadline = NO_TIMESTAMP
                        pendingRestart = false
                        ClickAction.Start
                    }
                }
            }
            State.Restarting -> {
                pendingRestart = false
                ClickAction.None
            }
        }
    }

    fun onStartAccepted(now: Long) {
        startDeadline = now + startTimeoutMs
        stopDeadline = NO_TIMESTAMP
        pendingRestart = false
    }

    fun onStartDeferredOrFailed() {
        startDeadline = NO_TIMESTAMP
    }

    fun onStopIssued(snapshotAfterStop: ServiceSnapshot, now: Long) {
        if (snapshotAfterStop.stopping) {
            // Synchronous in-process CloseModule.requestClose() succeeded; teardown is
            // tracked directly via ServiceSnapshot.stopping without a synthetic timer.
            stopDeadline = NO_TIMESTAMP
        } else {
            stopDeadline = now + stopTimeoutMs
        }
    }

    fun onServiceStarted(now: Long): ServiceEventAction {
        startDeadline = NO_TIMESTAMP
        // If the user queued a restart while an async stop was in flight, their latest
        // intent is to keep the service running rather than tear it down.
        val shouldStop = !pendingRestart && stopDeadline != NO_TIMESTAMP && now < stopDeadline
        stopDeadline = NO_TIMESTAMP
        pendingRestart = false
        return if (shouldStop) ServiceEventAction.Stop else ServiceEventAction.None
    }

    fun onServiceStopping() {
        startDeadline = NO_TIMESTAMP
        stopDeadline = NO_TIMESTAMP
    }

    fun onServiceStopped(): ServiceEventAction {
        startDeadline = NO_TIMESTAMP
        stopDeadline = NO_TIMESTAMP
        val shouldRestart = pendingRestart
        pendingRestart = false
        return if (shouldRestart) ServiceEventAction.Start else ServiceEventAction.None
    }

    /**
     * Clears expired in-flight timers. Returns true if a pending transient state
     * expired and the tile should resynchronize with the authoritative service state.
     */
    fun onWatchdogTick(snapshot: ServiceSnapshot, now: Long): Boolean {
        var expired = false
        if (startDeadline != NO_TIMESTAMP && now >= startDeadline) {
            startDeadline = NO_TIMESTAMP
            if (!snapshot.running && !snapshot.stopping) {
                expired = true
            }
        }
        if (stopDeadline != NO_TIMESTAMP && now >= stopDeadline) {
            stopDeadline = NO_TIMESTAMP
            if (!snapshot.stopping) {
                pendingRestart = false
                expired = true
            }
        }
        if (pendingRestart && !snapshot.running && !snapshot.stopping) {
            pendingRestart = false
            expired = true
        }
        return expired
    }

    fun nextWatchdogDelayMs(now: Long): Long? {
        var minDelay: Long? = null
        if (startDeadline != NO_TIMESTAMP) {
            val remaining = (startDeadline - now).coerceAtLeast(0L)
            minDelay = minDelay?.let { minOf(it, remaining) } ?: remaining
        }
        if (stopDeadline != NO_TIMESTAMP) {
            val remaining = (stopDeadline - now).coerceAtLeast(0L)
            minDelay = minDelay?.let { minOf(it, remaining) } ?: remaining
        }
        return minDelay
    }

    companion object {
        private const val NO_TIMESTAMP = Long.MIN_VALUE
        const val CLICK_DEBOUNCE_MS = 350L
        const val START_TIMEOUT_MS = 5_000L
        const val STOP_TIMEOUT_MS = 3_000L
    }
}
