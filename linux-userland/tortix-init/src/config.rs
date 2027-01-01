//! Configuration files.
//!
//! `/etc/tortix/tortix.conf` holds the global settings; every `*.toml` under the
//! service directories describes one service. Unknown fields are rejected so a typo
//! fails loudly instead of silently starting the wrong thing.

use crate::log;
use serde::Deserialize;
use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};

pub const DEFAULT_CONF_PATH: &str = "/etc/tortix/tortix.conf";

#[derive(Debug, Clone, Deserialize)]
#[serde(default, deny_unknown_fields)]
pub struct Config {
    pub session: SessionCfg,
    /// Settings of the browser-accessible desktop (`[session] kind = "web"`).
    pub web: WebCfg,
    pub paths: PathsCfg,
    /// Extra environment variables for every process started by tortix-init.
    pub env: BTreeMap<String, String>,
}

impl Default for Config {
    fn default() -> Self {
        Config {
            session: SessionCfg::default(),
            web: WebCfg::default(),
            paths: PathsCfg::default(),
            env: BTreeMap::new(),
        }
    }
}

impl Config {
    /// Loads the configuration from `TORTIX_CONF` or [`DEFAULT_CONF_PATH`].
    /// A missing file is not an error: defaults apply. A malformed file is.
    pub fn load() -> Result<Config, String> {
        let path = std::env::var("TORTIX_CONF").unwrap_or_else(|_| DEFAULT_CONF_PATH.to_string());
        Self::load_from(Path::new(&path))
    }

    pub fn load_from(path: &Path) -> Result<Config, String> {
        let text = match fs::read_to_string(path) {
            Ok(t) => t,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                log!(log::WARN, "{} not found, using defaults", path.display());
                return Ok(Config::default());
            }
            Err(e) => return Err(format!("cannot read {}: {e}", path.display())),
        };
        let mut cfg: Config = toml::from_str(&text).map_err(|e| format!("cannot parse {}: {e}", path.display()))?;
        // The Android host knows which displays exist on the device, so its choice wins.
        if let Some(kind) = SessionKind::from_env() {
            cfg.session.kind = kind;
        }
        Ok(cfg)
    }
}

#[derive(Debug, Clone, Deserialize)]
#[serde(default, deny_unknown_fields)]
pub struct SessionCfg {
    pub kind: SessionKind,
    /// Command run when `kind = "desktop"` or `"web"` (whitespace-separated argv, quotes allowed).
    pub command: String,
    /// Command run when `kind = "shell"`.
    pub shell: String,
}

