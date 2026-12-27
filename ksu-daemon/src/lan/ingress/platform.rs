//! All input to restore/nft is generated from validated values or a live,
//! strictly tagged rule. Never flush a table or unlink a chain by prefix.
use crate::command::run;
use std::{ffi::CString, io};

use super::{conflict, Batch, Firewall, Receipt};

pub(super) struct System;

impl Firewall for System {
    fn index(&self, name: &str) -> io::Result<u32> {
        let name = CString::new(name).map_err(|_| conflict())?;
        // SAFETY: CString is valid and lives until if_nametoindex returns.
        let index = unsafe { libc::if_nametoindex(name.as_ptr()) };
        if index == 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(index)
    }

    fn inspect(&mut self, owner: &Receipt) -> io::Result<Option<Vec<String>>> {
        if owner.nft {
            let output = run(
                "nft",
                &["-n", "list", "table", owner.family(), &owner.name()],
                None,
            )?;
            if !output.status.success() {
                let error = String::from_utf8_lossy(&output.stderr);
                if error.lines().next().is_some_and(|first| {
                    matches!(
                        first.trim(),
                        "Error: No such file or directory"
                            | "Error: Could not process rule: No such file or directory"
                    )
                }) {
                    // ENOENT also occurs for missing kernel support. Only
                    // a successful family listing can establish absence.
                    let tables = run("nft", &["list", "tables", owner.family()], None)?;
                    let list = std::str::from_utf8(&tables.stdout).map_err(|_| conflict())?;
                    if tables.status.success()
                        && tables.stderr.is_empty()
                        && nft_absent(owner, list)
                    {
                        return Ok(None);
                    }
                }
                return Err(io::Error::other("cannot inspect LAN nft table"));
            }
            if !output.stderr.is_empty() {
                return Err(conflict());
            }
            nft_listing(
                owner,
                std::str::from_utf8(&output.stdout).map_err(|_| conflict())?,
            )
            .map(Some)
        } else {
            let bin = if owner.v6 { "ip6tables" } else { "iptables" };
            let output = run(bin, &["-t", "mangle", "-S"], None)?;
            // A successful -S with a mixed-backend warning need not describe
            // the active table. Never infer absence from that observation.
            if !output.status.success()
                || !output.stderr.is_empty()
                || !output.stdout.ends_with(b"\n")
            {
                return Err(io::Error::other("cannot inspect LAN mangle rules"));
            }
            ipt_listing(
                owner,
                std::str::from_utf8(&output.stdout).map_err(|_| conflict())?,
            )
        }
    }

    fn replace(
        &mut self,
        old: Option<(&Receipt, Vec<String>)>,
        new: Option<&Batch>,
    ) -> io::Result<()> {
        let owner = new
            .map(|b| &b.owner)
            .or_else(|| old.as_ref().map(|o| o.0))
            .ok_or_else(conflict)?;
        let script = transition(old, new)?;
        let output = if owner.nft {
            run("nft", &["-f", "-"], Some(&script))?
        } else {
            let bin = if owner.v6 {
                "ip6tables-restore"
            } else {
                "iptables-restore"
            };
            run(bin, &["--noflush"], Some(&script))?
        };
        if !output.status.success() {
            return Err(io::Error::other("LAN forwarding transaction failed"));
        }
        Ok(())
    }
}

pub(super) fn nft_absent(owner: &Receipt, listing: &str) -> bool {
    let name = owner.name();
    let family = owner.family();
    listing.lines().all(|line| {
        let fields = line.split_whitespace().collect::<Vec<_>>();
        matches!(fields.as_slice(), ["table", fam, other] if *fam == family && *other != name)
    })
}

pub(super) fn transition(
    old: Option<(&Receipt, Vec<String>)>,
    new: Option<&Batch>,
) -> io::Result<String> {
    let owner = new
        .map(|b| &b.owner)
        .or_else(|| old.as_ref().map(|o| o.0))
        .ok_or_else(conflict)?;
    let mut script = String::new();
    if !owner.nft {
        script.push_str("*mangle\n");
    }
    if let Some((prev, rules)) = old {
        if owner.v6 != prev.v6 || owner.nft != prev.nft {
            return Err(conflict());
        }
        let name = prev.name();
        if prev.nft {
            // Check the unique marker again in the deletion transaction.
            let fam = prev.family();
            script.push_str(&format!(
                "delete chain {fam} {name} owner_{name}\ndelete table {fam} {name}\n"
            ));
        } else {
            // Exact -D only, then -X. A missing rule or a new reference
            // makes the noflush transaction fail before COMMIT.
            for spec in rules {
                script.push_str(&format!("-D {spec}\n"));
            }
            script.push_str(&format!("-X {name}\n"));
        }
    }
    if let Some(next) = new {
        script.push_str(&next.create);
    }
    if !owner.nft {
        script.push_str("COMMIT\n");
    }
    Ok(script)
}

