package io.github.netpilot.root

internal enum class DaemonConnectAction {
    STOP_DAEMON,
    START_DAEMON,
    UPDATE_CONFIG,
}

/**
 * Coordinates desired automation state and control request epochs across async RootService
 * connections so stale status callbacks or reconnects cannot reverse a user stop/start toggle.
 */
internal class DaemonSyncCoordinator {
    private val lock = Any()
    private var desiredStopped = false
    private var controlEpoch = 0L

    fun markStopRequested(): Long = synchronized(lock) {
        desiredStopped = true
        ++controlEpoch
    }

    fun markStartRequested(): Long = synchronized(lock) {
        desiredStopped = false
        ++controlEpoch
    }

    fun isStopRequested(): Boolean = synchronized(lock) { desiredStopped }

    fun isCurrentEpoch(epoch: Long): Boolean = synchronized(lock) { controlEpoch == epoch }

    fun shouldAdoptDaemonActive(daemonRunning: Boolean, localAutomationEnabled: Boolean): Boolean =
        synchronized(lock) {
            !desiredStopped && daemonRunning && !localAutomationEnabled
        }

    fun decideOnConnect(daemonRunning: Boolean, localAutomationEnabled: Boolean): DaemonConnectAction =
        synchronized(lock) {
            when {
                desiredStopped -> if (daemonRunning) {
                    DaemonConnectAction.STOP_DAEMON
                } else {
                    DaemonConnectAction.UPDATE_CONFIG
                }
                !daemonRunning && localAutomationEnabled -> DaemonConnectAction.START_DAEMON
                else -> DaemonConnectAction.UPDATE_CONFIG
            }
        }
}
