package com.tickin.guard

internal data class GuardConnectivity(
    val hostReachable: Boolean = false,
    val cloudReachable: Boolean = false,
    val checked: Boolean = false
) {
    val label: String
        get() = when {
            !checked -> "CONNECTING"
            hostReachable -> "HOST"
            cloudReachable -> "CLOUD"
            else -> "OFFLINE"
        }

    fun hostAvailable() = copy(hostReachable = true, checked = true)

    fun hostUnavailable() = copy(hostReachable = false, checked = true)

    fun cloudAvailable() = copy(cloudReachable = true, checked = true)

    fun cloudUnavailable() = copy(cloudReachable = false, checked = true)

    fun bothUnavailable() = GuardConnectivity(checked = true)
}
