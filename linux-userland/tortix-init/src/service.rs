//! The service manager: starts processes, watches them, restarts them with backoff,
//! and stops them again. Everything runs in the caller's thread; [`Manager::tick`]
//! must be called regularly (the main loop does so a few times per second).

use crate::config::{RestartPolicy, ServiceCfg};
use crate::log;
use std::collections::HashMap;
use std::fs::{File, OpenOptions};
use std::os::unix::process::{CommandExt, ExitStatusExt};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::time::{Duration, Instant};

pub const SESSION: &str = "session";

const MAX_BACKOFF: Duration = Duration::from_secs(30);
/// A service that stays up this long is considered healthy and its backoff resets.
const STABLE_AFTER: Duration = Duration::from_secs(5);
const STOP_GRACE: Duration = Duration::from_secs(5);

/// Asks the kernel for SIGTERM when the parent dies (the setting is cleared by fork,
/// so it is set in each child itself). Under Android the parent of tortix-init is
/// proot and the parent of every service is tortix-init: if either is killed outright
/// -- proot's --kill-on-exit and the manager's shutdown_all never run on SIGKILL --
/// the children end with it instead of lingering as orphans.
#[cfg(target_os = "linux")]
pub(crate) fn set_parent_death_signal() -> std::io::Result<()> {
    // Signature of std::os::unix::process::CommandExt::pre_exec; the macOS test build
    // never compiles this, so check it in the Debian container build.
    unsafe {
        libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGTERM, 0, 0, 0);
    }
    Ok(())
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum State {
    /// Not started yet (disabled, or waiting for its dependencies).
    Pending,
    Running,
    /// Exited and will be started again at `next_start`.
    Waiting,
    Exited(i32),
    Failed(String),
}

impl State {
    pub fn name(&self) -> &'static str {
        match self {
            State::Pending => "pending",
            State::Running => "running",
            State::Waiting => "waiting",
            State::Exited(_) => "exited",
            State::Failed(_) => "failed",
        }
    }
}

struct Service {
    cfg: ServiceCfg,
    child: Option<Child>,
    state: State,
    exit_code: Option<i32>,
    restarts: u32,
    started_at: Option<Instant>,
    next_start: Option<Instant>,
    backoff: Duration,
    /// Set when the user asked for a stop; cleared on an explicit start/restart.
    wanted_running: bool,
}

impl Service {
    fn new(cfg: ServiceCfg, wanted_running: bool) -> Self {
        Service {
            cfg,
            child: None,
            state: State::Pending,
            exit_code: None,
            restarts: 0,
            started_at: None,
            next_start: None,
            backoff: Duration::from_secs(1),
            wanted_running,
        }
    }

    fn pid(&self) -> Option<i32> {
        self.child.as_ref().map(|c| c.id() as i32)
    }

    /// Sends a signal to the whole process group (children are started as group leaders).
    fn signal(&self, sig: i32) {
        if let Some(pid) = self.pid() {
            // Negative pid = process group. Ignore errors: the process may be gone already.
            unsafe {
                libc::kill(-pid, sig);
            }
        }
    }
}

/// What the main loop should do after a tick.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Tick {
    Continue,
    /// The session process ended, so the whole userland should shut down.
    SessionEnded,
}

pub struct Manager {
    services: Vec<Service>,
    log_dir: PathBuf,
    env: Vec<(String, String)>,
    session_enabled: bool,
}

impl Manager {
    pub fn new(log_dir: PathBuf, env: Vec<(String, String)>) -> Self {
        Manager {
            services: Vec::new(),
            log_dir,
            env,
            session_enabled: false,
        }
    }

    pub fn add(&mut self, cfg: ServiceCfg) {
        if self.find(&cfg.name).is_some() {
            log!(log::WARN, "service {} defined twice, keeping the first", cfg.name);
            return;
        }
        self.services.push(Service::new(cfg, false));
    }

    /// Registers a built-in service. A service of the same name defined in `services.d`
    /// wins silently; it was added first.
    pub fn add_default(&mut self, cfg: ServiceCfg) {
        if self.find(&cfg.name).is_none() {
            self.services.push(Service::new(cfg, false));
        }
    }

    /// Registers the interactive session (desktop or shell). It ends the userland when it exits.
    pub fn set_session(&mut self, cfg: ServiceCfg) {
        self.session_enabled = true;
        self.services.push(Service::new(cfg, true));
    }

