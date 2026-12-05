package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The only place this app asks a root manager for `su` on behalf of the local engine.
 *
 * Root is opt-in: every call here happens after the person turned the developer option on.
 * A missing or refused grant fails the start with an error instead of quietly running
 * unprivileged, so the switch never claims something the engine does not have.
 */
object RootShell {
    private const val GRANT_TIMEOUT_MS = 30_000L
    private const val SHORT_TIMEOUT_MS = 5_000L
    private const val CHOWN_TIMEOUT_MS = 180_000L

    /** Where the common managers put `su`; this app's PATH does not cover all of them. */
    private val FALLBACKS = listOf("/system/bin/su", "/debug_ramdisk/su", "/data/adb/ksu/bin/su", "/data/adb/magisk/su")

    @Volatile private var resolved: String? = null

    /** Quotes one argv element into the single command string `su -c` accepts. */
    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /** The `su` that answered for this app; bare `su` until [available] finds another. */
    fun binary(): String = resolved ?: "su"

    /** True when `su -c id -u` reports 0. Blocks until the manager answers. */
    fun available(): Boolean {
        if (run("su", "id -u", GRANT_TIMEOUT_MS)?.trim() == "0") {
            resolved = "su"
            return true
        }
        // A manager that only ships an absolute path: short calls, no second prompt storm.
        for (candidate in FALLBACKS) {
            if (run(candidate, "id -u", SHORT_TIMEOUT_MS)?.trim() == "0") {
                resolved = candidate
                return true
            }
        }
        return false
    }

    /** Sends one signal as root; false when the grant is gone or the process already exited. */
    fun signal(pid: Int, signal: Int): Boolean = try {
        run(binary(), "kill -$signal $pid", SHORT_TIMEOUT_MS) != null
    } catch (_: Exception) {
        false
    }

    /** Hands files the root engine wrote back to the app's uid so it can update or delete them. */
    fun chown(paths: List<String>, uid: Int): Boolean {
        if (paths.isEmpty()) return true
        val targets = paths.joinToString(" ") { quote(it) }
        return try {
            run(binary(), "chown -R $uid:$uid $targets", CHOWN_TIMEOUT_MS) != null
        } catch (_: Exception) {
            false
        }
    }

    /** Runs one shell command as root and returns its stdout, or null when it could not run. */
    private fun run(executable: String, command: String, timeoutMs: Long): String? {
        val process = try {
            ProcessBuilder(listOf(executable, "-c", command)).start()
        } catch (_: IOException) {
            return null
        }
        val output = StringBuilder()
        val out = Thread {
            runCatching { process.inputStream.bufferedReader().forEachLine { output.append(it).append('\n') } }
        }.apply { isDaemon = true; name = "dsh-root-out"; start() }
        // su and the manager write prompts and refusals here: drain, keep nothing.
        val err = Thread {
            runCatching { while (process.errorStream.read() >= 0) { } }
        }.apply { isDaemon = true; name = "dsh-root-err"; start() }
        return try {
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                null
            } else {
                out.join(1000)
                err.join(1000)
                output.toString()
            }
        } catch (_: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            null
        }
    }
}
