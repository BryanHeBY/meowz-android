package org.rusttier.android

import java.io.Closeable

/** Settings projection of the native readback bound to the existing packet actor. */
internal class HostedPortSettingsObserver<Descriptor : Any>(
    private val owner: Any,
    private val configured: Configuration<Descriptor>? = null,
) {
    /** A real provider constructs this only after the existing transport ACK and authorization. */
    class Configuration<Descriptor : Any>(
        val actor: Any,
        val installation: HostedServiceNativeInstall,
        current: () -> HostedServiceNativeInstall?,
        evidence: HostedServicePortEvidence<Descriptor>,
        rules: List<HostedServiceRule>,
        reader: HostedServiceNativeReadSource<Descriptor>,
        enabled: () -> Boolean,
    ) {
        val readback = HostedServicePortNativeReadback(actor, installation, current, evidence, rules, reader, enabled)
    }

    private fun forActor(actor: Any) =
        configured?.takeIf { it.actor === actor && it.installation.scope.owner === owner }

    fun entered(actor: Any, lane: Closeable?) {
        forActor(actor)?.readback?.actorLaneEntered(actor, lane)
    }

    fun retiring(actor: Any) {
        forActor(actor)?.readback?.retirementRequested()
    }

    fun exited(actor: Any) {
        forActor(actor)?.readback?.actorExited(actor)
    }

    fun read(actor: Any, installation: Long, configuration: Long): HostedPortControlReadback {
        val active = forActor(actor) ?: return HostedPortControlReadback()
        val scope = active.installation.scope
        if (scope.installationGeneration != installation || scope.configurationGeneration != configuration) {
            active.readback.retirementRequested()
            return HostedPortControlReadback()
        }
        val status = active.readback.read()
        if (status.installationGeneration != installation) return HostedPortControlReadback()
        val state = when (status.cleanup) {
            HostedServiceCleanupState.Pending -> HostedPortControlState.WithdrawalPending
            HostedServiceCleanupState.Withdrawn -> HostedPortControlState.Withdrawn
            HostedServiceCleanupState.NotInstalled -> HostedPortControlState.Disabled
            HostedServiceCleanupState.None -> when (status.state) {
                HostedServiceApplicationState.Disabled -> HostedPortControlState.Disabled
                HostedServiceApplicationState.ReadyForAdmission -> HostedPortControlState.ReadyForAdmission
                HostedServiceApplicationState.Prepared -> HostedPortControlState.Prepared
                HostedServiceApplicationState.Applied -> HostedPortControlState.Applied
            }
        }
        return HostedPortControlReadback(state, scope.authorizationGeneration.takeIf { state != HostedPortControlState.Disabled })
    }
}
