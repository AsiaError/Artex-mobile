package com.artexm

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Base64
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

enum class EnginePhase {
    STOPPED,
    INSTALLING,
    STARTING_DB,
    STARTING_ARTEX,
    RUNNING,
    ERROR,
}

enum class LogSource(val tag: String) {
    SYS("SYS"),
    PG("PG"),
    ARTEX("ARTEX"),
    SH("SH"),
}

data class LogLine(
    val timestamp: String,
    val source: LogSource,
    val text: String,
    val isError: Boolean = false,
)

object AppState {
    private const val MAX_LOGS = 2500
    private val mainHandler = Handler(Looper.getMainLooper())
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val setupTokenRegexes = listOf(
        Regex("""Setup token[:\s]+([A-Za-z0-9_\-]{12,})""", RegexOption.IGNORE_CASE),
        Regex("""setup_token["']?\s*[:=]\s*["']?([A-Za-z0-9_\-]{12,})""", RegexOption.IGNORE_CASE),
        Regex("""one-time token[:\s]+([A-Za-z0-9_\-]{12,})""", RegexOption.IGNORE_CASE),
    )

    @Volatile
    var phase: EnginePhase = EnginePhase.STOPPED
        private set

    @Volatile
    var statusMessage: String = "Engine stopped"
        private set

    @Volatile
    var installProgress: Int = 0
        private set

    @Volatile
    var setupToken: String = ""
        private set

    @Volatile
    var pgHealthy: Boolean = false

    @Volatile
    var artexHealthy: Boolean = false

    @Volatile
    var startedAtMs: Long = 0L

    private val logs = ArrayList<LogLine>(512)
    private val logListeners = CopyOnWriteArrayList<(LogLine) -> Unit>()
    private val stateListeners = CopyOnWriteArrayList<() -> Unit>()

    fun updatePhase(newPhase: EnginePhase, message: String, progress: Int = installProgress) {
        phase = newPhase
        statusMessage = message
        installProgress = progress.coerceIn(0, 100)
        if (newPhase == EnginePhase.RUNNING && startedAtMs == 0L) {
            startedAtMs = System.currentTimeMillis()
        } else if (newPhase == EnginePhase.STOPPED || newPhase == EnginePhase.ERROR) {
            startedAtMs = 0L
        }
        mainHandler.post {
            stateListeners.forEach { it.invoke() }
        }
    }

    fun notifyStateChanged() {
        mainHandler.post {
            stateListeners.forEach { it.invoke() }
        }
    }

    fun appendLog(source: LogSource, rawLine: String, isError: Boolean = false) {
        val cleaned = rawLine.trimEnd('\r', '\n')
        if (cleaned.isEmpty()) return

        if (source == LogSource.ARTEX) {
            for (re in setupTokenRegexes) {
                val m = re.find(cleaned)
                if (m != null) {
                    val tok = m.groupValues[1]
                    if (tok.isNotBlank() && tok != setupToken) {
                        setupToken = tok
                        notifyStateChanged()
                    }
                    break
                }
            }
        }

        val entry = LogLine(timeFmt.format(Date()), source, cleaned, isError)
        synchronized(logs) {
            if (logs.size >= MAX_LOGS) {
                logs.removeAt(0)
            }
            logs.add(entry)
        }
        mainHandler.post {
            logListeners.forEach { it.invoke(entry) }
        }
    }

    fun snapshotLogs(): List<LogLine> = synchronized(logs) { logs.toList() }

    fun clearLogs() {
        synchronized(logs) { logs.clear() }
        notifyStateChanged()
    }

    fun addLogListener(listener: (LogLine) -> Unit) {
        logListeners.add(listener)
    }

    fun removeLogListener(listener: (LogLine) -> Unit) {
        logListeners.remove(listener)
    }

    fun addStateListener(listener: () -> Unit) {
        stateListeners.add(listener)
    }

