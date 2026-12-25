package io.github.bryanheby.meowz.android.bg

internal const val AUTO_UNDERLYING_NETWORK_MIN_SDK = 29

/** Android 10+ tracks the default underlying network automatically when none is pinned. */
internal fun shouldDeclareUnderlyingNetwork(sdkInt: Int): Boolean =
    sdkInt < AUTO_UNDERLYING_NETWORK_MIN_SDK

internal fun <N : Any> underlyingNetworkDeclaration(sdkInt: Int, physical: N?): List<N>? =
    if (shouldDeclareUnderlyingNetwork(sdkInt)) physical?.let(::listOf) else null
