package com.mobilerun.portal.skydive

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import androidx.annotation.RequiresApi
import com.mobilerun.portal.R
import com.mobilerun.portal.service.MobilerunAccessibilityService
import com.mobilerun.portal.ui.MainActivity
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Real-time Gemini Live voice + screen-control service.
 * Reuses SkydiveOverlay (pure OLED Dynamic Island), SkydiveMemory (encrypted local vault),
 * Typist (with password refusal), and DeviceHands.BLOCKED safety boundaries.
 */
@RequiresApi(Build.VERSION_CODES.R)
class GeminiLiveService : Service() {
    companion object {
        private const val TAG = "GeminiLiveService"
        private const val CHANNEL = "gemini_live"
        private const val NOTIFICATION_ID = 7302
        private const val ACTION_START = "com.mobilerun.portal.gemini.START"
        private const val ACTION_STOP = "com.mobilerun.portal.gemini.STOP"
        private const val EXTRA_PROJECTION = "projection"
        private const val MAX_SESSION_MS = 30 * 60_000L
        private const val IN_RATE = 16_000
        private const val OUT_RATE = 24_000
        private const val MAX_FRAME_EDGE = 768
        private const val JPEG_QUALITY = 62
        private const val HEARTBEAT_FRAME_MS = 4_000L

        private val HEADSETS = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID,
        )

        @Volatile private var current: GeminiLiveService? = null

        fun start(context: Context, projection: Intent) {
            context.startForegroundService(
                Intent(context, GeminiLiveService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_PROJECTION, projection),
            )
        }

        fun stop(context: Context) {
            if (current == null) return GeminiState.set(GeminiState.Phase.Idle)
            context.startService(Intent(context, GeminiLiveService::class.java).setAction(ACTION_STOP))
        }

