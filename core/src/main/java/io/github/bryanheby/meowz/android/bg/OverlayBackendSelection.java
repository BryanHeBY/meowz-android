package io.github.bryanheby.meowz.android.bg;

/**
 * The private trial may not fall back to the incumbent overlay. This pure
 * selection contract opens no service and issues no network permission.
 */
public final class OverlayBackendSelection {
    public static final int OVERLAY_FORWARDING = 1 << 1;
    public static final String TRIAL_SDK_VERSION = "0.1.0";
    public static final String TRIAL_SDK_COMMIT = "b34925f7075f6054d699eb17e269568405611bbc";

    public enum Backend {
        OFF, LEGACY_ZEROTIER, RUSTTIER_ONE
    }

    public enum Decision {
        STOPPED, WAITING_FOR_OWNER, REJECTED, ACTIVE
    }

    private OverlayBackendSelection() { }

    /**
     * A product caller must construct this only from the app-private VPN
     * owner's current registered native source, never from an exported Binder,
     * boolean build flag, list item, APK extra, or caller-provided snapshot.
     * It correlates an existing route/source lease; it does not mint one.
     */
    public static final class OwnerState {
        final Backend backend;
        final String sdkVersion;
        final String sourceCommit;
        final long run;
        final long attachment;
        final long generation;
        final long physicalEpoch;
        final boolean scopedOwnerAuthorized;
        final boolean packetActorReady;
        final boolean controllerScopeReady;

        public OwnerState(
                Backend backend, String sdkVersion, String sourceCommit,
                long run, long attachment, long generation, long physicalEpoch,
                boolean scopedOwnerAuthorized, boolean packetActorReady,
                boolean controllerScopeReady) {
            this.backend = backend;
            this.sdkVersion = sdkVersion;
            this.sourceCommit = sourceCommit;
            this.run = run;
            this.attachment = attachment;
            this.generation = generation;
            this.physicalEpoch = physicalEpoch;
            this.scopedOwnerAuthorized = scopedOwnerAuthorized;
            this.packetActorReady = packetActorReady;
            this.controllerScopeReady = controllerScopeReady;
        }
    }

    public static Decision choose(Backend requested, OwnerState owner,
            long currentRun, long currentAttachment, long currentGeneration, long currentPhysicalEpoch) {
        if (requested == null || requested == Backend.OFF) return Decision.STOPPED;
        if (owner == null) return Decision.WAITING_FOR_OWNER;
        if (owner.backend != requested) return Decision.REJECTED;
        if (currentRun <= 0 || currentAttachment <= 0 || currentGeneration <= 0
                || currentPhysicalEpoch <= 0 || owner.run != currentRun
                || owner.attachment != currentAttachment || owner.generation != currentGeneration
                || owner.physicalEpoch != currentPhysicalEpoch) return Decision.REJECTED;
        if (!owner.packetActorReady) return Decision.WAITING_FOR_OWNER;

        if (requested == Backend.RUSTTIER_ONE) {
            if (!owner.scopedOwnerAuthorized
                    || !TRIAL_SDK_VERSION.equals(owner.sdkVersion)
                    || !TRIAL_SDK_COMMIT.equals(owner.sourceCommit)) return Decision.REJECTED;
            if (!owner.controllerScopeReady) return Decision.WAITING_FOR_OWNER;
        }
        return Decision.ACTIVE;
    }

    public static int overlayBits(Decision d) {
        return d == Decision.ACTIVE ? OVERLAY_FORWARDING : 0;
    }
}
