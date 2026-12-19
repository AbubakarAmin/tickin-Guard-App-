package com.tickin.guard

import org.junit.Assert.assertEquals
import org.junit.Test

class GuardConnectivityTest {
    @Test
    fun hostTakesPriorityWhenBothServersAreReachable() {
        assertEquals(
            "HOST",
            GuardConnectivity(hostReachable = true, cloudReachable = true, checked = true).label
        )
    }

    @Test
    fun cloudRemainsAvailableWhenHostIsDown() {
        assertEquals("CLOUD", GuardConnectivity(cloudReachable = true, checked = true).label)
    }

    @Test
    fun offlineRequiresBothServersToBeUnavailable() {
        assertEquals("OFFLINE", GuardConnectivity(checked = true).label)
    }

    @Test
    fun losingHostDoesNotEraseKnownCloudAvailability() {
        val connected = GuardConnectivity().hostAvailable().cloudAvailable()

        assertEquals("CLOUD", connected.hostUnavailable().label)
        assertEquals("OFFLINE", connected.hostUnavailable().cloudUnavailable().label)
    }

    @Test
    fun losingCloudAvailabilityKeepsReachableHostStatus() {
        assertEquals(
            "HOST",
            GuardConnectivity().hostAvailable().cloudAvailable().cloudUnavailable().label
        )
    }

    @Test
    fun unverifiedConnectionIsNotReportedOffline() {
        assertEquals("CONNECTING", GuardConnectivity().label)
    }
}
