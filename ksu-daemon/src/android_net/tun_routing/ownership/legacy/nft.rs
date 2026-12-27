//! Read-only nf_tables inventory. KSU's PATH may have no nft binary at
//! all. Missing tools and invalid requests are never absence evidence.
//! Only NFT_MSG_GETTABLE / NFT_MSG_GETRULE are emitted. In particular no
//! create/delete test, no GETRULE_RESET and no dependency on a guest shell.

use super::{ambiguous, occupied};
use netlink_packet_core::{
    NetlinkBuffer, NlasIterator, NLM_F_DUMP, NLM_F_DUMP_FILTERED, NLM_F_DUMP_INTR, NLM_F_MULTIPART,
    NLM_F_REQUEST,
};
use netlink_sys::{protocols::NETLINK_NETFILTER, Socket, SocketAddr};
use std::io;
use std::time::{Duration, Instant};

// linux/netfilter/nfnetlink.h + nf_tables.h. A zeroed nfgenmsg means
// NFPROTO_UNSPEC (all families), version 0, no resource selector.
const NFT: u16 = 10 << 8;
const GET_TABLE: u16 = NFT | 1;
const GET_RULE: u16 = NFT | 7;
const NLMSG_ERROR: u16 = 2;
const NLMSG_DONE: u16 = 3;

fn unsupported(errno: i32) -> bool {
    matches!(errno, libc::EPROTONOSUPPORT | libc::EOPNOTSUPP)
}

pub(super) fn check(mark: u32) -> io::Result<()> {
    let mut socket = match Socket::new(NETLINK_NETFILTER) {
        Ok(socket) => socket,
        Err(err) if err.raw_os_error().is_some_and(unsupported) => return Ok(()),
        Err(err) => return Err(err),
    };
    socket.bind_auto()?;
    socket.connect(&SocketAddr::new(0, 0))?;
    let sock = socket2::SockRef::from(&socket);
    let timeout = Duration::from_secs(2);
    sock.set_read_timeout(Some(timeout))?;
    sock.set_write_timeout(Some(timeout))?;
    let started = Instant::now();
    for query in [GET_TABLE, GET_RULE] {
        let mut dump = Dump {
            query,
            mark,
            any: false,
        };
        let request = dump.request();
        if socket.send(&request, 0)? != request.len() {
            return Err(ambiguous());
        }
        loop {
            if started.elapsed() >= timeout {
                return Err(io::ErrorKind::TimedOut.into());
            }
            let (bytes, sender) = socket.recv_from_full()?;
            if sender.port_number() != 0 {
                return Err(ambiguous());
            }
            if dump.complete(&bytes)? {
                break;
            }
        }
        if !dump.any {
            // An empty confirmed table dump cannot contain rules.
            break;
        }
    }
    Ok(())
}

struct Dump {
    query: u16,
    mark: u32,
    any: bool,
}

impl Dump {
    fn request(&self) -> [u8; 20] {
        let mut request = [0; 20];
        let mut header = NetlinkBuffer::new(&mut request[..]);
        header.set_length(20);
        header.set_message_type(self.query);
        header.set_sequence_number(self.query.into());
        header.set_flags(NLM_F_REQUEST | NLM_F_DUMP);
        request
    }

    fn complete(&mut self, mut bytes: &[u8]) -> io::Result<bool> {
        if bytes.is_empty() {
            return Err(ambiguous());
        }
        while !bytes.is_empty() {
            let msg = NetlinkBuffer::new_checked(bytes).map_err(|_| ambiguous())?;
            if msg.sequence_number() != u32::from(self.query)
                || msg.flags() & (NLM_F_DUMP_INTR | NLM_F_DUMP_FILTERED) != 0
            {
                return Err(ambiguous());
            }
            let payload = msg.payload();
            let size = (msg.length() as usize + 3) & !3;
            bytes = bytes.get(size..).ok_or_else(ambiguous)?;
            match msg.message_type() {
                NLMSG_DONE if bytes.is_empty() && payload == [0; 4] => return Ok(true),
                NLMSG_ERROR if bytes.is_empty() && !self.any && self.query == GET_TABLE => {
                    // Require an echoed header matching this exact request.
                    // EPERM, EINVAL and an unsupported second dump are ambiguous.
                    if payload.get(4..20) != Some(&self.request()[..16]) {
                        return Err(ambiguous());
                    }
                    let code = i32::from_ne_bytes(payload[..4].try_into().unwrap());
                    if code.checked_neg().is_some_and(unsupported) {
                        return Ok(true);
                    }
                    return Err(ambiguous());
                }
                reply if reply == self.query - 1 && msg.flags() & NLM_F_MULTIPART != 0 => {
                    if payload.len() < 4 || payload[1] != 0 {
                        return Err(ambiguous());
                    }
                    let attrs = &payload[4..];
                    // NFTA_TABLE_NAME / NFTA_RULE_TABLE are both attribute 1.
                    if string(attrs, 1)?.contains("meowz_tproxy") {
                        return Err(occupied());
                    }
                    if self.query == GET_RULE {
                        check_rule(attrs, self.mark)?;
                    }
                    self.any = true;
                }
                _ => return Err(ambiguous()),
            }
        }
        Ok(false)
    }
}

