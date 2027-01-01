package dev.tortix.app.runtime

import android.content.Context
import java.io.File

/**
 * Layout of the tortix directories inside the app's no-backup storage:
 *
 * ```
 * tortix/
 *   rootfs/          the Debian 13 system, becomes / inside proot
 *   home/            (unused today) reserved for a separate /home
 *   run/             becomes /run/tortix: control socket, pulse socket, resolver file
 *   tmp/             becomes /tmp and holds the X11 socket shared with Termux:X11
 *   log/             tortix-init and X server output
 *   images/          downloaded rootfs images
 *   proot-tmp/       PROOT_TMP_DIR
 * ```
 */
class TortixDirs(val base: File) {
    val root = File(base, "tortix")
    val rootfs = File(root, "rootfs")
    val run = File(root, "run")
    val tmp = File(root, "tmp")
    val log = File(root, "log")
    val images = File(root, "images")
    val prootTmp = File(root, "proot-tmp")
    val pulse = File(run, "pulse")

    val initLog = File(log, "tortix-init.log")
    val x11Log = File(log, "termux-x11.log")
    val imageInfo = File(root, "image.properties")

    fun ensure() {
        for (dir in listOf(root, rootfs, run, tmp, log, images, prootTmp, pulse)) {
            dir.mkdirs()
        }
    }

    companion object {
        fun from(context: Context): TortixDirs = TortixDirs(File(context.noBackupFilesDir, "tortix"))
    }
}
