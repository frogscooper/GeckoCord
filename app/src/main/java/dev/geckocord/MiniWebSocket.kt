package dev.geckocord

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Minimal zero-dependency RFC 6455 WebSocket client over TLS/TCP for the
 * Discord Gateway. Supports masked text sends, ping/pong, close frames,
 * 16/64-bit payload lengths, and fragmented message reassembly.
 */
class MiniWebSocket(
    private val url: String,
    private val listener: Listener
) {
    interface Listener {
        fun onMessage(ws: MiniWebSocket, text: String)
        fun onClosed(ws: MiniWebSocket, code: Int, reason: String)
        fun onFailure(ws: MiniWebSocket, error: Throwable)
    }

    private val random = SecureRandom()
    private val closed = AtomicBoolean(false)
    private val writeLock = Any()
    private var handshakeDone = false
    private val pendingFrames = ArrayDeque<Pair<Int, ByteArray>>()
    private val readExecutor = Executors.newSingleThreadExecutor()
    private val writeExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var out: OutputStream? = null

    init {
        readExecutor.execute { connectAndRead() }
    }

    fun send(text: String): Boolean {
        if (closed.get()) return false
        val payload = text.toByteArray(Charsets.UTF_8)
        writeExecutor.execute { sendOrQueue(OP_TEXT, payload) }
        return true
    }

    fun close(code: Int = 1000, reason: String = "") {
        if (!closed.compareAndSet(false, true)) return
        val reasonBytes = reason.toByteArray(Charsets.UTF_8)
        val payload = ByteArray(2 + reasonBytes.size)
        payload[0] = ((code shr 8) and 0xFF).toByte()
        payload[1] = (code and 0xFF).toByte()
        System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.size)
        writeExecutor.execute {
            sendFrame(OP_CLOSE, payload)
            closeSocketQuietly()
            listener.onClosed(this, code, reason)
            shutdownExecutors()
        }
    }

    fun cancel() {
        if (!closed.compareAndSet(false, true)) return
        closeSocketQuietly()
        shutdownExecutors()
        listener.onClosed(this, 1006, "Cancelled")
    }

    private fun connectAndRead() {
        try {
            val uri = URI(url)
            val secure = uri.scheme.equals("wss", ignoreCase = true)
            val host = uri.host ?: throw IllegalArgumentException("Missing host in $url")
            val port = if (uri.port > 0) uri.port else if (secure) 443 else 80
            val path = buildString {
                append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
                uri.rawQuery?.takeIf { it.isNotEmpty() }?.let { append('?').append(it) }
            }

            val sock = if (secure) {
                val base = Socket()
                base.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val ssl = factory.createSocket(base, host, port, true) as SSLSocket
                ssl.startHandshake()
                ssl
            } else {
                Socket().apply { connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS) }
            }
            socket = sock
            val input = BufferedInputStream(sock.getInputStream())
            val output = sock.getOutputStream()
            out = output

            val keyBytes = ByteArray(16).also { random.nextBytes(it) }
            val wsKey = Base64.getEncoder().encodeToString(keyBytes)
            val handshake = buildString {
                append("GET ").append(path).append(" HTTP/1.1\r\n")
                append("Host: ").append(host).append("\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
                append("Sec-WebSocket-Version: 13\r\n")
                append("\r\n")
            }
            synchronized(writeLock) {
                output.write(handshake.toByteArray(Charsets.US_ASCII))
                output.flush()
            }

            val statusAndHeaders = readHttpHeaders(input)
            val statusLine = statusAndHeaders.firstOrNull() ?: throw EOFException("Empty handshake response")
            if (!statusLine.contains(" 101 ")) {
                throw IllegalStateException("WebSocket upgrade rejected: $statusLine")
            }
            val expectedAccept = computeAccept(wsKey)
            val actualAccept = statusAndHeaders.drop(1)
                .firstOrNull { it.startsWith("sec-websocket-accept:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
            if (actualAccept != expectedAccept) {
                throw IllegalStateException("Invalid Sec-WebSocket-Accept header")
            }

            val toFlush = synchronized(writeLock) {
                handshakeDone = true
                pendingFrames.toList().also { pendingFrames.clear() }
            }
            for ((op, data) in toFlush) {
                sendFrame(op, data)
            }

            readLoop(input)
        } catch (t: Throwable) {
            if (closed.compareAndSet(false, true)) {
                closeSocketQuietly()
                shutdownExecutors()
                listener.onFailure(this, t)
            }
        }
    }

    private fun readLoop(input: InputStream) {
        val fragBuffer = ByteArrayOutputStream()
        var fragOpcode = -1

        while (!closed.get()) {
            val b0 = input.read()
            if (b0 < 0) throw EOFException("Stream closed")
            val b1 = input.read()
            if (b1 < 0) throw EOFException("Stream closed")

            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var length = (b1 and 0x7F).toLong()
            when (length) {
                126L -> {
                    length = ((readByte(input) shl 8) or readByte(input)).toLong()
                }
                127L -> {
                    length = 0L
                    for (i in 0 until 8) {
                        length = (length shl 8) or readByte(input).toLong()
                    }
                }
            }
            if (length < 0 || length > MAX_FRAME_BYTES) {
                throw IllegalStateException("Frame too large: $length")
            }
            val mask = if (masked) readFully(input, 4) else null
            val payload = readFully(input, length.toInt())
            if (mask != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                }
            }

            when (opcode) {
                OP_TEXT -> {
                    if (fin) {
                        listener.onMessage(this, String(payload, Charsets.UTF_8))
                    } else {
                        fragOpcode = OP_TEXT
                        fragBuffer.reset()
                        fragBuffer.write(payload)
                    }
                }
                OP_CONTINUATION -> {
                    if (fragOpcode == OP_TEXT) {
                        fragBuffer.write(payload)
                        if (fin) {
                            val full = String(fragBuffer.toByteArray(), Charsets.UTF_8)
                            fragBuffer.reset()
                            fragOpcode = -1
                            listener.onMessage(this, full)
                        }
                    }
                }
                OP_PING -> writeExecutor.execute { sendFrame(OP_PONG, payload) }
                OP_PONG -> Unit
                OP_CLOSE -> {
                    val code = if (payload.size >= 2) {
                        ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
                    } else 1000
                    val reason = if (payload.size > 2) {
                        String(payload, 2, payload.size - 2, Charsets.UTF_8)
                    } else ""
                    if (closed.compareAndSet(false, true)) {
                        closeSocketQuietly()
                        shutdownExecutors()
                        listener.onClosed(this, code, reason)
                    }
                    return
                }
            }
        }
    }

    private fun sendOrQueue(opcode: Int, payload: ByteArray) {
        val ready = synchronized(writeLock) {
            if (handshakeDone) {
                true
            } else {
                if (!closed.get()) pendingFrames.addLast(opcode to payload)
                false
            }
        }
        if (ready) sendFrame(opcode, payload)
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        val output = out ?: return
        val mask = ByteArray(4).also { random.nextBytes(it) }
        val header = ByteArrayOutputStream(14)
        header.write(0x80 or (opcode and 0x0F))
        val len = payload.size
        when {
            len <= 125 -> header.write(0x80 or len)
            len <= 0xFFFF -> {
                header.write(0x80 or 126)
                header.write((len shr 8) and 0xFF)
                header.write(len and 0xFF)
            }
            else -> {
                header.write(0x80 or 127)
                val l = len.toLong()
                for (shift in 56 downTo 0 step 8) {
                    header.write(((l shr shift) and 0xFF).toInt())
                }
            }
        }
        header.write(mask)
        val masked = ByteArray(len)
        for (i in 0 until len) {
            masked[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        }
        try {
            synchronized(writeLock) {
                output.write(header.toByteArray())
                output.write(masked)
                output.flush()
            }
        } catch (t: Throwable) {
            if (closed.compareAndSet(false, true)) {
                closeSocketQuietly()
                shutdownExecutors()
                listener.onFailure(this, t)
            }
        }
    }

    private fun readHttpHeaders(input: InputStream): List<String> {
        val lines = mutableListOf<String>()
        val line = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) throw EOFException("Unexpected EOF in HTTP headers")
            if (b == '\n'.code) {
                val str = String(line.toByteArray(), Charsets.US_ASCII).trimEnd('\r')
                line.reset()
                if (str.isEmpty()) break
                lines.add(str)
            } else {
                line.write(b)
            }
        }
        return lines
    }

    private fun readByte(input: InputStream): Int {
        val b = input.read()
        if (b < 0) throw EOFException("Unexpected EOF")
        return b
    }

    private fun readFully(input: InputStream, size: Int): ByteArray {
        val buf = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val n = input.read(buf, offset, size - offset)
            if (n < 0) throw EOFException("Unexpected EOF")
            offset += n
        }
        return buf
    }

    private fun computeAccept(key: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
        val bytes = digest.digest((key + WS_GUID).toByteArray(Charsets.US_ASCII))
        return Base64.getEncoder().encodeToString(bytes)
    }

    private fun closeSocketQuietly() {
        runCatching { socket?.close() }
        socket = null
        out = null
    }

    private fun shutdownExecutors() {
        readExecutor.shutdown()
        writeExecutor.shutdown()
    }

    companion object {
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val MAX_FRAME_BYTES = 16 * 1024 * 1024

        private const val OP_CONTINUATION = 0x0
        private const val OP_TEXT = 0x1
        private const val OP_CLOSE = 0x8
        private const val OP_PING = 0x9
        private const val OP_PONG = 0xA
    }
}
