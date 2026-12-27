//! Bounded firewall tool invocation shared by legacy startup inventory
//! and live rule transactions. Only missing programs allow a fallback.
use std::{
    io::{self, Read, Write},
    os::fd::AsRawFd,
    process::{Child, Command, Output, Stdio},
    time::{Duration, Instant},
};

pub(crate) fn run(bin: &str, args: &[&str], input: Option<&str>) -> io::Result<Output> {
    let spawn = |path: &str| {
        Command::new(path)
            .args(args)
            .env("LC_ALL", "C")
            .stdin(if input.is_some() {
                Stdio::piped()
            } else {
                Stdio::null()
            })
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()
    };
    let child = match spawn(bin) {
        Err(e) if cfg!(target_os = "android") && e.kind() == io::ErrorKind::NotFound => {
            spawn(&format!("/system/bin/{bin}"))?
        }
        result => result?,
    };
    collect(
        child,
        input.unwrap_or_default().as_bytes(),
        Duration::from_secs(3),
    )
}

fn nonblocking(fd: &impl AsRawFd) -> io::Result<()> {
    // SAFETY: this is the parent's live end of a private child pipe. Retain
    // all flags except the blocking mode. No child descriptor is modified.
    let fd = fd.as_raw_fd();
    let flags = unsafe { libc::fcntl(fd, libc::F_GETFL) };
    if flags < 0 || unsafe { libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK) } < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

fn step(op: io::Result<usize>) -> io::Result<Option<usize>> {
    match op {
        Err(e)
            if matches!(
                e.kind(),
                io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted
            ) =>
        {
            Ok(None)
        }
        other => other.map(Some),
    }
}

fn drain(pipe: &mut Option<impl Read>, bytes: &mut Vec<u8>) -> io::Result<bool> {
    let Some(reader) = pipe else { return Ok(false) };
    let mut chunk = [0; 8192];
    match step(reader.read(&mut chunk))? {
        None => return Ok(false),
        Some(0) => *pipe = None,
        Some(n) => bytes.extend_from_slice(&chunk[..n]),
    }
    Ok(true)
}

/// The lifecycle lock covers each rule transaction. Waiting only on exit
/// would deadlock if a tool stalls while reading a large restore script, or
/// its error pipe fills. Bound all three pipes and child exit together.
fn collect(mut child: Child, mut input: &[u8], limit: Duration) -> io::Result<Output> {
    let started = Instant::now();
    let result = (|| {
        let mut out = child.stdout.take();
        let mut err = child.stderr.take();
        nonblocking(out.as_ref().ok_or(io::ErrorKind::InvalidInput)?)?;
        nonblocking(err.as_ref().ok_or(io::ErrorKind::InvalidInput)?)?;
        if let Some(writer) = &child.stdin {
            nonblocking(writer)?;
        } else if !input.is_empty() {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        let mut stdout = Vec::new();
        let mut stderr = Vec::new();
        while started.elapsed() < limit {
            let mut progress = drain(&mut out, &mut stdout)?;
            progress |= drain(&mut err, &mut stderr)?;
            if input.is_empty() {
                drop(child.stdin.take());
            } else if let Some(writer) = &mut child.stdin {
                if let Some(n) = step(writer.write(input))? {
                    if n == 0 {
                        return Err(io::ErrorKind::WriteZero.into());
                    }
                    input = &input[n..];
                    progress = true;
                }
            }
            if out.is_none() && err.is_none() && input.is_empty() {
                if let Some(status) = child.try_wait()? {
                    return Ok(Output {
                        status,
                        stdout,
                        stderr,
                    });
                }
            }
            if !progress {
                std::thread::sleep(Duration::from_millis(5));
            }
        }
        Err(io::ErrorKind::TimedOut.into())
    })();
    if result.is_err() {
        // The direct child is still unreaped. Never signal a PID from a
        // receipt or assume a failed command had no effect on kernel state.
        let _ = child.kill();
        child.wait()?;
    }
    result
}

#[cfg(test)]
#[test]
fn bounded_child_io_reaps_stalled_reader_and_drains_large_writes() {
    use std::process::{Command, Stdio};
    use std::time::Duration;
    let child = |program: &str, args: &[&str]| {
        let _fork = crate::TEST_FORK_GATE.blocking_write();
        Command::new(program)
            .args(args)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()
            .unwrap()
    };
    // Exercise backpressure on both parent and child without a firewall.
    let payload = vec![b'x'; 512 * 1024];
    let echoed = collect(child("cat", &[]), &payload, Duration::from_secs(5)).unwrap();
    assert!(echoed.status.success());
    assert_eq!(echoed.stdout, payload);
    assert!(echoed.stderr.is_empty());
    for input in [&[][..], &payload[..]] {
        let stalled = child("sleep", &["15"]);
        let pid = stalled.id();
        let error = collect(stalled, input, Duration::from_millis(60)).unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::TimedOut);
        // SAFETY: use only this fixture's child PID. WNOHANG never waits
        // for a different test case, and a null status pointer is valid.
        assert_eq!(
            unsafe { libc::waitpid(pid as libc::pid_t, std::ptr::null_mut(), libc::WNOHANG) },
            -1
        );
        assert_eq!(
            io::Error::last_os_error().raw_os_error(),
            Some(libc::ECHILD)
        );
    }
}