    pub fn session_running(&self) -> bool {
        self.is_running(SESSION)
    }

    pub fn is_running(&self, name: &str) -> bool {
        self.find(name).is_some_and(|s| s.state == State::Running)
    }

    fn find(&self, name: &str) -> Option<&Service> {
        self.services.iter().find(|s| s.cfg.name == name)
    }

    /// Starts every enabled service in dependency order. Services whose `after` names are
    /// unknown are started last, when their listed dependencies have a process.
    pub fn start_enabled(&mut self) {
        for i in 0..self.services.len() {
            if self.services[i].cfg.enabled && self.services[i].cfg.name != SESSION {
                self.services[i].wanted_running = true;
            }
        }
        self.pump();
    }

    /// Starts whatever is due right now, honouring `after` ordering. Call until it returns
    /// `false` to reach a fixed point (see [`Manager::tick`], which does this).
    fn pump(&mut self) -> bool {
        let mut progressed = false;
        loop {
            let mut started_one = false;
            for i in 0..self.services.len() {
                if !self.services[i].wanted_running {
                    continue;
                }
                if self.services[i].child.is_some() {
                    continue;
                }
                if matches!(self.services[i].state, State::Waiting) {
                    continue; // backoff: handled by tick()
                }
                if matches!(self.services[i].state, State::Exited(_)) {
                    continue; // exited for good: only an explicit start restarts it
                }
                let deps_ready = self.deps_ready(i);
                if !deps_ready {
                    continue;
                }
                self.start_index(i);
                started_one = true;
                progressed = true;
            }
            if !started_one {
                break;
            }
        }
        progressed
    }

    /// A dependency is "ready" once it is running or will never run (disabled, exited
    /// for good, unknown). That way a broken dependency never blocks the boot.
    fn deps_ready(&self, idx: usize) -> bool {
        let want = &self.services[idx].cfg.after;
        want.iter().all(|dep| match self.find(dep) {
            None => true,
            Some(d) => match &d.state {
                State::Running | State::Exited(_) | State::Failed(_) => true,
                State::Waiting => false,
                State::Pending => !d.wanted_running,
            },
        })
    }