fn optional(data: &[u8], kind: u16) -> io::Result<Option<&[u8]>> {
    let mut result = None;
    for attr in NlasIterator::new(data) {
        let attr = attr.map_err(|_| ambiguous())?;
        let end = usize::from(attr.length());
        if attr.kind() == kind && result.replace(&attr.into_inner()[4..end]).is_some() {
            return Err(ambiguous());
        }
    }
    Ok(result)
}

fn attribute(data: &[u8], kind: u16) -> io::Result<&[u8]> {
    optional(data, kind)?.ok_or_else(ambiguous)
}

fn string(data: &[u8], kind: u16) -> io::Result<&str> {
    let value = std::ffi::CStr::from_bytes_with_nul(attribute(data, kind)?)
        .map_err(|_| ambiguous())?
        .to_str()
        .map_err(|_| ambiguous())?;
    if value.is_empty() {
        return Err(ambiguous());
    }
    Ok(value)
}

// NFT_REG_1..4 alias every fourth register in NFT_REG32_00..15. Match
// operands on that register, not arbitrary IPs, UIDs or ports in the rule.
fn register(raw: &[u8]) -> io::Result<usize> {
    match u32::from_be_bytes(raw.try_into().map_err(|_| ambiguous())?) {
        r @ 1..=4 => Ok(((r - 1) * 4) as usize),
        r @ 8..=23 => Ok((r - 8) as usize),
        _ => Err(ambiguous()),
    }
}

fn literal(params: &[u8], key: u16) -> io::Result<Option<u32>> {
    // NFTA_DATA_VALUE with the native u32 representation of skb->mark.
    let data = attribute(attribute(params, key)?, 1)?;
    Ok(data.try_into().ok().map(u32::from_ne_bytes))
}

#[derive(Clone, Copy, Default)]
struct MarkOperand {
    from_mark: bool,
    masked: bool,
    assigns_bit: bool,
}

