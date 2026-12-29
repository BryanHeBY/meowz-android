// Shared by the VPN adapter and the KernelSU daemon, which use different
// YAML parsers. Neither parser collapses a missing key into explicit zero.
pub const DEFAULT_MIXED_PORT: u16 = 7895;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct MixedPolicy {
    pub port: u16,
    pub loopback_only: bool,
}

pub fn resolve_mixed(profile: Option<u16>, user: Option<u16>) -> MixedPolicy {
    MixedPolicy {
        port: user.or(profile).unwrap_or(DEFAULT_MIXED_PORT),
        // A port synthesized for an absent/disabled listener cannot inherit
        // a wildcard bind or LAN setting intended for other listeners.
        loopback_only: !profile.is_some_and(|port| port != 0),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn preserves_absence_zero_and_user_precedence() {
        for (profile, global, scoped, port, loopback) in [
            (None, None, None, 7895, true),
            (Some(7890), None, None, 7890, false),
            (Some(0), None, None, 0, true),
            (None, Some(7896), None, 7896, true),
            (Some(7890), Some(7896), Some(7895), 7895, false),
            (Some(7890), Some(7896), Some(0), 0, false),
            (Some(7890), Some(0), None, 0, false),
            (Some(0), None, Some(7895), 7895, true),
        ] {
            assert_eq!(
                resolve_mixed(profile, scoped.or(global)),
                MixedPolicy {
                    port,
                    loopback_only: loopback
                },
            );
        }
    }
}