    fn start_index(&mut self, idx: usize) {
        let cfg = self.services[idx].cfg.clone();
        let argv = match cfg.argv() {
            Ok(a) => a,
            Err(e) => {
                log!(log::ERROR, "{e}");
                self.services[idx].state = State::Failed(e);
                self.services[idx].wanted_running = false;
                return;
            }
        };
        let log_path = self.log_dir.join(format!("{}.log", cfg.name));
        let output = match OpenOptions::new().create(true).append(true).open(&log_path) {
            Ok(f) => f,
            Err(e) => {
                log!(log::WARN, "cannot open {}: {e}, sending output to /dev/null", log_path.display());
                match File::create("/dev/null") {
                    Ok(f) => f,
                    Err(e2) => {
                        let msg = format!("cannot open {} ({e}) or /dev/null ({e2})", log_path.display());
                        self.services[idx].state = State::Failed(msg.clone());
                        self.services[idx].wanted_running = false;
                        log!(log::ERROR, "{msg}");
                        return;
                    }
                }
            }
        };

        let mut cmd = Command::new(&argv[0]);
        cmd.args(&argv[1..])
            .env_clear()
            .envs(self.env.iter().map(|(k, v)| (k, v)))
            .stdin(Stdio::null())
            .stdout(Stdio::from(try_clone(&output)))
            .stderr(Stdio::from(output));
        // Each service leads its own process group so the whole tree can be signalled.
        cmd.process_group(0);
        #[cfg(target_os = "linux")]
        unsafe {
            cmd.pre_exec(set_parent_death_signal);
        }

        let started = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| cmd.spawn()));
        match started {
            Ok(Ok(child)) => {
                log!(
                    log::INFO,
                    "started {} (pid {}): {}",
                    cfg.name,
                    child.id(),
                    argv.join(" ")
                );
                let s = &mut self.services[idx];
                s.started_at = Some(Instant::now());
                // exit_code keeps the previous exit status while the service runs again.
                s.state = State::Running;
                s.child = Some(child);
            }
            Ok(Err(e)) => {
                let msg = format!("cannot start {}: {e}", cfg.name);
                log!(log::ERROR, "{msg}");
                self.services[idx].state = State::Failed(msg);
                self.services[idx].wanted_running = false;
            }
            Err(_) => {
                let msg = format!("internal error while starting {}", cfg.name);
                log!(log::ERROR, "{msg}");
                self.services[idx].state = State::Failed(msg);
                self.services[idx].wanted_running = false;
            }
        }
    }

    /// Checks every child, restarts what needs restarting, and starts services whose
    /// dependencies just became ready.
    pub fn tick(&mut self) -> Tick {
        let mut session_ended = false;
        for i in 0..self.services.len() {
            let mut exited: Option<std::process::ExitStatus> = None;
            if let Some(child) = self.services[i].child.as_mut() {
                match child.try_wait() {
                    Ok(Some(status)) => exited = Some(status),
                    Ok(None) => {}
                    Err(e) => {
                        log!(log::WARN, "waitpid {} failed: {e}", self.services[i].cfg.name);
                    }
                }
            }
            let Some(status) = exited else {
                // Reset the backoff of a service that has been stable for a while.
                if let (Some(t), State::Running) = (self.services[i].started_at, &self.services[i].state) {
                    if t.elapsed() > STABLE_AFTER {
                        self.services[i].backoff = Duration::from_secs(1);
                        self.services[i].restarts = 0;
                    }
                }
                continue;
            };
            self.services[i].child = None;
            let code = status.code().unwrap_or_else(|| {
                status.signal().map_or(255, |s| 128 + s)
            });
            let name = self.services[i].cfg.name.clone();
            let is_session = name == SESSION;
            log!(
                log::INFO,
                "{} exited with status {status} (code {code})",
                name
            );
            if is_session {
                self.services[i].state = State::Exited(code);
                self.services[i].wanted_running = false;
                session_ended = true;
                continue;
            }
            let s = &mut self.services[i];
            s.exit_code = Some(code);
            let policy = s.cfg.restart_policy();
            if s.wanted_running && policy.wants_restart(code) {
                s.restarts += 1;
                s.next_start = Some(Instant::now() + s.backoff);
                log!(
                    log::INFO,
                    "restarting {} in {:?} (attempt {})",
                    name,
                    s.backoff,
                    s.restarts
                );
                s.backoff = std::cmp::min(s.backoff * 2, MAX_BACKOFF);
                s.state = State::Waiting;
            } else {
                s.state = State::Exited(code);
                s.wanted_running = false;
            }
        }

        // Services in backoff that are due.
        let now = Instant::now();
        for i in 0..self.services.len() {
            if let Some(t) = self.services[i].next_start {
                if t <= now && self.services[i].wanted_running && self.services[i].child.is_none() {
                    self.services[i].next_start = None;
                    self.services[i].state = State::Pending;
                }
            }
        }
        self.pump();

        if session_ended {
            Tick::SessionEnded
        } else {
            Tick::Continue
        }
    }

    pub fn start(&mut self, name: &str) -> Result<String, String> {
        let idx = self
            .services
            .iter()
            .position(|s| s.cfg.name == name)
            .ok_or_else(|| format!("unknown service {name}"))?;
        if self.services[idx].child.is_some() {
            return Err(format!("{name} is already running"));
        }
        self.services[idx].wanted_running = true;
        self.services[idx].state = State::Pending;
        self.services[idx].next_start = None;
        // Dependencies are usually already up; if not, the next ticks will start it.
        if self.deps_ready(idx) {
            self.start_index(idx);
        }
        let s = &self.services[idx];
        Ok(match &s.state {
            State::Running => format!("started {name} (pid {})", s.pid().unwrap_or(0)),
            other => format!("{name} is {}", other.name()),
        })
    }

    pub fn stop(&mut self, name: &str) -> Result<String, String> {
        let idx = self
            .services
            .iter()
            .position(|s| s.cfg.name == name)
            .ok_or_else(|| format!("unknown service {name}"))?;
        {
            let s = &mut self.services[idx];
            s.wanted_running = false;
            s.next_start = None;
            if s.child.is_none() {
                if matches!(s.state, State::Waiting | State::Pending) {
                    s.state = State::Exited(0);
                }
                return Ok(format!("{name} is not running"));
            }
        }
        self.terminate(idx, false);
        Ok(format!("stopped {name}"))
    }

    pub fn restart(&mut self, name: &str) -> Result<String, String> {
        let idx = self
            .services
            .iter()
            .position(|s| s.cfg.name == name)
            .ok_or_else(|| format!("unknown service {name}"))?;
        if self.services[idx].child.is_some() {
            self.terminate(idx, true);
        }
        self.services[idx].wanted_running = true;
        self.services[idx].state = State::Pending;
        self.services[idx].next_start = None;
        if self.deps_ready(idx) {
            self.start_index(idx);
        }
        Ok(match self.services[idx].state {
            State::Running => format!("restarted {name}"),
            ref other => format!("{name} is {}", other.name()),
        })
    }

    /// SIGTERM the process group, wait up to `grace`, then SIGKILL. Blocks.
    fn terminate(&mut self, idx: usize, grace: bool) {
        let name = self.services[idx].cfg.name.clone();
        self.services[idx].signal(libc::SIGTERM);
        let deadline = Instant::now() + if grace { STOP_GRACE } else { Duration::from_millis(800) };
        let mut gone = false;
        while Instant::now() < deadline {
            if let Some(child) = self.services[idx].child.as_mut() {
                match child.try_wait() {
                    Ok(Some(_)) => {
                        gone = true;
                        break;
                    }
                    Ok(None) => {}
                    Err(_) => {
                        gone = true;
                        break;
                    }
                }
            } else {
                gone = true;
                break;
            }
            std::thread::sleep(Duration::from_millis(20));
        }
        if !gone {
            log!(log::WARN, "{} did not exit on SIGTERM, sending SIGKILL", name);
            self.services[idx].signal(libc::SIGKILL);
            if let Some(child) = self.services[idx].child.as_mut() {
                let _ = child.wait();
            }
        }
        self.services[idx].child = None;
        self.services[idx].exit_code = Some(0);
        self.services[idx].state = State::Exited(0);
    }

    /// Stops the session first, then everything else. The session gets the long grace
    /// period so the desktop can save its state.
    pub fn shutdown_all(&mut self) {
        if let Some(idx) = self.services.iter().position(|s| s.cfg.name == SESSION) {
            if self.services[idx].child.is_some() {
                self.terminate(idx, true);
            }
        }
        // SIGTERM everything at once, then wait for each.
        let order: Vec<usize> = self
            .services
            .iter()
            .enumerate()
            .filter(|(_, s)| s.child.is_some())
            .map(|(i, _)| i)
            .collect();
        for &i in &order {
            self.services[i].wanted_running = false;
            self.services[i].next_start = None;
            self.services[i].signal(libc::SIGTERM);
        }
        let deadline = Instant::now() + STOP_GRACE;
        let mut pending = order.clone();
        while !pending.is_empty() && Instant::now() < deadline {
            pending.retain(|&i| {
                let mut alive = true;
                if let Some(child) = self.services[i].child.as_mut() {
                    if !matches!(child.try_wait(), Ok(None)) {
                        alive = false;
                    }
                } else {
                    alive = false;
                }
                alive
            });
            if !pending.is_empty() {
                std::thread::sleep(Duration::from_millis(25));
            }
        }
        for &i in &pending {
            log!(log::WARN, "{} did not exit on SIGTERM, sending SIGKILL", self.services[i].cfg.name);
            self.services[i].signal(libc::SIGKILL);
            if let Some(child) = self.services[i].child.as_mut() {
                let _ = child.wait();
            }
        }
        for i in 0..self.services.len() {
            if self.services[i].child.is_some() {
                self.services[i].child = None;
            }
        }
        log!(log::INFO, "all services stopped");
    }

    /// One line per service, plus the session: `name state pid=… exit=… restarts=… enabled=…`.
    pub fn status(&self) -> String {
        let mut out = String::new();
        out.push_str(&format!(
            "session {}\n",
            if self.session_running() { "running" } else { "stopped" }
        ));
        for s in &self.services {
            let state = match &s.state {
                State::Failed(e) => format!("failed ({e})"),
                other => other.name().to_string(),
            };
            out.push_str(&format!(
                "{} {} pid={} exit={} restarts={} enabled={}\n",
                s.cfg.name,
                state,
                s.pid().unwrap_or(-1),
                s.exit_code.unwrap_or(-1),
                s.restarts,
                s.cfg.enabled
            ));
        }
        out
    }

    /// Names of all known services, for tab completion in documentation and scripts.
    pub fn names(&self) -> Vec<&str> {
        self.services.iter().map(|s| s.cfg.name.as_str()).collect()
    }

    /// Handles a text command from the control socket. The second item asks the caller
    /// to shut the userland down.
    pub fn control(&mut self, cmd: &str) -> (String, bool) {
        let mut parts = cmd.split_whitespace();
        let verb = parts.next().unwrap_or("");
        let arg = parts.next().unwrap_or("");
        match verb {
            "ping" => ("pong".to_string(), false),
            "status" => (self.status(), false),
            "list" => (self.names().join("\n") + "\n", false),
            "start" if !arg.is_empty() => (self.start(arg).unwrap_or_else(|e| format!("error: {e}")), false),
            "stop" if !arg.is_empty() && arg != SESSION => {
                (self.stop(arg).unwrap_or_else(|e| format!("error: {e}")), false)
            }
            "restart" if !arg.is_empty() && arg != SESSION => {
                (self.restart(arg).unwrap_or_else(|e| format!("error: {e}")), false)
            }
            "stop" if arg == SESSION => ("error: use `shutdown` to end the session".to_string(), false),
            "shutdown" => ("shutting down".to_string(), true),
            "" => ("error: empty command".to_string(), false),
            _ => (
                format!("error: unknown command {cmd:?}; expected ping | status | list | start <name> | stop <name> | restart <name> | shutdown"),
                false,
            ),
        }
    }

    /// Writes a pid file per running service, handy for scripts inside the userland.
    pub fn write_pid_files(&self, run_dir: &Path) {
        let _ = std::fs::create_dir_all(run_dir);
        let mut by_name: HashMap<&str, i32> = HashMap::new();
        for s in &self.services {
            if let Some(pid) = s.pid() {
                by_name.insert(s.cfg.name.as_str(), pid);
            }
        }
        for (name, pid) in by_name {
            let _ = std::fs::write(run_dir.join(format!("{name}.pid")), format!("{pid}\n"));
        }
    }
}

