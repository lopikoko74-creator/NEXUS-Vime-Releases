package com.nexus.vime

import android.app.Activity
import android.app.ActivityManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import java.util.concurrent.atomic.AtomicLong
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

/** Minimal in-app RFB viewer: raw framebuffer, CopyRect, pointer and keyboard events. */
class VncDisplayActivity : Activity() {
    private lateinit var screen: RfbCanvas
    private var client: RfbClient? = null
    private lateinit var status: TextView
    private lateinit var performancePanel: TextView
    private val framesReceived = AtomicLong(0L)
    private val statsHandler = Handler(Looper.getMainLooper())
    private var lastFrameCount = 0L
    private lateinit var controlsOverlay: FrameLayout
    private val controlsHide = Runnable { controlsOverlay.visibility = View.GONE }
    private var edgeStartY = 0f
    private var edgeGesture = false
    private val statsRefresh = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            val currentFrames = framesReceived.get()
            val vncUpdatesPerSecond = (currentFrames - lastFrameCount).coerceIn(0L, 240L)
            lastFrameCount = currentFrames
            val activityManager = getSystemService(ACTIVITY_SERVICE) as ActivityManager
            val memoryInfo = ActivityManager.MemoryInfo()
            activityManager.getMemoryInfo(memoryInfo)
            val processMemory = Debug.MemoryInfo()
            Debug.getMemoryInfo(processMemory)
            val appRamMb = processMemory.totalPss / 1024
            val freeRamMb = memoryInfo.availMem / (1024L * 1024L)
            performancePanel.text = "Кадры VNC/с (не FPS игры): $vncUpdatesPerSecond\nОЗУ Android-лаунчера: ${appRamMb} МБ\nДоступно Android: ${freeRamMb} МБ\nVRAM: Android не предоставляет значение"
            statsHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersiveMode()
        screen = RfbCanvas()
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(screen, FrameLayout.LayoutParams(-1, -1))
        }
        controlsOverlay = FrameLayout(this).apply {
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        status = TextView(this).apply {
            text = "Подключение к Linux display..."
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(16, 10, 16, 10)
            setBackgroundColor(0xAA101827.toInt())
        }
        controlsOverlay.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        val close = TextView(this).apply {
            text = "✕"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(18, 8, 18, 8)
            setBackgroundColor(0xAA101827.toInt())
            setOnClickListener { finish() }
        }
        controlsOverlay.addView(close, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END))
        performancePanel = TextView(this).apply {
            text = "Кадры VNC/с (не FPS игры): --\nОЗУ Android-лаунчера: --\nДоступно Android: --\nVRAM: Android не предоставляет значение"
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(12, 9, 12, 9)
            setBackgroundColor(0xB8101827.toInt())
            typeface = android.graphics.Typeface.MONOSPACE
            setLineSpacing(1f, 1f)
        }
        val panelParams = FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
            topMargin = dp(52)
            marginEnd = dp(10)
        }
        controlsOverlay.addView(performancePanel, panelParams)
        root.addView(controlsOverlay, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        statsHandler.post(statsRefresh)

        thread(name = "nexus-vnc-connect") {
            try {
                val rfb = RfbClient(
                    onFrame = { bitmap -> framesReceived.incrementAndGet(); runOnUiThread { screen.setFrame(bitmap) } },
                    onStatus = { message -> runOnUiThread { status.text = message } }
                )
                client = rfb
                rfb.connect()
            } catch (error: Throwable) {
                runOnUiThread { status.text = "VNC: " + (error.message ?: "ошибка соединения") }
            }
        }
    }

    private fun applyImmersiveMode() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(android.view.WindowInsets.Type.statusBars() or android.view.WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior =
                    android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )
        }
    }

    private fun revealControls() {
        controlsOverlay.visibility = View.VISIBLE
        controlsOverlay.bringToFront()
        statsHandler.removeCallbacks(controlsHide)
        statsHandler.postDelayed(controlsHide, 4500L)
        applyImmersiveMode()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveMode()
    }

    override fun onDestroy() {
        statsHandler.removeCallbacks(statsRefresh)
        statsHandler.removeCallbacks(controlsHide)
        client?.close()
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) { finish(); return true }
        return if (client?.sendKey(keyCode, true) == true) true else super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if (client?.sendKey(keyCode, false) == true) true else super.onKeyUp(keyCode, event)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private inner class RfbCanvas : View(this@VncDisplayActivity) {
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        @Volatile private var frame: Bitmap? = null
        private var pointerMask = 0

        init { isFocusable = true; isFocusableInTouchMode = true }

        fun setFrame(bitmap: Bitmap) {
            frame = bitmap
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(Color.rgb(13, 19, 29))
            val image = frame ?: return
            val scale = minOf(width.toFloat() / image.width, height.toFloat() / image.height)
            val left = (width - image.width * scale) / 2f
            val top = (height - image.height * scale) / 2f
            canvas.drawBitmap(image, null,
                android.graphics.RectF(left, top, left + image.width * scale, top + image.height * scale), paint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val edge = dp(28)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    edgeStartY = event.y
                    edgeGesture = event.y <= edge || event.y >= height - edge
                    if (edgeGesture) return true
                }
                MotionEvent.ACTION_MOVE -> if (edgeGesture) return true
                MotionEvent.ACTION_UP -> if (edgeGesture) {
                    val delta = event.y - edgeStartY
                    val inward = (edgeStartY <= edge && delta > dp(48)) ||
                        (edgeStartY >= height - edge && delta < -dp(48))
                    edgeGesture = false
                    if (inward) revealControls()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> if (edgeGesture) {
                    edgeGesture = false
                    return true
                }
            }
            val image = frame ?: return false
            val scale = minOf(width.toFloat() / image.width, height.toFloat() / image.height)
            val left = (width - image.width * scale) / 2f
            val top = (height - image.height * scale) / 2f
            val x = ((event.x - left) / scale).toInt().coerceIn(0, image.width - 1)
            val y = ((event.y - top) / scale).toInt().coerceIn(0, image.height - 1)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> pointerMask = 1
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> pointerMask = 0
            }
            client?.sendPointer(pointerMask, x, y)
            return true
        }
    }

    private class RfbClient(
        private val onFrame: (Bitmap) -> Unit,
        private val onStatus: (String) -> Unit
    ) {
        private var socket: Socket? = null
        private var input: DataInputStream? = null
        private var output: DataOutputStream? = null
        private var width = 0
        private var height = 0
        private var pixels = IntArray(0)
        private var bitmap: Bitmap? = null
        private var redShift = 16
        private var greenShift = 8
        private var blueShift = 0
        private var redMax = 255
        private var greenMax = 255
        private var blueMax = 255
        private var bigEndian = false
        private val writeLock = Any()

        fun connect() {
            val s = Socket()
            socket = s
            s.tcpNoDelay = true
            s.connect(InetSocketAddress("127.0.0.1", 5900), 8000)
            input = DataInputStream(s.getInputStream())
            output = DataOutputStream(s.getOutputStream())
            val i = input!!
            val o = output!!
            val banner = ByteArray(12)
            i.readFully(banner)
            o.write("RFB 003.008\n".toByteArray(Charsets.US_ASCII))
            o.flush()
            val securityCount = i.readUnsignedByte()
            if (securityCount == 0) {
                val reasonLength = i.readInt().coerceIn(0, 4096)
                val reason = ByteArray(reasonLength)
                i.readFully(reason)
                error(String(reason, Charsets.UTF_8))
            }
            val types = ByteArray(securityCount)
            i.readFully(types)
            if (!types.contains(1.toByte())) error("VNC server не предлагает локальную авторизацию None.")
            o.writeByte(1)
            o.flush()
            val securityResult = i.readInt()
            if (securityResult != 0) error("VNC security handshake failed: $securityResult")
            o.writeByte(1) // shared session
            o.flush()

            width = i.readUnsignedShort()
            height = i.readUnsignedShort()
            require(width in 1..8192 && height in 1..8192) { "Некорректный размер framebuffer: ${width}x$height" }
            val pixelFormat = ByteArray(16)
            i.readFully(pixelFormat)
            val nameLength = i.readInt().coerceIn(0, 65536)
            val name = ByteArray(nameLength)
            i.readFully(name)
            pixels = IntArray(width * height) { Color.BLACK }
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)

            // Request a predictable 32-bit little-endian true-colour pixel format.
            synchronized(writeLock) {
                o.writeByte(0); o.write(ByteArray(3))
                o.writeByte(32); o.writeByte(24); o.writeByte(0); o.writeByte(1)
                o.writeShort(255); o.writeShort(255); o.writeShort(255)
                o.writeByte(16); o.writeByte(8); o.writeByte(0); o.write(ByteArray(3))
                o.writeByte(2); o.writeByte(0); o.writeShort(2)
                o.writeInt(0); o.writeInt(1) // Raw, CopyRect
                requestUpdate(false)
                o.flush()
            }
            onStatus("Linux display подключён: ${width}×$height. Касания и клавиатура активны.")
            while (!s.isClosed) readServerMessage(i)
        }

        private fun readServerMessage(i: DataInputStream) {
            when (i.readUnsignedByte()) {
                0 -> {
                    i.readUnsignedByte()
                    val count = i.readUnsignedShort()
                    repeat(count) {
                        val x = i.readUnsignedShort()
                        val y = i.readUnsignedShort()
                        val w = i.readUnsignedShort()
                        val h = i.readUnsignedShort()
                        when (i.readInt()) {
                            0 -> readRaw(i, x, y, w, h)
                            1 -> {
                                val sx = i.readUnsignedShort()
                                val sy = i.readUnsignedShort()
                                copyRect(sx, sy, x, y, w, h)
                            }
                            -223 -> {
                                width = w; height = h
                                pixels = IntArray(width * height)
                                bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                            }
                            else -> error("VNC encoding не поддерживается.")
                        }
                    }
                    val image = bitmap ?: return
                    image.setPixels(pixels, 0, width, 0, 0, width, height)
                    onFrame(image)
                    synchronized(writeLock) { requestUpdate(true); output?.flush() }
                }
                1 -> {
                    i.readUnsignedByte() // padding
                    i.readUnsignedShort() // first colour
                    val n = i.readUnsignedShort()
                    repeat(n) { i.skipBytes(6) }
                }
                2 -> Unit // Bell
                3 -> {
                    i.skipBytes(3)
                    val length = i.readInt().coerceIn(0, 65536)
                    i.skipBytes(length)
                }
                else -> error("Неизвестный тип VNC-сообщения.")
            }
        }

        private fun readRaw(i: DataInputStream, x: Int, y: Int, w: Int, h: Int) {
            require(w >= 0 && h >= 0 && w.toLong() * h <= 16_000_000) { "Некорректный VNC rectangle." }
            val row = ByteArray(w * 4)
            repeat(h) { dy ->
                i.readFully(row)
                for (dx in 0 until w) {
                    val p = dx * 4
                    val value = if (bigEndian) {
                        ((row[p].toInt() and 255) shl 24) or ((row[p + 1].toInt() and 255) shl 16) or
                            ((row[p + 2].toInt() and 255) shl 8) or (row[p + 3].toInt() and 255)
                    } else {
                        (row[p].toInt() and 255) or ((row[p + 1].toInt() and 255) shl 8) or
                            ((row[p + 2].toInt() and 255) shl 16) or ((row[p + 3].toInt() and 255) shl 24)
                    }
                    val r = (((value ushr redShift) and redMax) * 255 / redMax).coerceIn(0, 255)
                    val g = (((value ushr greenShift) and greenMax) * 255 / greenMax).coerceIn(0, 255)
                    val b = (((value ushr blueShift) and blueMax) * 255 / blueMax).coerceIn(0, 255)
                    val px = x + dx; val py = y + dy
                    if (px in 0 until width && py in 0 until height) pixels[py * width + px] =
                        Color.rgb(r, g, b)
                }
            }
        }

        private fun copyRect(sx: Int, sy: Int, x: Int, y: Int, w: Int, h: Int) {
            if (w <= 0 || h <= 0) return
            require(sx >= 0 && sy >= 0 && x >= 0 && y >= 0 &&
                sx.toLong() + w <= width && x.toLong() + w <= width &&
                sy.toLong() + h <= height && y.toLong() + h <= height) {
                "CopyRect выходит за границы framebuffer."
            }
            // System.arraycopy handles horizontal overlap. Copy bottom-up when the
            // destination is below the source, otherwise top-down. This avoids a
            // full-frame IntArray allocation on every scrolling update.
            val rows = if (y > sy) (h - 1 downTo 0) else (0 until h)
            for (row in rows) {
                System.arraycopy(pixels, (sy + row) * width + sx,
                    pixels, (y + row) * width + x, w)
            }
        }

        private fun requestUpdate(incremental: Boolean) {
            output?.writeByte(3)
            output?.writeByte(if (incremental) 1 else 0)
            output?.writeShort(0); output?.writeShort(0)
            output?.writeShort(width); output?.writeShort(height)
        }

        fun sendPointer(mask: Int, x: Int, y: Int) = runCatching {
            synchronized(writeLock) {
                output?.writeByte(5); output?.writeByte(mask)
                output?.writeShort(x); output?.writeShort(y); output?.flush()
            }
        }.isSuccess

        fun sendKey(keyCode: Int, down: Boolean): Boolean {
            val symbol = keySym(keyCode) ?: return false
            return runCatching {
                synchronized(writeLock) {
                    output?.writeByte(4); output?.writeByte(if (down) 1 else 0)
                    output?.writeShort(0); output?.writeInt(symbol); output?.flush()
                }
            }.isSuccess
        }

        private fun keySym(code: Int): Int? = when (code) {
            KeyEvent.KEYCODE_ENTER -> 0xff0d
            KeyEvent.KEYCODE_DEL -> 0xff08
            KeyEvent.KEYCODE_TAB -> 0xff09
            KeyEvent.KEYCODE_ESCAPE -> 0xff1b
            KeyEvent.KEYCODE_SPACE -> 0x20
            KeyEvent.KEYCODE_DPAD_LEFT -> 0xff51
            KeyEvent.KEYCODE_DPAD_UP -> 0xff52
            KeyEvent.KEYCODE_DPAD_RIGHT -> 0xff53
            KeyEvent.KEYCODE_DPAD_DOWN -> 0xff54
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> 0xffe1
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> 0xffe3
            KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> 0xffe9
            in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> 'a'.code + (code - KeyEvent.KEYCODE_A)
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> '0'.code + (code - KeyEvent.KEYCODE_0)
            else -> null
        }

        fun close() { runCatching { socket?.close() }; socket = null }
    }
}

