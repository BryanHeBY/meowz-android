# Android unified layer-3 data plane

This is the target architecture and acceptance contract, not a description of
features guaranteed to be present in a released APK.

## Ownership

- MeowZ owns one Android `VpnService` and one active system TUN. The app
  configures its local prefix and displays the actual active address separately
  from a saved next-connection change. This setting has no RustTier or Tailscale
  dependency. The active IPv4/IPv6 and DNS stub plan is used by both Android and
  the native forwarding path. A native version mismatch must not activate it.
- The native router manages logical IP interfaces. MeowZ, RustTier and
  Tailscale use the same route and interface lifecycle contract. Overlay
  membership, peer authentication, DNS scopes, and route advertisements
  belong to the respective backend. They do not create another Android TUN.
- This is IP routing, not Ethernet bridging or a second kernel-visible network
  device. Applications bind OS-owned addresses, not logical interface names.
  Traffic must reach an authorized interface and have a correct return route;
  selecting a subnet alone does not advertise it to any controller.

## Packet handling

1. For Android-origin traffic, apply the MeowZ policy before selecting a direct
   path. Keep local destinations, proxy processing, overlay routes and the
   eligible physical default distinct. Approved private traffic must not fall
   back to the public default or public DNS when its route is withdrawn.
2. For overlay-origin traffic, validate actual packet admission, source
   ownership and the active network generation before dispatch. Keep separate
   local Android delivery, routed transit, and an optional explicit mapping.
   A peer snapshot, a plausible source address, or source MAC by itself is not
   proof of the origin of the received packet. Do not automatically interconnect
   different private networks.
3. Ordinary routed traffic keeps its endpoint addresses and does not terminate a
   TCP connection in the proxy stack. Use bounded packet queues and reuse
   storage where possible. As a future option, address/port translation may be
   required for a deliberate mapping; it is not a prerequisite for routing.
4. Local listeners follow their own configuration and authentication. A
   loopback-only listener never becomes reachable through the overlay by
   enabling routing. For a compatible Android core, `mixed-port` uses the
   effective profile's `allow-lan`, `bind-address`, authentication and LAN ACL.
   A requested bind must not silently become a wildcard. The internal
   management controllers retain separate loopback bindings and credentials.
5. DNS resolution follows explicit component/suffix ownership. It is not a
   series of unrestricted fallback attempts. Joining, leaving, or rebinding an
   interface must invalidate its obsolete routes, queued ingress, and replies.

## Acceptance

| Check | Evidence required |
| --- | --- |
| Address settings | Provider disabled, save does not alter live session, restart uses exactly one matching OS/native plan; invalid/conflicting settings leave old active behavior available. |
| Routing | IPv4 and IPv6 local delivery and transit, explicit ownership of overlaps/defaults, no return leak after a route withdrawal. Record the actual ingress, source, and return interface. |
| Android app selection | Authorized and excluded app cases on an isolated emulator, then equivalent physical-device checks. A local listener accept does not establish that its reply goes through the tunnel. |
| Mixed isolation | Verify intended local, exact address, and explicitly configured wildcard behavior independently, plus authentication and restart cleanup. Unset/zero opens no socket. Do not use production SSH/ADB as a fixture. |
| Overlay integration | Test ordinary RT and Tailscale app traffic over the shared Android TUN. For RT require verifiable packet-origin context; for Tailscale require real authorized route and ACL lifecycle, physical-socket protection and native ABI; a Go-only or SOCKS unit test is not sufficient. |
| Performance | Compare matching builds, paths, TCP/UDP direction, payload and timing. Record throughput, p95 latency, CPU, memory, saturation and teardown, separately for direct routing and proxy processing. |

Prefer the normal Android VPN API. Do not tie this design to root operations,
implicit controller changes, or exposing debugging services outside the
user-authorized networks.

### Domain routing with a scoped TPROXY application policy

For a nonempty app allow/bypass list, the local OUTPUT DNS/FAKE-IP shortcuts
carry positive socket-UID matches in both firewall backends and both address
families. The shared Android system resolver (root/system AIDs) is not
unconditionally captured, and TCP/853 is not globally blocked in scoped mode.
DNS sent directly by an eligible app can still reach the engine, including
unicast local DNS, before LAN-address bypass; marked core traffic and bypass
interfaces are exempt first. The existing LXC/RT interface and forwarded
traffic isolation is unchanged. An empty positive shortcut scope emits no
shortcut rules.

Android apps using the shared resolver cannot safely be attributed to an
individual package solely by the UID of its DNS socket. To preserve domain
routing, the KSU TPROXY v4 and v6 listeners share the configured Core sniffer.
If the profile declares neither a sniffer nor the legacy tproxy-sni option,
the default is bounded (100 ms), TLS 443/8443, HTTP 80/8080/8880 and QUIC 443;
an explicit disabled sniffer is honored. QUIC holds at most four Initial
datagrams under existing queue limits, authenticates Initial packets, then
replays the original bytes. The live Fake-IP mapping is authoritative.

These paths do not guarantee a name for opaque protocols, encrypted DNS
performed by an app, ECH, or a QUIC handshake without a readable name. Such
flows keep their actual IP and existing IP/ruleset/MATCH behavior rather
than inventing a host or broadening capture. Test on-device with the same
profile in rule/global mode, allow/bypass/all policies, direct DNS, shared
Android resolver, TCP and UDP/QUIC, and confirm LXC gateway DNS and excluded
apps remain unaffected. Do not interpret host-side unit tests as completed
device acceptance.
