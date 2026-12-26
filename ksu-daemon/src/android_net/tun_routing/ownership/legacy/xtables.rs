//! Read-only legacy xtables checks. A mixed-backend warning on stderr can
//! mean -S listed one ruleset but not the other. Never ignore such a warning.
use super::ambiguous;
use std::io;
use std::process::Command;

pub(in crate::android_net::tun_routing::ownership) fn mangle_listing(
    v6: bool,
) -> io::Result<String> {
    listing(v6, |program, args| {
        let run = |path: &str| Command::new(path).args(args).env("LC_ALL", "C").output();
        let output = match run(program) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                run(&format!("/system/bin/{program}"))?
            }
            result => result?,
        };
        if !output.status.success() || !output.stderr.is_empty() {
            return Err(ambiguous());
        }
        String::from_utf8(output.stdout).map_err(|_| ambiguous())
    })
}

fn listing(
    v6: bool,
    mut read: impl FnMut(&str, &[&str]) -> io::Result<String>,
) -> io::Result<String> {
    let program = if v6 { "ip6tables" } else { "iptables" };
    match read(program, &["-t", "mangle", "-S"]) {
        // Only an absent executable permits the equivalent -save listing.
        // A denial, failed dump, or unavailable family stays blocked.
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            normalize_save(&read(&format!("{program}-save"), &["-t", "mangle"])?)
        }
        result => result,
    }
}

// Convert exactly one complete *mangle section to -S syntax so both paths
// undergo the same policy, chain, jump and numeric mark checks.
fn normalize_save(raw: &str) -> io::Result<String> {
    let mut out = String::new();
    let mut lines = raw
        .lines()
        .filter(|line| !line.starts_with('#') && !line.is_empty());
    if !raw.ends_with('\n') || lines.next() != Some("*mangle") {
        return Err(ambiguous());
    }
    while let Some(line) = lines.next() {
        if line == "COMMIT" && lines.next().is_none() {
            return Ok(out);
        }
        if let Some(decl) = line.strip_prefix(':') {
            let mut words = decl.split_whitespace();
            let (Some(name), Some(policy), Some(counters), None) =
                (words.next(), words.next(), words.next(), words.next())
            else {
                return Err(ambiguous());
            };
            if !counters.starts_with('[') || !counters.ends_with(']') {
                return Err(ambiguous());
            }
            match policy {
                "-" => out.push_str(&format!("-N {name}")),
                "ACCEPT" | "DROP" => out.push_str(&format!("-P {name} {policy}")),
                _ => return Err(ambiguous()),
            }
        } else if line.starts_with("-A ") {
            out.push_str(line);
        } else {
            return Err(ambiguous());
        }
        out.push('\n');
    }
    Err(ambiguous())
}

#[cfg(test)]
mod tests {
    use super::super::check_mangle;
    use super::*;

    #[test]
    fn save_fallback_is_same_family_complete_and_only_for_missing_binary() {
        const SAVE:&str = "# sample\n*mangle\n:PREROUTING ACCEPT [0:0]\n:OUTPUT ACCEPT [0:0]\n:other - [0:0]\n-A OUTPUT -j other\nCOMMIT\n";
        for v6 in [true, false] {
            let program = if v6 { "ip6tables" } else { "iptables" };
            let output = listing(v6, |cmd, args| {
                if cmd == program {
                    assert_eq!(args, ["-t", "mangle", "-S"]);
                    return Err(io::ErrorKind::NotFound.into());
                }
                assert_eq!(cmd, format!("{program}-save"));
                assert_eq!(args, ["-t", "mangle"]);
                Ok(SAVE.into())
            })
            .unwrap();
            assert!(check_mangle(&output, true, 0x200000).is_ok());
            let mut calls = 0;
            assert!(listing(v6, |_, _| {
                calls += 1;
                Err(io::ErrorKind::PermissionDenied.into())
            })
            .is_err());
            assert_eq!(calls, 1);
        }
        for invalid in [
            SAVE.replace("COMMIT\n", ""),
            SAVE.repeat(2),
            SAVE.replace("*mangle", "*raw"),
        ] {
            assert!(normalize_save(&invalid).is_err());
        }
        for conflict in [
            SAVE.replace("other", "MZ_TPM_1"),
            SAVE.replace("-j other", "-j MARK --set-xmark 0x0/0x200000"),
        ] {
            assert!(check_mangle(&normalize_save(&conflict).unwrap(), true, 0x200000).is_err());
        }
    }
}
