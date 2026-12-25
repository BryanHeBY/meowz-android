package io.github.bryanheby.meowz.android.aidl;
import io.github.bryanheby.meowz.android.aidl.IMeowzAndroidServiceCallback;
import io.github.bryanheby.meowz.android.aidl.SessionStats;
import io.github.bryanheby.meowz.android.aidl.TrafficStats;
import io.github.bryanheby.meowz.android.aidl.VpnServiceSnapshot;

interface IMeowzAndroidService {
    VpnServiceSnapshot getLifecycle();
    void registerCallback(in IMeowzAndroidServiceCallback cb);
    void startListeningForBandwidth(in IMeowzAndroidServiceCallback cb, long timeout);
    void stopListeningForBandwidth(in IMeowzAndroidServiceCallback cb);
    void unregisterCallback(in IMeowzAndroidServiceCallback cb);

    // One proxy-detail probe through the named proxy of the running engine
    // (see the FFI crate's src/probe), or with an empty name through the
    // engine's routing. Blocks until the probe ends and returns its JSON
    // answer; cancelProxyProbe(id) ends it early.
    String probeProxy(long id, String proxy, String kind, String arg);
    oneway void cancelProxyProbe(long id);

    // Save against the selection the editor showed. Zero means no selected profile.
    // Returns a DNS issue code, or null on success.
    String setDnsSettings(String settings, long selectedId);

    // The running session's start time and its traffic per kind of network;
    // null while no engine is up.
    SessionStats getSessionStats();

    // Live forwarding controls. Must be called off the caller's main thread.
    int applyZeroTier();
    int setProxyForwarding(boolean enabled);
    int getForwardingFlags();

    String getDnsStatus();

    // Private application UID only; no caller-supplied grant or owner ticket.
    @nullable String getRustTierTrialSnapshot(boolean observePeers);
    @nullable String runRustTierTrialCommand(long attachment, long selectionGeneration, long physicalEpoch, String commandJson);
}
