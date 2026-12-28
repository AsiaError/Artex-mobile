package com.artexm

import android.content.Context
import android.system.Os
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream

object RuntimeInstaller {
    private const val RUNTIME_STAMP = "runtime-pg18-v3"
    private const val ARTEX_STAMP = "artex-2.2.0-mobile-v1"

    data class Paths(val root: File) {
        val usr = File(root, "usr")
        val usrBin = File(usr, "bin")
        val usrLib = File(usr, "lib")
        val usrTmp = File(usr, "tmp")
        val usrVarTmp = File(usr, "var/tmp")
        val usrEtc = File(usr, "etc")
        val pgLib = File(usrLib, "postgresql")
        val pgShare = File(usr, "share/postgresql")
        val certFile = File(usr, "etc/tls/cert.pem")
        val bin = File(root, "bin")
        val artexBin = File(bin, "artex")
        val home = File(root, "home")
        val tmp = File(root, "tmp")
        val data = File(root, "data")
        val keys = File(root, "keys")
        val skills = File(root, "skills")
        val wordlists = File(root, "wordlists")
        val pgData = File(root, "pgdata")
        val configJson = File(root, "config.json")
        val runtimeMarker = File(root, ".$RUNTIME_STAMP.ready")
        val artexMarker = File(root, ".$ARTEX_STAMP.ready")

        fun ensureDirs() {
            listOf(usr, usrTmp, usrVarTmp, usrEtc, bin, home, tmp, data, keys, skills, wordlists).forEach {
                if (!it.exists()) it.mkdirs()
            }
            try { Os.chmod(tmp.absolutePath, 0x1ff) } catch (_: Throwable) {}
            try { Os.chmod(usrTmp.absolutePath, 0x1ff) } catch (_: Throwable) {}
            try { Os.chmod(usrVarTmp.absolutePath, 0x1ff) } catch (_: Throwable) {}
            try { Os.chmod(keys.absolutePath, 0x1c0) } catch (_: Throwable) {}
        }
    }

    fun paths(ctx: Context): Paths = Paths(ctx.filesDir)

    fun buildEnv(ctx: Context, extra: Map<String, String> = emptyMap()): Map<String, String> {
        val p = paths(ctx)
        val env = LinkedHashMap<String, String>()
        env["HOME"] = p.home.absolutePath
        // Use usr/tmp to match libandroid-shmem & libandroid-posix-semaphore hardcoded paths
        env["TMPDIR"] = p.usrTmp.absolutePath
        env["TEMP"] = p.usrTmp.absolutePath
        env["TMP"] = p.usrTmp.absolutePath
        env["PREFIX"] = p.usr.absolutePath
        env["PATH"] = "${p.bin.absolutePath}:${p.usrBin.absolutePath}:/system/bin:/system/xbin"
        env["LD_LIBRARY_PATH"] = p.usrLib.absolutePath
        env["PGDATA"] = p.pgData.absolutePath
        env["PGHOST"] = "127.0.0.1"
        env["PGPORT"] = AppPrefs.pgPort(ctx).toString()
        env["PGUSER"] = "artex"
        env["PGDATABASE"] = "artex"
        env["PGSYSCONFDIR"] = File(p.usr, "etc").absolutePath
        env["LC_ALL"] = "C"
        env["LANG"] = "C"
        if (p.certFile.exists()) {
            env["SSL_CERT_FILE"] = p.certFile.absolutePath
            env["CURL_CA_BUNDLE"] = p.certFile.absolutePath
        }
        env["SHELL"] = File(p.usrBin, "bash").absolutePath
        env["ARTEX_ALLOW_UNISOLATED"] = "1"
        env["ARTEX_MOBILE_NO_AUTH"] = "1"
        env["ARTEX_MOBILE_SESSION_TOKEN"] = AppPrefs.mobileSessionToken(ctx)
        env["ARTEX_CONFIG"] = p.configJson.absolutePath
        env["ARTEX_JWT_KEY_DIR"] = p.keys.absolutePath
        env["ARTEX_SKILL_DIR"] = p.skills.absolutePath
        env["ARTEX_PG_DSN"] = AppPrefs.effectiveDsn(ctx)
        env["ARTEX_DNS_SERVER"] = "1.1.1.1:53,8.8.8.8:53"
        env.putAll(extra)
        return env
    }

