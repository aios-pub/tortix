//! tortix-init: the init process and service manager of the tortix Linux userland.
//!
//! There is no systemd under Android: the kernel's PID 1 is Android's init. tortix-init
//! is started by proot as the first process of the userland, launches the configured
//! services and the desktop session, keeps them alive, and stops everything on exit.
//!
//! The same binary acts as the client:
//!   tortix-init                 boot the userland
//!   tortix-init ctl status      talk to the running instance (= tortixctl status)
//!   tortix-init check           print the configuration and exit

#[macro_use]
mod log;
mod config;
mod ctl;
mod init;
mod service;

use std::path::Path;

fn usage() {
    eprintln!(
        "tortix-init {}\n\
         \n\
         USAGE:\n\
         \x20 tortix-init                start the userland (run by the Android host)\n\
         \x20 tortix-init check          validate /etc/tortix configuration and exit\n\
         \x20 tortix-init ctl <cmd>      control a running instance (same as tortixctl)\n\
         \x20 tortixctl <cmd>            ping | status | list | start <svc> | stop <svc> | restart <svc> | shutdown\n\
         \n\
         ENV:\n\
         \x20 TORTIX_CONF=<path>        main configuration (default /etc/tortix/tortix.conf)\n\
         \x20 TORTIX_SESSION=<kind>     desktop | web | shell | none (overrides [session] kind)\n\
         \x20 TORTIX_RUN_DIR=<dir>      control socket directory for ctl (default /run/tortix)\n\
         \x20 TORTIX_LOG=debug          log level",
        env!("CARGO_PKG_VERSION")
    );
}

fn main() {
    log::set_level_from_env();
    let args: Vec<String> = std::env::args().collect();
    let argv0 = args.first().map(String::as_str).unwrap_or("");
    let invoked_as_ctl = Path::new(argv0)
        .file_name()
        .and_then(|n| n.to_str())
        .is_some_and(|n| n == "tortixctl");

    let code = if invoked_as_ctl {
        ctl::client(&init::default_run_dir(), &args[1..])
    } else {
        match args.get(1).map(String::as_str) {
            Some("ctl") => ctl::client(&init::default_run_dir(), &args[2..]),
            Some("check") => init::check(),
            Some("help") | Some("--help") | Some("-h") => {
                usage();
                0
            }
            Some(other) => {
                eprintln!("tortix-init: unknown command {other:?}\n");
                usage();
                2
            }
            None => init::run(),
        }
    };
    std::process::exit(code);
}