impl Default for SessionCfg {
    fn default() -> Self {
        SessionCfg {
            kind: SessionKind::from_env().unwrap_or(SessionKind::Desktop),
            command: "dbus-launch --exit-with-session startxfce4".to_string(),
            shell: "/bin/bash -l".to_string(),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum SessionKind {
    /// Xfce on the X server the Android host provides (Termux:X11).
    Desktop,
    Shell,
    /// Xfce on a VNC server inside the userland, reachable from a browser through noVNC.
    Web,
    None,
}

impl SessionKind {
    /// Session kind selected by the Android host through `TORTIX_SESSION`. It overrides
    /// `[session] kind` of the configuration file; unset or empty means "use the file".
    pub fn from_env() -> Option<SessionKind> {
        let raw = std::env::var("TORTIX_SESSION").ok()?;
        Some(match raw.as_str() {
            "" => return None,
            "desktop" => SessionKind::Desktop,
            "shell" => SessionKind::Shell,
            "web" => SessionKind::Web,
            "none" | "headless" => SessionKind::None,
            other => {
                log!(log::WARN, "unknown TORTIX_SESSION={other:?}, ignored");
                return None;
            }
        })
    }
}

/// The browser-accessible desktop. Xvnc listens on the VNC port for `display` on
/// localhost only; websockify serves noVNC on `listen:port` and bridges to it.
#[derive(Debug, Clone, Deserialize)]
#[serde(default, deny_unknown_fields)]
pub struct WebCfg {
    /// X display number the desktop runs on, e.g. ":1" (VNC port 5901).
    pub display: String,
    /// Address websockify binds to. "0.0.0.0" exposes the desktop on every network
    /// interface of the device; use a VNC password file in that case.
    pub listen: String,
    /// HTTP port of the noVNC page.
    pub port: u16,
    /// Screen size of the desktop.
    pub geometry: String,
    /// VNC password file (created with `vncpasswd`). Used only when it exists.
    pub password_file: PathBuf,
}

impl Default for WebCfg {
    fn default() -> Self {
        WebCfg {
            display: ":1".to_string(),
            listen: "127.0.0.1".to_string(),
            port: 6080,
            geometry: "1280x800".to_string(),
            password_file: PathBuf::from("/etc/tortix/vnc.pass"),
        }
    }
}

impl WebCfg {
    /// Display number: ":1" -> 1. Falls back to 1 for anything unparsable.
    pub fn display_number(&self) -> u32 {
        self.display
            .trim_start_matches(':')
            .split('.')
            .next()
            .and_then(|n| n.parse().ok())
            .unwrap_or(1)
    }

    /// VNC port for the display: 5900 + display number.
    pub fn vnc_port(&self) -> u16 {
        (5900 + self.display_number() % 100) as u16
    }

    /// Address browsers use. A wildcard bind is reported as localhost.
    pub fn url(&self) -> String {
        let host = if self.listen == "0.0.0.0" || self.listen == "::" {
            "127.0.0.1"
        } else {
            self.listen.as_str()
        };
        format!("http://{host}:{}/vnc.html", self.port)
    }
}

#[derive(Debug, Clone, Deserialize)]
#[serde(default, deny_unknown_fields)]
pub struct PathsCfg {
    /// Directories scanned for `*.toml` service definitions (later dirs win on name clash).
    pub services: Vec<PathBuf>,
    pub log_dir: PathBuf,
    pub run_dir: PathBuf,
    pub home: PathBuf,
    /// Scripts run once through `/bin/sh` after the services are up. `{home}` is expanded.
    pub autostart: Vec<PathBuf>,
}

impl Default for PathsCfg {
    fn default() -> Self {
        PathsCfg {
            services: vec![PathBuf::from("/etc/tortix/services.d")],
            log_dir: PathBuf::from("/var/log/tortix"),
            run_dir: PathBuf::from("/run/tortix"),
            home: PathBuf::from("/home/tortix"),
            autostart: vec![
                PathBuf::from("/etc/tortix/rc.local"),
                PathBuf::from("{home}/.config/tortix/autostart"),
            ],
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum RestartPolicy {
    Always,
    OnFailure,
    Never,
}

impl RestartPolicy {
    pub(crate) fn wants_restart(self, exit_code: i32) -> bool {
        match self {
            RestartPolicy::Always => true,
            RestartPolicy::OnFailure => exit_code != 0,
            RestartPolicy::Never => false,
        }
    }
}

/// One entry from a `services.d/*.toml` file.
#[derive(Debug, Clone, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ServiceCfg {
    pub name: String,
    /// Whitespace-separated argv, quotes allowed. Either `command` or `shell` is required.
    #[serde(default)]
    pub command: String,
    /// Whole string handed to `/bin/sh -c`.
    #[serde(default)]
    pub shell: Option<String>,
    #[serde(default = "default_true")]
    pub enabled: bool,
    #[serde(default)]
    pub restart: Option<RestartPolicy>,
    /// Names of services that must be started first.
    #[serde(default)]
    pub after: Vec<String>,
}

impl Default for RestartPolicy {
    fn default() -> Self {
        RestartPolicy::OnFailure
    }
}

fn default_true() -> bool {
    true
}

impl ServiceCfg {
    pub fn restart_policy(&self) -> RestartPolicy {
        self.restart.unwrap_or(RestartPolicy::OnFailure)
    }

    /// Returns the argv to execute, or an error explaining why there is none.
    pub fn argv(&self) -> Result<Vec<String>, String> {
        if let Some(sh) = &self.shell {
            if !sh.trim().is_empty() {
                return Ok(vec![
                    "/bin/sh".to_string(),
                    "-c".to_string(),
                    sh.clone(),
                ]);
            }
        }
        let parts = split_argv(&self.command)?;
        if parts.is_empty() {
            return Err(format!("service {}: no command given", self.name));
        }
        Ok(parts)
    }
}

/// Loads every `*.toml` under the service directories, sorted by file name.
/// A broken file is skipped with a warning instead of preventing the system from booting.
pub fn load_services(dirs: &[PathBuf]) -> Vec<ServiceCfg> {
    let mut out: Vec<ServiceCfg> = Vec::new();
    for dir in dirs {
        let entries = match fs::read_dir(dir) {
            Ok(e) => e,
            Err(e) => {
                log!(log::INFO, "service dir {}: {e}", dir.display());
                continue;
            }
        };
        let mut files: Vec<PathBuf> = entries
            .filter_map(Result::ok)
            .map(|e| e.path())
            .filter(|p| p.extension().is_some_and(|x| x == "toml"))
            .collect();
        files.sort();
        for file in files {
            match fs::read_to_string(&file).map_err(|e| e.to_string()).and_then(|t| {
                toml::from_str::<ServiceCfg>(&t)
                    .map_err(|e| e.to_string())
            }) {
                Ok(cfg) => {
                    if cfg.name.is_empty() || cfg.name.contains(['/', '\n', ' ']) {
                        log!(log::WARN, "{}: invalid service name, skipped", file.display());
                        continue;
                    }
                    // A later definition of the same name replaces an earlier one.
                    if let Some(old) = out.iter().position(|s| s.name == cfg.name) {
                        log!(log::INFO, "service {} redefined by {}", cfg.name, file.display());
                        out.remove(old);
                    }
                    out.push(cfg);
                }
                Err(e) => log!(log::WARN, "{}: {e}", file.display()),
            }
        }
    }
    out
}

/// Splits a command line into argv. Supports single quotes, double quotes and
/// backslash escapes outside quotes. Returns an error on an unterminated quote.
pub fn split_argv(line: &str) -> Result<Vec<String>, String> {
    let mut out = Vec::new();
    let mut cur = String::new();
    let mut chars = line.chars().peekable();
    let mut has_token = false;
    while let Some(c) = chars.next() {
        match c {
            ' ' | '\t' | '\n' => {
                if has_token {
                    out.push(std::mem::take(&mut cur));
                    has_token = false;
                }
            }
            '\'' => {
                has_token = true;
                loop {
                    match chars.next() {
                        Some('\'') => break,
                        Some(c) => cur.push(c),
                        None => return Err("unterminated single quote".to_string()),
                    }
                }
            }
            '"' => {
                has_token = true;
                loop {
                    match chars.next() {
                        Some('"') => break,
                        Some('\\') => match chars.next() {
                            Some(c @ ('"' | '\\')) => cur.push(c),
                            Some(c) => {
                                cur.push('\\');
                                cur.push(c);
                            }
                            None => return Err("unterminated escape".to_string()),
                        },
                        Some(c) => cur.push(c),
                        None => return Err("unterminated double quote".to_string()),
                    }
                }
            }
            '\\' => match chars.next() {
                Some(c) => {
                    has_token = true;
                    cur.push(c);
                }
                None => return Err("dangling backslash".to_string()),
            },
            c => {
                has_token = true;
                cur.push(c);
            }
        }
    }
    if has_token {
        out.push(cur);
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn web_defaults_and_derived_values() {
        let web = WebCfg::default();
        assert_eq!(web.display_number(), 1);
        assert_eq!(web.vnc_port(), 5901);
        assert_eq!(web.url(), "http://127.0.0.1:6080/vnc.html");

        let web: WebCfg = toml::from_str("display = \":2\"\nlisten = \"0.0.0.0\"\nport = 8080\n").unwrap();
        assert_eq!(web.vnc_port(), 5902);
        assert_eq!(web.url(), "http://127.0.0.1:8080/vnc.html");
        assert_eq!(web.geometry, "1280x800");

        let cfg: Config = toml::from_str("[session]\nkind = \"web\"\n[web]\ngeometry = \"1920x1080\"\n").unwrap();
        assert_eq!(cfg.session.kind, SessionKind::Web);
        assert_eq!(cfg.web.geometry, "1920x1080");
    }

    #[test]
    fn env_session_overrides_file() {
        let dir = std::env::temp_dir().join(format!("tortix-init-test-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let file = dir.join("tortix.conf");
        std::fs::write(&file, "[session]\nkind = \"desktop\"\n").unwrap();
        unsafe { std::env::set_var("TORTIX_SESSION", "web") };
        assert_eq!(Config::load_from(&file).unwrap().session.kind, SessionKind::Web);
        unsafe { std::env::set_var("TORTIX_SESSION", "") };
        assert_eq!(Config::load_from(&file).unwrap().session.kind, SessionKind::Desktop);
        unsafe { std::env::set_var("TORTIX_SESSION", "bogus") };
        assert_eq!(Config::load_from(&file).unwrap().session.kind, SessionKind::Desktop);
        unsafe { std::env::remove_var("TORTIX_SESSION") };
        std::fs::remove_file(&file).unwrap();
    }

    #[test]
    fn parses_full_config() {
        let text = r#"
[session]
kind = "shell"

[paths]
home = "/home/x"
services = ["/a", "/b"]

[env]
GTK_IM_MODULE = "fcitx"
"#;
        let cfg: Config = toml::from_str(text).unwrap();
        assert_eq!(cfg.session.kind, SessionKind::Shell);
        assert_eq!(cfg.paths.home, PathBuf::from("/home/x"));
        assert_eq!(cfg.paths.services.len(), 2);
        assert_eq!(cfg.env["GTK_IM_MODULE"], "fcitx");
        // Defaults fill the rest.
        assert_eq!(cfg.paths.run_dir, PathBuf::from("/run/tortix"));
    }

    #[test]
    fn missing_file_uses_defaults() {
        let cfg = Config::load_from(Path::new("/nonexistent/tortix.conf")).unwrap();
        assert_eq!(cfg.paths.log_dir, PathBuf::from("/var/log/tortix"));
    }

    #[test]
    fn unknown_field_is_rejected() {
        let err = toml::from_str::<Config>("[session]\nkindd = \"shell\"\n").unwrap_err();
        assert!(err.to_string().contains("unknown field"), "{err}");
    }

    #[test]
    fn service_file_with_shell() {
        let svc: ServiceCfg = toml::from_str(
            "name = \"dbus\"\nshell = \"exec dbus-daemon --session\"\nenabled = false\n",
        )
        .unwrap();
        assert!(!svc.enabled);
        assert_eq!(svc.restart_policy(), RestartPolicy::OnFailure);
        assert_eq!(
            svc.argv().unwrap(),
            vec!["/bin/sh", "-c", "exec dbus-daemon --session"]
        );
    }

    #[test]
    fn service_argv_splitting() {
        let svc: ServiceCfg =
            toml::from_str("name = \"x\"\ncommand = \"/usr/bin/prog -o 'a b' \\\"c\\\" \"\n").unwrap();
        // Double quotes quote like single quotes; the trailing space is ignored.
        assert_eq!(svc.argv().unwrap(), vec!["/usr/bin/prog", "-o", "a b", "c"]);
    }

    #[test]
    fn split_argv_errors() {
        assert!(split_argv("echo 'open").is_err());
        assert!(split_argv("echo \"open").is_err());
        assert_eq!(split_argv("").unwrap().len(), 0);
    }

    #[test]
    fn loads_services_in_name_order_and_redefines() {
        let dir = std::env::temp_dir().join(format!("tortix-svc-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        fs::write(dir.join("b.toml"), "name = \"beta\"\ncommand = \"sleep 1\"\n").unwrap();
        fs::write(dir.join("a.toml"), "name = \"alpha\"\ncommand = \"sleep 1\"\n").unwrap();
        fs::write(dir.join("broken.toml"), "name = \n").unwrap();
        fs::write(dir.join("ignored.txt"), "name = \"nope\"\n").unwrap();
        let svcs = load_services(&[dir.clone()]);
        fs::remove_dir_all(&dir).unwrap();
        let names: Vec<_> = svcs.iter().map(|s| s.name.as_str()).collect();
        assert_eq!(names, vec!["alpha", "beta"]);
    }

    #[test]
    fn restart_policy_matches_exit_code() {
        assert!(RestartPolicy::Always.wants_restart(0));
        assert!(!RestartPolicy::OnFailure.wants_restart(0));
        assert!(RestartPolicy::OnFailure.wants_restart(1));
        assert!(!RestartPolicy::Never.wants_restart(1));
    }
}