    fun ensureInstalled(ctx: Context) {
        val p = paths(ctx)
        p.ensureDirs()

        if (!p.runtimeMarker.exists() || !File(p.usrBin, "postgres").exists()) {
            AppState.updatePhase(EnginePhase.INSTALLING, "Unpacking PostgreSQL & shell runtime…", 10)
            AppState.appendLog(LogSource.SYS, "Extracting bundled PostgreSQL 18.7 + bash runtime…")
            extractTarGzAsset(ctx, "runtime.bin", p.root, 10, 62)
            normalizeRuntimePermissions(p.usr, p)
            val shFile = File(p.usrBin, "sh")
            if (!shFile.exists()) {
                try { Os.symlink("bash", shFile.absolutePath) } catch (_: Throwable) {}
            }
            p.runtimeMarker.writeText("ok\n")
            AppState.appendLog(LogSource.SYS, "Runtime unpacked successfully.")
        }

        if (!p.artexMarker.exists() || !p.artexBin.exists()) {
            AppState.updatePhase(EnginePhase.INSTALLING, "Unpacking ARTEX arm64 engine & UI…", 65)
            AppState.appendLog(LogSource.SYS, "Extracting ARTEX backend binary (with embedded web UI)…")
            extractGzAsset(ctx, "artex.bin", p.artexBin)
            try { Os.chmod(p.artexBin.absolutePath, 0x1ed) } catch (_: Throwable) {
                p.artexBin.setExecutable(true, false)
            }
            AppState.updatePhase(EnginePhase.INSTALLING, "Unpacking skills & wordlists…", 82)
            extractTarGzAsset(ctx, "artex_assets.bin", p.root, 82, 92)
            p.artexMarker.writeText("ok\n")
            AppState.appendLog(LogSource.SYS, "ARTEX engine, skills, and wordlists ready.")
        }

        writeConfigJson(ctx, p)
        val hosts = File(p.usrEtc, "hosts")
        if (!hosts.exists()) {
            hosts.writeText("127.0.0.1 localhost\n::1 localhost\n")
        }
        try { Os.chmod(hosts.absolutePath, 0x1a4) } catch (_: Throwable) {}
        val resolv = File(p.usrEtc, "resolv.conf")
        if (!resolv.exists()) {
            resolv.writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
        }
        try { Os.chmod(resolv.absolutePath, 0x1a4) } catch (_: Throwable) {}
        AppState.updatePhase(EnginePhase.INSTALLING, "Runtime ready", 95)
    }

    fun writeConfigJson(ctx: Context, p: Paths = paths(ctx)) {
        if (p.configJson.exists()) {
            val current = try { p.configJson.readText() } catch (_: Throwable) { "" }
            if (!current.contains("/opt/artex/skills")) return
        }
        p.configJson.writeText("{}\n")
    }

    fun ensurePostgresInitialized(ctx: Context) {
        val p = paths(ctx)
        val pgVersionFile = File(p.pgData, "PG_VERSION")
        if (pgVersionFile.exists()) {
            writePostgresConfOverlay(ctx, p)
            return
        }

        AppState.updatePhase(EnginePhase.STARTING_DB, "Initializing PostgreSQL database cluster…", 96)
        AppState.appendLog(LogSource.PG, "Running initdb (first-time database setup)…")
        if (p.pgData.exists()) {
            p.pgData.deleteRecursively()
        }
        p.pgData.mkdirs()

        val initdb = File(p.usrBin, "initdb").absolutePath
        val pb = ProcessBuilder(
            initdb,
            "-D", p.pgData.absolutePath,
            "-L", p.pgShare.absolutePath,
            "-U", "artex",
            "--encoding=UTF8",
            "--no-locale",
            "--auth=trust",
            "--auth-host=trust",
            "--auth-local=trust",
        )
        pb.environment().putAll(buildEnv(ctx))
        pb.redirectErrorStream(true)
        val proc = pb.start()
        proc.inputStream.bufferedReader().forEachLine { line ->
            AppState.appendLog(LogSource.PG, line)
        }
        val code = proc.waitFor()
        if (code != 0) {
            throw RuntimeException("PostgreSQL initdb failed with exit code $code")
        }

        writePostgresConfOverlay(ctx, p)
        AppState.appendLog(LogSource.PG, "PostgreSQL cluster initialized.")
    }

