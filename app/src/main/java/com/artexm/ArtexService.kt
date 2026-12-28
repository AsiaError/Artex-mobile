package com.artexm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ArtexService : Service() {
    companion object {
        const val ACTION_START = "com.artexm.action.START"
        const val ACTION_STOP = "com.artexm.action.STOP"
        const val ACTION_RESTART = "com.artexm.action.RESTART"

        private const val CHANNEL_ID = "artex_engine_channel"
        private const val NOTIF_ID = 8787

        fun startEngine(ctx: Context) {
            val i = Intent(ctx, ArtexService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }

        fun restartEngine(ctx: Context) {
            val i = Intent(ctx, ArtexService::class.java).setAction(ACTION_RESTART)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }

        fun stopEngine(ctx: Context) {
            val i = Intent(ctx, ArtexService::class.java).setAction(ACTION_STOP)
            ctx.startService(i)
        }
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val stopping = AtomicBoolean(false)

    @Volatile
    private var pgProcess: Process? = null

    @Volatile
    private var artexProcess: Process? = null

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification("Initializing ARTEX engine…"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action ?: ACTION_START) {
            ACTION_STOP -> {
                worker.execute {
                    stopAllProcesses()
                    releaseWakeLock()
                    AppState.updatePhase(EnginePhase.STOPPED, "Engine stopped", 0)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
            ACTION_RESTART -> {
                worker.execute {
                    stopAllProcesses()
                    bootSequence()
                }
            }
            else -> {
                worker.execute {
                    if (AppState.phase == EnginePhase.RUNNING && artexProcess?.isAlive == true) {
                        updateNotification("Running on :${AppPrefs.consolePort(this)}")
                        return@execute
                    }
                    bootSequence()
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopAllProcesses()
        releaseWakeLock()
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun bootSequence() {
        if (artexProcess?.isAlive == true || pgProcess?.isAlive == true) {
            stopAllProcesses()
        }
        stopping.set(false)
        try {
            acquireEngineWakeLock()
            ensureFreePorts()

            // 1. Ensure bundled runtime + ARTEX arm64 binary + skills are unpacked
            updateNotification("Preparing runtime…")
            RuntimeInstaller.ensureInstalled(this)

            // 2. Start embedded PostgreSQL 18.7 unless external DSN mode is enabled
            val useExternal = AppPrefs.useExternalDb(this) && AppPrefs.externalDsn(this).isNotBlank()
            if (!useExternal) {
                RuntimeInstaller.ensurePostgresInitialized(this)
                startLocalPostgres()
            } else {
                AppState.pgHealthy = true
                AppState.appendLog(LogSource.SYS, "Using external PostgreSQL DSN (embedded DB skipped).")
            }

            if (stopping.get()) return

            // 3. Start ARTEX backend + embedded static Web UI
            startArtexBackend()

            // 4. Wait for /api/health
            val healthy = waitForHttpHealth(AppPrefs.healthUrl(this), 45_000L)
            AppState.artexHealthy = healthy
            if (healthy) {
                val port = AppPrefs.consolePort(this)
                val bindHint = if (AppPrefs.lanAccess(this)) "LAN :$port" else "127.0.0.1:$port"
                AppState.updatePhase(EnginePhase.RUNNING, "Running ($bindHint)", 100)
                updateNotification("Running · $bindHint")
                AppState.appendLog(LogSource.SYS, "ARTEX console ready at ${AppPrefs.consoleUrl(this)}")
            } else if (artexProcess?.isAlive == true) {
                AppState.updatePhase(EnginePhase.RUNNING, "Started (waiting for health…)", 100)
                updateNotification("Running · checking health…")
                AppState.appendLog(LogSource.SYS, "Health endpoint slow to answer; console may still be migrating.", isError = true)
            } else {
                AppState.updatePhase(EnginePhase.ERROR, "ARTEX exited unexpectedly — check Terminal", 0)
                updateNotification("Error — open Terminal for logs")
            }
        } catch (t: Throwable) {
            AppState.appendLog(LogSource.SYS, "Startup error: ${t.message}", isError = true)
            AppState.updatePhase(EnginePhase.ERROR, t.message ?: "Startup failed", 0)
            updateNotification("Startup failed — tap to inspect")
        }
    }

    private fun startLocalPostgres() {
        val p = RuntimeInstaller.paths(this)
        val pgPort = AppPrefs.pgPort(this)

        // Never assume that an open TCP port belongs to ARTEX. Another Android
        // app may own the configured port; verify PostgreSQL's data_directory before
        // reusing it, otherwise select a different port and leave the other service alone.
        if (isOurPostgres(p, pgPort)) {
            AppState.pgHealthy = true
            AppState.appendLog(LogSource.PG, "ARTEX PostgreSQL already listening on 127.0.0.1:$pgPort")
            ensureArtexDatabaseExists(p)
            return
        }
        if (isTcpOpen("127.0.0.1", pgPort) || !isPortBindable("127.0.0.1", pgPort)) {
            val replacement = findFreePort()
            AppPrefs.setPgPort(this, replacement)
            AppState.appendLog(
                LogSource.PG,
                "Configured PostgreSQL port $pgPort belongs to another service; ARTEX moved to $replacement without stopping it.",
            )
            startLocalPostgres()
            return
        }

        // Remove stale postmaster.pid after a hard OS kill
        val pidFile = File(p.pgData, "postmaster.pid")
        if (pidFile.exists()) {
            AppState.appendLog(LogSource.PG, "Removing stale postmaster.pid")
            pidFile.delete()
        }

        AppState.updatePhase(EnginePhase.STARTING_DB, "Starting PostgreSQL 18.7…", 97)
        updateNotification("Starting PostgreSQL database…")
        AppState.appendLog(LogSource.PG, "Launching postgres on 127.0.0.1:$pgPort…")

        val pgBin = File(p.usrBin, "postgres").absolutePath
        val pb = ProcessBuilder(
            pgBin,
            "-D", p.pgData.absolutePath,
            "-k", p.usrTmp.absolutePath,
            "-h", "127.0.0.1",
            "-p", pgPort.toString(),
        )
        pb.environment().putAll(RuntimeInstaller.buildEnv(this))
        pb.directory(p.pgData)
        val proc = pb.start()
        pgProcess = proc
        pipeStream(proc.inputStream, LogSource.PG, false)
        pipeStream(proc.errorStream, LogSource.PG, false)

        val ready = waitForPostgres(p, pgPort, 30_000L)
        if (!ready) {
            // A listener may have appeared after the initial bind check. Never
            // treat that listener as our database; retry on a newly allocated port.
            if (proc.isAlive) {
                proc.destroy()
                try { proc.waitFor(2, TimeUnit.SECONDS) } catch (_: Throwable) {}
                if (proc.isAlive) proc.destroyForcibly()
            }
            if (!isPortBindable("127.0.0.1", pgPort)) {
                val replacement = findFreePort()
                AppPrefs.setPgPort(this, replacement)
                AppState.appendLog(
                    LogSource.PG,
                    "Port $pgPort was claimed during startup; retrying ARTEX PostgreSQL on $replacement.",
                )
                startLocalPostgres()
                return
            }
            throw RuntimeException("ARTEX PostgreSQL did not become ready on port $pgPort. Check Terminal tab.")
        }
        AppState.pgHealthy = true
        AppState.appendLog(LogSource.PG, "PostgreSQL listening on 127.0.0.1:$pgPort")
        ensureArtexDatabaseExists(p)
    }

    private fun ensureArtexDatabaseExists(p: RuntimeInstaller.Paths) {
        try {
            val psql = File(p.usrBin, "psql").absolutePath
            val check = ProcessBuilder(
                psql, "-h", "127.0.0.1", "-p", AppPrefs.pgPort(this).toString(),
                "-U", "artex", "-d", "postgres", "-tAc",
                "SELECT 1 FROM pg_database WHERE datname='artex'",
            )
            check.environment().putAll(RuntimeInstaller.buildEnv(this))
            check.redirectErrorStream(true)
            val cp = check.start()
            val out = cp.inputStream.bufferedReader().readText().trim()
            cp.waitFor(10, TimeUnit.SECONDS)
            if (out != "1") {
                val createdb = File(p.usrBin, "createdb").absolutePath
                val cb = ProcessBuilder(
                    createdb, "-h", "127.0.0.1", "-p", AppPrefs.pgPort(this).toString(),
                    "-U", "artex", "artex",
                )
                cb.environment().putAll(RuntimeInstaller.buildEnv(this))
                cb.redirectErrorStream(true)
                val p2 = cb.start()
                p2.inputStream.bufferedReader().forEachLine { AppState.appendLog(LogSource.PG, it) }
                p2.waitFor(15, TimeUnit.SECONDS)
                AppState.appendLog(LogSource.PG, "Created database 'artex'")
            }
        } catch (t: Throwable) {
            AppState.appendLog(LogSource.PG, "ensureDatabase note: ${t.message}")
        }
    }

    private fun startArtexBackend() {
        val p = RuntimeInstaller.paths(this)
        val bindHost = if (AppPrefs.lanAccess(this)) "0.0.0.0" else "127.0.0.1"
        val consolePort = AppPrefs.consolePort(this)
        val proxyPort = AppPrefs.proxyPort(this)

        AppState.updatePhase(EnginePhase.STARTING_ARTEX, "Starting ARTEX backend on :$consolePort…", 99)
        updateNotification("Starting ARTEX console…")
        AppState.appendLog(LogSource.SYS, "Launching ARTEX (-addr $bindHost:$consolePort -proxy $bindHost:$proxyPort -exec-uid -1)")

        val pb = ProcessBuilder(
            p.artexBin.absolutePath,
            "-addr", "$bindHost:$consolePort",
            "-proxy", "$bindHost:$proxyPort",
            "-data", p.data.absolutePath,
            "-exec-uid", "-1",
        )
        pb.directory(p.root)
        pb.environment().putAll(
            RuntimeInstaller.buildEnv(
                this,
                mapOf("ARTEX_MOBILE_SESSION_TOKEN" to AppPrefs.mobileSessionToken(this)),
            )
        )
        val proc = pb.start()
        artexProcess = proc
        pipeStream(proc.inputStream, LogSource.ARTEX, false)
        pipeStream(proc.errorStream, LogSource.ARTEX, false)

        Thread {
            val code = try { proc.waitFor() } catch (_: InterruptedException) { -1 }
            AppState.artexHealthy = false
            if (!stopping.get() && artexProcess === proc) {
                AppState.appendLog(LogSource.SYS, "ARTEX process exited with code $code", isError = code != 0)
                AppState.updatePhase(EnginePhase.ERROR, "ARTEX stopped (exit $code)", 0)
                updateNotification("ARTEX stopped (exit $code)")
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun stopAllProcesses() {
        stopping.set(true)
        AppState.artexHealthy = false

        artexProcess?.let { proc ->
            AppState.appendLog(LogSource.SYS, "Stopping ARTEX backend…")
            proc.destroy()
            try { proc.waitFor(4, TimeUnit.SECONDS) } catch (_: Throwable) {}
            if (proc.isAlive) proc.destroyForcibly()
        }
        artexProcess = null

        val p = RuntimeInstaller.paths(this)
        // Only stop the process we launched or the cluster identified by ARTEX's
        // own PGDATA. A TCP listener on the configured port is never ours by default.
        if (pgProcess != null || isLocalPgCtlRunning(p)) {
            AppState.appendLog(LogSource.PG, "Stopping ARTEX PostgreSQL gracefully…")
            try {
                val pgCtl = File(p.usrBin, "pg_ctl")
                if (pgCtl.exists() && File(p.pgData, "PG_VERSION").exists()) {
                    val stopPb = ProcessBuilder(pgCtl.absolutePath, "-D", p.pgData.absolutePath, "stop", "-m", "fast")
                    stopPb.environment().putAll(RuntimeInstaller.buildEnv(this))
                    val sp = stopPb.start()
                    sp.waitFor(6, TimeUnit.SECONDS)
                }
            } catch (_: Throwable) {}
            pgProcess?.let { proc ->
                if (proc.isAlive) {
                    proc.destroy()
                    try { proc.waitFor(3, TimeUnit.SECONDS) } catch (_: Throwable) {}
                    if (proc.isAlive) proc.destroyForcibly()
                }
            }
        }
        pgProcess = null
        AppState.pgHealthy = false
    }

    private fun pipeStream(stream: java.io.InputStream, source: LogSource, isErr: Boolean) {
        Thread {
            try {
                stream.bufferedReader().forEachLine { line ->
                    AppState.appendLog(source, line, isErr)
                }
            } catch (_: Throwable) {}
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun waitForTcp(host: String, port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && !stopping.get()) {
            if (isTcpOpen(host, port)) return true
            if (pgProcess?.isAlive == false) return false
            try { Thread.sleep(250) } catch (_: InterruptedException) { return false }
        }
        return false
    }

    private fun ensureFreePorts() {
        val cPort = AppPrefs.consolePort(this)
        if (!isPortBindable("127.0.0.1", cPort)) {
            val free = findFreePort()
            AppPrefs.setConsolePort(this, free)
            AppState.appendLog(LogSource.SYS, "Port $cPort is occupied; switched console port to $free")
        }
        val pPort = AppPrefs.proxyPort(this)
        if (!isPortBindable("127.0.0.1", pPort) || pPort == AppPrefs.consolePort(this)) {
            val free = findFreePort()
            AppPrefs.setProxyPort(this, free)
            AppState.appendLog(LogSource.SYS, "Port $pPort is occupied; switched proxy port to $free")
        }
        val useExternal = AppPrefs.useExternalDb(this) && AppPrefs.externalDsn(this).isNotBlank()
        if (!useExternal) {
            val dbPort = AppPrefs.pgPort(this)
            if (!isPortBindable("127.0.0.1", dbPort)) {
                val free = findFreePort()
                AppPrefs.setPgPort(this, free)
                AppState.appendLog(
                    LogSource.PG,
                    "PostgreSQL port $dbPort is already bound by another service; ARTEX will use $free.",
                )
            }
        }
    }

    private fun findFreePort(): Int =
        ServerSocket().use { socket ->
            socket.reuseAddress = false
            socket.bind(InetSocketAddress("127.0.0.1", 0))
            socket.localPort
        }

    // A connect probe only detects listeners. Binding the exact address detects
    // occupied ports even when a service is not accepting connections yet.
    private fun isPortBindable(host: String, port: Int): Boolean =
        try {
            ServerSocket().use { socket ->
                socket.reuseAddress = false
                socket.bind(InetSocketAddress(host, port))
            }
            true
        } catch (_: Throwable) {
            false
        }

    private fun isTcpOpen(host: String, port: Int): Boolean =
        try {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), 350)
                true
            }
        } catch (_: Throwable) {
            false
        }

    private fun waitForPostgres(p: RuntimeInstaller.Paths, port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && !stopping.get()) {
            if (isTcpOpen("127.0.0.1", port) && isOurPostgres(p, port)) return true
            if (pgProcess?.isAlive == false) return false
            try { Thread.sleep(500) } catch (_: InterruptedException) { return false }
        }
        return false
    }

    private fun isOurPostgres(p: RuntimeInstaller.Paths, port: Int): Boolean {
        return try {
            val psql = File(p.usrBin, "psql").absolutePath
            val pb = ProcessBuilder(
                psql, "-h", "127.0.0.1", "-p", port.toString(),
                "-U", "artex", "-d", "postgres", "-tAc", "SHOW data_directory",
            )
            pb.environment().putAll(RuntimeInstaller.buildEnv(this))
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val output = proc.inputStream.bufferedReader().use { it.readText() }.trim()
            proc.waitFor(4, TimeUnit.SECONDS) && proc.exitValue() == 0 &&
                output == p.pgData.canonicalPath
        } catch (_: Throwable) {
            false
        }
    }

    private fun isLocalPgCtlRunning(p: RuntimeInstaller.Paths): Boolean {
        return try {
            val pgCtl = File(p.usrBin, "pg_ctl")
            if (!pgCtl.exists() || !File(p.pgData, "PG_VERSION").exists()) return false
            val pb = ProcessBuilder(pgCtl.absolutePath, "-D", p.pgData.absolutePath, "status")
            pb.environment().putAll(RuntimeInstaller.buildEnv(this))
            pb.redirectErrorStream(true)
            val proc = pb.start()
            proc.inputStream.bufferedReader().use { it.readText() }
            proc.waitFor(4, TimeUnit.SECONDS) && proc.exitValue() == 0
        } catch (_: Throwable) {
            false
        }
    }

    private fun waitForHttpHealth(urlStr: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && !stopping.get()) {
            try {
                val conn = URL(urlStr).openConnection() as HttpURLConnection
                conn.connectTimeout = 1000
                conn.readTimeout = 1000
                conn.requestMethod = "GET"
                val code = conn.responseCode
                conn.disconnect()
                if (code in 200..299) return true
            } catch (_: Throwable) {}
            if (artexProcess?.isAlive == false) return false
            try { Thread.sleep(400) } catch (_: InterruptedException) { return false }
        }
        return false
    }

    /**
     * Keep the CPU awake for the lifetime of the foreground ARTEX service.
     * This is deliberately independent from the UI's "Keep Screen Awake" setting:
     * the display may turn off while PostgreSQL and ARTEX continue working.
     *
     * The lock is released only when the engine is explicitly stopped or the
     * service is destroyed. No fixed 12-hour timeout, so long-running tasks do
     * not silently lose the CPU wake lock after half a day.
     */
    private fun acquireEngineWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ArtexMobile::EngineWakeLock").apply {
            setReferenceCounted(false)
            acquire()
        }
        AppState.appendLog(LogSource.SYS, "Engine WakeLock held (CPU may sleep screen-off; released on engine stop).")
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {}
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
            }
            mgr.createNotificationChannel(ch)
        }
    }

    private fun updateNotification(text: String) {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val restartIntent = PendingIntent.getService(
            this, 1,
            Intent(this, ArtexService::class.java).setAction(ACTION_RESTART),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this, 2,
            Intent(this, ArtexService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_artex)
            .setContentTitle("ARTEX Mobile")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Restart", restartIntent)
            .addAction(0, "Stop", stopIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }
}
