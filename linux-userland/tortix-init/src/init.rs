//! Boot sequence of the Linux userland: prepare directories and first-run files,
//! register services and the session, then loop until the session ends or a
//! `shutdown` command / signal arrives.

use crate::config::{load_services, Config, ServiceCfg, SessionKind};
use crate::ctl::{client_run_dir, ControlServer};
use crate::log;
use crate::service::{Manager, Tick, SESSION};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

static SHUTDOWN: AtomicBool = AtomicBool::new(false);

extern "C" fn on_signal(_sig: libc::c_int) {
    SHUTDOWN.store(true, Ordering::SeqCst);
}

fn install_handlers() {
    unsafe {
        for sig in [libc::SIGTERM, libc::SIGINT, libc::SIGHUP] {
            libc::signal(sig, on_signal as *const () as libc::sighandler_t);
        }
    }
}

/// Environment variables copied from the host process when present.
const INHERIT: &[&str] = &[
    "LANG",
    "LANGUAGE",
    "LC_ALL",
    "LC_CTYPE",
    "LC_MESSAGES",
    "DISPLAY",
    "PULSE_SERVER",
    "TERM",
    "TZ",
    "DBUS_SESSION_BUS_ADDRESS",
];

pub fn build_env(cfg: &Config) -> Vec<(String, String)> {
    let mut env: Vec<(String, String)> = Vec::new();
    let set = |env: &mut Vec<(String, String)>, key: &str, value: String| {
        env.retain(|(k, _)| k != key);
        env.push((key.to_string(), value));
    };
    let home = cfg.paths.home.display().to_string();
    set(&mut env, "HOME", home);
    set(&mut env, "USER", "root".to_string());
    set(&mut env, "LOGNAME", "root".to_string());
    set(&mut env, "SHELL", "/bin/bash".to_string());
    set(
        &mut env,
        "PATH",
        "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/usr/games".to_string(),
    );
    set(&mut env, "LANG", "zh_CN.UTF-8".to_string());
    let display = match cfg.session.kind {
        SessionKind::Web => cfg.web.display.clone(),
        _ => ":0".to_string(),
    };
    set(&mut env, "DISPLAY", display);
    set(&mut env, "XDG_RUNTIME_DIR", "/run/user/0".to_string());
    set(&mut env, "XDG_SESSION_TYPE", "x11".to_string());
    set(&mut env, "XDG_CURRENT_DESKTOP", "XFCE".to_string());
    set(&mut env, "DESKTOP_SESSION", "xfce".to_string());
    set(&mut env, "TERM", "xterm-256color".to_string());
    // Input method defaults for the desktop; a user's [env] section can override them.
    for key in ["GTK_IM_MODULE", "QT_IM_MODULE", "XMODIFIERS"] {
        set(&mut env, key, if key == "XMODIFIERS" { "@im=fcitx" } else { "fcitx" }.to_string());
    }
    // dbus-launch silences the message bus it starts (and its own babysitter) unless
    // this is set; without it a dying bus leaves no trace in the session log.
    set(&mut env, "DBUS_DEBUG_OUTPUT", "1".to_string());
    for key in INHERIT {
        // The web session always runs on its own Xvnc display, never on the host's.
        if *key == "DISPLAY" && cfg.session.kind == SessionKind::Web {
            continue;
        }
        if let Ok(value) = std::env::var(key) {
            if !value.is_empty() {
                set(&mut env, key, value);
            }
        }
    }
    // Explicit configuration wins over defaults and inherited values.
    for (key, value) in &cfg.env {
        set(&mut env, key, value.clone());
    }
    env
}

/// Shell wrapper that waits until the X display really accepts connections and then
/// runs `cmd`. Checking the socket file is not enough: `dbus-launch --exit-with-session`
/// attaches the lifetime of the message bus to its own X connection and kills the bus
/// when that connection fails, which leaves the desktop without D-Bus ("Unable to
/// contact settings server"). `xdpyinfo` completes a full handshake, so a success
/// means every later client gets through; without it (no x11-utils) the socket test
/// is all we have.
fn x_wait_wrapper(display: &str, cmd: &str) -> String {
    format!(
        "d={display}; i=0; \
         while ! ( if command -v xdpyinfo >/dev/null 2>&1; then DISPLAY=$d xdpyinfo >/dev/null 2>&1; \
                   else [ -S /tmp/.X11-unix/X${{d#:}} ]; fi ); do \
         i=$((i+1)); [ $i -gt 150 ] && {{ echo \"X display $d did not come up\" >&2; exit 1; }}; \
         sleep 0.2; done; \
         exec {cmd}"
    )
}