    fun removeStateListener(listener: () -> Unit) {
        stateListeners.remove(listener)
    }

    fun formatUptime(): String {
        if (startedAtMs <= 0L) return "—"
        val secs = ((System.currentTimeMillis() - startedAtMs) / 1000L).coerceAtLeast(0L)
        val h = secs / 3600
        val m = (secs % 3600) / 60
        val s = secs % 60
        return if (h > 0) String.format(Locale.US, "%dh %02dm %02ds", h, m, s)
        else String.format(Locale.US, "%02dm %02ds", m, s)
    }
}

object AppPrefs {
    private const val PREFS_NAME = "artex_mobile_prefs"
    private const val KEY_USE_EXTERNAL_DB = "use_external_db"
    private const val KEY_EXTERNAL_DSN = "external_dsn"
    private const val KEY_LAN_ACCESS = "lan_access"
    private const val KEY_AUTO_START = "auto_start"
    private const val KEY_KEEP_AWAKE = "keep_awake"
    private const val KEY_PORT = "console_port"
    private const val KEY_PROXY_PORT = "proxy_port"
    private const val KEY_PG_PORT = "pg_port"
    private const val KEY_MOBILE_SESSION_TOKEN = "mobile_session_token"

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun mobileSessionToken(ctx: Context): String {
        val store = prefs(ctx)
        val existing = store.getString(KEY_MOBILE_SESSION_TOKEN, null)
        if (!existing.isNullOrBlank()) return existing

        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        val token = Base64.encodeToString(
            bytes,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
        check(store.edit().putString(KEY_MOBILE_SESSION_TOKEN, token).commit()) {
            "Unable to persist the local ARTEX session token"
        }
        return token
    }

    fun useExternalDb(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_USE_EXTERNAL_DB, false)
    fun setUseExternalDb(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean(KEY_USE_EXTERNAL_DB, v).apply()

    fun externalDsn(ctx: Context): String = prefs(ctx).getString(KEY_EXTERNAL_DSN, "") ?: ""
    fun setExternalDsn(ctx: Context, v: String) = prefs(ctx).edit().putString(KEY_EXTERNAL_DSN, v.trim()).apply()

    fun lanAccess(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_LAN_ACCESS, false)
    fun setLanAccess(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean(KEY_LAN_ACCESS, v).apply()

    fun autoStart(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_AUTO_START, true)
    fun setAutoStart(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean(KEY_AUTO_START, v).apply()

    fun keepAwake(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_KEEP_AWAKE, true)
    fun setKeepAwake(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean(KEY_KEEP_AWAKE, v).apply()

    fun consolePort(ctx: Context): Int = prefs(ctx).getInt(KEY_PORT, 18787)
    fun setConsolePort(ctx: Context, v: Int) = prefs(ctx).edit().putInt(KEY_PORT, v).apply()
    fun proxyPort(ctx: Context): Int = prefs(ctx).getInt(KEY_PROXY_PORT, 18788)
    fun setProxyPort(ctx: Context, v: Int) = prefs(ctx).edit().putInt(KEY_PROXY_PORT, v).apply()
    fun pgPort(ctx: Context): Int = prefs(ctx).getInt(KEY_PG_PORT, 15432)
    fun setPgPort(ctx: Context, v: Int) = prefs(ctx).edit().putInt(KEY_PG_PORT, v).apply()

    fun consoleUrl(ctx: Context): String = "http://127.0.0.1:${consolePort(ctx)}"
    fun healthUrl(ctx: Context): String = "${consoleUrl(ctx)}/api/health"
    fun localDsn(ctx: Context): String = "postgres://artex:artex@127.0.0.1:${pgPort(ctx)}/artex?sslmode=disable"
    fun effectiveDsn(ctx: Context): String {
        return if (useExternalDb(ctx) && externalDsn(ctx).isNotBlank()) {
            externalDsn(ctx)
        } else {
            localDsn(ctx)
        }
    }
}
