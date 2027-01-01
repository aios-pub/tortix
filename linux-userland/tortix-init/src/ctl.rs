//! Control socket: a Unix datagram... no, a stream socket at `<run_dir>/init.sock`
//! speaking one line of text per command. `tortixctl` is the client.

use crate::log;
use crate::service::Manager;
use std::io::{ErrorKind, Read, Write};
use std::os::unix::net::{UnixListener, UnixStream};
use std::path::{Path, PathBuf};
use std::time::Duration;

const MAX_COMMAND: usize = 4096;

pub fn socket_path(run_dir: &Path) -> PathBuf {
    run_dir.join("init.sock")
}

/// Run directory for the client: `TORTIX_RUN_DIR` or the default.
pub fn client_run_dir() -> PathBuf {
    std::env::var("TORTIX_RUN_DIR").unwrap_or_else(|_| "/run/tortix".to_string()).into()
}

pub struct ControlServer {
    listener: UnixListener,
}

impl ControlServer {
    pub fn bind(path: &Path) -> std::io::Result<ControlServer> {
        if let Some(parent) = path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        // A socket left behind by a crashed run would make bind() fail.
        let _ = std::fs::remove_file(path);
        let listener = UnixListener::bind(path)?;
        listener.set_nonblocking(true)?;
        Ok(ControlServer { listener })
    }

    /// Answers every pending connection (one command each). Returns true when a client
    /// asked for a shutdown.
    pub fn poll(&mut self, mgr: &mut Manager) -> bool {
        let mut shutdown = false;
        loop {
            match self.listener.accept() {
                Ok((stream, _)) => {
                    if ControlServer::serve(stream, mgr) {
                        shutdown = true;
                    }
                }
                Err(e) if e.kind() == ErrorKind::WouldBlock => break,
                Err(e) => {
                    log!(log::WARN, "control socket accept: {e}");
                    break;
                }
            }
        }
        shutdown
    }

    fn serve(mut stream: UnixStream, mgr: &mut Manager) -> bool {
        let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
        let _ = stream.set_write_timeout(Some(Duration::from_secs(2)));
        let mut buf = Vec::new();
        let mut chunk = [0u8; 512];
        loop {
            match stream.read(&mut chunk) {
                Ok(0) => break,
                Ok(n) => {
                    buf.extend_from_slice(&chunk[..n]);
                    if buf.len() > MAX_COMMAND || buf.contains(&b'\n') {
                        break;
                    }
                }
                Err(e) => {
                    if !matches!(e.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut | ErrorKind::Interrupted) {
                        log!(log::WARN, "control socket read: {e}");
                    }
                    break;
                }
            }
        }
        let cmd = String::from_utf8_lossy(&buf).trim().to_string();
        let (reply, halt) = mgr.control(&cmd);
        let _ = stream.write_all(reply.as_bytes());
        if !reply.ends_with('\n') {
            let _ = stream.write_all(b"\n");
        }
        log!(
            log::INFO,
            "ctl {:?} -> {}",
            cmd,
            reply.lines().next().unwrap_or("")
        );
        halt
    }
}

