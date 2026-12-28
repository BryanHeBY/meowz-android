//! Opt-in Android portal rules. MeowZ Core owns DNS and route evaluation.
use serde_yaml::{Mapping, Value};

#[derive(Default)]
pub(crate) struct CaptivePortal(Vec<Domain>);

struct Domain {
    host: String,
    suffix: bool,
}

impl CaptivePortal {
    /// The app sends canonical exact hosts and +.suffix patterns from its settings.
    pub(crate) fn decode(wire: &str) -> Self {
        Self(wire.lines().filter_map(Domain::parse).collect())
    }

    pub(crate) fn apply_dns(&self, dns: &mut Mapping) {
        if self.0.is_empty() {
            return;
        }
        // Whitelist entries opt INTO Fake-IP. Rule mode has its own syntax.
        let blacklist = match dns.get("fake-ip-filter-mode") {
            None | Some(Value::Null) => true,
            Some(value) => value
                .as_str()
                .is_some_and(|mode| mode.eq_ignore_ascii_case("blacklist")),
        };
        if !blacklist {
            return;
        }
        let filter = dns.entry("fake-ip-filter".into()).or_insert(Value::Null);
        if filter.is_null() {
            *filter = Value::Sequence(Vec::new());
        }
        if let Some(filter) = filter.as_sequence_mut() {
            for domain in &self.0 {
                let pattern = Value::String(domain.pattern());
                if !filter.contains(&pattern) {
                    filter.push(pattern);
                }
            }
        }
    }

    pub(crate) fn apply_rules(&self, profile: &mut Mapping) {
        if self.0.is_empty() {
            return;
        }
        let Some(rules) = profile.get_mut("rules").and_then(Value::as_sequence_mut) else {
            return;
        };
        // Keep explicitly authored domain rules. Only precede broad rules with
        // new exceptions. The pinned Core still decides Global and Direct mode.
        let mut prefix = Vec::new();
        for domain in &self.0 {
            if !rules.iter().any(|rule| {
                rule.as_str()
                    .is_some_and(|rule| domain.has_authored_rule(rule))
            }) {
                let kind = if domain.suffix {
                    "DOMAIN-SUFFIX"
                } else {
                    "DOMAIN"
                };
                let rule = Value::String(format!("{kind},{},DIRECT", domain.host));
                if !prefix.contains(&rule) {
                    prefix.push(rule);
                }
            }
        }
        prefix.append(rules);
        *rules = prefix;
    }
}

impl Domain {
    fn parse(rule: &str) -> Option<Self> {
        let (host, suffix) = rule
            .strip_prefix("+.")
            .map_or((rule, false), |host| (host, true));
        if host.len() > 253
            || !host.contains('.')
            || !host
                .rsplit('.')
                .next()?
                .bytes()
                .any(|c| c.is_ascii_alphabetic())
            || !host.split('.').all(|label| {
                !label.is_empty()
                    && label.len() <= 63
                    && !label.starts_with('-')
                    && !label.ends_with('-')
                    && label
                        .bytes()
                        .all(|c| c.is_ascii_alphanumeric() || c == b'-')
            })
        {
            return None;
        }
        Some(Self {
            host: host.to_ascii_lowercase(),
            suffix,
        })
    }

    fn pattern(&self) -> String {
        if self.suffix {
            format!("+.{}", self.host)
        } else {
            self.host.clone()
        }
    }