fn session_service(cfg: &Config) -> Option<ServiceCfg> {
    let (command, shell, kind): (String, Option<String>, &str) = match cfg.session.kind {
        // The X server is provided by the Android host (Termux:X11) on $DISPLAY.
        SessionKind::Desktop => (
            String::new(),
            Some(x_wait_wrapper("${DISPLAY:-:0}", &cfg.session.command)),
            "desktop",
        ),
        SessionKind::Shell => (cfg.session.shell.clone(), None, "shell"),
        // The X server is the xvnc service on the browser-facing display.
        SessionKind::Web => (
            String::new(),
            Some(x_wait_wrapper(&cfg.web.display, &cfg.session.command)),
            "web",
        ),
        SessionKind::None => {
            log!(log::INFO, "session disabled (kind = \"none\"), running services only");
            return None;
        }
    };
    let mut svc: ServiceCfg = toml::from_str(&format!(
        "name = \"{SESSION}\"\ncommand = \"\"\nenabled = true\nrestart = \"never\"\n"
    ))
    .expect("static session toml");
    svc.command = command;
    svc.shell = shell;
    if cfg.session.kind == SessionKind::Web {
        svc.after = vec!["xvnc".to_string()];
    }
    // Desktop sessions are a wait wrapper around the configured command; show the command.
    let shown = match &svc.shell {
        Some(_) if cfg.session.kind != SessionKind::Shell => format!(
            "<wait for X {}> && exec {}",
            if cfg.session.kind == SessionKind::Web { cfg.web.display.as_str() } else { "$DISPLAY" },
            cfg.session.command
        ),
        Some(sh) => format!("/bin/sh -c '{sh}'"),
        None => svc.command.clone(),
    };
    log!(log::INFO, "session: {kind} ({shown})");
    Some(svc)
}

/// Built-in services of the browser-accessible desktop (`kind = "web"`): an Xvnc
/// server on the userland's own display, and websockify serving noVNC and bridging
/// the browser's WebSocket to that display. Definitions in `services.d` win.
fn web_services(cfg: &Config) -> Vec<ServiceCfg> {
    let web = &cfg.web;
    let pw = web.password_file.display();
    let mut xvnc: ServiceCfg = toml::from_str(&format!(
        "name = \"xvnc\"\ncommand = \"\"\nenabled = true\nrestart = \"always\"\n"
    ))
    .expect("static xvnc toml");
    xvnc.shell = Some(format!(
        "[ -x /usr/bin/Xvnc ] || {{ echo \"Xvnc is not installed: apt install tigervnc-standalone-server\" >&2; exit 1; }}\n\
         security=None; [ -f \"{pw}\" ] && security=\"VncAuth -PasswordFile {pw}\"\n\
         exec /usr/bin/Xvnc {display} -desktop tortix -geometry {geometry} -depth 24 \
         -localhost -SecurityTypes $security -AlwaysShared -nolisten tcp",
        display = web.display,
        geometry = web.geometry,
    ));
    let mut webvnc: ServiceCfg = toml::from_str(&format!(
        "name = \"webvnc\"\ncommand = \"\"\nenabled = true\nrestart = \"always\"\nafter = [\"xvnc\"]\n"
    ))
    .expect("static webvnc toml");
    webvnc.shell = Some(format!(
        "[ -x /usr/bin/websockify ] || {{ echo \"websockify is not installed: apt install websockify novnc\" >&2; exit 1; }}\n\
         exec /usr/bin/websockify --web={webdir} {listen}:{port} localhost:{vnc}",
        webdir = websockify_web_dir(cfg),
        listen = web.listen,
        port = web.port,
        vnc = web.vnc_port(),
    ));
    vec![xvnc, webvnc]
}

/// Directory of the noVNC library shipped by the Debian package (`apt install novnc`).
const SYSTEM_NOVNC: &str = "/usr/share/novnc";

/// Web root of the browser-facing desktop: `<run_dir>/novnc-web` holds the bundled
/// mobile client page (touch gestures, auto reshape on rotation) plus symlinks into
/// the system noVNC package, so the packaged files stay untouched.
fn web_root(cfg: &Config) -> PathBuf {
    cfg.paths.run_dir.join("novnc-web")
}

