package dev.geckocord

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Zero-dependency JVM test suite for GeckoCord's pure-Kotlin helpers and
 * RFC 6455 MiniWebSocket loopback behavior.
 *
 * Run with: ./gradlew :app:runUnitTests
 */
object GeckoCordSelfTest {
    private var passed = 0

    private fun check(condition: Boolean, message: String) {
        if (!condition) throw AssertionError("FAILED: $message")
        passed++
    }

    private fun testUpdateChecker() {
        check(UpdateChecker.isNewer("0.2.0", "0.1.0"), "0.2.0 > 0.1.0")
        check(UpdateChecker.isNewer("1.0.0", "0.9.9"), "1.0.0 > 0.9.9")
        check(UpdateChecker.isNewer("0.1.1", "0.1.0"), "0.1.1 > 0.1.0")
        check(UpdateChecker.isNewer("0.1.0.1", "0.1.0"), "0.1.0.1 > 0.1.0")
        check(!UpdateChecker.isNewer("0.1.0", "0.1.0"), "0.1.0 == 0.1.0")
        check(!UpdateChecker.isNewer("0.0.9", "0.1.0"), "0.0.9 < 0.1.0")
        check(!UpdateChecker.isNewer("0.1", "0.1.0"), "0.1 == 0.1.0")
        check(UpdateChecker.isNewer("1.15.24", "1.15.23"), "1.15.24 > 1.15.23")
        check(UpdateChecker.isNewer("2.0.0-rc1", "1.9.9"), "2.0.0-rc1 > 1.9.9")
    }

    private fun testUrlSanitizer() {
        val tracking = listOf(
            "utm_source", "UTM_CAMPAIGN", "utm_medium", "utm_term", "utm_content",
            "fbclid", "gclid", "si", "igshid", "igsh", "mc_cid", "mc_eid", "ref_src", "_ga", "_gl"
        )
        for (p in tracking) {
            check(UrlSanitizer.isTrackingParam(p), "$p should be stripped")
        }
        val safe = listOf("q", "v", "id", "page", "t", "lang", "list", "channel")
        for (p in safe) {
            check(!UrlSanitizer.isTrackingParam(p), "$p should be preserved")
        }
    }

    private fun readHttpHeaders(input: InputStream): List<String> {
        val lines = mutableListOf<String>()
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            check(b >= 0, "Unexpected EOF reading HTTP headers")
            if (b == '\n'.code) {
                val line = String(buf.toByteArray(), Charsets.US_ASCII).trimEnd('\r')
                buf.reset()
                if (line.isEmpty()) break
                lines.add(line)
            } else {
                buf.write(b)
            }
        }
        return lines
    }

    private fun readExact(input: InputStream, n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(out, off, n - off)
            check(r >= 0, "Unexpected EOF reading frame")
            off += r
        }
        return out
    }

    private fun readClientFrame(input: InputStream): Pair<Int, ByteArray> {
        val h = readExact(input, 2)
        val opcode = h[0].toInt() and 0x0F
        val masked = (h[1].toInt() and 0x80) != 0
        check(masked, "Client frame must be masked (RFC 6455)")
        var len = h[1].toInt() and 0x7F
        if (len == 126) {
            val ext = readExact(input, 2)
            len = ((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)
        }
        val mask = readExact(input, 4)
        val payload = readExact(input, len)
        for (i in payload.indices) {
            payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        }
        return opcode to payload
    }

    private fun serverFrame(fin: Boolean, opcode: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((if (fin) 0x80 else 0x00) or (opcode and 0x0F))
        out.write(payload.size)
        out.write(payload)
        return out.toByteArray()
    }

    private fun testMiniWebSocketLoopback() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port = server.localPort
        val received = mutableListOf<String>()
        val msgLatch = CountDownLatch(2)
        val closedLatch = CountDownLatch(1)
        val closeCode = AtomicReference<Int>()
        val serverError = AtomicReference<Throwable?>()
        val pongPayload = AtomicReference<String>()

        val serverThread = Thread {
            try {
                server.accept().use { sock ->
                    val input = BufferedInputStream(sock.getInputStream())
                    val output = sock.getOutputStream()
                    val headers = readHttpHeaders(input)
                    val wsKey = headers.first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }
                        .substringAfter(':').trim()
                    val accept = Base64.getEncoder().encodeToString(
                        MessageDigest.getInstance("SHA-1")
                            .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
                    )
                    output.write(
                        ("HTTP/1.1 101 Switching Protocols\r\n" +
                            "Upgrade: websocket\r\n" +
                            "Connection: Upgrade\r\n" +
                            "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(Charsets.US_ASCII)
                    )
                    output.flush()

                    // Verify client masked text send
                    val (op1, data1) = readClientFrame(input)
                    check(op1 == 0x1, "Expected text opcode from client, got $op1")
                    check(String(data1, Charsets.UTF_8) == "hello-gecko", "Unexpected client payload")

                    // Send single text frame
                    output.write(serverFrame(true, 0x1, "single".toByteArray(Charsets.UTF_8)))
                    // Send fragmented text frame (2 parts)
                    output.write(serverFrame(false, 0x1, "frag-".toByteArray(Charsets.UTF_8)))
                    output.write(serverFrame(true, 0x0, "ment".toByteArray(Charsets.UTF_8)))
                    // Send ping and expect pong echo
                    output.write(serverFrame(true, 0x9, "ping1".toByteArray(Charsets.UTF_8)))
                    output.flush()

                    val (pongOp, pongData) = readClientFrame(input)
                    check(pongOp == 0xA, "Expected pong opcode, got $pongOp")
                    pongPayload.set(String(pongData, Charsets.UTF_8))

                    // Close with code 1000
                    val closeBody = byteArrayOf(0x03, 0xE8.toByte())
                    output.write(serverFrame(true, 0x8, closeBody))
                    output.flush()
                }
            } catch (t: Throwable) {
                serverError.set(t)
            } finally {
                server.close()
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val ws = MiniWebSocket(
            "ws://127.0.0.1:$port/gateway",
            object : MiniWebSocket.Listener {
                override fun onMessage(ws: MiniWebSocket, text: String) {
                    synchronized(received) { received.add(text) }
                    msgLatch.countDown()
                }

                override fun onClosed(ws: MiniWebSocket, code: Int, reason: String) {
                    closeCode.set(code)
                    closedLatch.countDown()
                }

                override fun onFailure(ws: MiniWebSocket, error: Throwable) {
                    serverError.compareAndSet(null, error)
                    closedLatch.countDown()
                }
            }
        )
        try {
            ws.send("hello-gecko")

            check(msgLatch.await(5, TimeUnit.SECONDS), "Timed out waiting for WebSocket messages")
            check(closedLatch.await(5, TimeUnit.SECONDS), "Timed out waiting for WebSocket close")
            serverThread.join(3000)
        } finally {
            ws.cancel()
            runCatching { server.close() }
        }

        serverError.get()?.let { throw AssertionError("Server/client error: ${it.message}", it) }
        check(received == listOf("single", "frag-ment"), "Unexpected received messages: $received")
        check(pongPayload.get() == "ping1", "Unexpected pong payload: ${pongPayload.get()}")
        check(closeCode.get() == 1000, "Expected close code 1000, got ${closeCode.get()}")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testUpdateChecker()
        testUrlSanitizer()
        testMiniWebSocketLoopback()
        println("GeckoCordSelfTest PASSED ($passed checks)")
    }
}
