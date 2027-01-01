package dev.tortix.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

class ProotCommandTest {
    private val nativeLibDir = File("/data/app/dev.tortix.app/lib/arm64")
    private val dirs = TortixDirs(File("/data/user/0/dev.tortix.app/no_backup"))

    /** `-b host` binds to the same path; `-b host:guest` to guest. */
    private fun pairs(argv: List<String>): List<Pair<String, String>> =
        argv.windowed(2, 1).filter { it[0] == "-b" }.map { arg ->
            val host = arg[1].substringBefore(':')
            host to if (':' in arg[1]) arg[1].substringAfter(':') else host
        }

    @Test
    fun `argv starts proot with the init command and the documented options`() {
        val argv = ProotCommand.args(nativeLibDir, dirs, RuntimeConfig())
        assertEquals("/data/app/dev.tortix.app/lib/arm64/libproot.so", argv.first())
        assertTrue(argv.containsAll(listOf("--kill-on-exit", "--link2symlink", "--root-id")))
        assertEquals(listOf("-r", dirs.rootfs.absolutePath), argv.subList(argv.indexOf("-r"), argv.indexOf("-r") + 2))
        assertEquals("/usr/bin/tortix-init", argv.last())
        assertEquals("/home/tortix", argv[argv.indexOf("-w") + 1])
    }

    @Test
    fun `binds kernel views, storage and the android-side files`() {
        val argv = ProotCommand.args(nativeLibDir, dirs, RuntimeConfig(), extraBinds = listOf("/storage/1234-5678" to "/media/usb"))
        val binds = pairs(argv).toMap()
        for (host in listOf("/dev", "/proc", "/sys", "/sdcard", "/storage")) {
            assertEquals(host, binds[host])
        }
        assertEquals("/media/usb", binds["/storage/1234-5678"])
        assertEquals("/run/tortix", binds[dirs.run.absolutePath])
        assertEquals("/etc/resolv.conf", binds[File(dirs.run, "resolv.conf").absolutePath])
        assertEquals("/etc/hostname", binds[File(dirs.run, "hostname").absolutePath])
        assertEquals("/tmp", binds[dirs.tmp.absolutePath])
    }

    @Test
    fun `a custom command replaces tortix-init`() {
        val argv = ProotCommand.args(nativeLibDir, dirs, RuntimeConfig(), command = listOf("/bin/ls", "/"))
        assertEquals(listOf("/bin/ls", "/"), argv.takeLast(2))
    }

    @Test
    fun `verbosity is passed as a value, not as repeated flags`() {
        fun flags(cfg: RuntimeConfig) = ProotCommand.args(nativeLibDir, dirs, cfg).filter { it.startsWith("-v") }
        assertEquals(listOf("-v"), flags(RuntimeConfig()))
        val argv = ProotCommand.args(nativeLibDir, dirs, RuntimeConfig(verbose = 3))
        assertEquals("3", argv[argv.indexOf("-v") + 1])
        assertEquals(emptyList<String>(), flags(RuntimeConfig(verbose = 0)))
    }

    @Test
    fun `environment carries proot paths and the session settings`() {
        // The loader file is not present in this JVM test, so proot's embedded copy is used.
        val env = ProotCommand.env(
            nativeLibDir, dirs,
            RuntimeConfig(lang = "en_US.UTF-8", session = "shell", verbose = 3),
        )
        assertEquals(dirs.prootTmp.absolutePath, env["PROOT_TMP_DIR"])
        assertFalse(env.containsKey("PROOT_LOADER"))
        assertEquals(":0", env["DISPLAY"])
        assertEquals("en_US.UTF-8", env["LANG"])
        assertEquals("shell", env["TORTIX_SESSION"])
        assertEquals("debug", env["TORTIX_LOG"])
        assertEquals("unix:/run/tortix/pulse/native", env["PULSE_SERVER"])
        assertFalse(ProotCommand.env(nativeLibDir, dirs, RuntimeConfig()).containsKey("TORTIX_SESSION"))
    }

    @Test
    fun `standalone loader is used when it exists`() {
        val libDir = createTempDir("tortix-libs")
        File(libDir, "libproot_loader.so").writeBytes(byteArrayOf(1))
        try {
            val env = ProotCommand.env(libDir, dirs, RuntimeConfig())
            assertEquals(File(libDir, "libproot_loader.so").absolutePath, env["PROOT_LOADER"])
        } finally {
                File(libDir, "libproot_loader.so").delete()
                libDir.delete()
        }
    }

    @Test
    fun `android locales map to generated ones`() {
        assertEquals("zh_CN.UTF-8", ProotCommand.langFor(Locale.SIMPLIFIED_CHINESE))
        assertEquals("zh_TW.UTF-8", ProotCommand.langFor(Locale.TRADITIONAL_CHINESE))
        assertEquals("ja_JP.UTF-8", ProotCommand.langFor(Locale.JAPANESE))
        assertEquals("en_GB.UTF-8", ProotCommand.langFor(Locale.UK))
        assertEquals("en_US.UTF-8", ProotCommand.langFor(Locale.FRANCE))
        assertEquals("en_US.UTF-8", ProotCommand.langFor(Locale.ROOT))
    }

    @Test
    fun `hostnames are sanitised`() {
        assertEquals("pixel-8-pro", ProotCommand.sanitizeHostname("Pixel 8 Pro"))
        assertEquals("tortix", ProotCommand.sanitizeHostname("---"))
        assertEquals(63, ProotCommand.sanitizeHostname("x".repeat(200)).length)
        assertTrue(ProotCommand.sanitizeHostname("SM-X910N").all { it.isLetterOrDigit() || it == '-' || it == '.' })
    }

    @Test
    fun `resolver file lists up to three distinct servers`() {
        assertEquals(
            "nameserver 1.1.1.1\nnameserver 223.5.5.5\nnameserver 8.8.8.8\n",
            ProotCommand.resolvConf(listOf("1.1.1.1", "1.1.1.1", "223.5.5.5", "8.8.8.8", "9.9.9.9")),
        )
        assertEquals("", ProotCommand.resolvConf(listOf(" ", "")))
    }

    @Test
    fun `x11 dpi follows android density`() {
        assertEquals(96, ProotCommand.x11Dpi(160))
        assertEquals(192, ProotCommand.x11Dpi(320))
        assertEquals(252, ProotCommand.x11Dpi(420))
        assertEquals(384, ProotCommand.x11Dpi(1400))
        assertEquals(96, ProotCommand.x11Dpi(80))
    }
}