/// What websockify should serve: our web root when the client page was written
/// there, otherwise the stock noVNC page as a fallback.
fn websockify_web_dir(cfg: &Config) -> String {
    let root = web_root(cfg);
    match std::fs::metadata(root.join("vnc.html")) {
        Ok(_) => root.display().to_string(),
        Err(_) => SYSTEM_NOVNC.to_string(),
    }
}

/// Writes the mobile client page and the symlinks into the system noVNC package
/// (`core`/`vendor` for the library, `full` for the classic UI). Safe to run again:
/// existing files and links are replaced.
fn prepare_web_root(root: &Path, novnc_dir: &Path) -> std::io::Result<()> {
    std::fs::create_dir_all(root)?;
    let page = include_str!("../assets/vnc.html");
    std::fs::write(root.join("vnc.html"), page)?;
    std::fs::write(root.join("index.html"), page)?;
    for link in ["core", "vendor", "full"] {
        let target = if link == "full" { novnc_dir } else { &novnc_dir.join(link) };
        let path = root.join(link);
        let _ = std::fs::remove_file(&path);
        std::os::unix::fs::symlink(target, &path)?;
    }
    Ok(())
}

/// Creates the runtime directories and the files that must differ per device.
fn prepare(cfg: &Config) {
    let dirs = [
        cfg.paths.run_dir.clone(),
        cfg.paths.log_dir.clone(),
        PathBuf::from("/run/user/0"),
        PathBuf::from("/tmp/.X11-unix"),
    ];
    for d in &dirs {
        if let Err(e) = std::fs::create_dir_all(d) {
            log!(log::WARN, "cannot create {}: {e}", d.display());
        }
    }
    let _ = std::fs::set_permissions("/run/user/0", std::os::unix::fs::PermissionsExt::from_mode(0o700));

    // Populate the home directory from /etc/skel on a fresh system.
    if let Ok(mut entries) = std::fs::read_dir(&cfg.paths.home) {
        if entries.next().is_none() {
            if copy_tree(Path::new("/etc/skel"), &cfg.paths.home) {
                log!(log::INFO, "populated {} from /etc/skel", cfg.paths.home.display());
            }
        }
    }

    // machine-id: dbus and several desktop components dislike an empty one.
    let machine_id = Path::new("/etc/machine-id");
    let needs_id = match std::fs::read_to_string(machine_id) {
        Ok(t) => t.trim().is_empty(),
        Err(_) => true,
    };
    if needs_id {
        if let Some(id) = random_hex(16) {
            if std::fs::write(machine_id, &id).is_ok() {
                log!(log::INFO, "generated /etc/machine-id");
            }
        }
    }
    let dbus_id = Path::new("/var/lib/dbus/machine-id");
    if dbus_id.parent().is_some_and(|p| p.exists()) && !dbus_id.exists() {
        let _ = std::os::unix::fs::symlink("/etc/machine-id", dbus_id);
    }

    // SSH host keys are created on first use so every device has its own.
    if Path::new("/usr/sbin/sshd").exists() && !Path::new("/etc/ssh/ssh_host_ed25519_key").exists() {
        log!(log::INFO, "generating SSH host keys");
        let _ = Command::new("/usr/bin/ssh-keygen")
            .arg("-A")
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status();
    }
}

fn random_hex(bytes: usize) -> Option<String> {
    use std::io::Read;
    let mut buf = vec![0u8; bytes];
    std::fs::File::open("/dev/urandom").ok()?.read_exact(&mut buf).ok()?;
    Some(buf.iter().map(|b| format!("{b:02x}")).collect())
}

fn copy_tree(src: &Path, dst: &Path) -> bool {
    let Ok(entries) = std::fs::read_dir(src) else {
        return false;
    };
    if std::fs::create_dir_all(dst).is_err() {
        return false;
    }
    let mut ok = true;
    for entry in entries.flatten() {
        let path = entry.path();
        let target = dst.join(entry.file_name());
        let meta = match entry.metadata() {
            Ok(m) => m,
            Err(_) => {
                ok = false;
                continue;
            }
        };
        if meta.is_dir() {
            ok &= copy_tree(&path, &target);
        } else if meta.is_symlink() {
            let _ = std::os::unix::fs::symlink(std::fs::read_link(&path).unwrap_or_default(), &target);
        } else if std::fs::copy(&path, &target).is_err() {
            ok = false;
        }
    }
    ok
}

