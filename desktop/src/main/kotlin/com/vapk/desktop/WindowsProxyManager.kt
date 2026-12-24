package com.vapk.desktop

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Properties
import java.util.concurrent.TimeUnit

/**
 * Optional Windows system proxy toggle. Never enabled automatically by the app; the user turns it
 * on only when needed. The previous WinINET proxy values are backed up and restored on disable or
 * app exit.
 */
object WindowsProxyManager {
    private const val REG_PATH = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings"
    private const val DEFAULT_BYPASS = "localhost;127.*;10.*;172.16.*;172.17.*;172.18.*;172.19.*;172.20.*;172.21.*;172.22.*;172.23.*;172.24.*;172.25.*;172.26.*;172.27.*;172.28.*;172.29.*;172.30.*;172.31.*;192.168.*;<local>"

    fun isSupported(): Boolean = System.getProperty("os.name").lowercase().contains("win")

    private fun backupFile(): File = File(DesktopStore.dataDir(), "proxy_backup.properties")

    private data class Snapshot(
        val enabled: String?,
        val server: String?,
        val override: String?,
        val autoConfig: String?,
    )

    private fun run(vararg args: String): Pair<Int, String> {
        val pb = ProcessBuilder(*args)
        pb.redirectErrorStream(true)
        val p = pb.start()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        if (!p.waitFor(8, TimeUnit.SECONDS)) {
            runCatching { p.destroyForcibly() }
            return 124 to out
        }
        return p.exitValue() to out
    }

    private fun query(name: String): String? {
        val (code, out) = run("reg", "query", REG_PATH, "/v", name)
        if (code != 0) return null
        val line = out.lineSequence().firstOrNull { it.trim().startsWith(name, ignoreCase = true) } ?: return null
        val parts = line.trim().split(Regex("\\s+"), limit = 3)
        return parts.getOrNull(2)?.trim()
    }

    private fun setString(name: String, value: String) {
        run("reg", "add", REG_PATH, "/v", name, "/t", "REG_SZ", "/d", value, "/f")
    }

    private fun setDword(name: String, value: Int) {
        run("reg", "add", REG_PATH, "/v", name, "/t", "REG_DWORD", "/d", value.toString(), "/f")
    }

    private fun deleteValue(name: String) {
        run("reg", "delete", REG_PATH, "/v", name, "/f")
    }

    private fun snapshot(): Snapshot = Snapshot(
        enabled = query("ProxyEnable"),
        server = query("ProxyServer"),
        override = query("ProxyOverride"),
        autoConfig = query("AutoConfigURL"),
    )

    private fun saveBackup(s: Snapshot) {
        val p = Properties()
        s.enabled?.let { p.setProperty("enabled", it) }
        s.server?.let { p.setProperty("server", it) }
        s.override?.let { p.setProperty("override", it) }
        s.autoConfig?.let { p.setProperty("autoConfig", it) }
        FileOutputStream(backupFile()).use { p.store(it, "Vapk system proxy backup") }
    }

    private fun loadBackup(): Snapshot? {
        val f = backupFile()
        if (!f.isFile) return null
        val p = Properties()
        runCatching { FileInputStream(f).use { p.load(it) } }
        return Snapshot(
            enabled = p.getProperty("enabled"),
            server = p.getProperty("server"),
            override = p.getProperty("override"),
            autoConfig = p.getProperty("autoConfig"),
        )
    }

    private fun restoreSnapshot(s: Snapshot) {
        if (s.enabled == null) {
            deleteValue("ProxyEnable")
        } else {
            val n = Regex("0x([0-9a-fA-F]+)").find(s.enabled)?.groupValues?.getOrNull(1)?.toIntOrNull(16)
                ?: s.enabled.toIntOrNull()
            if (n != null) setDword("ProxyEnable", if (n != 0) 1 else 0)
        }
        if (s.server == null) deleteValue("ProxyServer") else setString("ProxyServer", s.server)
        if (s.override == null) deleteValue("ProxyOverride") else setString("ProxyOverride", s.override)
        if (s.autoConfig == null) deleteValue("AutoConfigURL") else setString("AutoConfigURL", s.autoConfig)
        notifyChanged()
    }

    private fun notifyChanged() {
        runCatching {
            run("rundll32.exe", "user32.dll,UpdatePerUserSystemParameters")
        }
    }

    /** Enable system proxy to 127.0.0.1:httpPort, preserving the previous settings in a backup. */
    @Synchronized
    fun enable(httpPort: Int): Result<Unit> {
        if (!isSupported()) return Result.failure(IllegalStateException("仅 Windows 支持系统代理开关"))
        return runCatching {
            if (!backupFile().exists()) saveBackup(snapshot())
            setDword("ProxyEnable", 1)
            setString("ProxyServer", "127.0.0.1:$httpPort")
            val backup = loadBackup()
            if (backup?.override == null) setString("ProxyOverride", DEFAULT_BYPASS)
            // AutoConfigURL can override the manual proxy; temporarily remove and restore on disable.
            deleteValue("AutoConfigURL")
            notifyChanged()
        }
    }

    /** Disable the system proxy and restore values captured before [enable]. */
    @Synchronized
    fun disable(): Result<Unit> {
        if (!isSupported()) return Result.success(Unit)
        return runCatching {
            val backup = loadBackup()
            if (backup != null) {
                restoreSnapshot(backup)
                backupFile().delete()
            } else {
                setDword("ProxyEnable", 0)
                notifyChanged()
            }
        }
    }

    /** If a previous run crashed while system proxy was enabled, restore the saved settings. */
    @Synchronized
    fun recoverStaleBackup() {
        if (!isSupported()) return
        if (backupFile().exists()) {
            runCatching { disable() }
        }
    }
}
