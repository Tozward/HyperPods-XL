package io.github.leset0ng.hyperpodsxl.device

import java.io.Closeable
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/** Interactive stdin stays empty of restart commands until root authorization succeeds. */
internal class RootCommandSession : Closeable {
    private val process = ProcessBuilder("su").redirectErrorStream(true).start()
    private val writer = process.outputStream.bufferedWriter()
    private val lines = LinkedBlockingQueue<String>(2048)
    @Volatile private var eofReached = false
    @Volatile private var poisoned = false
    private var sequence = 0
    private val reader = thread(name = "scope-root-output", isDaemon = true) {
        try {
            process.inputStream.bufferedReader().use { input ->
                while (true) {
                    val line = input.readLine() ?: break
                    if (line.length > 8192) break
                    if (!lines.offer(line)) break
                }
            }
        } catch (_: java.io.IOException) {
            // Closing the shell interrupts its output reader; this is not an app crash.
        } finally {
            eofReached = true
            if (!lines.offer(EOF)) {
                lines.clear()
                lines.offer(EOF)
            }
        }
    }

    fun authorize() {
        val reply = execute("id -u", 45)
        check(reply.code == 0 && reply.output.any { it.trim() == "0" }) { "Root permission denied" }
    }

    fun execute(command: String, timeoutSeconds: Long = 10): Reply {
        check(!poisoned) { "Root shell session is poisoned" }
        val marker = "HYPERPODS_COMMAND_${++sequence}:"
        try {
            writer.write(command)
            writer.write("\nprintf '\\n$marker%s\\n' \"\$?\"\n")
            writer.flush()
        } catch (error: java.io.IOException) {
            poisoned = true
            throw error
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        val output = mutableListOf<String>()
        var bytes = 0
        while (true) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) {
                poisoned = true
                throw TimeoutException("Root command timed out")
            }
            val pollNs = minOf(remaining, TimeUnit.MILLISECONDS.toNanos(250))
            val line = lines.poll(pollNs, TimeUnit.NANOSECONDS)
            if (line == null) {
                if (eofReached) {
                    poisoned = true
                    throw IllegalStateException("Root shell closed or permission denied")
                }
                continue
            }
            if (line == EOF) {
                poisoned = true
                throw IllegalStateException("Root shell closed or permission denied")
            }
            if (line.startsWith(marker)) {
                val code = line.removePrefix(marker).toIntOrNull()
                    ?: throw IllegalStateException("Malformed root exit code")
                return Reply(code, output)
            }
            bytes += line.length
            if (bytes > 128 * 1024) {
                poisoned = true
                throw IllegalStateException("Root output limit exceeded")
            }
            output += line
        }
    }

    override fun close() {
        runCatching {
            writer.write("exit\n")
            writer.flush()
        }
        runCatching { writer.close() }
        process.destroy()
        try {
            if (!process.waitFor(300, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                process.waitFor(200, TimeUnit.MILLISECONDS)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            process.destroyForcibly()
        }
        runCatching { process.inputStream.close() }
        try {
            reader.join(300)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    data class Reply(val code: Int, val output: List<String>)
    private companion object { const val EOF = "\u0000" }
}
