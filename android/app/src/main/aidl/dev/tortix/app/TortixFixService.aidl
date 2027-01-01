package dev.tortix.app;

// Loaded by Shizuku into its server process (shell uid) — an adb-equivalent
// identity for the one-time phantom-process fix.
interface TortixFixService {
    String applyFix();
    void destroy();
}