    private fun writePostgresConfOverlay(ctx: Context, p: Paths) {
        val confFile = File(p.pgData, "postgresql.conf")
        if (!confFile.exists()) return
        val pgPort = AppPrefs.pgPort(ctx)
        val marker = "# ARTEX_MOBILE_OVERRIDES"
        val current = confFile.readText()
        val stripped = if (current.contains(marker)) {
            current.substringBefore(marker).trimEnd()
        } else {
            current.trimEnd()
        }
        val overlay = """
            $stripped

            $marker
            listen_addresses = '127.0.0.1'
            port = $pgPort
            max_connections = 45
            shared_buffers = 32MB
            work_mem = 4MB
            maintenance_work_mem = 16MB
            dynamic_library_path = '${p.pgLib.absolutePath}'
            unix_socket_directories = '${p.usrTmp.absolutePath}'
            ssl = off
            fsync = on
            synchronous_commit = off
            wal_level = minimal
            max_wal_senders = 0
            log_destination = 'stderr'
            logging_collector = off
        """.trimIndent() + "\n"
        confFile.writeText(overlay)

        val hba = File(p.pgData, "pg_hba.conf")
        hba.writeText(
            """
            local   all   all                     trust
            host    all   all   127.0.0.1/32      trust
            host    all   all   ::1/128           trust
            """.trimIndent() + "\n"
        )
    }

    fun resetDatabase(ctx: Context) {
        val p = paths(ctx)
        if (p.pgData.exists()) p.pgData.deleteRecursively()
        if (p.data.exists()) p.data.deleteRecursively()
        if (p.keys.exists()) p.keys.deleteRecursively()
        p.ensureDirs()
        AppState.appendLog(LogSource.SYS, "Database, runtime data, and keys reset.")
    }

    fun storageUsageMb(ctx: Context): String {
        val bytes = dirSize(ctx.filesDir)
        return String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    }

    private fun dirSize(f: File): Long {
        if (!f.exists()) return 0L
        if (f.isFile) return f.length()
        val children = f.listFiles() ?: return 0L
        var sum = 0L
        for (c in children) {
            sum += try {
                if (isSymlink(c)) 0L else dirSize(c)
            } catch (_: Throwable) { 0L }
        }
        return sum
    }

    private fun isSymlink(file: File): Boolean =
        try {
            val st = Os.lstat(file.absolutePath)
            android.system.OsConstants.S_ISLNK(st.st_mode)
        } catch (_: Throwable) {
            false
        }

    private fun normalizeRuntimePermissions(usrDir: File, p: Paths) {
        val binPrefix = p.usrBin.absolutePath
        val libexecPrefix = File(p.usr, "libexec").absolutePath
        val usrTmpPath = p.usrTmp.absolutePath
        val usrVarTmpPath = p.usrVarTmp.absolutePath

        fun walk(f: File) {
            if (isSymlink(f)) return
            val path = f.absolutePath
            if (f.isDirectory) {
                val dirMode = if (path == usrTmpPath || path == usrVarTmpPath) 0x1ff else 0x1ed
                try { Os.chmod(path, dirMode) } catch (_: Throwable) {}
                f.listFiles()?.forEach { walk(it) }
            } else if (f.isFile) {
                val isExe = path.startsWith("$binPrefix/") ||
                    path.startsWith("$libexecPrefix/") ||
                    f.name.endsWith(".so") ||
                    f.name.contains(".so.")
                val mode = if (isExe) 0x1ed else 0x1a4
                try { Os.chmod(path, mode) } catch (_: Throwable) {}
            }
        }

        if (usrDir.isDirectory) {
            walk(usrDir)
        }
        p.ensureDirs()
    }