fn expand_home(path: &Path, home: &Path) -> PathBuf {
    PathBuf::from(path.display().to_string().replace("{home}", &home.display().to_string()))
}

/// Opens `path` for appending as a `Stdio` sink, falling back to /dev/null.
fn log_sink(path: &Path) -> Stdio {
    match std::fs::OpenOptions::new().create(true).append(true).open(path) {
        Ok(f) => Stdio::from(f),
        Err(e) => {
            log!(log::WARN, "cannot open {}: {e}", path.display());
            Stdio::null()
        }
    }
}

/// Runs the autostart scripts once; returns the children so their exit can be reaped.
fn run_autostart(cfg: &Config, env: &[(String, String)]) -> Vec<Child> {
    let log_path = cfg.paths.log_dir.join("autostart.log");
    let mut children = Vec::new();
    for script in &cfg.paths.autostart {
        let script = expand_home(script, &cfg.paths.home);
        if !script.is_file() {
            continue;
        }
        match Command::new("/bin/sh")
            .arg(&script)
            .env_clear()
            .envs(env.iter().map(|(k, v)| (k, v)))
            .stdin(Stdio::null())
            .stdout(log_sink(&log_path))
            .stderr(log_sink(&log_path))
            .spawn()
        {
            Ok(child) => {
                log!(log::INFO, "autostart {} (pid {})", script.display(), child.id());
                children.push(child);
            }
            Err(e) => log!(log::WARN, "cannot run {}: {e}", script.display()),
        }
    }
    children
}

/// `tortix-init check`: load and print the configuration without starting anything.
pub fn check() -> i32 {
    let cfg = match Config::load() {
        Ok(c) => c,
        Err(e) => {
            eprintln!("tortix-init: {e}");
            return 1;
        }
    };
    println!("session kind: {:?}", cfg.session.kind);
    let services = load_services(&cfg.paths.services);
    if cfg.session.kind == SessionKind::Web {
        println!("web desktop:  {}", cfg.web.url());
        for svc in web_services(&cfg) {
            match svc.argv() {
                Ok(argv) => println!("{}: {} [enabled={}, restart={}]", svc.name, argv.join(" "), svc.enabled, svc.restart_policy_name()),
                Err(e) => println!("{e}"),
            }
        }
    }
    if let Some(s) = session_service(&cfg) {
        match s.argv() {
            Ok(argv) => println!("{}: {}", s.name, argv.join(" ")),
            Err(e) => println!("{e}"),
        }
    }
    let mut bad = 0;
    for svc in services {
        match svc.argv() {
            Ok(argv) if argv.is_empty() => println!("{}: no command [enabled={}]", svc.name, svc.enabled),
            Ok(argv) => println!(
                "{}: {} [enabled={}, restart={}]",
                svc.name,
                argv.join(" "),
                svc.enabled,
                svc.restart_policy_name()
            ),
            Err(e) => {
                println!("{e}");
                bad += 1;
            }
        }
    }
    if bad == 0 {
        0
    } else {
        1
    }
}

