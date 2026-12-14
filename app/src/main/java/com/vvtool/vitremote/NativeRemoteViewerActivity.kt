package com.vvtool.vitremote

import android.app.Activity
import android.graphics.Color
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import kotlin.concurrent.thread

/** Native remote display. The remote pixels are decoded by MediaCodec directly into SurfaceView. */
class NativeRemoteViewerActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var surfaceView: SurfaceView
    private lateinit var status: TextView
    private lateinit var remoteImage: ImageView
    private var sourceWidth = 0
    private var sourceHeight = 0
    @Volatile private var videoReady = false
    private var socket: Socket? = null
    private var input: BufferedInputStream? = null
    private var output: BufferedOutputStream? = null
    private var decoder: MediaCodec? = null
    @Volatile private var alive = false
    @Volatile private var surface: Surface? = null
    private val writeLock = Any()
    private val remoteControlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            val command = intent?.getStringExtra("command") ?: return
            if (command == "ui:close") { finish(); return }
            if (command == "ui:fullscreen") {
                window.decorView.systemUiVisibility = if (window.decorView.systemUiVisibility == 0)
                    (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY) else 0
            } else sendText(command)
        }
    }
    private var frameIndex = 0L
    private var streamFps = 30
    private var inputDrops = 0L
    private var receivedFrames = 0L
    private var decodedFrames = 0L
    private var slowWindows = 0
    private var healthyWindows = 0
    private var qualityWidth = 720
    private var lastQualityChangeMs = 0L
    private var lastStatsMs = 0L
    @Volatile private var awaitingKeyframe = false
    private var displayOnly = false
    private var connectionUrl: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        displayOnly = intent.getStringExtra("url")?.contains("layout=display") == true
        buildUi()
        surfaceView.holder.addCallback(this)
        val filter = IntentFilter(ControllerActivity.ACTION_VIEWER_CONTROL)
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(remoteControlReceiver, filter, RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(remoteControlReceiver, filter)
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.rgb(8, 16, 22)) }
        surfaceView = SurfaceView(this)
        root.addView(surfaceView, FrameLayout.LayoutParams(-1, -1))
        remoteImage = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.BLACK); visibility = View.GONE; isClickable = false; isFocusable = false }
        root.addView(remoteImage, FrameLayout.LayoutParams(-1, -1))
        status = TextView(this).apply {
            text = "1/4 · جاري اكتشاف الجهاز…\n2/4 · فحص قناة الاتصال\n3/4 · انتظار صلاحية مشاركة الشاشة\n4/4 · تجهيز العرض والتحكم"
            setTextColor(Color.WHITE); textSize = 13f
            setPadding(18, 12, 18, 12)
            setBackgroundColor(0xCC10252D.toInt())
        }
        root.addView(status, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        status.setOnClickListener { connectionUrl?.let { if (!alive) connect(it) } }
        if (!displayOnly) {
            val controls = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setBackgroundColor(0xCC10252D.toInt())
            }
            listOf("رجوع" to "a:back", "الرئيسية" to "a:home", "التطبيقات" to "a:recents", "ملء الشاشة" to "ui:fullscreen").forEach { (label, command) ->
                controls.addView(Button(this).apply {
                    text = label; isAllCaps = false
                    setOnClickListener { sendText(command) }
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            root.addView(controls, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        }
        setContentView(root)
        surfaceView.setOnTouchListener { v, event ->
                val point = mapToRemote(event.x, event.y, v.width.toFloat(), v.height.toFloat())
            if (point != null) when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> sendText("d:${point.first},${point.second}")
                MotionEvent.ACTION_MOVE -> sendText("m:${point.first},${point.second}")
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> sendText("u:${point.first},${point.second}")
            }
            true
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surface = holder.surface
        intent.getStringExtra("url")?.let { connectionUrl = it; connect(it) }
    }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    private fun mapToRemote(x: Float, y: Float, viewW: Float, viewH: Float): Pair<Int, Int>? {
        if (sourceWidth <= 0 || sourceHeight <= 0 || viewW <= 0 || viewH <= 0) return null
        val scale = minOf(viewW / sourceWidth, viewH / sourceHeight)
        val shownW = sourceWidth * scale
        val shownH = sourceHeight * scale
        val left = (viewW - shownW) / 2f
        val top = (viewH - shownH) / 2f
        if (x < left || x > left + shownW || y < top || y > top + shownH) return null
        return (((x - left) / shownW) * 10000).toInt().coerceIn(0, 10000) to
            (((y - top) / shownH) * 10000).toInt().coerceIn(0, 10000)
    }
    override fun surfaceDestroyed(holder: SurfaceHolder) { surface = null; closeConnection() }

    private fun connect(raw: String) {
        if (alive) return
        alive = true
        setStatus("1/4 · التحقق من عنوان الجهاز والشبكة…\n2/4 · فتح قناة الاتصال الآمنة محلياً\n3/4 · طلب مشاركة الشاشة عند الحاجة\n4/4 · تجهيز عرض الشاشة والتحكم")
        thread(name = "vit-native-ws") {
            try {
                val uri = URI(raw)
                val host = uri.host ?: error("عنوان الجهاز غير صالح")
                val port = if (uri.port > 0) uri.port else 8080
                val s = Socket().apply { tcpNoDelay = true; keepAlive = true; connect(java.net.InetSocketAddress(host, port), 6000); soTimeout = 15000 }
                socket = s
                input = BufferedInputStream(s.getInputStream())
                output = BufferedOutputStream(s.getOutputStream())
                val keyBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
                val key = Base64.getEncoder().encodeToString(keyBytes)
                output!!.write(("GET /ws HTTP/1.1\r\n" +
                    "Host: $host:$port\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: $key\r\n" +
                    "Sec-WebSocket-Version: 13\r\n" +
                    "\r\n").toByteArray())
                output!!.flush()
                val response = readHttpHeaders(input!!)
                check(response.startsWith("HTTP/1.1 101")) { "لم يستجب الجهاز على المنفذ 8080؛ تأكد من الشبكة وتشغيل vitRemote على الجهاز المستهدف" }
                s.soTimeout = 0
                sendText("V:720,1800,30")
                sendText("i")
                setStatus("1/4 ✓ تم الاتصال بالجهاز\n2/4 ✓ قناة التحكم جاهزة\n3/4 … بانتظار مشاركة الشاشة\n4/4 … تجهيز بث الشاشة الأصلي")
                while (alive) {
                    val frame = readServerFrame(input!!) ?: break
                    when (frame.first) {
                        1 -> handleText(String(frame.second))
                        2 -> handleBinary(frame.second)
                        8 -> break
                        9 -> sendFrame(10, frame.second)
                    }
                }
            } catch (e: Exception) {
                setStatus("تعذر الاتصال: ${e.message ?: "تحقق من الشبكة"}\nاضغط هنا لإعادة المحاولة بعد التأكد من تشغيل الجهاز المستهدف على الشبكة نفسها.")
            } finally {
                closeConnection()
            }
        }
    }

    private fun readHttpHeaders(stream: BufferedInputStream): String {
        val out = StringBuilder()
        var state = 0
        while (out.length < 8192) {
            val b = stream.read()
            if (b < 0) break
            out.append(b.toChar())
            state = when {
                state == 0 && b == 13 -> 1
                state == 1 && b == 10 -> 2
                state == 2 && b == 13 -> 3
                state == 3 && b == 10 -> 4
                else -> 0
            }
            if (state == 4) break
        }
        return out.toString()
    }

    private fun readServerFrame(stream: BufferedInputStream): Pair<Int, ByteArray>? {
        val a = stream.read(); if (a < 0) return null
        val b = stream.read(); if (b < 0) return null
        val op = a and 0x0f
        var len = (b and 0x7f).toLong()
        if (len == 126L) len = ((stream.read().toLong() and 255) shl 8) or (stream.read().toLong() and 255)
        else if (len == 127L) {
            len = 0
            repeat(8) { len = (len shl 8) or (stream.read().toLong() and 255) }
        }
        require(len in 0..8_000_000) { "حجم إطار غير صالح" }
        val payload = ByteArray(len.toInt())
        var offset = 0
        while (offset < payload.size) {
            val n = stream.read(payload, offset, payload.size - offset)
            if (n < 0) throw java.io.EOFException()
            offset += n
        }
        return op to payload
    }

    private fun sendText(text: String) = sendFrame(1, text.toByteArray())
    private fun sendFrame(op: Int, data: ByteArray) {
        synchronized(writeLock) {
            val out = output ?: return
            try {
                val mask = ByteArray(4).also { SecureRandom().nextBytes(it) }
                out.write(0x80 or op)
                when {
                    data.size < 126 -> out.write(0x80 or data.size)
                    data.size <= 65535 -> { out.write(0x80 or 126); out.write(data.size ushr 8); out.write(data.size) }
                    else -> {
                        out.write(0x80 or 127)
                        for (i in 7 downTo 0) out.write((data.size.toLong() ushr (i * 8)).toInt())
                    }
                }
                out.write(mask)
                data.forEachIndexed { i, value -> out.write((value.toInt() xor mask[i and 3].toInt()) and 255) }
                out.flush()
            } catch (_: Exception) { alive = false }
        }
    }

    private fun handleText(text: String) {
        try {
            val j = JSONObject(text)
            when (j.optString("t")) {
                "info" -> {
                    val model = j.optString("model", j.optString("device", "الجهاز البعيد"))
                    val touch = j.optBoolean("touch", false)
                    val video = j.optBoolean("video", false)
                    val w = j.optInt("w", 0); val h = j.optInt("h", 0)
                    if (w > 0 && h > 0) { sourceWidth = w; sourceHeight = h }
                    setStatus("1/4 ✓ تم الاتصال بـ $model\n2/4 ✓ قناة الاتصال جاهزة\n3/4 ${if (video) "✓ مشاركة الشاشة مفعّلة" else "… وافق على نافذة مشاركة الشاشة في الجهاز الآخر"}\n4/4 ${if (touch) "✓ التحكم باللمس جاهز" else "… يلزم تفعيل خدمة إمكانية الوصول للتحكم"}")
                }
                "ok" -> setStatus("تم الاتصال بالجهاز ✓\nيرجى الموافقة على نافذة «بدء التسجيل أو الإرسال» في الجهاز المستهدف لإظهار الشاشة مباشرة.")
                "err" -> setStatus("تعذر إكمال خطوة الاتصال\n${j.optString("m", "حدث خطأ في الجهاز")}")
            }
        } catch (_: Exception) {}
    }

    private fun handleBinary(data: ByteArray) {
        if (data.isEmpty()) return
        when (data[0].toInt() and 255) {
            3 -> configureDecoder(data)
            4 -> decodeFrame(data)
            1, 2 -> decodeJpeg(data)
        }
    }

    private fun decodeJpeg(data: ByteArray) {
        if (videoReady || data.size < 3) return
        try {
            val bitmap = BitmapFactory.decodeByteArray(data, 1, data.size - 1) ?: return
            sourceWidth = bitmap.width; sourceHeight = bitmap.height
            runOnUiThread { remoteImage.setImageBitmap(bitmap); remoteImage.visibility = View.VISIBLE }
            setStatus("1/4 ✓ الاتصال جاهز\n2/4 ✓ تم استلام صورة الجهاز\n3/4 … بانتظار موافقة مشاركة الشاشة\n4/4 … العرض المؤقت يعمل")
        } catch (_: Exception) {}
    }

    private fun configureDecoder(data: ByteArray) {
        if (data.size < 8) return
        val width = ((data[1].toInt() and 255) shl 8) or (data[2].toInt() and 255)
        val height = ((data[3].toInt() and 255) shl 8) or (data[4].toInt() and 255)
        val incomingFps = ((data[5].toInt() and 255) shl 8) or (data[6].toInt() and 255)
        val annex = data.copyOfRange(7, data.size)
        val nals = splitNals(annex)
        val sps = nals.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 31) == 7 } ?: return
        val pps = nals.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 31) == 8 } ?: return
        try {
            decoder?.stop(); decoder?.release()
            val target = surface ?: return
            sourceWidth = width; sourceHeight = height
            streamFps = incomingFps.coerceIn(5, 60)
            remoteImage.visibility = View.GONE; surfaceView.visibility = View.VISIBLE
            var codec = createPreferredAvcDecoder()
            fun makeFormat(lowLatency: Boolean) = MediaFormat.createVideoFormat("video/avc", width, height).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0,0,0,1) + sps))
                setByteBuffer("csd-1", ByteBuffer.wrap(byteArrayOf(0,0,0,1) + pps))
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, (width * height).coerceAtMost(4_000_000))
                if (lowLatency && android.os.Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            try {
                try {
                    codec.configure(makeFormat(true), target, null, 0)
                } catch (_: Exception) {
                    try { codec.reset() } catch (_: Exception) {}
                    codec.configure(makeFormat(false), target, null, 0)
                }
            } catch (hardwareFailure: Exception) {
                try { codec.release() } catch (_: Exception) {}
                codec = MediaCodec.createDecoderByType("video/avc")
                codec.configure(makeFormat(false), target, null, 0)
            }
            decoder = codec
            codec.start()
            frameIndex = 0
            inputDrops = 0; receivedFrames = 0; decodedFrames = 0
            slowWindows = 0; healthyWindows = 0
            awaitingKeyframe = false
            lastStatsMs = android.os.SystemClock.elapsedRealtime()
            videoReady = true
            setStatus("1/4 ✓ الجهاز متصل\n2/4 ✓ قناة البث جاهزة\n3/4 ✓ مشاركة الشاشة مفعّلة\n4/4 ✓ بث مباشر · ${width}×${height} · ${incomingFps.coerceIn(1,60)} إطار/ث")
        } catch (e: Exception) { setStatus("تعذر تشغيل مفكك الفيديو: ${e.message}") }
    }

    private fun createPreferredAvcDecoder(): MediaCodec {
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            val infos = android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).codecInfos
            val preferred = infos.firstOrNull { info ->
                val avc = info.supportedTypes.any { it.equals("video/avc", true) }
                val hardware = if (android.os.Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
                    else !info.name.lowercase().let { it.contains("google") || it.contains("ffmpeg") || it.contains("software") }
                !info.isEncoder && avc && hardware
            }
            if (preferred != null) {
                try { return MediaCodec.createByCodecName(preferred.name) } catch (_: Exception) {}
            }
        }
        return MediaCodec.createDecoderByType("video/avc")
    }

    private fun splitNals(bytes: ByteArray): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        var start = -1; var i = 0
        while (i + 3 < bytes.size) {
            val len = when {
                bytes[i] == 0.toByte() && bytes[i+1] == 0.toByte() && bytes[i+2] == 1.toByte() -> 3
                i + 4 < bytes.size && bytes[i] == 0.toByte() && bytes[i+1] == 0.toByte() && bytes[i+2] == 0.toByte() && bytes[i+3] == 1.toByte() -> 4
                else -> 0
            }
            if (len > 0) {
                if (start >= 0) out.add(bytes.copyOfRange(start, i))
                start = i + len; i += len
            } else i++
        }
        if (start >= 0 && start < bytes.size) out.add(bytes.copyOfRange(start, bytes.size))
        return out
    }

    private fun decodeFrame(data: ByteArray) {
        val codec = decoder ?: return
        if (data.size <= 2) return
        receivedFrames++
        val isKeyFrame = data.size > 1 && data[1].toInt() == 1
        if (awaitingKeyframe && !isKeyFrame) return
        if (isKeyFrame) awaitingKeyframe = false
        try {
            val inputId = codec.dequeueInputBuffer(0)
            if (inputId >= 0) {
                val buf = codec.getInputBuffer(inputId)
                if (buf != null) {
                    buf.clear()
                    val payload = data.copyOfRange(2, data.size)
                    if (payload.size <= buf.remaining()) {
                        buf.put(payload)
                        val ptsUs = frameIndex++ * (1_000_000L / streamFps.coerceIn(5, 60))
                        codec.queueInputBuffer(inputId, 0, payload.size, ptsUs, 0)
                    } else {
                        codec.queueInputBuffer(inputId, 0, 0, 0, 0)
                        inputDrops++
                        awaitingKeyframe = true
                        sendText("k")
                    }
                } else inputDrops++
            } else {
                inputDrops++
                awaitingKeyframe = true
                if (inputDrops % 8L == 1L) sendText("k")
            }

            val info = MediaCodec.BufferInfo()
            var outId = codec.dequeueOutputBuffer(info, 0)
            while (outId >= 0) {
                codec.releaseOutputBuffer(outId, true)
                decodedFrames++
                outId = codec.dequeueOutputBuffer(info, 0)
            }
            adaptStreamQuality()
        } catch (_: Exception) { inputDrops++ }
    }

    private fun adaptStreamQuality() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastStatsMs < 1000) return
        val rx = receivedFrames
        val decoded = decodedFrames
        val dropped = inputDrops
        receivedFrames = 0; decodedFrames = 0; inputDrops = 0
        lastStatsMs = now
        if (rx < 5) return
        val ratio = decoded.toFloat() / rx.coerceAtLeast(1)
        if (ratio < 0.78f || dropped > 2) {
            slowWindows++; healthyWindows = 0
        } else if (ratio > 0.94f && dropped == 0L) {
            healthyWindows++; slowWindows = 0
        } else {
            slowWindows = 0; healthyWindows = 0
        }
        if (now - lastQualityChangeMs < 5000) return

        if (slowWindows >= 3) {
            if (streamFps > 20) streamFps = (streamFps - 5).coerceAtLeast(20)
            else if (streamFps > 12) streamFps = 12
            else qualityWidth = (qualityWidth - 160).coerceAtLeast(480)
            sendText("V:$qualityWidth,${if (qualityWidth <= 480) 700 else 1200},$streamFps")
            lastQualityChangeMs = now; slowWindows = 0
            setStatus("تكييف البث حسب قدرة الهاتف · ${qualityWidth}px · ${streamFps} FPS")
        } else if (healthyWindows >= 15) {
            streamFps = (streamFps + 5).coerceAtMost(30)
            if (streamFps >= 30) qualityWidth = (qualityWidth + 160).coerceAtMost(720)
            sendText("V:$qualityWidth,${if (qualityWidth >= 720) 1800 else 1200},$streamFps")
            lastQualityChangeMs = now; healthyWindows = 0
        }
    }

    private fun setStatus(value: String) = runOnUiThread { if (::status.isInitialized) status.text = value }

    private fun closeConnection() {
        alive = false
        videoReady = false
        try { sendFrame(8, byteArrayOf()) } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        socket = null; input = null; output = null
        try { decoder?.stop() } catch (_: Exception) {}
        try { decoder?.release() } catch (_: Exception) {}
        decoder = null
    }

    override fun onDestroy() {
        try { unregisterReceiver(remoteControlReceiver) } catch (_: Exception) {}
        closeConnection(); super.onDestroy()
    }
}