    private fun extractGzAsset(ctx: Context, assetName: String, outFile: File) {
        outFile.parentFile?.mkdirs()
        if (outFile.exists()) outFile.delete()
        ctx.assets.open(assetName).use { raw ->
            GZIPInputStream(BufferedInputStream(raw, 65536)).use { gz ->
                BufferedOutputStream(FileOutputStream(outFile), 65536).use { out ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = gz.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
        }
    }

    private fun extractTarGzAsset(
        ctx: Context,
        assetName: String,
        targetDir: File,
        startPct: Int,
        endPct: Int,
    ) {
        val totalHint = try {
            ctx.assets.openFd(assetName).use { it.length.coerceAtLeast(1L) }
        } catch (_: Throwable) {
            1L
        }
        var extractedCount = 0
        ctx.assets.open(assetName).use { raw ->
            val counting = CountingInputStream(BufferedInputStream(raw, 65536))
            GZIPInputStream(counting, 65536).use { gz ->
                TarArchiveInputStream(gz).use { tar ->
                    var entry: TarArchiveEntry?
                    val buf = ByteArray(65536)
                    while (tar.nextEntry.also { entry = it } != null) {
                        val e = entry ?: continue
                        val rel = e.name.removePrefix("./").trimStart('/')
                        if (rel.isEmpty() || rel.contains("..")) continue
                        val outFile = File(targetDir, rel)
                        if (e.isDirectory) {
                            outFile.mkdirs()
                        } else if (e.isSymbolicLink) {
                            outFile.parentFile?.mkdirs()
                            try {
                                if (isSymlink(outFile) || outFile.exists()) outFile.delete()
                                Os.symlink(e.linkName, outFile.absolutePath)
                            } catch (_: Throwable) {}
                        } else if (e.isLink) {
                            val linkTarget = File(targetDir, e.linkName.removePrefix("./").trimStart('/'))
                            outFile.parentFile?.mkdirs()
                            try {
                                if (outFile.exists()) outFile.delete()
                                Os.link(linkTarget.absolutePath, outFile.absolutePath)
                            } catch (_: Throwable) {
                                if (linkTarget.exists()) linkTarget.copyTo(outFile, overwrite = true)
                            }
                        } else {
                            outFile.parentFile?.mkdirs()
                            if (isSymlink(outFile) || outFile.exists()) outFile.delete()
                            BufferedOutputStream(FileOutputStream(outFile), 65536).use { out ->
                                while (true) {
                                    val n = tar.read(buf)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                }
                            }
                            val mode = e.mode and 0x1ff
                            if (mode > 0) {
                                try { Os.chmod(outFile.absolutePath, mode) } catch (_: Throwable) {}
                            }
                        }
                        extractedCount++
                        if (extractedCount % 60 == 0 && totalHint > 1L) {
                            val frac = (counting.bytesRead.toDouble() / totalHint.toDouble()).coerceIn(0.0, 1.0)
                            val pct = startPct + ((endPct - startPct) * frac).toInt()
                            AppState.updatePhase(EnginePhase.INSTALLING, "Unpacking runtime ($extractedCount files)…", pct)
                        }
                    }
                }
            }
        }
    }

    private class CountingInputStream(private val delegate: InputStream) : InputStream() {
        var bytesRead: Long = 0L
        override fun read(): Int {
            val r = delegate.read()
            if (r >= 0) bytesRead++
            return r
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) bytesRead += n
            return n
        }
        override fun close() = delegate.close()
    }
}