pub(super) fn ipt_listing(owner: &Receipt, text: &str) -> io::Result<Option<Vec<String>>> {
    let name = owner.name();
    let expected_hook = format!("PREROUTING -m comment --comment {name} -j {name}");
    let mut rules = Vec::new();
    let mut hook = false;
    let mut chain = false;
    let mut prerouting = false;
    let mut output = false;
    for line in text.lines().map(str::trim) {
        if let Some(policy) = line.strip_prefix("-P ") {
            let (builtin, action) = policy.split_once(' ').ok_or_else(conflict)?;
            if !matches!(action, "ACCEPT" | "DROP") {
                return Err(conflict());
            }
            match builtin {
                "PREROUTING" if !prerouting => prerouting = true,
                "OUTPUT" if !output => output = true,
                "POSTROUTING" | "INPUT" | "FORWARD" => {}
                _ => return Err(conflict()),
            }
            continue;
        }
        if let Some(declaration) = line.strip_prefix("-N ") {
            if declaration == name {
                if chain {
                    return Err(conflict());
                }
                chain = true;
            } else if declaration.contains(&name) {
                return Err(conflict());
            }
            continue;
        }
        let spec = line.strip_prefix("-A ").ok_or_else(conflict)?;
        if !spec.contains(&name) {
            continue;
        }
        // Only the literal tag can be quoted. Arbitrarily stripping quotes
        // could turn a foreign rule into a synthetic deletion command.
        let spec = if let Some((prefix, tagged)) = spec.split_once("--comment \"") {
            let (tag, rest) = tagged.split_once("\" -j ").ok_or_else(conflict)?;
            format!("{prefix}--comment {tag} -j {rest}")
        } else {
            spec.to_owned()
        };
        let Some((source, args)) = spec.split_once(' ') else {
            return Err(conflict());
        };
        if source == name {
            let (_, suffix) = args
                .split_once(" -m comment --comment ")
                .ok_or_else(conflict)?;
            let expected = format!("{name}_{} -j ", rules.len());
            let target = suffix.strip_prefix(&expected).ok_or_else(conflict)?;
            if (target != "RETURN" && !target.starts_with("TPROXY --"))
                || !spec
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b" ._-!/:".contains(&b))
            {
                return Err(conflict());
            }
            rules.push(spec);
        } else if spec == expected_hook && !hook {
            hook = true;
        } else {
            return Err(conflict());
        }
    }
    if !prerouting || !output {
        return Err(conflict());
    }
    if !chain && !hook && rules.is_empty() {
        return Ok(None);
    }
    if !chain || !hook || rules.len() != owner.count {
        return Err(conflict());
    }
    rules.push(expected_hook);
    Ok(Some(rules))
}

pub(super) fn nft_listing(owner: &Receipt, text: &str) -> io::Result<Vec<String>> {
    let name = owner.name();
    let header = format!("table {} {name} {{", owner.family());
    let identity = format!("chain owner_{name} {{");
    let mut lines = text.lines().map(str::trim).filter(|s| !s.is_empty());
    if lines.next() != Some(&header) {
        return Err(conflict());
    }
    let mut marked = false;
    let mut pre = false;
    let mut rules = Vec::new();
    while let Some(line) = lines.next() {
        if line == "}" && lines.next().is_none() && marked && pre && rules.len() == owner.count {
            return Ok(rules);
        }
        if line == identity && !marked && lines.next() == Some("}") {
            marked = true;
            continue;
        }
        if line != "chain pre {"
            || pre
            || !matches!(
                lines.next(),
                Some(
                    "type filter hook prerouting priority mangle; policy accept;"
                        | "type filter hook prerouting priority -150; policy accept;"
                )
            )
        {
            return Err(conflict());
        }
        pre = true;
        for rule in lines.by_ref() {
            if rule == "}" {
                break;
            }
            let tag = format!(" comment \"{name}_{}\"", rules.len());
            if !rule.ends_with(&tag) {
                return Err(conflict());
            }
            rules.push(rule.to_owned());
        }
    }
    Err(conflict())
}
