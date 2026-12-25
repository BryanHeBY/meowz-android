package io.github.bryanheby.meowz.android.vpn

enum class ServiceState(val canStop: Boolean = false) {
    Idle,
    Connecting(true),
    Connected(true),
    Stopping,
    Stopped,
}