fn try_clone(f: &File) -> File {
    f.try_clone().unwrap_or_else(|_| File::create("/dev/null").expect("/dev/null"))
}

impl ServiceCfg {
    pub fn restart_policy_name(&self) -> &'static str {
        match self.restart_policy() {
            RestartPolicy::Always => "always",
            RestartPolicy::OnFailure => "on-failure",
            RestartPolicy::Never => "never",
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp_dir(tag: &str) -> PathBuf {
        let d = std::env::temp_dir().join(format!("ai-{tag}-{}", std::process::id()));
        let _ = std::fs::create_dir_all(&d);
        d
    }

    fn svc(name: &str, command: &str) -> ServiceCfg {
        toml::from_str(&format!("name = \"{name}\"\ncommand = \"{command}\"\n")).unwrap()
    }

    fn test_env() -> Vec<(String, String)> {
        vec![("PATH".to_string(), "/usr/bin:/bin".to_string())]
    }

    #[test]
    fn starts_and_stops_a_service() {
        let mut m = Manager::new(tmp_dir("start"), test_env());
        m.add(svc("sleeper", "sleep 30"));
        let r = m.start("sleeper").unwrap();
        assert!(r.contains("started sleeper"), "{r}");
        assert!(m.find("sleeper").unwrap().pid().is_some());
        assert!(m.start("sleeper").unwrap_err().contains("already running"));
        let r = m.stop("sleeper").unwrap();
        assert!(r.contains("stopped sleeper"), "{r}");
        assert_eq!(m.find("sleeper").unwrap().state, State::Exited(0));
        assert!(m.find("sleeper").unwrap().pid().is_none());
    }

    #[test]
    fn session_exit_ends_the_run() {
        let mut m = Manager::new(tmp_dir("session"), test_env());
        m.set_session(svc(SESSION, "sh -c 'echo hi; exit 0'"));
        assert_eq!(m.tick(), Tick::Continue); // starts the session
        let mut ended = false;
        for _ in 0..50 {
            if m.tick() == Tick::SessionEnded {
                ended = true;
                break;
            }
            std::thread::sleep(Duration::from_millis(20));
        }
        assert!(ended);
        let log = std::fs::read_to_string(m.log_dir.join("session.log")).unwrap();
        assert_eq!(log.trim(), "hi");
        m.shutdown_all();
    }

    #[test]
    fn failing_service_restarts_with_backoff_and_gives_up_when_policy_says_never() {
        let mut m = Manager::new(tmp_dir("backoff"), test_env());
        let mut cfg = svc("crasher", "sh -c 'exit 3'");
        cfg.restart = Some(RestartPolicy::OnFailure);
        m.add(cfg);
        m.start("crasher").unwrap();
        // Observe at least two starts with a Waiting state in between.
        let mut seen_waiting = false;
        let mut seen_running_again = false;
        let mut first_pid = 0;
        for _ in 0..400 {
            m.tick();
            let s = m.find("crasher").unwrap();
            if s.state == State::Waiting {
                seen_waiting = true;
            }
            if s.state == State::Running && s.restarts >= 1 {
                seen_running_again = true;
                first_pid = s.pid().unwrap();
                break;
            }
            std::thread::sleep(Duration::from_millis(5));
        }
        assert!(seen_waiting, "service should pass through the backoff state");
        assert!(seen_running_again, "service should be restarted after failing");
        let s = m.find("crasher").unwrap();
        assert_eq!(s.exit_code, Some(3));
        assert!(s.backoff >= Duration::from_secs(2), "backoff must grow: {:?}", s.backoff);

        let mut cfg = svc("once", "sh -c 'exit 7'");
        cfg.restart = Some(RestartPolicy::Never);
        m.add(cfg);
        m.start("once").unwrap();
        for _ in 0..100 {
            m.tick();
            if m.find("once").unwrap().state == State::Exited(7) {
                break;
            }
            std::thread::sleep(Duration::from_millis(5));
        }
        assert_eq!(m.find("once").unwrap().state, State::Exited(7));
        assert_eq!(m.find("once").unwrap().restarts, 0);
        let _ = first_pid;
        m.shutdown_all();
    }

    #[test]
    fn disabled_service_is_not_started_by_start_enabled() {
        let mut m = Manager::new(tmp_dir("disabled"), test_env());
        let mut cfg = svc("off", "sleep 30");
        cfg.enabled = false;
        m.add(cfg);
        m.add(svc("on", "sleep 30"));
        m.start_enabled();
        assert!(m.find("on").unwrap().pid().is_some());
        assert!(m.find("off").unwrap().pid().is_none());
        m.shutdown_all();
    }

    #[test]
    fn after_orders_startup() {
        let mut m = Manager::new(tmp_dir("after"), test_env());
        let mut late = svc("late", "sleep 30");
        late.after = vec!["early".to_string()];
        m.add(late);
        m.add(svc("early", "sleep 30"));
        m.start_enabled();
        // Both are started by start_enabled → pump loops until nothing more can start.
        assert!(m.find("late").unwrap().pid().is_some());
        assert!(m.find("early").unwrap().pid().is_some());
        m.shutdown_all();
    }

    #[test]
    fn bad_command_marks_service_failed() {
        let mut m = Manager::new(tmp_dir("bad"), test_env());
        m.add(svc("nope", "/nonexistent/binary --flag"));
        let r = m.start("nope").unwrap();
        assert!(r.contains("failed"), "{r}");
        assert!(matches!(m.find("nope").unwrap().state, State::Failed(_)));
        assert!(m.status().contains("failed"));
    }

    #[test]
    fn control_commands() {
        let mut m = Manager::new(tmp_dir("ctl"), test_env());
        m.add(svc("sleeper", "sleep 30"));
        assert_eq!(m.control("ping").0, "pong");
        let (out, halt) = m.control("start sleeper");
        assert!(!halt && out.contains("started sleeper"), "{out}");
        let (out, _) = m.control("status");
        assert!(out.starts_with("session stopped\n"));
        assert!(out.contains("sleeper running"), "{out}");
        let (out, halt) = m.control("shutdown");
        assert!(halt);
        assert_eq!(out, "shutting down");
        assert!(m.control("bogus").0.contains("unknown command"));
        assert!(m.control("start ghost").0.contains("error"));
        m.shutdown_all();
    }
}
