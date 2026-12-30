package io.github.meow.android

import io.github.meow.android.TileStateMachine.ClickAction
import io.github.meow.android.TileStateMachine.ServiceEventAction
import io.github.meow.android.TileStateMachine.ServiceSnapshot
import io.github.meow.android.TileStateMachine.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TileStateMachineTest {
    private val stopped = ServiceSnapshot(running = false, stopping = false)
    private fun running(profile: String? = "Main") =
        ServiceSnapshot(running = true, stopping = false, currentProfile = profile)
    private val stopping = ServiceSnapshot(running = true, stopping = true)

    @Test
    fun coldStartAfterUpdateStartsOnFirstTap() {
        val sm = TileStateMachine()

        assertEquals(State.Stopped, sm.resolve(stopped, now = 0L).state)
        assertEquals(ClickAction.Start, sm.onClick(stopped, now = 0L))

        sm.onStartAccepted(now = 0L)
        assertEquals(State.Starting, sm.resolve(stopped, now = 100L).state)
        assertTrue(sm.resolve(stopped, now = 100L).state.tileActive)

        assertEquals(ServiceEventAction.None, sm.onServiceStarted(now = 200L))
        val presentation = sm.resolve(running("Work"), now = 200L)
        assertEquals(State.Running, presentation.state)
        assertEquals("Work", presentation.profile)
        assertNull(sm.nextWatchdogDelayMs(now = 200L))
    }

    @Test
    fun clickDebounceEnforcedEvenAtZeroTimestamp() {
        val sm = TileStateMachine(clickDebounceMs = 350L)

        assertEquals(ClickAction.Start, sm.onClick(stopped, now = 0L))
        sm.onStartAccepted(now = 0L)

        assertEquals(ClickAction.IgnoreDebounced, sm.onClick(stopped, now = 349L))
        assertEquals(ClickAction.Stop, sm.onClick(stopped, now = 350L))
    }

    @Test
    fun droppedStartDoesNotDeadlockStoppingAndRestarting() {
        val sm = TileStateMachine()

        // Tap 1: start requested, OS silently drops startForegroundService so service never runs.
        assertEquals(ClickAction.Start, sm.onClick(stopped, now = 1_000L))
        sm.onStartAccepted(now = 1_000L)
        assertEquals(State.Starting, sm.resolve(stopped, now = 1_500L).state)

        // Tap 2: user cancels the in-flight start while service is still not running.
        assertEquals(ClickAction.Stop, sm.onClick(stopped, now = 1_500L))
        sm.onStopIssued(stopped, now = 1_500L)
        assertEquals(State.Stopping, sm.resolve(stopped, now = 1_600L).state)

        // Tap 3: user taps again to start. Because no service is actually running or stopping,
        // it must start immediately rather than wedging in Restarting waiting for onServiceStopped().
        assertEquals(ClickAction.Start, sm.onClick(stopped, now = 2_000L))
        sm.onStartAccepted(now = 2_000L)
        assertEquals(State.Starting, sm.resolve(stopped, now = 2_100L).state)
    }

    @Test
    fun startTimeoutWatchdogResetsStuckStartingTile() {
        val sm = TileStateMachine(startTimeoutMs = 5_000L)

        assertEquals(ClickAction.Start, sm.onClick(stopped, now = 1_000L))
        sm.onStartAccepted(now = 1_000L)
        assertEquals(5_000L, sm.nextWatchdogDelayMs(now = 1_000L))

        assertFalse(sm.onWatchdogTick(stopped, now = 5_999L))
        assertEquals(State.Starting, sm.resolve(stopped, now = 5_999L).state)

        assertTrue(sm.onWatchdogTick(stopped, now = 6_000L))
        assertEquals(State.Stopped, sm.resolve(stopped, now = 6_000L).state)
        assertNull(sm.nextWatchdogDelayMs(now = 6_000L))
    }

    @Test
    fun cancelBeforeServiceOnCreateStopsLateArrivingService() {
        val sm = TileStateMachine()

        assertEquals(ClickAction.Start, sm.onClick(stopped, now = 1_000L))
        sm.onStartAccepted(now = 1_000L)

        // User cancels before TunService.onCreate() executes.
        assertEquals(ClickAction.Stop, sm.onClick(stopped, now = 1_400L))
        sm.onStopIssued(stopped, now = 1_400L)
        assertEquals(State.Stopping, sm.resolve(stopped, now = 1_500L).state)

        // Service finishes starting 200ms later; coordinator must immediately stop it.
        assertEquals(ServiceEventAction.Stop, sm.onServiceStarted(now = 1_600L))
        sm.onStopIssued(stopping, now = 1_600L)
        assertEquals(State.Stopping, sm.resolve(stopping, now = 1_650L).state)
        assertNull(sm.nextWatchdogDelayMs(now = 1_650L))

        assertEquals(ServiceEventAction.None, sm.onServiceStopped())
        assertEquals(State.Stopped, sm.resolve(stopped, now = 1_800L).state)
    }

    @Test
    fun tapDuringRealTeardownQueuesAndExecutesRestart() {
        val sm = TileStateMachine()

        // Tap 1: stop a running service (CloseModule marks stopping synchronously).
        assertEquals(ClickAction.Stop, sm.onClick(running(), now = 1_000L))
        sm.onStopIssued(stopping, now = 1_000L)
        assertEquals(State.Stopping, sm.resolve(stopping, now = 1_100L).state)

        // Tap 2: user wants to restart while teardown is in progress.
        assertEquals(ClickAction.None, sm.onClick(stopping, now = 1_500L))
        assertEquals(State.Restarting, sm.resolve(stopping, now = 1_600L).state)

        // Tap 3: user changes mind and cancels restart.
        assertEquals(ClickAction.None, sm.onClick(stopping, now = 2_000L))
        assertEquals(State.Stopping, sm.resolve(stopping, now = 2_100L).state)

        // Tap 4: user re-queues restart, then teardown finishes.
        assertEquals(ClickAction.None, sm.onClick(stopping, now = 2_500L))
        assertEquals(State.Restarting, sm.resolve(stopping, now = 2_600L).state)
        assertEquals(ServiceEventAction.Start, sm.onServiceStopped())

        sm.onStartAccepted(now = 2_700L)
        assertEquals(State.Starting, sm.resolve(stopped, now = 2_700L).state)
    }

    @Test
    fun asyncStopBroadcastSupportsRestartAndRecoversIfLost() {
        val sm = TileStateMachine(stopTimeoutMs = 3_000L)

        // Stop issued while service is still running (e.g. broadcast path before CloseModule).
        assertEquals(ClickAction.Stop, sm.onClick(running(), now = 1_000L))
        sm.onStopIssued(running(), now = 1_000L)
        assertEquals(State.Stopping, sm.resolve(running(), now = 1_200L).state)

        // User queues restart while stop broadcast is in flight.
        assertEquals(ClickAction.None, sm.onClick(running(), now = 1_500L))
        assertEquals(State.Restarting, sm.resolve(running(), now = 1_600L).state)

        // If the stop broadcast is completely lost, watchdog restores accurate Running state.
        assertTrue(sm.onWatchdogTick(running(), now = 4_000L))
        assertEquals(State.Running, sm.resolve(running(), now = 4_000L).state)
        assertNull(sm.nextWatchdogDelayMs(now = 4_000L))
    }

    @Test
    fun serviceStartedDuringPendingRestartKeepsServiceRunning() {
        val sm = TileStateMachine(stopTimeoutMs = 3_000L)

        // Running service receives a stop click whose broadcast hasn't flipped stopping yet.
        assertEquals(ClickAction.Stop, sm.onClick(running(), now = 1_000L))
        sm.onStopIssued(running(), now = 1_000L)
        assertEquals(State.Stopping, sm.resolve(running(), now = 1_200L).state)

        // User immediately clicks again to keep/restart the service.
        assertEquals(ClickAction.None, sm.onClick(running(), now = 1_500L))
        assertEquals(State.Restarting, sm.resolve(running(), now = 1_600L).state)

        // A duplicate/late onServiceStarted() arrives while stopDeadline is still armed;
        // it must honor the user's Restarting intent instead of stopping the service.
        assertEquals(ServiceEventAction.None, sm.onServiceStarted(now = 1_700L))
        assertEquals(State.Running, sm.resolve(running("Main"), now = 1_700L).state)
        assertNull(sm.nextWatchdogDelayMs(now = 1_700L))
    }

    @Test
    fun serviceStoppingClearsSyntheticStopTimerWhilePreservingRestartIntent() {
        val sm = TileStateMachine(stopTimeoutMs = 3_000L)

        assertEquals(ClickAction.Stop, sm.onClick(running(), now = 1_000L))
        sm.onStopIssued(running(), now = 1_000L)
        assertEquals(ClickAction.None, sm.onClick(running(), now = 1_500L))
        assertEquals(State.Restarting, sm.resolve(running(), now = 1_600L).state)

        // Async stop broadcast now reaches CloseModule -> serviceStopping becomes true.
        sm.onServiceStopping()
        assertNull(sm.nextWatchdogDelayMs(now = 1_700L))
        assertEquals(State.Restarting, sm.resolve(stopping, now = 1_700L).state)

        // When teardown completes, restart must execute.
        assertEquals(ServiceEventAction.Start, sm.onServiceStopped())
    }

    @Test
    fun deferredOrFailedStartLeavesTileStopped() {
        val sm = TileStateMachine()

        assertEquals(ClickAction.Start, sm.onClick(stopped, now = 1_000L))
        sm.onStartDeferredOrFailed()

        assertEquals(State.Stopped, sm.resolve(stopped, now = 1_000L).state)
        assertFalse(sm.resolve(stopped, now = 1_000L).state.tileActive)
        assertNull(sm.nextWatchdogDelayMs(now = 1_000L))
    }
}
