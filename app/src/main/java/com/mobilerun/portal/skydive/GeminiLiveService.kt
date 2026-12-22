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
import android.graphics.Rect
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
import android.view.accessibility.AccessibilityNodeInfo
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Real-time Gemini Live voice + screen-control service (v1.0.14).
 * Fixes:
 * - Quiet-worker mode (GPT-style): silent on start, ignores idle status-bar/Dynamic-Island flips,
 *   suppresses verbose auto-reply few-shot pollution, never narrates steps.
 * - Echo gate runaway fix: tracks queued PCM duration strictly after enqueue, clamps on queue drop,
 *   caps max lead, and syncs down on drain + tighter 400ms AudioTrack buffer.
 * - Frame capture skips top 6.5% (status bar + Dynamic Island) with perceptual grid diff, wakes
 *   immediately on speech start, app switch, or tool execution, and handles rotation cleanly.
 * - Thread safety: volatile screen dims, guarded audio mode restore, safe AudioRecord teardown,
 *   synchronous session save on onDestroy, auto-hiding pointer, stricter canControl on null root.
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
        private const val JPEG_QUALITY = 60
        private const val QUIET_HEARTBEAT_FRAME_MS = 25_000L
        private const val ACTIVE_HEARTBEAT_FRAME_MS = 6_000L
        private const val ACTIVE_WINDOW_MS = 8_000L
        private const val IDLE_MIN_FRAME_GAP_MS = 2_500L
        private const val QUIET_IDLE_DIFF_RATIO = 0.22f
        private const val ACTIVE_DIFF_RATIO = 0.06f
        private const val CHATTY_DIFF_RATIO = 0.05f
        private const val TOP_EXCLUDE_FRAC = 0.065f
        private const val VOICE_WAKE_PEAK = 1800
        private const val VOICE_WAKE_DEBOUNCE_MS = 1_800L
        private const val MAX_BUSY_LEAD_MS = 12_000L
        private const val HW_DRAIN_MS = 220L
        private const val ROOM_TAIL_MS = 380L
        private const val TRANSCRIPT_SPLIT_MS = 2_500L
        private const val POINTER_HIDE_MS = 1_200L
        private const val QUEUE_CAPACITY = 200
        private const val ELEMENTS_PLACEHOLDER = "__ELEMENTS__"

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
            val quiet = GeminiConfig.quietMode(app)
            val skills = GeminiConfig.appSkillsEnabled(app)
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
                        quietMode = quiet,
                        appSkillsEnabled = skills,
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

    private class PcmChunk(val bytes: ByteArray, val durationMs: Long)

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
    private val audioQueue = ArrayBlockingQueue<PcmChunk>(QUEUE_CAPACITY)
    private val gateLock = Any()
    private var playThread: Thread? = null
    private var audioThread: Thread? = null
    private var frameThread: HandlerThread? = null
    private var frameHandler: Handler? = null
    private var prevAudioMode = AudioManager.MODE_NORMAL
    private var audioModeChanged = false

    @Volatile private var micChunksSent = 0
    @Volatile private var serverAudioCount = 0
    @Volatile private var framesSentCount = 0
    @Volatile private var lastDiagMs = 0L
    @Volatile private var micPeak = 0
    @Volatile private var playbackBusyUntilMs = 0L
    @Volatile private var lastTranscriptChunkMs = 0L
    @Volatile private var echoGateSkips = 0
    @Volatile private var useHeadset = false
    @Volatile private var quietMode = true
    @Volatile private var appSkillsOn = true
    @Volatile private var activeWindowUntilMs = 0L
    @Volatile private var lastVoiceWakeMs = 0L

    @Volatile private var started = false
    @Volatile private var finished = false
    @Volatile private var setupReady = false
    @Volatile private var forceNextFrame = true
    @Volatile private var lastFrameGrid: IntArray? = null
    @Volatile private var lastSentFrameMs = 0L
    @Volatile private var capWCurrent = 0
    @Volatile private var capHCurrent = 0

    private var onSpeaker = false
    private var foregroundPkg: String? = null
    private val transcriptBuf = StringBuilder()
    private var lastBannerAtMs = 0L
    @Volatile private var screenW = 1440
    @Volatile private var screenH = 3088

    private val hidePointerTask = Runnable { overlay?.hidePointer() }

    // --- v1.0.15 speak-only-when-asked state (worker thread only) ---
    private enum class Voice { UNDECIDED, SPEAK, MUTE }
    @Volatile private var speakOnlyAsked = true
    private var turnVoice = Voice.UNDECIDED
    private val userUtter = StringBuilder()
    private var lastUserHeardMs = 0L
    private var questionPending = false
    private val turnOut = StringBuilder()
    private val pendingAudio = ArrayList<String>()
    private var turnHadTools = false
    private var turnPlayedAudio = false
    private var decideScheduled = false
    private val decideTask = Runnable { decideVoice(force = true) }

    // --- v1.0.15 accessibility element map (Lucy-style tap-by-id) ---
    private class Elem(val node: AccessibilityNodeInfo?, val px: Float, val py: Float, val editable: Boolean)
    @Volatile private var elements: Map<Int, Elem> = emptyMap()

    private val framePollTask = object : Runnable {
        override fun run() {
            if (finished || !setupReady) return
            val reader = imageReader
            val cw = capWCurrent
            val ch = capHCurrent
            if (reader != null && cw > 0 && ch > 0) {
                if (orientationChanged(cw, ch)) {
                    rebuildVirtualDisplayLocked()
                } else {
                    sendLatestFrame(reader, cw, ch)
                }
            }
            val delay = if (quietMode && System.currentTimeMillis() > activeWindowUntilMs) {
                IDLE_MIN_FRAME_GAP_MS
            } else {
                GeminiConfig.frameIntervalMs(this@GeminiLiveService)
            }
            frameHandler?.postDelayed(this, delay)
        }
    }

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
        quietMode = GeminiConfig.quietMode(this)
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
        runCatching {
            val bounds = service.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            screenW = bounds.width()
            screenH = bounds.height()
        }

        val view = SkydiveOverlay(service, onStop = { stop(this) }, onToggleMic = {}, onType = {})
        overlay = view
        view.show()
        view.setStatus("连接中")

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
        val quiet = GeminiConfig.quietMode(this)
        val skills = GeminiConfig.appSkillsEnabled(this)
        quietMode = quiet
        appSkillsOn = skills
        val initialPkg = runCatching {
            service.windows.firstOrNull { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }?.root?.packageName?.toString()
                ?: service.rootInActiveWindow?.packageName?.toString()
        }.getOrNull()?.takeIf { it != packageName }
        foregroundPkg = initialPkg
        // Quiet mode excludes old unpinned auto-replies so verbose history doesn't infect prompts.
        val mem = SkydiveMemory.buildOpeningWithStats(this, includeAutoReplies = !quiet)
        if (mem != null) {
            SkydiveMemory.markInjected(this, mem.first.length, mem.second)
            Log.i(TAG, "Memory injected chars=${mem.first.length} quiet=$quiet skills=$skills thinking=$thinking stats=${mem.second}")
        }
        val setupJson = GeminiProtocol.buildSetupJson(
            model = model,
            voiceName = voice,
            thinking = thinking,
            memoryPrompt = mem?.first,
            screenW = screenW,
            screenH = screenH,
            includeTools = true,
            quietMode = quiet,
            appSkillsEnabled = skills,
            foregroundPkg = initialPkg,
        )

        val req = Request.Builder().url(GeminiProtocol.wsUrl(apiKey)).build()
        ws = httpClient.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    Log.i(TAG, "WS opened, sending setup for $model quiet=$quiet")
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
                    routeAudio(ev.base64Pcm24k)
                }
                is GeminiProtocol.ServerEvent.Transcript -> {
                    turnOut.append(ev.text)
                    if (speakOnlyAsked) {
                        if (turnVoice == Voice.UNDECIDED) {
                            decideVoice(force = false)
                        } else if (turnVoice == Voice.MUTE && GeminiProtocol.replyNeedsVoice(turnOut.toString(), turnHadTools)) {
                            // Safety net: if a real failure/confirmation transcript arrives late after mute, show it on island.
                            val msg = turnOut.toString().trim()
                            if (msg.isNotEmpty()) main.post { overlay?.banner(msg) }
                        }
                    }
                    appendTranscript(ev.text)
                }
                is GeminiProtocol.ServerEvent.UserHeard -> {
                    Log.i(TAG, "RX userHeard=${ev.text}")
                    val now = System.currentTimeMillis()
                    if (now - lastUserHeardMs > 1_500L) userUtter.setLength(0)
                    lastUserHeardMs = now
                    userUtter.append(ev.text)
                    // Each new utterance decides afresh whether the user expects a spoken answer.
                    questionPending = GeminiProtocol.isQuestion(userUtter.toString())
                    if (speakOnlyAsked && turnVoice == Voice.UNDECIDED && questionPending) setVoice(Voice.SPEAK)
                    if (!quietMode && !isEchoGated() && transcriptBuf.isEmpty()) {
                        main.post { overlay?.banner("听到：${ev.text}") }
                    }
                }
                is GeminiProtocol.ServerEvent.Interrupted -> {
                    flushPlayback()
                    transcriptBuf.setLength(0)
                    resetTurn()
                }
                is GeminiProtocol.ServerEvent.TurnComplete -> {
                    if (speakOnlyAsked && turnVoice == Voice.UNDECIDED && (turnOut.isNotEmpty() || pendingAudio.isNotEmpty())) decideVoice(force = true)
                    flushTranscriptToMemory()
                    // Keep questionPending across tool-only turns and LOW/MEDIUM/HIGH IN_PROGRESS fillers.
                    if (turnPlayedAudio && ev.interactionStatus != "IN_PROGRESS") questionPending = false
                    resetTurn()
                }
                is GeminiProtocol.ServerEvent.ToolCalls -> {
                    Log.i(TAG, "RX toolCalls=${ev.calls.joinToString { it.name }}")
                    turnHadTools = true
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
        speakOnlyAsked = GeminiConfig.speakOnlyWhenAsked(this)
        Log.i(TAG, "Gemini Live session ready (quiet=$quietMode speakOnlyAsked=$speakOnlyAsked)")
        activeWindowUntilMs = System.currentTimeMillis() + 3_000L
        useSpeaker()
        setupAudioTrack()
        startAudioCapture()
        startScreenCapture()
        SkydiveMemory.beginSession()
        GeminiState.set(GeminiState.Phase.Live)
        goForeground(if (quietMode) "Gemini 就绪" else "Gemini 聆听中")
        main.post { overlay?.setStatus(if (quietMode) "就绪" else "聆听中") }
        worker.post(watchAppSwitch)

        // Quiet worker starts silently like ChatGPT Skydive unless user enables greeting explicitly.
        if (GeminiConfig.sendGreeting(this)) {
            worker.postDelayed({
                if (!finished && setupReady) {
                    val ok = ws?.send(GeminiProtocol.buildGreetingJson()) == true
                    Log.i(TAG, "Sent initial greeting ok=$ok")
                }
            }, 350L)
        }
    }

    private fun voiceAllowed(): Boolean = !speakOnlyAsked || turnVoice == Voice.SPEAK

    private fun decideVoice(force: Boolean) {
        if (!speakOnlyAsked || turnVoice != Voice.UNDECIDED) return
        val need = questionPending || GeminiProtocol.replyNeedsVoice(turnOut.toString(), turnHadTools)
        if (need) setVoice(Voice.SPEAK) else if (force) setVoice(Voice.MUTE)
    }

    private fun setVoice(v: Voice) {
        if (turnVoice != Voice.UNDECIDED) return
        turnVoice = v
        worker.removeCallbacks(decideTask)
        Log.i(TAG, "VOICE decision=$v question=$questionPending tools=$turnHadTools out=${turnOut.take(30)}")
        if (v == Voice.SPEAK) {
            for (b in pendingAudio) playAudioChunk(b)
            if (pendingAudio.isNotEmpty()) turnPlayedAudio = true
            val text = transcriptBuf.toString().trim()
            if (text.isNotEmpty()) main.post { overlay?.banner(text) }
        }
        pendingAudio.clear()
    }

    private fun routeAudio(b64: String) {
        if (!speakOnlyAsked) {
            playAudioChunk(b64)
            return
        }
        when (turnVoice) {
            Voice.SPEAK -> {
                playAudioChunk(b64)
                turnPlayedAudio = true
            }
            Voice.MUTE -> Unit
            Voice.UNDECIDED -> {
                pendingAudio += b64
                decideVoice(force = false)
                if (turnVoice == Voice.UNDECIDED && !decideScheduled) {
                    decideScheduled = true
                    worker.postDelayed(decideTask, 950L)
                }
            }
        }
    }

    private fun resetTurn() {
        worker.removeCallbacks(decideTask)
        turnVoice = Voice.UNDECIDED
        turnOut.setLength(0)
        pendingAudio.clear()
        turnHadTools = false
        turnPlayedAudio = false
        decideScheduled = false
    }

    private fun appendTranscript(chunk: String) {
        val now = System.currentTimeMillis()
        if (now - lastTranscriptChunkMs > TRANSCRIPT_SPLIT_MS && transcriptBuf.isNotEmpty()) {
            flushTranscriptToMemory()
        }
        lastTranscriptChunkMs = now
        transcriptBuf.append(chunk)
        Log.i(TAG, "RX transcript+=${chunk.take(60)}")
        if (!voiceAllowed()) return
        if (now - lastBannerAtMs >= 400L) {
            lastBannerAtMs = now
            val text = transcriptBuf.toString().trim()
            if (text.isNotEmpty()) main.post { overlay?.banner(text) }
        }
    }

    private fun flushTranscriptToMemory() {
        val text = transcriptBuf.toString().trim()
        transcriptBuf.setLength(0)
        if (text.isEmpty()) return
        val isPinnedRemember = SkydiveMemory.extractPinnedFact(text) != null
        // Muted acknowledgements ("好的/已打开/抱歉") never reach the island or memory,
        // except explicit "已记住：..." confirmations which must always be saved & briefly shown.
        if (voiceAllowed() || isPinnedRemember) {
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
                    wakeFrameCapture(delayMs = 150L, extendActiveMs = ACTIVE_WINDOW_MS)
                }
                foregroundPkg = pkg
            }
            runCatching {
                val bounds = service.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
                screenW = bounds.width()
                screenH = bounds.height()
            }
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
        return audioQueue.isNotEmpty() || System.currentTimeMillis() < (playbackBusyUntilMs + ROOM_TAIL_MS)
    }

    private fun useSpeaker() {
        val audio = getSystemService(AudioManager::class.java) ?: return
        useHeadset = isHeadsetConnected()
        runCatching {
            if (!audioModeChanged) {
                prevAudioMode = audio.mode
                audioModeChanged = true
            }
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            if (audio.isMicrophoneMute) audio.isMicrophoneMute = false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (useHeadset) return
        val curType = audio.communicationDevice?.type
        if (curType != null && curType != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) return
        val speaker = audio.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } ?: return
        onSpeaker = audio.setCommunicationDevice(speaker)
        Log.i(TAG, "Speaker route=$onSpeaker headset=$useHeadset mode=${audio.mode} callVol=${audio.getStreamVolume(AudioManager.STREAM_VOICE_CALL)}")
    }

    private fun setupAudioTrack() {
        val minBuf = AudioTrack.getMinBufferSize(OUT_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufSize = max(minBuf * 2, 19_200) // ~400ms at 24kHz PCM16 (low tail latency)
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
            .setBufferSizeInBytes(bufSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track.play()
        audioTrack = track
        playThread = Thread({
            while (!finished) {
                val chunk = runCatching { audioQueue.poll(200, TimeUnit.MILLISECONDS) }.getOrNull() ?: continue
                val t = audioTrack ?: break
                runCatching { t.write(chunk.bytes, 0, chunk.bytes.size, AudioTrack.WRITE_BLOCKING) }
                // Sync busy deadline back down once queue drains so the mic never stays wedged.
                if (audioQueue.isEmpty()) {
                    synchronized(gateLock) {
                        val drainedAt = System.currentTimeMillis() + HW_DRAIN_MS
                        if (playbackBusyUntilMs > drainedAt) {
                            playbackBusyUntilMs = drainedAt
                        }
                    }
                }
            }
        }, "GeminiPlay").apply { isDaemon = true; start() }
    }

    private fun playAudioChunk(base64: String) {
        val bytes = runCatching { Base64.decode(base64, Base64.DEFAULT) }.getOrNull() ?: return
        if (bytes.isEmpty()) return
        val chunkMs = max(20L, (bytes.size * 1000L) / (OUT_RATE * 2L))
        val item = PcmChunk(bytes, chunkMs)
        synchronized(gateLock) {
            val now = System.currentTimeMillis()
            var droppedMs = 0L
            if (!audioQueue.offer(item)) {
                val dropped = audioQueue.poll()
                if (dropped != null) droppedMs = dropped.durationMs
                if (!audioQueue.offer(item)) return
            }
            val base = max(playbackBusyUntilMs - droppedMs, now)
            playbackBusyUntilMs = (base + chunkMs).coerceAtMost(now + MAX_BUSY_LEAD_MS)
        }
    }

    private fun flushPlayback() {
        synchronized(gateLock) {
            audioQueue.clear()
            playbackBusyUntilMs = 0L
        }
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
                    val now = System.currentTimeMillis()
                    if (isEchoGated()) {
                        echoGateSkips++
                    } else {
                        // The moment user starts speaking, wake a fresh frame so Gemini sees current screen!
                        if (peak >= VOICE_WAKE_PEAK && now - lastVoiceWakeMs >= VOICE_WAKE_DEBOUNCE_MS) {
                            lastVoiceWakeMs = now
                            wakeFrameCapture(delayMs = 0L, extendActiveMs = ACTIVE_WINDOW_MS)
                        }
                        val socket = ws
                        if (socket != null && socket.queueSize() < 512_000L) {
                            val b64 = Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)
                            socket.send(GeminiProtocol.buildAudioChunkJson(b64))
                            micChunksSent++
                        }
                    }
                    if (now - lastDiagMs >= 3000L) {
                        lastDiagMs = now
                        val prevHeadset = useHeadset
                        val nowHeadset = isHeadsetConnected()
                        useHeadset = nowHeadset
                        if (prevHeadset && !nowHeadset) {
                            worker.post { useSpeaker() }
                        }
                        Log.i(TAG, "DIAG txAudio=$micChunksSent gated=$echoGateSkips txFrames=$framesSentCount micPeak=$micPeak rxAudio=$serverAudioCount quiet=$quietMode")
                        micPeak = 0
                    }
                } else if (n < 0) {
                    Log.w(TAG, "AudioRecord read=$n")
                    break
                }
            }
        }, "GeminiMic").apply { isDaemon = true; start() }
    }

    // --- Screen Capture (excludes status bar & Dynamic Island; wakes on speech/tool/app switch) ---

    private fun computeCapDims(): Pair<Int, Int> {
        val sw = screenW.coerceAtLeast(1)
        val sh = screenH.coerceAtLeast(1)
        val maxSide = max(sw, sh)
        val scale = if (maxSide > MAX_FRAME_EDGE) MAX_FRAME_EDGE.toFloat() / maxSide else 1f
        return (sw * scale).roundToInt().coerceAtLeast(160) to (sh * scale).roundToInt().coerceAtLeast(160)
    }

    private fun orientationChanged(cw: Int, ch: Int): Boolean =
        (screenW > screenH) != (cw > ch)

    private fun startScreenCapture() {
        val ft = HandlerThread("GeminiFrames").apply { start() }
        val fh = Handler(ft.looper)
        frameThread = ft
        frameHandler = fh
        fh.post {
            if (finished || !setupReady) return@post
            rebuildVirtualDisplayLocked()
            fh.post(framePollTask)
        }
    }

    private fun rebuildVirtualDisplayLocked() {
        val mp = projection ?: return
        val fh = frameHandler ?: return
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null

        val (capW, capH) = computeCapDims()
        capWCurrent = capW
        capHCurrent = capH
        lastFrameGrid = null
        forceNextFrame = true
        val dpi = resources.displayMetrics.densityDpi

        val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = mp.createVirtualDisplay(
            "GeminiLiveScreen",
            capW, capH, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, fh,
        )
        Log.i(TAG, "VirtualDisplay created ${capW}x${capH}")
    }

    private fun wakeFrameCapture(delayMs: Long, extendActiveMs: Long = ACTIVE_WINDOW_MS) {
        val now = System.currentTimeMillis()
        if (now + extendActiveMs > activeWindowUntilMs) {
            activeWindowUntilMs = now + extendActiveMs
        }
        forceNextFrame = true
        val fh = frameHandler ?: return
        fh.removeCallbacks(framePollTask)
        fh.postDelayed(framePollTask, delayMs)
    }

    private fun sampleDiffRatio(bmp: Bitmap, capW: Int, capH: Int, prev: IntArray?): Pair<IntArray, Float> {
        // Exclude top 6.5% (status bar clock, VPN speed, battery, camera cutout, and Dynamic Island!).
        val yStart = (capH * TOP_EXCLUDE_FRAC).toInt().coerceIn(0, (capH - 2).coerceAtLeast(0))
        val cols = 16
        val rows = 20
        val grid = IntArray(cols * rows)
        val spanY = (capH - yStart).coerceAtLeast(1)
        var diffCount = 0
        var idx = 0
        for (ry in 0 until rows) {
            val y = (yStart + (ry * spanY) / rows).coerceIn(0, capH - 1)
            for (cx in 0 until cols) {
                val x = ((cx * capW) / cols).coerceIn(0, capW - 1)
                val p = bmp.getPixel(x, y)
                // Quantize RGB to 4-bit per channel so minor compression/cursor/anti-alias jitter is ignored.
                val q = (((p shr 20) and 0xF) shl 8) or (((p shr 12) and 0xF) shl 4) or ((p shr 4) and 0xF)
                grid[idx] = q
                if (prev != null && prev.size == grid.size && prev[idx] != q) diffCount++
                idx++
            }
        }
        val ratio = if (prev == null || prev.size != grid.size) 1f else diffCount.toFloat() / grid.size.toFloat()
        return grid to ratio
    }

    private fun sendLatestFrame(reader: ImageReader, capW: Int, capH: Int) {
        val img = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        var bmp: Bitmap? = null
        var cropped: Bitmap? = null
        try {
            val plane = img.planes[0]
            val buf = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * capW
            bmp = Bitmap.createBitmap(capW + rowPadding / pixelStride, capH, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(buf)
            cropped = if (rowPadding > 0) {
                Bitmap.createBitmap(bmp, 0, 0, capW, capH).also {
                    bmp?.recycle()
                    bmp = null
                }
            } else {
                bmp.also { bmp = null }
            }

            val (grid, diffRatio) = sampleDiffRatio(cropped!!, capW, capH, lastFrameGrid)
            val now = System.currentTimeMillis()
            val elapsed = now - lastSentFrameMs
            val isActive = now <= activeWindowUntilMs
            val threshold = when {
                !quietMode -> CHATTY_DIFF_RATIO
                isActive -> ACTIVE_DIFF_RATIO
                else -> QUIET_IDLE_DIFF_RATIO
            }
            val heartbeatMs = when {
                !quietMode -> ACTIVE_HEARTBEAT_FRAME_MS
                isActive -> ACTIVE_HEARTBEAT_FRAME_MS
                else -> QUIET_HEARTBEAT_FRAME_MS
            }

            val shouldSend = forceNextFrame || diffRatio >= threshold || elapsed >= heartbeatMs
            if (!shouldSend) return

            lastFrameGrid = grid
            lastSentFrameMs = now
            forceNextFrame = false

            val baos = ByteArrayOutputStream()
            cropped!!.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos)
            val socket = ws
            if (socket != null && socket.queueSize() < 512_000L) {
                val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                socket.send(GeminiProtocol.buildImageFrameJson(b64))
                framesSentCount++
            }
        } catch (t: Throwable) {
            Log.w(TAG, "frame encode err: ${t.message}")
        } finally {
            cropped?.recycle()
            bmp?.recycle()
            img.close()
        }
    }

    // --- Tool Execution ---

    private fun canControl(): Boolean {
        val kg = getSystemService(KeyguardManager::class.java)
        if (kg?.isKeyguardLocked == true) return false
        val service = a11y ?: return false
        val rootPkg = runCatching { service.rootInActiveWindow?.packageName?.toString() }.getOrNull()
        if (rootPkg != null) return rootPkg !in DeviceHands.BLOCKED
        val appWin = runCatching {
            service.windows.firstOrNull { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        }.getOrNull()
        if (appWin != null) {
            val winPkg = runCatching { appWin.root?.packageName?.toString() }.getOrNull() ?: return false
            return winPkg !in DeviceHands.BLOCKED
        }
        return true
    }

    private fun schedulePointerHide() {
        main.removeCallbacks(hidePointerTask)
        main.postDelayed(hidePointerTask, POINTER_HIDE_MS)
    }

    private fun handleToolCalls(calls: List<GeminiProtocol.ToolCallItem>) {
        val service = a11y ?: return
        val results = mutableListOf<Triple<String, String, String>>()
        var launchedApp = false
        var acted = false
        for (c in calls) {
            val msg = when (c.name) {
                "list_elements" -> ELEMENTS_PLACEHOLDER
                "tap_element" -> execTapElement(service, c).also { acted = true }
                "tap" -> execTap(service, c).also { acted = true }
                "swipe" -> execSwipe(service, c).also { acted = true }
                "type_text" -> execType(c).also { acted = true }
                "press_key" -> execKey(service, c).also { acted = true }
                "open_app" -> execOpenApp(c).also { if (it.startsWith("opened ")) launchedApp = true }
                "show_note" -> {
                    val t = c.args.optString("text").trim()
                    if (t.isNotEmpty() && voiceAllowed()) main.post { overlay?.banner(t) }
                    "ok"
                }
                else -> "unsupported tool: ${c.name}"
            }
            results += Triple(c.id, c.name, msg)
        }
        // Let the UI settle, then answer with a fresh element list so the next tap targets real elements.
        val settleMs = when {
            launchedApp -> 900L
            acted -> 420L
            else -> 0L
        }
        val needTree = launchedApp || acted || results.any { it.third == ELEMENTS_PLACEHOLDER }
        worker.postDelayed({
            if (finished) return@postDelayed
            val tree = if (needTree) runCatching { buildElementsText() }.getOrDefault("（读取元素失败）") else ""
            val final = results.map { (id, name, m) ->
                if (m == ELEMENTS_PLACEHOLDER) Triple(id, name, tree) else Triple(id, name, m)
            }.toMutableList()
            if ((launchedApp || acted) && final.isNotEmpty()) {
                val (i, n, m) = final.last()
                if (m != tree) final[final.lastIndex] = Triple(i, n, "$m\n当前屏幕元素：\n$tree")
            }
            ws?.send(GeminiProtocol.buildToolResponseJson(final))
        }, settleMs)
        wakeFrameCapture(delayMs = if (launchedApp) 650L else 280L, extendActiveMs = ACTIVE_WINDOW_MS)
    }

    // --- v1.0.15 accessibility element tree (tap by id, never guess pixels) ---

    private fun nodeLabel(n: AccessibilityNodeInfo, depth: Int = 0): String {
        val t = n.text?.toString()?.trim().orEmpty()
        if (t.isNotEmpty() && !(n.isEditable && n.isShowingHintText)) return t
        val d = n.contentDescription?.toString()?.trim().orEmpty()
        if (d.isNotEmpty()) return d
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val h = n.hintText?.toString()?.trim().orEmpty()
            if (h.isNotEmpty()) return "提示:$h"
        }
        if (depth < 3) {
            for (i in 0 until n.childCount) {
                val ch = n.getChild(i) ?: continue
                val l = nodeLabel(ch, depth + 1)
                if (l.isNotEmpty()) return l
            }
        }
        return ""
    }

    private fun buildElementsText(): String {
        val service = a11y ?: return GeminiProtocol.formatElements(emptyList())
        val roots = runCatching {
            service.windows
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .sortedByDescending { it.isActive }
                .mapNotNull { it.root }
        }.getOrDefault(emptyList()).ifEmpty { listOfNotNull(service.rootInActiveWindow) }

        val sw = screenW.coerceAtLeast(1)
        val sh = screenH.coerceAtLeast(1)
        val found = ArrayList<Triple<AccessibilityNodeInfo, Rect, String>>()
        val interactiveLabels = HashSet<String>()
        val r = Rect()
        for (root in roots) {
            if (root.packageName?.toString() == packageName) continue
            val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
            var seen = 0
            while (queue.isNotEmpty() && seen++ < 900 && found.size < 90) {
                val n = queue.removeFirst()
                for (i in 0 until n.childCount) n.getChild(i)?.let(queue::addLast)
                if (!n.isVisibleToUser) continue
                n.getBoundsInScreen(r)
                if (r.width() < 4 || r.height() < 4 || r.right <= 0 || r.bottom <= 0 || r.left >= sw || r.top >= sh) continue
                val interactive = n.isClickable || n.isLongClickable || n.isEditable || n.isCheckable
                val label = nodeLabel(n).replace(Regex("\\s+"), " ").take(26)
                if (!interactive) {
                    if (label.isEmpty() || label in interactiveLabels) continue
                    if (n.childCount > 0) continue
                } else {
                    if (label.isEmpty() && !n.isEditable && r.width() * r.height() > sw * sh / 3) continue
                    if (label.isNotEmpty()) interactiveLabels += label
                }
                found += Triple(n, Rect(r), label)
            }
        }
        found.sortWith(compareBy({ it.second.centerY() / 24 }, { it.second.centerX() }))
        val map = HashMap<Int, Elem>()
        val list = ArrayList<GeminiProtocol.UiElement>()
        var id = 1
        for ((n, rect, label) in found) {
            val cx = rect.exactCenterX().coerceIn(0f, sw - 1f)
            val cy = rect.exactCenterY().coerceIn(0f, sh - 1f)
            val flags = buildList {
                if (n.isEditable) add("可输入")
                else if (n.isClickable) add("可点")
                if (n.isLongClickable) add("可长按")
                if (n.isCheckable) add(if (n.isChecked) "已开" else "未开")
                if (n.isFocused) add("当前焦点")
            }.joinToString("/")
            map[id] = Elem(n, cx, cy, n.isEditable)
            list += GeminiProtocol.UiElement(
                id = id,
                type = GeminiProtocol.typeLabel(n.className?.toString()),
                label = label.ifEmpty { "无文字" },
                nx = (cx * 1000f / sw).roundToInt(),
                ny = (cy * 1000f / sh).roundToInt(),
                flags = flags,
            )
            id++
        }
        elements = map
        val activePkg = roots.firstOrNull { it.packageName?.toString() != packageName }?.packageName?.toString() ?: foregroundPkg
        val appName = SkydiveMemory.appLabel(this, activePkg)
        val skillHint = if (appSkillsOn) AndroidAppSkills.hintForPackage(activePkg) else ""
        val header = buildString {
            append("当前应用：").append(appName)
            if (skillHint.isNotEmpty()) append("\n本软件技能：").append(skillHint)
            append("\n")
        }
        return header + GeminiProtocol.formatElements(list)
    }

    private fun gestureAt(service: AccessibilityService, x: Float, y: Float, holdMs: Long): Boolean {
        val stroke = GestureDescription.StrokeDescription(Path().apply { moveTo(x, y) }, 0, holdMs)
        return service.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, main)
    }

    private fun execTapElement(service: AccessibilityService, c: GeminiProtocol.ToolCallItem): String {
        if (!canControl()) return "blocked on protected/locked screen"
        val id = c.args.optInt("id", -1)
        val longPress = c.args.optBoolean("long_press", false)
        val el = elements[id] ?: return "unknown element id $id, call list_elements first"
        main.post {
            overlay?.movePointer(el.px, el.py, press = true)
            schedulePointerHide()
        }
        var ok = false
        var how = "gesture"
        val node = el.node
        if (node != null && runCatching { node.refresh() }.getOrDefault(false)) {
            if (el.editable && !longPress) {
                runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
            }
            var target: AccessibilityNodeInfo? = node
            var depth = 0
            val action = if (longPress) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
            while (target != null && depth < 4) {
                val cur = target
                val can = if (longPress) cur.isLongClickable else cur.isClickable
                if (can) {
                    ok = runCatching { cur.performAction(action) }.getOrDefault(false)
                    how = "node"
                    break
                }
                target = cur.parent
                depth++
            }
        }
        if (!ok) {
            ok = gestureAt(service, el.px, el.py, if (longPress) 750L else 60L)
            how = "gesture"
        }
        if (ok) {
            val app = SkydiveMemory.appLabel(this, runCatching { service.rootInActiveWindow?.packageName?.toString() }.getOrNull())
            runCatching { SkydiveMemory.recordAction(this, "在[$app]${if (longPress) "长按" else "点击"}元素") }
        }
        return if (ok) "ok ($how${if (longPress) ", long_press" else ""})" else "tap failed"
    }

    /** Focuses the first visible editable field when type_text finds no focused input. */
    private fun focusFirstEditable(): Boolean {
        runCatching { buildElementsText() }
        val el = elements.values.firstOrNull { it.editable } ?: return false
        val node = el.node ?: return false
        if (!runCatching { node.refresh() }.getOrDefault(false)) return false
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        return true
    }

    private fun execTap(service: AccessibilityService, c: GeminiProtocol.ToolCallItem): String {
        if (!canControl()) return "blocked on protected/locked screen"
        val nx = c.args.optDouble("x", -1.0)
        val ny = c.args.optDouble("y", -1.0)
        if (nx < 0 || ny < 0) return "invalid coordinates"
        val x = GeminiProtocol.scaleNormToPx(nx, screenW)
        val y = GeminiProtocol.scaleNormToPx(ny, screenH)
        val hold = c.args.optLong("hold_ms", 60L).coerceIn(30L, 1500L)
        main.post {
            overlay?.movePointer(x, y, press = true)
            schedulePointerHide()
        }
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
        main.post {
            overlay?.movePointer(x2, y2, press = false)
            schedulePointerHide()
        }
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
        fun attempt(): Outcome {
            val latch = CountDownLatch(1)
            var outcome = Outcome.REFUSED
            main.post {
                outcome = runCatching { typist?.type(text) ?: Outcome.REFUSED }.getOrDefault(Outcome.REFUSED)
                latch.countDown()
            }
            latch.await(2, TimeUnit.SECONDS)
            return outcome
        }
        var outcome = attempt()
        if (outcome != Outcome.DONE && focusFirstEditable()) {
            Thread.sleep(280L)
            outcome = attempt()
        }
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
                val latch = CountDownLatch(1)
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
        val raw = c.args.optString("name").trim().trim('"', '\'', '“', '”', '「', '」')
        if (raw.isEmpty()) return "empty app name"
        val candidates = AndroidAppSkills.resolveAliases(raw)
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        val pairs = resolved.mapNotNull { ri ->
            val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
            if (pkg == packageName) return@mapNotNull null
            val lbl = runCatching { ri.loadLabel(pm).toString().trim() }.getOrDefault("")
            if (lbl.isEmpty()) null else Triple(ri, pkg, lbl)
        }
        var picked: Triple<android.content.pm.ResolveInfo, String, String>? = null
        for (cand in candidates) {
            picked = pairs.firstOrNull { it.third.equals(cand, ignoreCase = true) }
                ?: pairs.filter { it.third.contains(cand, ignoreCase = true) }.minByOrNull { it.third.length }
                ?: pairs.firstOrNull { it.second.equals(cand, ignoreCase = true) }
            if (picked != null) break
        }
        if (picked == null) {
            val sample = pairs.map { it.third }.distinct().take(12).joinToString("、")
            return "app not found: $raw（本机部分已装软件：$sample）"
        }

        val (_, pkg, label) = picked
        val launch = pm.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return "no launch intent"
        val started = runCatching { startActivity(launch) }
        if (started.isFailure) return "launch failed: ${started.exceptionOrNull()?.message}"
        runCatching { SkydiveMemory.recordAction(this, "打开APP[$label]") }
        return "opened $label"
    }

    // --- Shutdown ---

    private fun finish(message: String?, userStop: Boolean) {
        if (finished) return
        finished = true
        setupReady = false
        worker.removeCallbacksAndMessages(null)
        frameHandler?.removeCallbacksAndMessages(null)
        main.removeCallbacks(hidePointerTask)
        runCatching { flushTranscriptToMemory() }
        runCatching { SkydiveMemory.endSession(this) }
        resetTurn()
        userUtter.setLength(0)
        questionPending = false
        elements = emptyMap()
        runCatching { ws?.close(1000, "stopped") }
        ws = null

        val rec = audioRecord
        audioRecord = null
        runCatching { rec?.stop() }
        val at = audioThread
        audioThread = null
        runCatching { at?.join(350L) }
        runCatching { rec?.release() }

        runCatching { echoCanceler?.release() }
        echoCanceler = null

        synchronized(gateLock) {
            audioQueue.clear()
            playbackBusyUntilMs = 0L
        }
        val pt = playThread
        playThread = null
        runCatching { audioTrack?.pause(); audioTrack?.flush(); audioTrack?.stop() }
        runCatching { pt?.join(350L) }
        runCatching { audioTrack?.release() }
        audioTrack = null

        getSystemService(AudioManager::class.java)?.let { audio ->
            if (onSpeaker && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { audio.clearCommunicationDevice() }
            }
            if (audioModeChanged) {
                runCatching { audio.mode = prevAudioMode }
                audioModeChanged = false
            }
        }
        onSpeaker = false

        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { projection?.stop() }
        projection = null
        runCatching { frameThread?.quitSafely() }
        frameThread = null
        frameHandler = null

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
        if (!finished) {
            val done = CountDownLatch(1)
            worker.post {
                runCatching { finish(null, userStop = true) }
                done.countDown()
            }
            runCatching { done.await(1500L, TimeUnit.MILLISECONDS) }
        }
        worker.post { thread.quitSafely() }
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
