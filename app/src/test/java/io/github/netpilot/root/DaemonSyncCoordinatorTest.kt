package io.github.netpilot.root

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DaemonSyncCoordinatorTest {
    @Test
    fun `stop request prevents adopting stale active daemon status and stops on connect`() {
        val coordinator = DaemonSyncCoordinator()
        val stopEpoch = coordinator.markStopRequested()

        assertTrue(coordinator.isStopRequested())
        assertTrue(coordinator.isCurrentEpoch(stopEpoch))
        assertFalse(
            coordinator.shouldAdoptDaemonActive(
                daemonRunning = true,
                localAutomationEnabled = false,
            ),
        )
        assertEquals(
            DaemonConnectAction.STOP_DAEMON,
            coordinator.decideOnConnect(
                daemonRunning = true,
                localAutomationEnabled = false,
            ),
        )
        assertEquals(
            DaemonConnectAction.UPDATE_CONFIG,
            coordinator.decideOnConnect(
                daemonRunning = false,
                localAutomationEnabled = false,
            ),
        )
    }

    @Test
    fun `rapid stop then start invalidates stop epoch and starts daemon on connect`() {
        val coordinator = DaemonSyncCoordinator()
        val stopEpoch = coordinator.markStopRequested()
        val startEpoch = coordinator.markStartRequested()

        assertFalse(coordinator.isCurrentEpoch(stopEpoch))
        assertTrue(coordinator.isCurrentEpoch(startEpoch))
        assertFalse(coordinator.isStopRequested())
        assertEquals(
            DaemonConnectAction.START_DAEMON,
            coordinator.decideOnConnect(
                daemonRunning = false,
                localAutomationEnabled = true,
            ),
        )
    }

    @Test
    fun `fresh coordinator adopts running daemon after app process restart`() {
        val coordinator = DaemonSyncCoordinator()

        assertFalse(coordinator.isStopRequested())
        assertTrue(
            coordinator.shouldAdoptDaemonActive(
                daemonRunning = true,
                localAutomationEnabled = false,
            ),
        )
        assertEquals(
            DaemonConnectAction.UPDATE_CONFIG,
            coordinator.decideOnConnect(
                daemonRunning = true,
                localAutomationEnabled = false,
            ),
        )
    }
}