fn check_rule(attrs: &[u8], mark: u32) -> io::Result<()> {
    // Old MZ uses dedicated tables. Also reject a conflicting foreign
    // meta mark match/set with a literal from cmp, immediate or bitwise.
    if string(attrs, 2)?.contains("MZ_TP") {
        return Err(occupied());
    }
    let mut regs = [MarkOperand::default(); 16];
    // Also keep accepting the legacy network-order literal encoding.
    let uses_bit = |value: u32| value & mark != 0 || value == mark.to_be();
    for expr in NlasIterator::new(attribute(attrs, 4)?) {
        let expr = expr.map_err(|_| ambiguous())?;
        if expr.kind() != 1 {
            return Err(ambiguous());
        }
        let name = string(expr.value(), 1)?;
        match name {
            "meta" => {
                let params = attribute(expr.value(), 2)?;
                let from_mark = attribute(params, 2)? == 3u32.to_be_bytes(); // NFT_META_MARK
                if let Some(dest) = optional(params, 1)? {
                    regs[register(dest)?] = MarkOperand {
                        from_mark,
                        ..Default::default()
                    };
                } else if from_mark && regs[register(attribute(params, 3)?)?].assigns_bit {
                    return Err(occupied());
                }
            }
            "immediate" => {
                let params = attribute(expr.value(), 2)?;
                let dest = attribute(params, 1)?;
                if dest != [0; 4] {
                    // NFT_REG_VERDICT does not carry data.
                    regs[register(dest)?] = MarkOperand {
                        assigns_bit: literal(params, 2)?.is_some_and(uses_bit),
                        ..Default::default()
                    };
                }
            }
            "cmp" => {
                let params = attribute(expr.value(), 2)?;
                let source = regs[register(attribute(params, 1)?)?];
                if source.from_mark
                    && (source.masked || uses_bit(literal(params, 3)?.ok_or_else(ambiguous)?))
                {
                    return Err(occupied());
                }
            }
            "bitwise" => {
                // nft computes (source & mask) XOR value. A comparison
                // against zero may still select our bit. A store that
                // preserves it while changing netd bits must stay legal.
                let params = attribute(expr.value(), 2)?;
                let source = regs[register(attribute(params, 1)?)?];
                let dest = register(attribute(params, 2)?)?;
                let (Some(mask), Some(xor)) = (literal(params, 4)?, literal(params, 5)?) else {
                    if source.from_mark {
                        return Err(ambiguous());
                    }
                    regs[dest] = MarkOperand::default();
                    continue;
                };
                regs[dest] = MarkOperand {
                    from_mark: source.from_mark,
                    masked: source.masked || (mask != u32::MAX && uses_bit(mask)) || uses_bit(xor),
                    assigns_bit: source.assigns_bit || mask & mark == 0 || uses_bit(xor),
                };
            }
            _ => (),
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn dump(query: u16) -> Dump {
        Dump {
            query,
            mark: 0x200000,
            any: false,
        }
    }

    // Build wire messages directly from UAPI layout (not the production
    // decoder) so neither nft nor a privileged netfilter socket is needed.
    fn frame(kind: u16, flags: u16, seq: u16, payload: &[u8]) -> Vec<u8> {
        let mut raw = ((16 + payload.len()) as u32).to_ne_bytes().to_vec();
        raw.extend(kind.to_ne_bytes());
        raw.extend(flags.to_ne_bytes());
        raw.extend(u32::from(seq).to_ne_bytes());
        raw.extend([0; 4]);
        raw.extend(payload);
        raw
    }

    fn nla(kind: u16, bytes: &[u8]) -> Vec<u8> {
        let mut raw = ((bytes.len() + 4) as u16).to_ne_bytes().to_vec();
        raw.extend(kind.to_ne_bytes());
        raw.extend(bytes);
        raw.resize((raw.len() + 3) & !3, 0);
        raw
    }

    fn table(family: u8, name: &[u8]) -> Vec<u8> {
        let payload = [vec![family, 0, 0, 1], nla(1, name)].concat();
        frame(NFT, NLM_F_MULTIPART, GET_TABLE, &payload)
    }

    #[test]
    fn table_inventory_requires_complete_unfiltered_acknowledgement() {
        let query = dump(GET_TABLE).request();
        assert_eq!(
            query,
            frame(GET_TABLE, NLM_F_REQUEST | NLM_F_DUMP, GET_TABLE, &[0; 4]).as_slice()
        );
        let mut probe = dump(GET_TABLE);
        let done = frame(NLMSG_DONE, NLM_F_MULTIPART, GET_TABLE, &[0; 4]);
        assert!(dump(GET_TABLE).complete(&done).unwrap());
        assert!(!probe.complete(&table(2, b"foreign\0")).unwrap());
        assert!(probe.complete(&done).unwrap());
        for invalid in [
            table(2, b"meowz_tproxy4_42_3\0"),
            table(10, b"meowz_tproxy6_probe_42_2\0"),
            table(1, b"meowz_tproxy\0"),
            table(1, b"missing terminator"),
            table(1, b"two\0names\0"),
            table(1, b"\0"),
            frame(NLMSG_DONE, NLM_F_DUMP_INTR, GET_TABLE, &[0; 4]),
            frame(NLMSG_DONE, NLM_F_DUMP_FILTERED, GET_TABLE, &[0; 4]),
            frame(NLMSG_DONE, 0, GET_RULE, &[0; 4]),
            frame(NLMSG_DONE, 0, GET_TABLE, &(-libc::EPERM).to_ne_bytes()),
            done[..19].to_vec(),
            [done.clone(), table(2, b"other\0")].concat(),
        ] {
            assert!(dump(GET_TABLE).complete(&invalid).is_err());
        }
    }

    #[test]
    fn distinguish_explicit_kernel_unsupported_from_denial_and_partial_results() {
        let error = |errno: i32, query: u16| {
            let payload = [
                (-errno).to_ne_bytes().to_vec(),
                dump(query).request().to_vec(),
            ]
            .concat();
            frame(NLMSG_ERROR, 0, GET_TABLE, &payload)
        };
        for code in [libc::EOPNOTSUPP, libc::EPROTONOSUPPORT] {
            assert!(dump(GET_TABLE).complete(&error(code, GET_TABLE)).unwrap());
            assert!(dump(GET_TABLE).complete(&error(code, GET_RULE)).is_err());
            let mut partial = dump(GET_TABLE);
            assert!(!partial.complete(&table(10, b"other\0")).unwrap());
            assert!(partial.complete(&error(code, GET_TABLE)).is_err());
        }
        for code in [
            libc::EPERM,
            libc::EACCES,
            libc::ETIMEDOUT,
            libc::EINVAL,
            libc::EINTR,
            0,
        ] {
            assert!(dump(GET_TABLE).complete(&error(code, GET_TABLE)).is_err());
        }
    }

    fn expr(name: &[u8], value: &[Vec<u8>]) -> Vec<u8> {
        nla(
            0x8001,
            &[nla(1, name), nla(0x8002, &value.concat())].concat(),
        )
    }

    fn rule_frame(exprs: &[Vec<u8>]) -> Vec<u8> {
        let attrs = [
            vec![10, 0, 0, 5],
            nla(1, b"other\0"),
            nla(2, b"OUTPUT\0"),
            nla(0x8004, &exprs.concat()),
        ]
        .concat();
        frame(NFT | 6, NLM_F_MULTIPART, GET_RULE, &attrs)
    }

    fn num(kind: u16, value: u32) -> Vec<u8> {
        nla(kind, &value.to_be_bytes())
    }

    #[test]
    fn detect_nft_mark_literals_only_in_a_rule_using_meta_mark() {
        let rule = |key: u32, mark: [u8; 4]| {
            let meta = expr(b"meta\0", &[num(1, 1), num(2, key)]);
            let cmp = expr(b"cmp\0", &[num(1, 8), nla(0x8003, &nla(1, &mark))]);
            rule_frame(&[meta, cmp])
        };
        for mark in [0x200000u32.to_ne_bytes(), 0x200000u32.to_be_bytes()] {
            assert_eq!(
                dump(GET_RULE).complete(&rule(3, mark)).unwrap_err().kind(),
                io::ErrorKind::AlreadyExists
            );
            assert!(!dump(GET_RULE).complete(&rule(2, mark)).unwrap());
        }
        assert!(!dump(GET_RULE)
            .complete(&rule(3, 0x100000u32.to_ne_bytes()))
            .unwrap());
    }

    #[test]
    fn nft_combined_mark_masks_distinguish_compare_clear_and_netd_update() {
        let data = |field: u16, val: u32| nla(0x8000 | field, &nla(1, &val.to_ne_bytes()));
        let load = || expr(b"meta\0", &[num(1, 1), num(2, 3)]);
        let write = || expr(b"meta\0", &[num(2, 3), num(3, 9)]);
        let bitwise = |mask, xor| {
            expr(
                b"bitwise\0",
                &[num(1, 8), num(2, 9), num(3, 4), data(4, mask), data(5, xor)],
            )
        };
        let compare = |reg, value| expr(b"cmp\0", &[num(1, reg), data(3, value)]);
        let literal = |reg, value| expr(b"immediate\0", &[num(1, reg), data(2, value)]);
        for rule in [
            vec![load(), bitwise(0x300000, 0), compare(9, 0)],
            vec![load(), bitwise(!0x300000, 0), write()],
            vec![load(), bitwise(u32::MAX, 0x300000), write()],
            vec![literal(9, 0x200001), write()],
            vec![load(), compare(8, 0x200001)],
        ] {
            assert_eq!(
                dump(GET_RULE)
                    .complete(&rule_frame(&rule))
                    .unwrap_err()
                    .kind(),
                io::ErrorKind::AlreadyExists
            );
        }
        for rule in [
            vec![load(), bitwise(!0x40000, 0x40000), write()],
            vec![load(), bitwise(0xfffff, 0), compare(9, 0)],
            vec![load(), compare(9, 0x200000)],
            vec![literal(8, 0x200000), literal(9, 1), write()],
        ] {
            assert!(!dump(GET_RULE).complete(&rule_frame(&rule)).unwrap());
        }
    }
}