pub fn run() -> i32 {
    #[cfg(target_os = "linux")]
    let _ = crate::service::set_parent_death_signal();
    let cfg = match Config::load() {
        Ok(c) => c,
        Err(e) => {
            eprintln!("tortix-init: {e}");
            return 1;
        }
    };
    prepare(&cfg);
    let env = build_env(&cfg);
    let mut mgr = Manager::new(cfg.paths.log_dir.clone(), env.clone());
    for svc in load_services(&cfg.paths.services) {
        mgr.add(svc);
    }
    if cfg.session.kind == SessionKind::Web {
        // The client page must be in place before websockify starts serving it.
        match prepare_web_root(&web_root(&cfg), Path::new(SYSTEM_NOVNC)) {
            Ok(()) => log!(log::INFO, "web client page: {}", web_root(&cfg).join("vnc.html").display()),
            Err(e) => log!(log::WARN, "cannot write the web client page to {}: {e} (serving the stock noVNC page)", web_root(&cfg).display()),
        }
        for svc in web_services(&cfg) {
            mgr.add_default(svc);
        }
        log!(log::INFO, "web desktop: {}", cfg.web.url());
    }
    let session = session_service(&cfg);
    if let Some(s) = session {
        mgr.set_session(s);
    }

    let socket = crate::ctl::socket_path(&cfg.paths.run_dir);
    let mut control = match ControlServer::bind(&socket) {
        Ok(c) => Some(c),
        Err(e) => {
            log!(log::ERROR, "cannot listen on {}: {e} (tortixctl will not work)", socket.display());
            None
        }
    };
    let pid_file = cfg.paths.run_dir.join("init.pid");
    let _ = std::fs::write(&pid_file, format!("{}\n", std::process::id()));
    log!(log::INFO, "tortix-init {} starting (pid {})", env!("CARGO_PKG_VERSION"), std::process::id());

    install_handlers();
    mgr.start_enabled();

    let mut autostarted = false;
    let mut autostart_children: Vec<Child> = Vec::new();
    let reason;
    loop {
        if SHUTDOWN.load(Ordering::SeqCst) {
            reason = "signal";
            break;
        }
        if mgr.tick() == Tick::SessionEnded {
            reason = "session ended";
            break;
        }
        if control.as_mut().is_some_and(|c| c.poll(&mut mgr)) {
            reason = "shutdown request";
            break;
        }
        if !autostarted {
            autostarted = true;
            autostart_children = run_autostart(&cfg, &env);
        }
        autostart_children.retain_mut(|c| !matches!(c.try_wait(), Ok(Some(_))));
        mgr.write_pid_files(&cfg.paths.run_dir);
        std::thread::sleep(Duration::from_millis(200));
    }

    log!(log::INFO, "stopping: {reason}");
    mgr.shutdown_all();
    let _ = std::fs::remove_file(&pid_file);
    let _ = std::fs::remove_file(&socket);
    log!(log::INFO, "tortix-init exited");
    0
}

