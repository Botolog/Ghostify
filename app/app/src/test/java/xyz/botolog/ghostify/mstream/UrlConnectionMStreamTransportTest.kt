package xyz.botolog.ghostify.mstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.concurrent.thread

class UrlConnectionMStreamTransportTest {

    @Test
    fun probeSendsHeadAndExposesContentLengthHeader() {
        val server = ServerSocket(0)
        var requestLine: String? = null
        val serverThread = thread(start = true) {
            server.accept().use { socket ->
                socket.soTimeout = 1500
                val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                requestLine = reader.readLine()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }
                socket.getOutputStream().write(
                    "HTTP/1.1 200 OK\r\nContent-Length: 456\r\nConnection: close\r\n\r\n"
                        .toByteArray(),
                )
                socket.getOutputStream().flush()
            }
        }
        try {
            val response = UrlConnectionMStreamTransport().probe(
                "http://127.0.0.1:${server.localPort}/media/a.mp3",
                mapOf("x-access-token" to "tok"),
            )
            serverThread.join(5000)
            assertEquals(200, response.statusCode)
            assertEquals("456", response.header("content-length"))
            assertTrue(requestLine!!.startsWith("HEAD "))
        } finally {
            server.close()
        }
    }

    @Test
    fun uploadSendsWellFormedMultipartBodyWithInterpolatedHeaders() {
        val server = ServerSocket(0)
        var captured: String? = null
        val serverThread = thread(start = true) {
            server.accept().use { socket ->
                socket.soTimeout = 1500
                val input = socket.getInputStream()
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                try {
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                    }
                } catch (_: java.net.SocketTimeoutException) {
                }
                captured = String(out.toByteArray(), Charsets.ISO_8859_1)
                socket.getOutputStream().write(
                    "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}".toByteArray(),
                )
                socket.getOutputStream().flush()
            }
        }
        val file = Files.createTempFile("ghostify-upload", ".mp3").toFile()
        file.writeBytes(byteArrayOf(1, 2, 3, 4, 5))
        try {
            val transport = UrlConnectionMStreamTransport()
            val response = transport.upload(
                url = "http://127.0.0.1:${server.localPort}/upload",
                headers = mapOf(
                    "x-access-token" to "tok",
                    "data-location" to "/library/Ghostify",
                ),
                file = file,
                fieldName = "file",
            )
            serverThread.join(5000)
            assertEquals(200, response.statusCode)
            val raw = captured!!
            val headers = raw.substringBefore("\r\n\r\n")
            assertTrue("missing content type: $headers", headers.contains("Content-Type: multipart/form-data; boundary=", ignoreCase = true))
            val boundary = headers.lineSequence()
                .first { it.startsWith("Content-Type:", ignoreCase = true) }
                .substringAfter("boundary=")
                .trim()
            assertTrue("boundary not interpolated: $boundary", boundary.startsWith("----GhostifyMStream"))
            assertTrue("boundary still has dollar: $boundary", !boundary.contains("$"))
            val body = raw.substringAfter("\r\n\r\n")
            assertTrue("missing opening boundary: $body", body.contains("--$boundary\r\n"))
            assertTrue("field name not interpolated: $body", body.contains("name=\"file\"; filename=\"${file.name}\""))
            assertTrue("missing closing boundary: $body", body.contains("\r\n--$boundary--\r\n"))
        } finally {
            server.close()
            file.delete()
        }
    }
}