    fn has_authored_rule(&self, rule: &str) -> bool {
        let mut parts = rule.split(',').map(str::trim);
        let (Some(kind), Some(host)) = (parts.next(), parts.next()) else {
            return false;
        };
        let host = host.trim_end_matches('.').to_ascii_lowercase();
        let exact = kind.eq_ignore_ascii_case("DOMAIN");
        let suffix = kind.eq_ignore_ascii_case("DOMAIN-SUFFIX");
        if !exact && !suffix {
            return false;
        }
        // An inserted suffix would also precede authored descendants. Leave
        // that suffix to the profile rather than bypass any narrower rule.
        host == self.host
            || (suffix && self.host.ends_with(&format!(".{host}")))
            || (self.suffix && host.ends_with(&format!(".{}", self.host)))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn disabled_policy_cannot_change_dns_or_rules() {
        let original: Mapping =
            serde_yaml::from_str("rules: ['MATCH,REJECT']\ndns: {nameserver: [system]}").unwrap();
        let mut after = original.clone();
        let off = CaptivePortal::decode("");
        off.apply_rules(&mut after);
        off.apply_dns(after.get_mut("dns").unwrap().as_mapping_mut().unwrap());
        assert_eq!(after, original);
    }

    #[test]
    fn enabled_rules_preserve_explicit_routes_and_all_dns_upstreams() {
        let mut profile: Mapping = serde_yaml::from_str(
            "rules: ['DOMAIN-SUFFIX,keep.example,REJECT', 'MATCH,REJECT']\ndns: {nameserver: [system], fake-ip-filter: [old.example]}",
        ).unwrap();
        let on = CaptivePortal::decode(
            "auth.hotel.example\n+.other.example\nlogin.keep.example\n0.0.0.0\nx.example,DIRECT",
        );
        on.apply_rules(&mut profile);
        on.apply_dns(profile.get_mut("dns").unwrap().as_mapping_mut().unwrap());
        let expected: Mapping = serde_yaml::from_str(
            "rules: ['DOMAIN,auth.hotel.example,DIRECT', 'DOMAIN-SUFFIX,other.example,DIRECT', 'DOMAIN-SUFFIX,keep.example,REJECT', 'MATCH,REJECT']\ndns: {nameserver: [system], fake-ip-filter: [old.example, auth.hotel.example, +.other.example, login.keep.example]}",
        ).unwrap();
        assert_eq!(profile, expected);
    }

    #[test]
    fn portal_filter_can_be_reapplied_after_rebuilding_dns_without_changing_upstreams() {
        use crate::dns_override::{engine_dns_block, DnsUpstreams};
        use crate::nameserver_policy_override::NameserverPolicyOverride;

        let profile: Value = serde_yaml::from_str("fake-ip-filter: [old.example]").unwrap();
        let policy = NameserverPolicyOverride::default();
        let portal = CaptivePortal::decode("auth.hotel.example");
        for mode in [DnsUpstreams::Builtin, DnsUpstreams::Cn] {
            let baseline = engine_dns_block(Some(profile.clone()), &mode, &policy).unwrap();
            let mut active = baseline.clone();
            portal.apply_dns(&mut active);
            assert_eq!(active["nameserver"], baseline["nameserver"]);
            assert_eq!(active["fake-ip-filter"][0], "old.example");
            assert_eq!(active["fake-ip-filter"][1], "auth.hotel.example");
            let mut next = baseline.clone();
            CaptivePortal::default().apply_dns(&mut next);
            assert_eq!(next, baseline);
        }
    }

    #[test]
    fn a_portal_suffix_cannot_override_an_authored_narrower_rule() {
        let original: Mapping =
            serde_yaml::from_str("rules: ['DOMAIN,blocked.hotel.example,REJECT', 'MATCH,REJECT']")
                .unwrap();
        let mut after = original.clone();
        CaptivePortal::decode("+.hotel.example").apply_rules(&mut after);
        assert_eq!(after, original);
    }

    #[test]
    fn dns_whitelist_and_rule_mode_keep_their_original_meaning() {
        for mode in ["whitelist", "rule"] {
            let original: Mapping = serde_yaml::from_str(&format!(
                "fake-ip-filter-mode: {mode}\nfake-ip-filter: [original.example]"
            ))
            .unwrap();
            let mut after = original.clone();
            CaptivePortal::decode("auth.hotel.example").apply_dns(&mut after);
            assert_eq!(after, original);
        }
    }
}
