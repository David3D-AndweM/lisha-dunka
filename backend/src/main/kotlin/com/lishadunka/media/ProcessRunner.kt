package com.lishadunka.media

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

data class ProcessResult(val exitCode: Int, val stdout: String, val stderr: String)

class ProcessTimeoutException(command: String, timeout: Duration) : RuntimeException("$command exceeded $timeout")

/**
 * Runs an external tool without a shell, with a cleared environment, a hard timeout and capped output capture.
 * Arguments are passed as a list, so file names can never be interpreted as shell syntax.
 */
object ProcessRunner {
    private const val MAX_CAPTURE_BYTES = 1024 * 1024

    fun run(command: List<String>, workDir: Path, timeout: Duration): ProcessResult {
        val process = ProcessBuilder(command)
            .directory(workDir.toFile())
            .apply {
                val path = environment()["PATH"]
                environment().clear()
                path?.let { environment()["PATH"] = it }
            }
            .start()
        process.outputStream.close() // the child gets an immediately-closed stdin
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val readers = listOf(drain(process.inputStream, stdout), drain(process.errorStream, stderr))

        if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
            throw ProcessTimeoutException(command.first(), timeout)
        }
        readers.forEach { it.join(READER_JOIN_MS) }
        return ProcessResult(process.exitValue(), stdout.toString(Charsets.UTF_8), stderr.toString(Charsets.UTF_8))
    }

    private fun drain(input: InputStream, sink: ByteArrayOutputStream) = thread(isDaemon = true, name = "process-output") {
        input.use { stream ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                val room = MAX_CAPTURE_BYTES - sink.size()
                if (room > 0) sink.write(buffer, 0, minOf(read, room))
            }
        }
    }

    private const val READER_JOIN_MS = 5_000L
}