/// Path of the run directory the client should talk to (kept here so `main` stays tiny).
pub fn default_run_dir() -> PathBuf {
    client_run_dir()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_cfg() -> Config {
        toml::from_str(
            "[session]\nkind = \"desktop\"\n[paths]\nhome = \"/home/tortix\"\n[env]\nQT_IM_MODULE = \"ibus\"\n",
        )
        .unwrap()
    }

    #[test]
    fn env_has_defaults_and_overrides() {
        let cfg = test_cfg();
        let env = build_env(&cfg);
        let get = |k: &str| env.iter().find(|(n, _)| n == k).map(|(_, v)| v.as_str()).unwrap_or("");
        assert_eq!(get("HOME"), "/home/tortix");
        assert_eq!(get("USER"), "root");
        assert_eq!(get("DISPLAY"), ":0");
        assert_eq!(get("GTK_IM_MODULE"), "fcitx");
        assert_eq!(get("QT_IM_MODULE"), "ibus"); // [env] wins
        assert_eq!(get("XMODIFIERS"), "@im=fcitx");
        assert_eq!(get("DBUS_DEBUG_OUTPUT"), "1");
        // No duplicates.
        let mut names: Vec<_> = env.iter().map(|(k, _)| k.clone()).collect();
        names.sort();
        let before = names.len();
        names.dedup();
        assert_eq!(names.len(), before);
    }

    #[test]
    fn session_follows_kind() {
        let mut cfg = test_cfg();
        let s = session_service(&cfg).unwrap();
        assert_eq!(s.name, SESSION);
        assert_eq!(s.restart_policy_name(), "never");
        // The desktop session waits for a handshake with the host's X server first.
        let argv = s.argv().unwrap();
        assert_eq!(&argv[..2], ["/bin/sh", "-c"]);
        assert!(argv[2].starts_with("d=${DISPLAY:-:0}; "));
        assert!(argv[2].contains("xdpyinfo"));
        assert!(argv[2].ends_with("exec dbus-launch --exit-with-session startxfce4"));
        cfg.session.kind = SessionKind::None;
        assert!(session_service(&cfg).is_none());
        cfg.session.kind = SessionKind::Shell;
        let s = session_service(&cfg).unwrap();
        assert_eq!(s.argv().unwrap(), vec!["/bin/bash", "-l"]);
    }

    #[test]
    fn web_session_waits_for_xvnc_and_derives_ports() {
        let mut cfg = test_cfg();
        cfg.session.kind = SessionKind::Web;
        // A run dir that cannot hold a client page, so websockify serves the system
        // noVNC page below no matter where the test runs.
        cfg.paths.run_dir = std::env::temp_dir().join(format!("tortix-init-absent-{}", std::process::id()));
        let s = session_service(&cfg).unwrap();
        assert_eq!(s.after, vec!["xvnc"]);
        let argv = s.argv().unwrap();
        assert_eq!(&argv[..2], ["/bin/sh", "-c"]);
        assert!(argv[2].starts_with("d=:1; "));
        assert!(argv[2].contains("/tmp/.X11-unix/X${d#:}"));
        assert!(argv[2].ends_with("exec dbus-launch --exit-with-session startxfce4"));
        // The host exports DISPLAY=:0 for Termux:X11; the web session must not inherit it.
        unsafe { std::env::set_var("DISPLAY", ":0") };
        assert_eq!(build_env(&cfg).iter().find(|(k, _)| k == "DISPLAY").unwrap().1, ":1");
        cfg.session.kind = SessionKind::Desktop;
        assert_eq!(build_env(&cfg).iter().find(|(k, _)| k == "DISPLAY").unwrap().1, ":0");
        unsafe { std::env::remove_var("DISPLAY") };
        cfg.session.kind = SessionKind::Web;

        let svcs = web_services(&cfg);
        let names: Vec<_> = svcs.iter().map(|s| s.name.as_str()).collect();
        assert_eq!(names, vec!["xvnc", "webvnc"]);
        assert_eq!(svcs[1].after, vec!["xvnc"]);
        let xvnc = svcs[0].argv().unwrap()[2].replace('\n', " ");
        assert!(xvnc.contains("exec /usr/bin/Xvnc :1 -desktop tortix -geometry 1280x800"));
        assert!(xvnc.contains("-SecurityTypes $security"));
        let webvnc = svcs[1].argv().unwrap()[2].replace('\n', " ");
        assert!(webvnc.starts_with("[ -x /usr/bin/websockify ] || {"));
        assert!(webvnc.ends_with("exec /usr/bin/websockify --web=/usr/share/novnc 127.0.0.1:6080 localhost:5901"));

        cfg.web.display = ":3".to_string();
        cfg.web.port = 7070;
        let svcs = web_services(&cfg);
        assert!(svcs[1].argv().unwrap()[2].contains("127.0.0.1:7070 localhost:5903"));
    }

    #[test]
    fn web_client_page_is_written_and_served() {
        let tmp = std::env::temp_dir().join(format!("tortix-init-webroot-{}", std::process::id()));
        let novnc = tmp.join("usr/share/novnc");
        std::fs::create_dir_all(novnc.join("core")).unwrap();
        std::fs::write(novnc.join("core/rfb.js"), b"// stub").unwrap();
        let root = tmp.join("run/novnc-web");
        prepare_web_root(&root, &novnc).unwrap();
        // The page is embedded in the binary and served under both names.
        for name in ["vnc.html", "index.html"] {
            let page = std::fs::read_to_string(root.join(name)).unwrap();
            assert!(page.contains("<html") && page.contains("core/rfb.js"));
        }
        assert_eq!(std::fs::read_link(root.join("core")).unwrap(), novnc.join("core"));
        assert_eq!(std::fs::read_link(root.join("vendor")).unwrap(), novnc.join("vendor"));
        assert_eq!(std::fs::read_link(root.join("full")).unwrap(), novnc);
        // Re-running replaces the files instead of failing.
        prepare_web_root(&root, &novnc).unwrap();

        // With the page in place websockify serves our web root ...
        let mut cfg = test_cfg();
        cfg.session.kind = SessionKind::Web;
        cfg.paths.run_dir = tmp.join("run");
        let argv = web_services(&cfg)[1].argv().unwrap()[2].replace('\n', " ");
        assert!(argv.contains(&format!("--web={}", root.display())));
        // ... and falls back to the stock page when it is missing.
        std::fs::remove_dir_all(&root).unwrap();
        let argv = web_services(&cfg)[1].argv().unwrap()[2].replace('\n', " ");
        assert!(argv.contains("--web=/usr/share/novnc"));

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn home_placeholder_expands() {
        let p = expand_home(Path::new("{home}/.config/tortix/autostart"), Path::new("/home/tortix"));
        assert_eq!(p, PathBuf::from("/home/tortix/.config/tortix/autostart"));
    }

    #[test]
    fn missing_services_dir_is_not_fatal() {
        assert!(load_services(&[PathBuf::from("/nonexistent/services.d")]).is_empty());
    }
}
