package dev.tortix.app.runtime

import android.system.Os
import android.system.OsConstants
import dev.tortix.app.util.Logger
import java.io.File

/**
 * Finds the processes of the Linux userland through /proc. Apps only see their own
 * processes there, so every pid found belongs to us and may be signalled.
 *
 * proot's `--kill-on-exit` only works while proot itself can run code: when Android
 * kills the app or proot dies by SIGKILL, its tracees survive, reparented to init.
 * Inside the userland every process is started with a path that proot translates,
 * so its argv[0] (`/usr/bin/Xvnc`, `/bin/sh`, ...) names a file that does not exist
 * on the Android side -- which is how such leftovers are recognised.
 */
class UserlandProcesses(private val pids: Set<Int>) {

    fun isEmpty(): Boolean = pids.isEmpty()

    fun killAll() {
        for (pid in pids) {
            runCatching { Os.kill(pid, OsConstants.SIGKILL) }
                .onFailure { Logger.d("cannot kill $pid: $it") }
        }
        if (pids.isNotEmpty()) Logger.i("killed userland processes: $pids")
    }

    companion object {
        private const val PROOT = "libproot.so"

        /** Everything of a userland that outlived its app process: a proot still
         *  running with its tree, and processes whose proot is already gone. */
        fun leftovers(): UserlandProcesses =
            UserlandProcesses(collect().pids + orphans().pids)

        /** proot plus every process descending from it. */
        fun collect(): UserlandProcesses {
            val parents = HashMap<Int, Int>()
            val roots = HashSet<Int>()
            scan { pid, ppid, argv0 ->
                parents[pid] = ppid
                if (argv0.endsWith(PROOT)) roots += pid
            }
            val all = HashSet<Int>(roots)
            var grew = true
            while (grew) {
                grew = false
                for ((pid, ppid) in parents) {
                    if (pid !in all && ppid in all) {
                        all += pid
                        grew = true
                    }
                }
            }
            return UserlandProcesses(all)
        }

        /** Processes of a userland whose proot is gone (reparented to init). */
        fun orphans(): UserlandProcesses {
            val found = HashSet<Int>()
            scan { pid, ppid, argv0 ->
                if (ppid == 1 && argv0.startsWith("/") && !File(argv0).exists()) found += pid
            }
            return UserlandProcesses(found)
        }

        private fun scan(visit: (pid: Int, ppid: Int, argv0: String) -> Unit) {
            val entries = File("/proc").list() ?: return
            for (name in entries) {
                val pid = name.toIntOrNull() ?: continue
                val dir = File("/proc", name)
                val stat = runCatching { File(dir, "stat").readText() }.getOrNull() ?: continue
                // "pid (comm) state ppid ..."; comm may contain spaces and parentheses.
                val afterComm = stat.substring(stat.lastIndexOf(')') + 2).split(' ')
                val ppid = afterComm.getOrNull(1)?.toIntOrNull() ?: continue
                val argv0 = runCatching {
                    File(dir, "cmdline").readBytes().toString(Charsets.UTF_8).substringBefore('\u0000')
                }.getOrDefault("")
                visit(pid, ppid, argv0)
            }
        }
    }
}
