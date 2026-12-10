package com.vvtool.vitremote

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPOutputStream

/**
 * Minimal HTTP + WebSocket server (RFC 6455), no external libraries.
 * One thread per connection, blocking I/O => ~0% CPU while idle.
 */
class WebServer(
    private val port: Int,
    private val accessToken: String,
    indexHtml: ByteArray,
    private val listener: Listener,
) {
    interface Listener {
        fun onOpen(c: Client)
        fun onText(c: Client, msg: String)
        fun onClose(c: Client)
    }

    // Gzip the page once at startup to save bandwidth
    private val indexGz: ByteArray = ByteArrayOutputStream().also { bo ->
        GZIPOutputStream(bo).use { it.write(indexHtml) }
    }.toByteArray()

    val clients = CopyOnWriteArrayList<Client>()
    private val servers = CopyOnWriteArrayList<ServerSocket>()
    private val activeSockets = CopyOnWriteArrayList<Socket>()
    private val started = AtomicBoolean(false)

    // Per-IP failed-authentication window. Kept bounded so source addresses cannot
    // grow this map indefinitely on a device that may be exposed to a LAN.
    private data class AuthWindow(val startedAtMs: Long, var failures: Int)
    private val authLock = Any()
    private val authWindows = LinkedHashMap<String, AuthWindow>()
    // Bound connection-handler threads and unauthenticated socket pressure.
    private val connectionSlots = Semaphore(16)
    private val authWindowMs = 60_000L
    private val maxAuthFailures = 5
    private val maxAuthEntries = 128

    /** 0 = accepted, 1 = invalid capability token, 2 = temporarily rate limited. */
    private fun authenticate(address: String, supplied: String?): Int = synchronized(authLock) {
        val now = System.nanoTime() / 1_000_000L
        val expired = authWindows.filterValues { now - it.startedAtMs >= authWindowMs }.keys
        expired.forEach { authWindows.remove(it) }

        val window = authWindows[address]
        if (window != null && window.failures >= maxAuthFailures) return@synchronized 2

        val candidate = supplied.orEmpty().toByteArray(Charsets.UTF_8)
        val expected = accessToken.toByteArray(Charsets.UTF_8)
        if (MessageDigest.isEqual(candidate, expected)) {
            authWindows.remove(address)
            return@synchronized 0
        }

        if (window != null) {
            window.failures++
        } else {
            while (authWindows.size >= maxAuthEntries) {
                val oldest = authWindows.entries.iterator()
                if (oldest.hasNext()) { oldest.next(); oldest.remove() } else break
            }
            authWindows[address] = AuthWindow(now, 1)
        }
        1
    }

    /** http on [port]; https on port+1 (secure context => WebCodecs, lowest latency). */
    @Synchronized
    fun start() {
        if (!started.compareAndSet(false, true)) return
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(port), 16)
            servers.add(ss)
            acceptLoop(ss)
            try {
                Tls.context?.serverSocketFactory?.createServerSocket()?.let { ts ->
                    ts.reuseAddress = true
                    ts.bind(InetSocketAddress(port + 1), 16)
                    servers.add(ts)
                    acceptLoop(ts)
                }
            } catch (_: Exception) {
                // HTTPS is optional; HTTP remains available when TLS is not configured.
            }
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        Thread({
            while (started.get() && !ss.isClosed) {
                val s = try { ss.accept() } catch (_: Exception) { break }
                if (!connectionSlots.tryAcquire()) {
                    try { s.close() } catch (_: Exception) {}
                    continue
                }
                activeSockets.add(s)
                if (!started.get()) {
                    activeSockets.remove(s)
                    try { s.close() } catch (_: Exception) {}
                    connectionSlots.release()
                    continue
                }
                val worker = Thread({
                    try {
                        handle(s)
                    } finally {
                        activeSockets.remove(s)
                        connectionSlots.release()
                    }
                }, "vit-conn").apply { isDaemon = true }
                try {
                    worker.start()
                } catch (_: Exception) {
                    activeSockets.remove(s)
                    try { s.close() } catch (_: Exception) {}
                    connectionSlots.release()
                }
            }
        }, "vit-accept").apply { isDaemon = true }.start()
    }

    @Synchronized
    fun stop() {
        started.set(false)
        servers.forEach { try { it.close() } catch (_: Exception) {} }
        servers.clear()
        // Close HTTP handshakes as well as established WebSockets immediately.
        activeSockets.forEach { try { it.close() } catch (_: Exception) {} }
        activeSockets.clear()
        clients.forEach { it.close() }
        clients.clear()
    }

    private fun handle(s: Socket) {
        try {
            s.tcpNoDelay = true
            s.keepAlive = true
            s.soTimeout = 15000
            val inp = s.getInputStream().buffered(8192)
            val out = s.getOutputStream()
            val reqLine = readLine(inp) ?: return s.close()
            val headers = HashMap<String, String>()
            while (true) {
                val l = readLine(inp) ?: return s.close()
                if (l.isEmpty()) break
                val i = l.indexOf(':')
                if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
            }
            val target = reqLine.split(' ').getOrElse(1) { "/" }
            val path = target.substringBefore('?')
            val query = target.substringAfter('?', "")
            val key = headers["sec-websocket-key"]

            if (path == "/ws" && key != null) {
                val k = query.split('&').firstOrNull { it.startsWith("t=") }?.substring(2)
                when (authenticate(s.inetAddress?.hostAddress ?: "?", k)) {
                    1 -> {
                        respond(out, "401 Unauthorized", "text/plain", "Unauthorized".toByteArray())
                        return s.close()
                    }
                    2 -> {
                        out.write("HTTP/1.1 429 Too Many Requests\r\nRetry-After: 60\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                        return s.close()
                    }
                }
                val accept = Base64.encodeToString(
                    MessageDigest.getInstance("SHA-1")
                        .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
                    Base64.NO_WRAP
                )
                out.write(
                    ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray()
                )
                out.flush()
                s.soTimeout = 0
                val c = Client(s, out)
                clients.add(c)
                try {
                    listener.onOpen(c)
                    wsLoop(c, inp)
                } finally {
                    clients.remove(c)
                    c.close()
                    try { listener.onClose(c) } catch (_: Exception) {}
                }
            } else if (path == "/" || path == "/index.html") {
                val gz = headers["accept-encoding"]?.contains("gzip") == true
                out.write(
                    ("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                        (if (gz) "Content-Encoding: gzip\r\n" else "") +
                        "Content-Length: ${if (gz) indexGz.size else indexRaw.size}\r\n" +
                        "Cache-Control: no-cache\r\nConnection: close\r\n\r\n").toByteArray()
                )
                out.write(if (gz) indexGz else indexRaw)
                out.flush(); s.close()
            } else {
                respond(out, "404 Not Found", "text/plain", "404".toByteArray()); s.close()
            }
        } catch (_: Exception) {
            try { s.close() } catch (_: Exception) {}
        }
    }

    private val indexRaw = indexHtml

    private fun respond(out: OutputStream, status: String, type: String, body: ByteArray) {
        out.write("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(body); out.flush()
    }

    private fun readLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 8192) return null
            sb.append(b.toChar())
        }
    }

    private fun wsLoop(c: Client, inp: InputStream) {
        val hdr = ByteArray(8)
        val mask = ByteArray(4)
        while (true) {
            readFully(inp, hdr, 2)
            val first = hdr[0].toInt() and 0xFF
            val second = hdr[1].toInt() and 0xFF
            val fin = first and 0x80 != 0
            val reserved = first and 0x70
            val op = first and 0x0F
            val masked = second and 0x80 != 0
            if (reserved != 0 || !masked) return protocolClose(c, 1002)

            // This server handles complete messages only; reject fragmented frames.
            if (!fin || op == 0x0) return protocolClose(c, 1002)
            if (op !in setOf(0x1, 0x2, 0x8, 0x9, 0xA)) return protocolClose(c, 1002)

            val control = op >= 0x8
            var len = (second and 0x7F).toLong()
            when (len) {
                126L -> {
                    readFully(inp, hdr, 2)
                    len = (((hdr[0].toInt() and 0xFF) shl 8) or (hdr[1].toInt() and 0xFF)).toLong()
                    if (len < 126L) return protocolClose(c, 1002) // non-minimal encoding
                }
                127L -> {
                    readFully(inp, hdr, 8)
                    if (hdr[0].toInt() and 0x80 != 0) return protocolClose(c, 1002)
                    len = 0L
                    for (i in 0 until 8) {
                        val part = hdr[i].toLong() and 0xFFL
                        if (len > (Long.MAX_VALUE - part) / 256L) return protocolClose(c, 1002)
                        len = len * 256L + part
                    }
                    if (len < 65536L) return protocolClose(c, 1002)
                }
            }

            if ((control && (!fin || len > 125L)) || len > 1_000_000L) {
                return protocolClose(c, if (control) 1002 else 1009)
            }
            readFully(inp, mask, 4)
            val data = ByteArray(len.toInt())
            readFully(inp, data, data.size)
            for (i in data.indices) {
                data[i] = (data[i].toInt() xor (mask[i and 3].toInt() and 0xFF)).toByte()
            }

            when (op) {
                0x1 -> {
                    val message = try {
                        Charsets.UTF_8.newDecoder()
                            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                            .decode(java.nio.ByteBuffer.wrap(data)).toString()
                    } catch (_: java.nio.charset.CharacterCodingException) {
                        return protocolClose(c, 1007)
                    }
                    listener.onText(c, message)
                }
                0x2 -> Unit // Binary client messages are not used by the current control protocol.
                0x8 -> {
                    if (data.size == 1) return protocolClose(c, 1002)
                    c.sendFrame(0x8, data)
                    return
                }
                0x9 -> c.sendFrame(0xA, data)
                0xA -> Unit
            }
        }
    }

    private fun protocolClose(c: Client, status: Int) {
        val payload = byteArrayOf((status shr 8).toByte(), status.toByte())
        c.sendFrame(0x8, payload)
    }

    private fun readFully(inp: InputStream, b: ByteArray, n: Int) {
        var off = 0
        while (off < n) {
            val r = inp.read(b, off, n - off)
            if (r < 0) throw EOFException()
            off += r
        }
    }

    class Client(private val socket: Socket, private val out: OutputStream) {
        @Volatile var liveWidth = 0          // requested stream width, 0 = not watching
        @Volatile var kbps = 2000
        @Volatile var fps = 30
        @Volatile var lastFrameCrc = 0L
        val addr: String = socket.inetAddress?.hostAddress ?: "?"

        // ---- Video: frames go through a small queue sent by a dedicated thread, so a slow
        // viewer never blocks the encoder. When the queue backs up, P-frames are dropped
        // until the next keyframe => latency stays low instead of growing.
        @Volatile var needKey = true
        @Volatile var videoQueuedFrames = 0L
            private set
        @Volatile var videoSentFrames = 0L
            private set
        @Volatile var videoDroppedFrames = 0L
            private set
        val videoQueueDepth: Int get() = vq.size
        private val vq = java.util.concurrent.ArrayBlockingQueue<ByteArray>(3)
        private var vThread: Thread? = null

        /** Returns false if a keyframe is needed to resync this viewer. */
        @Synchronized
        fun queueVideo(data: ByteArray, key: Boolean, config: Boolean): Boolean {
            if (config) {
                vq.clear()
                vq.offer(data)
                needKey = true
                startSender()
                return true
            }
            if (key) {
                if (vq.remainingCapacity() == 0) {
                    videoDroppedFrames += vq.size.toLong()
                    vq.clear()
                }
                needKey = false
            } else if (needKey) {
                videoDroppedFrames++
                return false
            }
            if (!vq.offer(data)) {
                // Never let a slow viewer create an unbounded frame backlog.
                // Drop stale deltas and wait for a fresh keyframe to resync.
                videoDroppedFrames += vq.size.toLong() + 1L
                vq.clear()
                needKey = true
                return false
            }
            videoQueuedFrames++
            startSender()
            return true
        }

        @Synchronized private fun startSender() {
            if (vThread != null || socket.isClosed) return
            val sender = Thread({
                try {
                    while (!socket.isClosed) {
                        val frame = vq.take()
                        sendFrame(0x2, frame)
                        videoSentFrames++
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } finally {
                    synchronized(this) {
                        if (vThread === Thread.currentThread()) vThread = null
                        if (!socket.isClosed && vq.isNotEmpty()) startSender()
                    }
                }
            }, "vit-send").apply { isDaemon = true }
            vThread = sender
            try {
                sender.start()
            } catch (_: Exception) {
                if (vThread === sender) vThread = null
                close()
            }
        }

        fun send(text: String) = sendFrame(0x1, text.toByteArray(Charsets.UTF_8))
        fun sendBin(data: ByteArray) = sendFrame(0x2, data)

        @Synchronized
        fun sendFrame(op: Int, data: ByteArray) {
            if (socket.isClosed) return
            val n = data.size
            val hl = if (n < 126) 2 else if (n < 65536) 4 else 10
            // Header + payload in one write => one TCP packet for small messages
            val buf = ByteArray(hl + n)
            buf[0] = (0x80 or op).toByte()
            when (hl) {
                2 -> buf[1] = n.toByte()
                4 -> { buf[1] = 126; buf[2] = (n shr 8).toByte(); buf[3] = n.toByte() }
                else -> { buf[1] = 127; for (i in 0 until 8) buf[2 + i] = (n.toLong() shr (56 - 8 * i)).toByte() }
            }
            System.arraycopy(data, 0, buf, hl, n)
            try { out.write(buf); out.flush() } catch (_: Exception) { close() }
        }

        @Synchronized
        fun close() {
            try { socket.close() } catch (_: Exception) {}
            vq.clear()
            val sender = vThread
            vThread = null
            sender?.interrupt()
        }
    }
}