/// Client side: sends `args` joined by spaces and prints the reply.
/// Exit codes: 0 ok, 1 the manager reported an error, 2 I/O failure, 3 tortix is not running.
pub fn client(run_dir: &Path, args: &[String]) -> i32 {
    let path = socket_path(run_dir);
    let mut stream = match UnixStream::connect(&path) {
        Ok(s) => s,
        Err(e) if e.kind() == ErrorKind::NotFound => {
            eprintln!(
                "tortixctl: tortix is not running (no control socket at {})",
                path.display()
            );
            return 3;
        }
        Err(e) => {
            eprintln!("tortixctl: cannot connect to {}: {e}", path.display());
            return 3;
        }
    };
    let cmd = args.join(" ");
    if stream.write_all(cmd.as_bytes()).is_err() || stream.write_all(b"\n").is_err() {
        eprintln!("tortixctl: cannot send command");
        return 2;
    }
    if stream.shutdown(std::net::Shutdown::Write).is_err() {
        eprintln!("tortixctl: cannot close the sending side");
        return 2;
    }
    let mut out = String::new();
    if stream.read_to_string(&mut out).is_err() {
        eprintln!("tortixctl: connection closed before a full reply");
        return 2;
    }
    print!("{out}");
    if out.starts_with("error:") {
        1
    } else {
        0
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::ServiceCfg;

    fn tmp_run_dir(tag: &str) -> PathBuf {
        // macOS limits sun_path to 104 bytes, so keep the path short and flat.
        let p = std::env::temp_dir().join(format!("ai-{}-{}", tag, std::process::id() % 100000));
        let _ = std::fs::create_dir_all(&p);
        p
    }

    fn sleeper() -> ServiceCfg {
        toml::from_str("name = \"sleeper\"\ncommand = \"sleep 30\"\n").unwrap()
    }

    /// Connects from a thread, writes `cmd`, waits for the reply while the caller's
    /// server polls. Returns the reply and whether a shutdown was requested.
    fn roundtrip(server: &mut ControlServer, mgr: &mut Manager, run_dir: &Path, cmd: &str) -> (String, bool) {
        let dir = run_dir.to_path_buf();
        let cmd = cmd.to_string();
        let worker = std::thread::spawn(move || {
            let mut s = UnixStream::connect(socket_path(&dir)).unwrap();
            s.write_all(cmd.as_bytes()).unwrap();
            s.write_all(b"\n").unwrap();
            s.shutdown(std::net::Shutdown::Write).unwrap();
            let mut out = String::new();
            s.read_to_string(&mut out).unwrap();
            out
        });
        let mut halt = false;
        for _ in 0..400 {
            halt |= server.poll(mgr);
            if worker.is_finished() {
                break;
            }
            std::thread::sleep(Duration::from_millis(5));
        }
        (worker.join().unwrap(), halt)
    }

    #[test]
    fn server_answers_commands() {
        let run_dir = tmp_run_dir("ctl");
        let mut mgr = Manager::new(run_dir.clone(), vec![(String::from("PATH"), String::from("/usr/bin:/bin"))]);
        mgr.add(sleeper());
        let mut server = ControlServer::bind(&socket_path(&run_dir)).unwrap();

        let (reply, halt) = roundtrip(&mut server, &mut mgr, &run_dir, "ping");
        assert_eq!(reply, "pong\n");
        assert!(!halt);

        let (reply, _) = roundtrip(&mut server, &mut mgr, &run_dir, "start sleeper");
        assert!(reply.contains("started sleeper"), "{reply}");
        assert!(mgr.is_running("sleeper"));

        let (reply, _) = roundtrip(&mut server, &mut mgr, &run_dir, "status");
        assert!(reply.starts_with("session stopped\n"), "{reply}");
        assert!(reply.contains("sleeper running"), "{reply}");

        let (reply, _) = roundtrip(&mut server, &mut mgr, &run_dir, "bogus");
        assert!(reply.starts_with("error:"), "{reply}");

        let (reply, halt) = roundtrip(&mut server, &mut mgr, &run_dir, "shutdown");
        assert_eq!(reply, "shutting down\n");
        assert!(halt, "shutdown must be reported to the main loop");
        mgr.shutdown_all();
        let _ = std::fs::remove_dir_all(&run_dir);
    }

    #[test]
    fn client_talks_to_server() {
        let run_dir = tmp_run_dir("client");
        let mut mgr = Manager::new(run_dir.clone(), vec![]);
        let mut server = ControlServer::bind(&socket_path(&run_dir)).unwrap();
        let dir = run_dir.clone();
        let worker = std::thread::spawn(move || client(&dir, &["status".to_string()]));
        for _ in 0..400 {
            server.poll(&mut mgr);
            if worker.is_finished() {
                break;
            }
            std::thread::sleep(Duration::from_millis(5));
        }
        assert_eq!(worker.join().unwrap(), 0);
        let _ = std::fs::remove_dir_all(&run_dir);
    }

    #[test]
    fn client_reports_not_running() {
        let run_dir = tmp_run_dir("nope");
        let code = client(&run_dir, &["status".to_string()]);
        let _ = std::fs::remove_dir_all(&run_dir);
        assert_eq!(code, 3);
    }
}
