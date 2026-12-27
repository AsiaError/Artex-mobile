package com.artexm

import android.content.Context
import java.io.File
import java.util.concurrent.Executors

object ShellRunner {
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var currentProcess: Process? = null

    fun run(ctx: Context, command: String) {
        val cmd = command.trim()
        if (cmd.isEmpty()) return
        AppState.appendLog(LogSource.SH, "$ $cmd")

        executor.execute {
            try {
                val p = RuntimeInstaller.paths(ctx)
                val bash = File(p.usrBin, "bash")
                val shellExe = if (bash.exists()) bash.absolutePath else "/system/bin/sh"
                val pb = ProcessBuilder(shellExe, "-c", cmd)
                pb.directory(p.home.takeIf { it.exists() } ?: ctx.filesDir)
                pb.environment().putAll(RuntimeInstaller.buildEnv(ctx))
                pb.redirectErrorStream(true)
                val proc = pb.start()
                currentProcess = proc
                proc.inputStream.bufferedReader().forEachLine { line ->
                    AppState.appendLog(LogSource.SH, line)
                }
                val code = proc.waitFor()
                if (code != 0) {
                    AppState.appendLog(LogSource.SH, "[exit $code]", isError = true)
                }
            } catch (t: Throwable) {
                AppState.appendLog(LogSource.SH, "Shell error: ${t.message}", isError = true)
            } finally {
                currentProcess = null
            }
        }
    }

    fun killCurrent() {
        currentProcess?.destroy()
        currentProcess = null
    }
}
