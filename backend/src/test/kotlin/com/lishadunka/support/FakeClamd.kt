package com.lishadunka.support

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Minimal clamd speaking the real zINSTREAM protocol. Reports the EICAR test signature as infected, everything
 * else as clean. Lets tests exercise the production [com.lishadunka.media.ClamdScanner] end to end.
 */
class FakeClamd : AutoCloseable {
    private val server = ServerSocket(0)
    val port: Int get() = server.localPort

    init {
        thread(isDaemon = true, name = "fake-clamd") {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { socket.use(::handle) }
            }
        }
    }

    private fun handle(socket: Socket) {
        val input = DataInputStream(socket.getInputStream().buffered())
        val command = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b <= 0) break
            command.write(b)
        }
        if (command.toString(Charsets.US_ASCII) != "zINSTREAM") {
            socket.getOutputStream().write("UNKNOWN COMMAND\u0000".toByteArray())
            return
        }
        val content = ByteArrayOutputStream()
        while (true) {
            val length = input.readInt()
            if (length == 0) break
            content.write(input.readNBytes(length))
        }
        val reply = if (content.toString(Charsets.ISO_8859_1).contains(EICAR_MARKER)) "stream: Eicar-Test-Signature FOUND" else "stream: OK"
        socket.getOutputStream().apply { write("$reply\u0000".toByteArray()); flush() }
    }

    override fun close() = server.close()

    companion object {
        const val EICAR_MARKER = "EICAR-STANDARD-ANTIVIRUS-TEST-FILE"
        /** The standard, harmless EICAR antivirus test string. */
        const val EICAR = "X5O!P%@AP[4\\PZX54(P^)7CC)7}\$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!\$H+H*"
    }
}