        /** Tests the encrypted API key + selected model via a brief WebSocket handshake (no mic/screen needed). */
        fun testConnectionAsync(context: Context, onResult: (ok: Boolean, message: String) -> Unit) {
            val app = context.applicationContext
            val key = GeminiConfig.apiKey(app)
            if (key.isNullOrBlank()) {
                onResult(false, "请先保存 Gemini API Key")
                return
            }
            val model = GeminiConfig.model(app)
            val voice = GeminiConfig.voice(app)
            val thinking = GeminiConfig.thinking(app)
            val client = OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .build()
            val done = java.util.concurrent.atomic.AtomicBoolean(false)
            val main = Handler(Looper.getMainLooper())
            val req = Request.Builder().url(GeminiProtocol.wsUrl(key)).build()
            val ws = client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val setup = GeminiProtocol.buildSetupJson(
                        model = model,
                        voiceName = voice,
                        thinking = thinking,
                        memoryPrompt = null,
                        screenW = 1080,
                        screenH = 2400,
                        includeTools = true,
                    )
                    webSocket.send(setup)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleMsg(webSocket, text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    handleMsg(webSocket, bytes.utf8())
                }

                private fun handleMsg(webSocket: WebSocket, text: String) {
                    for (ev in GeminiProtocol.parseServerMessage(text)) {
                        when (ev) {
                            is GeminiProtocol.ServerEvent.SetupComplete -> {
                                if (done.compareAndSet(false, true)) {
                                    main.post { onResult(true, "连接成功 ✅ 模型 $model 可用") }
                                    webSocket.close(1000, "test done")
                                    client.dispatcher.executorService.shutdown()
                                }
                            }
                            is GeminiProtocol.ServerEvent.Error -> {
                                if (done.compareAndSet(false, true)) {
                                    main.post { onResult(false, "服务端报错：${ev.message.take(140)}") }
                                    webSocket.close(1000, "error")
                                    client.dispatcher.executorService.shutdown()
                                }
                            }
                            else -> Unit
                        }
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    if (done.compareAndSet(false, true)) {
                        main.post { onResult(false, "连接被关闭 ($code)：${reason.ifEmpty { "请检查 Key 或模型权限" }}") }
                        client.dispatcher.executorService.shutdown()
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (done.compareAndSet(false, true)) {
                        val hint = response?.let { "HTTP ${it.code} " }.orEmpty()
                        main.post { onResult(false, "连接失败：$hint${t.message ?: "请检查代理节点"}") }
                        client.dispatcher.executorService.shutdown()
                    }
                }
            })
            main.postDelayed({
                if (done.compareAndSet(false, true)) {
                    ws.cancel()
                    client.dispatcher.executorService.shutdown()
                    onResult(false, "握手超时（8秒），请确认日本/美国代理节点畅通")
                }
            }, 8_500L)
        }
    }

    private val thread = HandlerThread("GeminiLive").apply { start() }
    private val worker = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .build()

    private var overlay: SkydiveOverlay? = null
    private var a11y: AccessibilityService? = null
    private var typist: Typist? = null
    private var ws: WebSocket? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var audioTrack: AudioTrack? = null
    private val audioQueue = ArrayBlockingQueue<ByteArray>(240)
    private var playThread: Thread? = null
    private var audioThread: Thread? = null
    private var frameThread: HandlerThread? = null
    private var frameHandler: Handler? = null
    private var prevAudioMode = AudioManager.MODE_NORMAL
    @Volatile private var micChunksSent = 0
    @Volatile private var serverAudioCount = 0
    @Volatile private var framesSentCount = 0
    @Volatile private var lastDiagMs = 0L
    @Volatile private var micPeak = 0
    @Volatile private var playbackBusyUntilMs = 0L
    @Volatile private var lastTranscriptChunkMs = 0L
    @Volatile private var echoGateSkips = 0
    @Volatile private var useHeadset = false

    @Volatile private var started = false
    @Volatile private var finished = false
    @Volatile private var setupReady = false
    @Volatile private var forceNextFrame = true
    @Volatile private var lastFrameHash = 0L
    @Volatile private var lastSentFrameMs = 0L

    private var onSpeaker = false
    private var foregroundPkg: String? = null
    private val transcriptBuf = StringBuilder()
    private var lastBannerAtMs = 0L
    private var screenW = 1440
    private var screenH = 3088

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> worker.post { finish(null, userStop = true) }
            ACTION_START -> begin(intent)
        }
        return START_NOT_STICKY
    }

    private fun begin(intent: Intent) {
        if (started) return
        started = true
        current = this
        goForeground("Gemini Live 连接中…")
        GeminiState.set(GeminiState.Phase.Connecting)

        val projData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_PROJECTION, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_PROJECTION)
        }
        val service = MobilerunAccessibilityService.getInstance()
        val key = GeminiConfig.apiKey(this)
        if (projData == null || service == null || key.isNullOrBlank()) {
            worker.post { finish(if (key.isNullOrBlank()) "未配置 Gemini API Key" else "无障碍服务未开启", userStop = false) }
            return
        }
        a11y = service
        typist = Typist(service)
        val bounds = service.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        screenW = bounds.width()
        screenH = bounds.height()

        val view = SkydiveOverlay(service, onStop = { stop(this) }, onToggleMic = {}, onType = {})
        overlay = view
        view.show()
        view.setStatus("Gemini 连接中")

        worker.post { connect(key, projData, service) }
    }

    private fun goForeground(text: String) {
        startForeground(
            NOTIFICATION_ID,
            notification(text),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
        )
    }

    private fun connect(apiKey: String, projData: Intent, service: AccessibilityService) {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = runCatching { mpm.getMediaProjection(android.app.Activity.RESULT_OK, projData) }.getOrNull()
        if (mp == null) {
            finish("无法启动屏幕共享", userStop = false)
            return
        }
        mp.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    worker.post { finish("屏幕共享已停止", userStop = false) }
                }
            },
            worker,
        )
        projection = mp

        val model = GeminiConfig.model(this)
        val voice = GeminiConfig.voice(this)
        val thinking = GeminiConfig.thinking(this)
        val mem = SkydiveMemory.buildOpeningWithStats(this)
        if (mem != null) {
            SkydiveMemory.markInjected(this, mem.first.length, mem.second)
            Log.i(TAG, "Memory injected chars=${mem.first.length} stats=${mem.second}")
        }
        val setupJson = GeminiProtocol.buildSetupJson(model, voice, thinking, mem?.first, screenW, screenH, includeTools = true)

        val req = Request.Builder().url(GeminiProtocol.wsUrl(apiKey)).build()
        ws = httpClient.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    Log.i(TAG, "WS opened, sending setup for $model")
                    webSocket.send(setupJson)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    worker.post { onServerText(text) }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    worker.post { onServerText(bytes.utf8()) }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    Log.w(TAG, "WS closing $code: $reason")
                    worker.post { finish(if (code == 1000) null else "连接断开 ($code)：$reason", userStop = code == 1000) }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    Log.w(TAG, "WS failure", t)
                    val code = response?.code?.let { "HTTP $it " }.orEmpty()
                    worker.post { finish("连接失败：$code${t.message ?: "请检查代理"}", userStop = false) }
                }
            },
        )
        worker.postDelayed({ finish("已达单次 30 分钟上限", userStop = false) }, MAX_SESSION_MS)
        // Return home if Portal is currently on top so Gemini immediately sees the launcher
        if (service.rootInActiveWindow?.packageName == packageName) {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        }
    }

    private fun onServerText(raw: String) {
        if (finished) return
        val events = GeminiProtocol.parseServerMessage(raw)
        for (ev in events) {
            when (ev) {
                is GeminiProtocol.ServerEvent.SetupComplete -> {
                    if (!setupReady) {
                        setupReady = true
                        onSessionLive()
                    }
                }
                is GeminiProtocol.ServerEvent.AudioChunk -> {
                    serverAudioCount++
                    if (serverAudioCount == 1 || serverAudioCount % 25 == 0) {
                        Log.i(TAG, "RX audio chunk #$serverAudioCount (b64 len=${ev.base64Pcm24k.length})")
                    }
                    playAudioChunk(ev.base64Pcm24k)
                }
                is GeminiProtocol.ServerEvent.Transcript -> appendTranscript(ev.text)
                is GeminiProtocol.ServerEvent.UserHeard -> {
                    Log.i(TAG, "RX userHeard=${ev.text}")
                    if (!isEchoGated() && transcriptBuf.isEmpty()) {
                        main.post { overlay?.banner("听到：${ev.text}") }
                    }
                }
                is GeminiProtocol.ServerEvent.Interrupted -> {
                    flushPlayback()
                    transcriptBuf.setLength(0)
                }
                is GeminiProtocol.ServerEvent.TurnComplete -> flushTranscriptToMemory()
                is GeminiProtocol.ServerEvent.ToolCalls -> {
                    Log.i(TAG, "RX toolCalls=${ev.calls.joinToString { it.name }}")
                    handleToolCalls(ev.calls)
                }
                is GeminiProtocol.ServerEvent.Error -> finish("Gemini 报错：${ev.message.take(160)}", userStop = false)
                is GeminiProtocol.ServerEvent.Ignore -> {
                    if (raw.length > 4 && !raw.contains("\"serverContent\": {}")) {
                        Log.d(TAG, "RX meta: ${raw.take(120)}")
                    }
                }
            }
        }
    }

    private fun onSessionLive() {
        Log.i(TAG, "Gemini Live session ready")
        useSpeaker()
        setupAudioTrack()
        startAudioCapture()
        startScreenCapture()
        SkydiveMemory.beginSession()
        GeminiState.set(GeminiState.Phase.Live)
        goForeground("Gemini 聆听中")
        main.post { overlay?.setStatus("聆听中") }
        worker.post(watchAppSwitch)
        // Immediate greeting so user hears audio & sees Dynamic Island confirm end-to-end connection!
        worker.postDelayed({
            if (!finished && setupReady) {
                val ok = ws?.send(GeminiProtocol.buildGreetingJson()) == true
                Log.i(TAG, "Sent initial greeting ok=$ok")
            }
        }, 350L)
    }

    private fun appendTranscript(chunk: String) {
        val now = System.currentTimeMillis()
        if (now - lastTranscriptChunkMs > 900L && transcriptBuf.isNotEmpty()) {
            flushTranscriptToMemory()
        }
        lastTranscriptChunkMs = now
        transcriptBuf.append(chunk)
        Log.i(TAG, "RX transcript+=${chunk.take(60)}")
        if (now - lastBannerAtMs >= 400L) {
            lastBannerAtMs = now
            val text = transcriptBuf.toString().trim()
            if (text.isNotEmpty()) main.post { overlay?.banner(text) }
        }
    }

    private fun flushTranscriptToMemory() {
        val text = transcriptBuf.toString().trim()
        transcriptBuf.setLength(0)
        if (text.isNotEmpty()) {
            main.post { overlay?.banner(text) }
            runCatching { SkydiveMemory.recordReply(this, text) }
        }
    }

    private val watchAppSwitch = object : Runnable {
        override fun run() {
            if (finished) return
            val service = a11y ?: return
            val windows = runCatching { service.windows }.getOrDefault(emptyList())
            val pkg = windows.firstOrNull { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }?.root?.packageName?.toString()
            if (pkg != null && pkg != packageName) {
                if (foregroundPkg != null && pkg != foregroundPkg) {
                    runCatching { SkydiveMemory.recordAppSwitch(this@GeminiLiveService, foregroundPkg, pkg) }
                    forceNextFrame = true
                }
                foregroundPkg = pkg
            }
            val bounds = service.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            screenW = bounds.width()
            screenH = bounds.height()
            worker.postDelayed(this, 300L)
        }
    }

    // --- Audio (16kHz PCM16 in / 24kHz PCM16 out) ---

    private fun isHeadsetConnected(): Boolean {
        val audio = getSystemService(AudioManager::class.java) ?: return false
        return audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in HEADSETS }
    }

    private fun isEchoGated(): Boolean {
        if (useHeadset) return false
        return audioQueue.isNotEmpty() || System.currentTimeMillis() < (playbackBusyUntilMs + 550L)
    }

    private fun useSpeaker() {
        val audio = getSystemService(AudioManager::class.java) ?: return
        useHeadset = isHeadsetConnected()
        runCatching {
            prevAudioMode = audio.mode
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            if (audio.isMicrophoneMute) audio.isMicrophoneMute = false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val devices = audio.availableCommunicationDevices
        if (audio.communicationDevice?.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE || useHeadset) return
        val speaker = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } ?: return
        onSpeaker = audio.setCommunicationDevice(speaker)
        Log.i(TAG, "Speaker route=$onSpeaker headset=$useHeadset mode=${audio.mode} callVol=${audio.getStreamVolume(AudioManager.STREAM_VOICE_CALL)}")
    }

    private fun setupAudioTrack() {
        val minBuf = AudioTrack.getMinBufferSize(OUT_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(OUT_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(max(minBuf * 3, OUT_RATE * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track.play()
        audioTrack = track
        playThread = Thread({
            while (!finished) {
                val pcm = runCatching { audioQueue.poll(200, TimeUnit.MILLISECONDS) }.getOrNull() ?: continue
                val t = audioTrack ?: break
                runCatching { t.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING) }
            }
        }, "GeminiPlay").apply { isDaemon = true; start() }
    }

    private fun playAudioChunk(base64: String) {
        val bytes = runCatching { Base64.decode(base64, Base64.DEFAULT) }.getOrNull() ?: return
        if (bytes.isEmpty()) return
        // Reserve playback duration immediately so the mic echo gate closes BEFORE audio hits the speaker!
        val chunkMs = max(20L, (bytes.size * 1000L) / (OUT_RATE * 2L))
        val now = System.currentTimeMillis()
        playbackBusyUntilMs = max(playbackBusyUntilMs, now) + chunkMs
        if (!audioQueue.offer(bytes)) {
            audioQueue.poll()
            audioQueue.offer(bytes)
        }
    }

    private fun flushPlayback() {
        audioQueue.clear()
        playbackBusyUntilMs = 0L
        audioTrack?.let { t ->
            runCatching {
                t.pause()
                t.flush()
                t.play()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioCapture() {
        val minBuf = AudioRecord.getMinBufferSize(IN_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                IN_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minBuf * 2, IN_RATE),
            )
        }.getOrNull() ?: run {
            Log.e(TAG, "AudioRecord create returned null")
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord failed init state=${rec.state}")
            rec.release()
            return
        }
        if (AcousticEchoCanceler.isAvailable()) {
            echoCanceler = runCatching {
                AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
            }.getOrNull()
        }
        audioRecord = rec
        rec.startRecording()
        Log.i(TAG, "AudioRecord started state=${rec.recordingState} aec=${echoCanceler != null} minBuf=$minBuf")

        audioThread = Thread({
            val buf = ByteArray(3200) // 100ms at 16kHz PCM16
            while (!finished && setupReady) {
                val n = runCatching { rec.read(buf, 0, buf.size) }.getOrDefault(-1)
                if (n > 0) {
                    var i = 0
                    var peak = 0
                    while (i + 1 < n) {
                        val s = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort().toInt()
                        val a = abs(s)
                        if (a > peak) peak = a
                        i += 2
                    }
                    if (peak > micPeak) micPeak = peak
                    if (isEchoGated()) {
                        echoGateSkips++
                    } else {
                        val socket = ws
                        if (socket != null && socket.queueSize() < 512_000L) {
                            val b64 = Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)
                            socket.send(GeminiProtocol.buildAudioChunkJson(b64))
                            micChunksSent++
                        }
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastDiagMs >= 3000L) {
                        lastDiagMs = now
                        useHeadset = isHeadsetConnected()
                        Log.i(TAG, "DIAG txAudio=$micChunksSent gated=$echoGateSkips txFrames=$framesSentCount micPeak=$micPeak rxAudio=$serverAudioCount")
                        micPeak = 0
                    }
                } else if (n < 0) {
                    Log.w(TAG, "AudioRecord read=$n")
                    break
                }
            }
        }, "GeminiMic").apply { isDaemon = true; start() }
    }

    // --- Screen Capture (scaled JPEG <= 768px + change dedup to save 65K TPM) ---

    private fun startScreenCapture() {
        val mp = projection ?: return
        val ft = HandlerThread("GeminiFrames").apply { start() }
        val fh = Handler(ft.looper)
        frameThread = ft
        frameHandler = fh

        val maxSide = max(screenW, screenH).coerceAtLeast(1)
        val scale = if (maxSide > MAX_FRAME_EDGE) MAX_FRAME_EDGE.toFloat() / maxSide else 1f
        val capW = (screenW * scale).roundToInt().coerceAtLeast(160)
        val capH = (screenH * scale).roundToInt().coerceAtLeast(160)
        val dpi = resources.displayMetrics.densityDpi

        val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = mp.createVirtualDisplay(
            "GeminiLiveScreen",
            capW, capH, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, fh,
        )

        fh.post(object : Runnable {
            override fun run() {
                if (finished || !setupReady) return
                sendLatestFrame(reader, capW, capH)
                fh.postDelayed(this, GeminiConfig.frameIntervalMs(this@GeminiLiveService))
            }
        })
    }

    private fun sendLatestFrame(reader: ImageReader, capW: Int, capH: Int) {
        val img = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        try {
            val plane = img.planes[0]
            val buf = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * capW
            val bmp = Bitmap.createBitmap(capW + rowPadding / pixelStride, capH, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(buf)
            val cropped = if (rowPadding > 0) Bitmap.createBitmap(bmp, 0, 0, capW, capH).also { bmp.recycle() } else bmp

            // Sampled pixel hash to skip static unchanged frames (saves huge TPM on Free tier!)
            var hash = 1125899906842597L
            val stepX = (capW / 16).coerceAtLeast(1)
            val stepY = (capH / 24).coerceAtLeast(1)
            var y = 0
            while (y < capH) {
                var x = 0
                while (x < capW) {
                    hash = hash * 31L + cropped.getPixel(x, y).toLong()
                    x += stepX
                }
                y += stepY
            }
            val now = System.currentTimeMillis()
            val unchanged = !forceNextFrame && hash == lastFrameHash && (now - lastSentFrameMs) < HEARTBEAT_FRAME_MS
            if (unchanged) {
                cropped.recycle()
                return
            }
            lastFrameHash = hash
            lastSentFrameMs = now
            forceNextFrame = false

            val baos = ByteArrayOutputStream()
            cropped.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos)
            cropped.recycle()
            val socket = ws
            if (socket != null && socket.queueSize() < 512_000L) {
                val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                socket.send(GeminiProtocol.buildImageFrameJson(b64))
                framesSentCount++
            }
        } catch (t: Throwable) {
            Log.w(TAG, "frame encode err: ${t.message}")
        } finally {
            img.close()
        }
    }

    // --- Tool Execution ---

    private fun canControl(): Boolean {
        val kg = getSystemService(KeyguardManager::class.java)
        if (kg?.isKeyguardLocked == true) return false
        val pkg = runCatching { a11y?.rootInActiveWindow?.packageName?.toString() }.getOrNull() ?: return true
        return pkg !in DeviceHands.BLOCKED
    }

    private fun handleToolCalls(calls: List<GeminiProtocol.ToolCallItem>) {
        val service = a11y ?: return
        val results = mutableListOf<Triple<String, String, String>>()
        for (c in calls) {
            val msg = when (c.name) {
                "tap" -> execTap(service, c)
                "swipe" -> execSwipe(service, c)
                "type_text" -> execType(c)
                "press_key" -> execKey(service, c)
                "open_app" -> execOpenApp(c)
                "show_note" -> {
                    val t = c.args.optString("text").trim()
                    if (t.isNotEmpty()) main.post { overlay?.banner(t) }
                    "ok"
                }
                else -> "unsupported tool: ${c.name}"
            }
            results += Triple(c.id, c.name, msg)
        }
        ws?.send(GeminiProtocol.buildToolResponseJson(results))
        // Immediately schedule a fresh screenshot so Gemini sees the result quickly!
        worker.postDelayed({ forceNextFrame = true }, 260L)
    }

    private fun execTap(service: AccessibilityService, c: GeminiProtocol.ToolCallItem): String {
        if (!canControl()) return "blocked on protected/locked screen"
        val nx = c.args.optDouble("x", -1.0)
        val ny = c.args.optDouble("y", -1.0)
        if (nx < 0 || ny < 0) return "invalid coordinates"
        val x = GeminiProtocol.scaleNormToPx(nx, screenW)
        val y = GeminiProtocol.scaleNormToPx(ny, screenH)
        val hold = c.args.optLong("hold_ms", 60L).coerceIn(30L, 1500L)
        main.post { overlay?.movePointer(x, y, press = true) }
        val stroke = GestureDescription.StrokeDescription(Path().apply { moveTo(x, y) }, 0, hold)
        val ok = service.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, main)
        if (ok) {
            val app = SkydiveMemory.appLabel(this, runCatching { service.rootInActiveWindow?.packageName?.toString() }.getOrNull())
            runCatching { SkydiveMemory.recordAction(this, "在[$app]点击${GeminiProtocol.formatDurationSummary(nx, ny)}") }
        }
        return if (ok) "ok" else "gesture failed"
    }

    private fun execSwipe(service: AccessibilityService, c: GeminiProtocol.ToolCallItem): String {
        if (!canControl()) return "blocked on protected/locked screen"
        val x1 = GeminiProtocol.scaleNormToPx(c.args.optDouble("x1", 500.0), screenW)
        val y1 = GeminiProtocol.scaleNormToPx(c.args.optDouble("y1", 700.0), screenH).coerceIn(screenH * 0.06f, screenH * 0.92f)
        val x2 = GeminiProtocol.scaleNormToPx(c.args.optDouble("x2", 500.0), screenW)
        val y2 = GeminiProtocol.scaleNormToPx(c.args.optDouble("y2", 250.0), screenH).coerceIn(screenH * 0.06f, screenH * 0.92f)
        main.post { overlay?.movePointer(x2, y2, press = false) }
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 280L)
        val ok = service.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, main)
        if (ok) {
            val app = SkydiveMemory.appLabel(this, runCatching { service.rootInActiveWindow?.packageName?.toString() }.getOrNull())
            runCatching { SkydiveMemory.recordAction(this, "在[$app]滑动") }
        }
        return if (ok) "ok" else "swipe failed"
    }

    private fun execType(c: GeminiProtocol.ToolCallItem): String {
        if (!canControl()) return "blocked on protected/locked screen"
        val text = c.args.optString("text")
        if (text.isEmpty()) return "empty text"
        val latch = java.util.concurrent.CountDownLatch(1)
        var outcome = Outcome.REFUSED
        main.post {
            outcome = runCatching { typist?.type(text) ?: Outcome.REFUSED }.getOrDefault(Outcome.REFUSED)
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        if (outcome == Outcome.DONE) {
            runCatching { SkydiveMemory.recordAction(this, "输入文字(${text.length}字)") }
            return "ok"
        }
        return "refused (no focused field or password field)"
    }

    private fun execKey(service: AccessibilityService, c: GeminiProtocol.ToolCallItem): String {
        val k = c.args.optString("key").lowercase().trim()
        val ok = when (k) {
            "back" -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            "home" -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            "recents", "overview" -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            else -> {
                if (!canControl()) return "blocked on protected/locked screen"
                val latch = java.util.concurrent.CountDownLatch(1)
                var out = Outcome.REFUSED
                main.post {
                    out = runCatching { typist?.key(KeyChord(k)) ?: Outcome.REFUSED }.getOrDefault(Outcome.REFUSED)
                    latch.countDown()
                }
                latch.await(1500, TimeUnit.MILLISECONDS)
                out == Outcome.DONE
            }
        }
        if (ok) runCatching { SkydiveMemory.recordAction(this, "按键($k)") }
        return if (ok) "ok" else "key failed"
    }

    private fun execOpenApp(c: GeminiProtocol.ToolCallItem): String {
        val target = c.args.optString("name").trim()
        if (target.isEmpty()) return "empty app name"
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        val match = resolved.firstOrNull {
            it.loadLabel(pm).toString().equals(target, ignoreCase = true)
        } ?: resolved.firstOrNull {
            it.loadLabel(pm).toString().contains(target, ignoreCase = true)
        } ?: return "app not found: $target"

        val pkg = match.activityInfo.packageName
        if (pkg == packageName) return "refused"
        val launch = pm.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return "no launch intent"
        val started = runCatching { startActivity(launch) }
        if (started.isFailure) return "launch failed: ${started.exceptionOrNull()?.message}"
        runCatching { SkydiveMemory.recordAction(this, "打开APP[${match.loadLabel(pm)}]") }
        return "opened ${match.loadLabel(pm)}"
    }

    // --- Shutdown ---

    private fun finish(message: String?, userStop: Boolean) {
        if (finished) return
        finished = true
        setupReady = false
        worker.removeCallbacksAndMessages(null)
        frameHandler?.removeCallbacksAndMessages(null)
        runCatching { flushTranscriptToMemory() }
        runCatching { SkydiveMemory.endSession(this) }
        runCatching { ws?.close(1000, "stopped") }
        ws = null
        runCatching { audioRecord?.stop(); audioRecord?.release() }
        audioRecord = null
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        audioQueue.clear()
        getSystemService(AudioManager::class.java)?.let { audio ->
            if (onSpeaker && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { audio.clearCommunicationDevice() }
            }
            runCatching { audio.mode = prevAudioMode }
        }
        onSpeaker = false
        runCatching { audioTrack?.stop(); audioTrack?.release() }
        audioTrack = null
        playThread = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { projection?.stop() }
        projection = null
        runCatching { frameThread?.quitSafely() }
        frameThread = null
        main.post {
            overlay?.close()
            overlay = null
            GeminiState.set(if (message == null) GeminiState.Phase.Idle else GeminiState.Phase.Ended(message))
            if (message != null && !userStop) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        worker.post {
            if (!finished) finish(null, userStop = true)
            thread.quitSafely()
        }
        if (current === this) current = null
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager?.getNotificationChannel(CHANNEL) == null) {
            manager?.createNotificationChannel(NotificationChannel(CHANNEL, "Gemini Live", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, GeminiLiveService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_skydive)
            .setContentTitle("Gemini Live")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.skydive_stop), stop).build())
            .build()
    }
}
