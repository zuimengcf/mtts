package com.mtts.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
// WifiLock 已移除（离线引擎不需要网络）
import android.os.Build
import android.os.PowerManager
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import androidx.core.app.ServiceCompat
import com.mtts.app.R
import com.mtts.app.engine.EngineRegistry
import com.mtts.app.engine.TtsEngine
import com.mtts.app.ui.MainActivity
import com.mtts.app.util.MttsLog
import com.mtts.app.util.PcmResampler
import com.mtts.app.util.TextPreprocessor
import com.mtts.app.util.AppPrefs
import com.mtts.app.util.AudioMix
import com.mtts.app.util.BgmPlayer
import com.mtts.app.util.SoundEffectManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 系统级 TTS 输出服务 —— 把 mtts 注册为 Android 全局语音合成引擎。
 *
 * 参考 MultiTTS 的 TTSService：继承 [android.speech.tts.TextToSpeechService]，
 * 实现 onSynthesizeText 把文本交给内置微软嵌入式离线引擎合成 PCM，
 * 再经 SynthesisCallback 交给系统 TextToSpeech 框架播放。
 *
 * 于是任何 App（阅读器/导航/输入法等）只要调用
 * android.speech.tts.TextToSpeech，把默认引擎切到 "mtts"，
 * 就能离线调用微软音色，无需网络、无需各自授权。
 *
 * 输出格式：微软引擎固定 Raw24Khz16BitMonoPcm（24000Hz / 16bit / 单声道）。
 *
 * 系统可调用性关键点（对齐 MultiTTS TTSService）：
 *  - onIsValidVoiceName / onLoadVoice：系统 setVoice/绑定音色时校验，缺省会判定音色无效
 *  - startForeground：声明了 foregroundServiceType=mediaPlayback，startService 拉起须前台化
 */
class TtsService : TextToSpeechService() {
    private val TAG = "Tts"
    @Volatile
    private var loadedLocale: TtsLocaleInfo? = null
    // 合成请求自增序号：每条请求一个 #N，贯穿其日志，便于按请求追踪生命周期
    private val reqCounter = java.util.concurrent.atomic.AtomicInteger(0)
    // ★ 队列架构（对齐 MultiTTS）：不自建任务队列，onSynthesizeText 直接在框架合成线程上同步执行。
    //   排队/串行/停止清队全部由 Android TTS 框架管理——框架收到 TextToSpeech.stop() 时
    //   会回调 onStop() 并清空自己的待处理队列；自建队列反而框架管不到，积压请求会继续跑完。
    // 停止标记：onStop/onDestroy 置 true，当前任务在段边界快速退出
    @Volatile
    private var stoppedFlag = false
    // ★ 段合成共享线程池（原每段新建 SingleThreadExecutor 且不关闭 → 线程泄漏）
    //   @Volatile 可变：onDestroy/onStop 后若外部 App 立刻又 speak()，需要原地重建
    @Volatile
    private var synthPool = java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
        Thread(r, "mtts-seg-synth").apply { isDaemon = true }
    }

    // ★ 代际号：onStop() 递增；每个请求在入队时捕获代际，旧队列任务不能冒充新请求。
    @Volatile
    private var generation = 0
    private val requestStateLock = Any()

    // ★ 音效误触发抑制（与 MainViewModel 保持一致的参数）
    private val tsRandom = java.util.Random()
    private val TS_SFX_SINGLE_CHAR_PROB = 0.35f
    private val TS_SFX_MULTI_CHAR_PROB = 0.65f
    /** 关键词冷静期：同一关键词短时间内不重复触发 */
    private val TS_SFX_KW_REPEAT_WINDOW_MS = 6000L
    /**
     * ★ 同类音效冷却：同一类音效在窗口内只响一次（窗口时长在设置页可调，默认 120 秒）。
     *
     * 为什么需要它：一页里可能连续出现「推开门」「门被踹开」「锁上门」，
     * 逐条触发会让门声反复响起，阅读体验很吵。锁的是「类别」而不是「具体文件」——
     * 「门开.mp3」「门关.mp3」「铁门吱呀.mp3」都属于「门」，一次阅读里响一次就够。
     *
     * 实际窗口取自 [AppPrefs.getSfxCategoryLockSec]（0 = 关闭）。
     */
    private fun sfxCategoryLockMs(): Long = AppPrefs.getSfxCategoryLockSec() * 1000L
    /** 具体音效文件 → 上次播放时间（防止同一文件连响） */
    private val tsLastSfxPlayAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** 音效类别 → 上次播放时间（同类冷却） */
    private val tsLastSfxCategoryAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val tsLastKwTriggerAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    // ★ 防回环静默：连续空音频请求计数（≥3 视为引擎故障，上报 error 让外部 App 停止翻页）
    @Volatile
    private var consecutiveEmptyReqs = 0

    /** 判断单字关键词所在的字符位（charIdx）是否处于某个反屏蔽词内部（TtsService 侧） */
    private fun isInBlockedWordTs(raw: String, charIdx: Int, blockedWords: List<String>): Boolean {
        for (w in blockedWords) {
            if (w.length <= 1) continue
            var i = raw.indexOf(w)
            while (i >= 0) {
                if (charIdx >= i && charIdx < i + w.length) return true
                i = raw.indexOf(w, i + w.length)
            }
        }
        return false
    }

    // ★ 发热修复：WakeLock 按需获取（合成开始 acquire、完成/停止/异常 release）。
    //   WifiLock 已移除：所有引擎均为离线引擎，合成不需要网络，WiFi 锁纯属白白阻止 WiFi 休眠。
    private var wakeLock: PowerManager.WakeLock? = null
    private val wakeLockLock = Any()
    private var wakeLockGeneration = -1

    // ★ zv-fix90：外部参数锚点机制已废除（extRateBase/extVolBase/extPitchBase/anchorExternalParams）。
    //   「首次收到的值=基准 1x」会把客户端预设的绝对参数吃掉（用户设 2x 被当 1x 播），
    //   现按 AOSP 标准绝对语义直读：rate 100=1x / pitch 100=±0 / 音量 1.0=1x（见 onSynthesizeText）。

    // ★ zv-fix91：BGM 改为独立音轨播放（MultiTTS 同款架构），不再混入语音 PCM。
    //   混音方案下框架只在 utterance 内有数据，句间空隙 BGM 跟着断；独立音轨
    //   完全跟随 TTS：请求来即播、onStop 即停、句间连续、暂停位置保留。
    //   音源复用 zv-fix89 落盘转码缓存（mmap），与应用内朗读（AudioMix 混音）互不影响。
    //   ★ 无空闲超时：BGM 只由「有请求在合成」与 onStop/onDestroy 决定，不自动消失。
    private fun startBgmPlayer(requestGeneration: Int) {
        if (generation != requestGeneration) return
        if (userStopped) return
        // ★ zv-fix92：BGM 绝不允许反向影响语音合成线程（旧版 BgmPlayer 抛
        //   IllegalMonitorStateException → SynthThread 未捕获 → mtts 进程被杀）。
        try { BgmPlayer.start(this@TtsService) } catch (t: Throwable) {
            MttsLog.e(TAG, "bgm start 失败（已隔离，不影响语音）: ${t.message}", t)
        }
        // ★ zv-fix98：新请求到来 → 取消空闲兜底（独立音轨跟随 TTS 的前提是
        //   客户端会调 onStop，实测部分客户端（输入法/阅读器）说完话从不调
        //   onStop，BGM 独立音轨会永远播下去 → 需要空闲兜底）。
        cancelBgmIdleWatchdog()
    }
    /** 停止 BGM（统一入口）：暂停独立音轨（位置保留，下个请求原位续播）。 */
    private fun stopBgmPlayer(requestGeneration: Int? = null) {
        cancelBgmIdleWatchdog()
        try { BgmPlayer.stop() } catch (t: Throwable) {
            MttsLog.e(TAG, "bgm stop 失败（已隔离，不影响语音）: ${t.message}", t)
        }
    }
    // ★ zv-fix98/zv-fix98j：BGM 空闲兜底 —— 最后一个请求 done 后起定时器，
    //   超时无新请求则暂停。兜底场景：客户端 stop 在 done() 之后到达被 AOSP
    //   框架吞掉（onStop 不转发），或客户端根本不调 stop。
    private val bgmIdleHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var bgmIdleTask: Runnable? = null
    private fun cancelBgmIdleWatchdog() {
        bgmIdleTask?.let { bgmIdleHandler.removeCallbacks(it) }
        bgmIdleTask = null
    }
    private fun scheduleBgmIdleWatchdog() {
        cancelBgmIdleWatchdog()
        val task = Runnable {
            bgmIdleTask = null
            MttsLog.i(TAG, "BGM 空闲超时（${BGM_IDLE_TIMEOUT_MS / 1000.0}s 无新请求）→ 自动暂停（客户端 stop 被框架吞掉或未调）")
            try { BgmPlayer.stop() } catch (t: Throwable) {
                MttsLog.e(TAG, "bgm 空闲暂停失败（已隔离）: ${t.message}", t)
            }
        }
        bgmIdleTask = task
        bgmIdleHandler.postDelayed(task, BGM_IDLE_TIMEOUT_MS)
    }

    companion object {
        private const val CHANNEL_ID = "mtts_tts_service"
        private const val NOTIF_ID = 0x54445453 // 'TDTS'
        // ★ zv-fix98j：BGM 空闲兜底时长降至 1.5s。
        //   背景：AOSP 框架在 utterance done() 之后会吞掉客户端的 stop()
        //   （找不到「在飞请求」直接 no-op，onStop 不转发），哑 stop 场景
        //   只能靠空闲兜底。30s 会让 BGM 多播 30s；1.5s 把多播窗口压到最小。
        //   翻页间隙误停的代价可接受：BgmPlayer 位置保留，下个请求 bgm resume 原位续播。
        private const val BGM_IDLE_TIMEOUT_MS = 1_500L
        // 前台服务类型：媒体播放（合成输出被当作媒体播放）
        private const val FGS_TYPE_MEDIA_PLAYBACK =
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        // ★ WakeLock 超时 5 分钟（单次合成最多几十秒，5 分钟足够兜底；旧值 20 分钟过长）
        private const val WAKE_LOCK_TIMEOUT_MS = 300_000L

        // ★ zv-fix91：BGM_IDLE_TIMEOUT_MS（5s 空闲自动停）已随混音方案一起删除——
        //   独立音轨完全跟随 TTS（请求=播、onStop/onDestroy=停），不需要空闲兜底。
        // ★ zv-fix87：PLAY_AHEAD_MS / PLAY_BACKPRESSURE_MAX_MS 已随自建播放管线一起删除
        //   （官方写法下由框架 callback 的阻塞写自然流控，不再自建背压）。
        // ★ BGM 复活修复：跨实例持久化停止标志。
        //   onDestroy 后服务被重建，实例变量丢失 → 新实例 userStopped=false → BGM 复活。
        //   放 companion object 里，新旧实例共享同一份标志。
        @Volatile
        private var userStopped = false
        @Volatile
        private var lastStopTime = 0L
        // ★ zv-fix98i：调用方追踪（放 companion：onStop 拿不到 request，只能用最近一次归属）
        @Volatile var lastCaller = "?"
        @Volatile var lastRequestAt = 0L
    }

    /** ★ zv-fix98i：从 SynthesisRequest 解析调用方包名（uid → 包名），失败回退 uid 数字。 */
    private fun resolveCaller(request: android.speech.tts.SynthesisRequest): String = try {
        val uid = request.callerUid
        val name = packageManager.getNameForUid(uid)
        if (!name.isNullOrBlank()) name else "uid$uid"
    } catch (_: Throwable) { "?" }

    /** 当前已注册的全部引擎（微软内置恒在 + 已导入的外部语音包引擎） */
    private val engines: List<TtsEngine>
        get() = EngineRegistry.all()

    /**
     * 解析音色名 → (引擎, shortName)。
     * 支持两种 voiceName 格式：
     *  - "engineCode:shortName"（如 "sougou:yaxin"）—— 多引擎显式指定
     *  - "shortName"（如 "zh-CN-YunxiNeural"）—— 系统 TTS 常见无前缀格式，
     *    在所有引擎中按 shortName 匹配，命中唯一则用之，否则回退微软默认。
     */
    private fun resolveVoice(voiceName: String): Pair<TtsEngine?, String> {
        if (voiceName.isBlank()) return Pair(null, "")
        if (voiceName.contains(':')) {
            val code = voiceName.substringBefore(':')
            val short = voiceName.substringAfter(':')
            val eng = engines.firstOrNull { it.code == code }
            if (eng != null) return Pair(eng, short)
            // code 不匹配则当作纯 shortName 处理
        }
        // 无前缀：匹配所有引擎的 shortName（走音色缓存，避免每次全量枚举）
        val matches = engines.filter { e ->
            runCatching { com.mtts.app.util.TtsVoicesCache.get(e).any { it.shortName == voiceName } }.getOrDefault(false)
        }
        return Pair(matches.firstOrNull(), voiceName)
    }

    /** 生成指定毫秒的静音 PCM（24kHz / 16bit / 单声道，值为 0） */
    private fun silencePcm(ms: Int): ByteArray {
        if (ms <= 0) return ByteArray(0)
        val bytes = (24000 * 2 * ms / 1000).coerceAtLeast(0)
        return ByteArray(bytes) // 全 0 = 静音
    }

    /** PCM16 小端 ByteArray → ShortArray（混音用） */
    private fun ByteArrayToShorts(b: ByteArray): ShortArray {
        val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val s = ShortArray(b.size / 2)
        bb.asShortBuffer().get(s)
        return s
    }

    /** ShortArray → PCM16 小端 ByteArray */
    private fun ShortsToBytes(s: ShortArray): ByteArray {
        val bb = java.nio.ByteBuffer.allocate(s.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bb.asShortBuffer().put(s)
        return bb.array()
    }

    /** 引擎默认合成采样率（微软 24k / 搜狗 16k / 其余按缓存首音色，缺省 24k）——兜底用 */
    private fun engineSampleRate(engine: TtsEngine?): Int {
        if (engine == null) return 24000
        return when (engine.code) {
            "sougou" -> 16000
            "microsoft" -> 24000
            // ★ zv-fix99：mili-tts 模型固定输出 24kHz 单声道 PCM16
            "mili" -> 24000
            // ★ anytts-zh 固定输出 24kHz 单声道 PCM16
            "anytts" -> 24000
            else -> runCatching {
                com.mtts.app.util.TtsVoicesCache.get(engine).firstOrNull()?.sampleRate
                    .takeIf { it != null && it > 0 } ?: 24000
            }.getOrDefault(24000)
        }
    }

    /**
     * 按「具体音色」取合成采样率。
     *
     * ★ 修复百度杂音根因：百度同一引擎内不同音色采样率不同
     *   （90013 系=24kHz、6082724 系=16kHz），且每次合成用的音色不定。
     *   若用「引擎第一个音色」的采样率做重采样判断，实际播放的是另一支
     *   不同采样率的音色时，会误判 segRate==24000 而跳过重采样，
     *   把 16kHz 数据当晚 24kHz 直交系统 → 音调偏高/字节错位 → 听感杂音。
     *   这里精确匹配当前音色：命中音色的 sampleRate>0 用之，否则回退引擎默认。
     */
    private fun voiceSampleRate(engine: TtsEngine?, voiceName: String): Int {
        if (engine == null) return 24000
        val cached = com.mtts.app.util.TtsVoicesCache.get(engine)
        val hit = cached.firstOrNull { it.shortName == voiceName }?.sampleRate
        if (hit != null && hit > 0) return hit
        return engineSampleRate(engine)
    }

    // ---------------- 生命周期：前台服务 + 休眠锁（对齐 MultiTTS） ----------------

    override fun onCreate() {
        super.onCreate()
        MttsLog.d(TAG, "onCreate")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = getSystemService(NotificationManager::class.java)
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "MTTS 语音合成", NotificationManager.IMPORTANCE_LOW)
                )
            }
        } catch (t: Throwable) {
            MttsLog.w(TAG, "create channel failed: ${t.message}")
        }
        // ★ 发热修复：不在 onCreate 无条件获取锁，改为按需在合成时获取
        // acquireLocks()
        // 前台化（对齐 MultiTTS 在 onCreate 完成 startForeground，而非 onStartCommand）
        startInForeground()
        // ★ zv-fix87：自建播放管线（AudioTrack/播放线程）整段取消，不再预建。
        //   官方写法下真实 PCM 由框架 callback 消费（speak→框架播放器 / synthesizeToFile→框架写 WAV）。
    }

    /**
     * 系统 TTS 引擎由框架通过 bindService(ACTION_TTS_SERVICE) 调用；
     * 生命周期与前台化交由父类 TextToSpeechService 管理（官方标准实现）。
     * 这里不覆盖返回常量，保持框架默认行为，避免与应用启动竞争/卡顿。
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        MttsLog.d(TAG, "onStartCommand", mapOf("action" to (intent?.action ?: "null")))
        // 收到「退出」动作：完全退出（停 HTTP + 停保活 + 落盘 + 杀进程），不再转发给保活服务
        // （保活服务可能未在运行，靠 PendingIntent 临时拉起不可靠，这里就地处理）
        if (intent?.action == KeepAliveService.ACTION_EXIT) {
            MttsLog.i(TAG, "exit action received, full shutdown")
            try { com.mtts.app.server.LocalHttpServer.stop() } catch (_: Throwable) {}
            try { stopService(Intent(this, KeepAliveService::class.java)) } catch (_: Throwable) {}
            com.mtts.app.util.AppPrefs.setKeepAliveEnabledSync(false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            Thread {
                try { Thread.sleep(200) } catch (_: InterruptedException) {}
                try { android.os.Process.killProcess(android.os.Process.myPid()) } catch (_: Throwable) {}
            }.apply {
                name = "mtts-tts-exit-killer"
                isDaemon = false
            }.start()
            return START_NOT_STICKY
        }
        // 若进程曾被粘性重建（框架对 TTS 引擎的标准行为），重新确保前台化与锁
        startInForeground()
        return super.onStartCommand(intent, flags, startId)
    }

    /** 获取本请求代际的 CPU 锁（PARTIAL_WAKE_LOCK，合成期间防止 CPU 休眠） */
    private fun acquireLocks(requestGeneration: Int) {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val created = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mtts:tts").apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
            var previous: PowerManager.WakeLock? = null
            val accepted = synchronized(wakeLockLock) {
                if (generation != requestGeneration) {
                    false
                } else {
                    previous = wakeLock
                    wakeLock = created
                    wakeLockGeneration = requestGeneration
                    true
                }
            }
            if (!accepted) {
                try { if (created.isHeld) created.release() } catch (_: Throwable) {}
                return
            }
            try { previous?.takeIf { it.isHeld }?.release() } catch (_: Throwable) {}
        } catch (t: Throwable) {
            MttsLog.w(TAG, "wakeLock acquire failed: ${t.message}")
        }
    }

    /** 请求收尾只释放自己的 CPU 锁；onStop/onDestroy 无参调用以释放当前所有者。 */
    private fun releaseLocks(requestGeneration: Int? = null) {
        val current = synchronized(wakeLockLock) {
            if (requestGeneration != null && wakeLockGeneration != requestGeneration) return
            val held = wakeLock
            wakeLock = null
            wakeLockGeneration = -1
            held
        }
        try { current?.takeIf { it.isHeld }?.release() } catch (_: Throwable) {}
    }

    private fun startInForeground() {
        try {
            val notif = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // API 34+：startForeground 需显式声明前台服务类型
                ServiceCompat.startForeground(
                    this, NOTIF_ID, notif, FGS_TYPE_MEDIA_PLAYBACK
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // API 29-33：支持带类型的前台化（媒体播放）
                startForeground(NOTIF_ID, notif, FGS_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            MttsLog.d(TAG, "foreground started")
        } catch (t: Throwable) {
            MttsLog.w(TAG, "startForeground failed: ${t.message}")
        }
    }

    override fun onDestroy() {
        MttsLog.d(TAG, "onDestroy")
        // ★ 与 onStop 同等处理：递增代际 + shutdownNow + 替换队列，
        //   否则 onDestroy 后外部 App 立刻又 speak() → 旧 synthExecutor 已 shutdown → RejectedExecutionException → 静默丢弃
        synchronized(requestStateLock) {
            stoppedFlag = true
            userStopped = true
            lastStopTime = android.os.SystemClock.elapsedRealtime()
            generation++
            stopBgmPlayer()
            // ★ zv-fix91：销毁时彻底释放独立音轨（zv-fix92 加异常隔离，绝不影响销毁流程）
            try { BgmPlayer.release() } catch (t: Throwable) {
                MttsLog.e(TAG, "bgm release 失败（已隔离）: ${t.message}", t)
            }
            releaseLocks()
            synthPool.shutdownNow()
        }
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) {}
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val builder: Notification.Builder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                Notification.Builder(this, CHANNEL_ID)
            else
                Notification.Builder(this)
        return builder
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("MTTS 语音合成")
            .setContentText("系统 TTS 引擎服务运行中")
            .setOngoing(true)
            .setContentIntent(contentIntent)
            .addAction(0, "退出", exitIntent())
            .build()
    }

    /** 「退出」按钮：发给本服务处理（停 HTTP + 停保活 + 落盘 + 杀进程） */
    private fun exitIntent(): PendingIntent {
        val i = Intent(this, TtsService::class.java)
            .setAction(KeepAliveService.ACTION_EXIT)
        return PendingIntent.getService(this, 11, i, PendingIntent.FLAG_IMMUTABLE)
    }

    // ---------------- 系统 TTS 引擎回调 ----------------

    override fun onIsLanguageAvailable(lang: String, country: String, variant: String): Int =
        TtsLocaleSupport.availability(lang, country, variant, availableLocales()).toAndroidStatus()

    override fun onLoadLanguage(lang: String, country: String, variant: String): Int {
        val available = availableLocales()
        val status = TtsLocaleSupport.availability(lang, country, variant, available)
        if (status != TtsLanguageAvailability.UNSUPPORTED) {
            loadedLocale = TtsLocaleSupport.bestMatch(lang, country, variant, available)
        }
        return status.toAndroidStatus()
    }

    override fun onGetLanguage(): Array<String> {
        val locale = loadedLocale ?: availableLocales().firstOrNull()
        return if (locale == null) arrayOf("", "", "")
        else arrayOf(locale.languageIso3, locale.countryIso3, locale.variant)
    }

    override fun onGetDefaultVoiceNameFor(lang: String, country: String, variant: String): String {
        // ★ 用户在设置里显式指定的系统默认音色优先（语言不匹配也尊重用户选择）
        val fixed = com.mtts.app.util.AppPrefs.getSystemDefaultVoice()
        if (fixed.isNotBlank()) {
            val (eng, _) = resolveVoice(fixed)
            if (eng != null) return fixed
        }
        val voices = TtsVoiceInventory.actualVoices()
        val match = TtsLocaleSupport.bestMatch(lang, country, variant, voices.map { it.locale }.distinctBy { it.id })
            ?: return ""
        val voice = voices.firstOrNull { it.locale.id == match.id } ?: return ""
        return "${voice.engineCode}:${voice.shortName}"
    }

    override fun onGetVoices(): MutableList<Voice> {
        val result = mutableListOf<Voice>()
        val voices = TtsVoiceInventory.actualVoices()
        if (voices.isEmpty()) {
            MttsLog.w(TAG, "no voice with an available locale")
            return result
        }
        for (entry in voices) {
            val locale = entry.locale.locale
            // 特征：离线本地合成（无需网络）
            val features = setOf(TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS)
            // 音色名带引擎前缀，便于系统 TTS 精确路由；仍保留现有裸 shortName 兼容入口。
            result.add(
                Voice(
                    "${entry.engineCode}:${entry.shortName}",
                    locale,
                    Voice.QUALITY_HIGH,
                    Voice.LATENCY_NORMAL,
                    false,
                    features
                )
            )
            if (result.none { it.name == entry.shortName }) {
                result.add(
                    Voice(
                        entry.shortName,
                        locale,
                        Voice.QUALITY_HIGH,
                        Voice.LATENCY_NORMAL,
                        false,
                        features
                    )
                )
            }
        }
        engines.forEach { engine ->
            MttsLog.d(TAG, "onGetVoices engine=${engine.code} count=${voices.count { it.engineCode == engine.code }}")
        }
        MttsLog.d(TAG, "onGetVoices total=${result.size}")
        return result
    }

    override fun onGetFeaturesForLanguage(lang: String, country: String, variant: String): Set<String> =
        if (TtsLocaleSupport.availability(lang, country, variant, availableLocales()) == TtsLanguageAvailability.UNSUPPORTED) {
            emptySet()
        } else {
            setOf(TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS)
        }

    private fun availableLocales(): List<TtsLocaleInfo> =
        TtsVoiceInventory.actualVoices().map { it.locale }.distinctBy { it.id }

    private fun TtsLanguageAvailability.toAndroidStatus(): Int = when (this) {
        TtsLanguageAvailability.LANGUAGE -> TextToSpeech.LANG_AVAILABLE
        TtsLanguageAvailability.COUNTRY -> TextToSpeech.LANG_COUNTRY_AVAILABLE
        TtsLanguageAvailability.COUNTRY_VARIANT -> TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE
        TtsLanguageAvailability.UNSUPPORTED -> TextToSpeech.LANG_NOT_SUPPORTED
    }

    /** 校验音色名是否有效（对齐 MultiTTS）：系统 setVoice/绑定音色时调用，缺失返回 -1 致音色无效 */
    override fun onIsValidVoiceName(voiceName: String): Int {
        if (engines.isEmpty()) {
            MttsLog.w(TAG, "onIsValidVoiceName: no engine, name=$voiceName")
            return TextToSpeech.ERROR
        }
        val (engine, _) = resolveVoice(voiceName)
        val ok = engine != null
        MttsLog.d(TAG, "onIsValidVoiceName", mapOf("name" to voiceName, "engine" to (engine?.code ?: "none"), "ok" to ok))
        return if (ok) TextToSpeech.SUCCESS else TextToSpeech.ERROR
    }

    /** 加载音色（对齐 MultiTTS）：返回音色有效性 */
    override fun onLoadVoice(voiceName: String): Int = onIsValidVoiceName(voiceName)

    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        if (engines.isEmpty()) {
            MttsLog.e(TAG, "synthesize: no engine registered")
            if (callback.start(24000, AudioFormat.ENCODING_PCM_16BIT, 1) == TextToSpeech.SUCCESS) callback.error()
            return
        }

        val rawText = request.charSequenceText?.toString() ?: ""
        if (rawText.isBlank()) {
            if (callback.start(24000, AudioFormat.ENCODING_PCM_16BIT, 1) == TextToSpeech.SUCCESS) callback.error()
            return
        }

        // ★ 试听识别：系统试听链路 GET_SAMPLE_TEXT → speak()，外部 App 朗读永远不触发 GET_SAMPLE_TEXT。
        //   GetSampleTextActivity 在 GET_SAMPLE_TEXT 时设 previewPending=true + 时间戳；
        //   此处检查标志位（10 秒窗口内有效），精确区分试听 vs 外部朗读。
        //   试听完成后系统不回调 onStop()，若不停 BGM 会延迟到 onDestroy 才停（实测 ~16s）。
        val isPreview = GetSampleTextActivity.previewPending &&
            (android.os.SystemClock.elapsedRealtime() - GetSampleTextActivity.previewTimestamp < 10_000L)

        // ★ BGM 复活修复：onStop/onDestroy 后外部 App 可能立刻又 speak()（翻页/续读）。
        //   翻页间隔通常 <1s，新朗读间隔 >2s。超过 2s 的重新 speak 视为新朗读，允许 BGM 重启。
        if (userStopped) {
            val sinceStop = android.os.SystemClock.elapsedRealtime() - lastStopTime
            if (sinceStop > 2000) {
                userStopped = false
                MttsLog.d(TAG, "userStopped reset (new speech after ${sinceStop}ms)")
            }
        }

        // ★ 轻量参数提取（纯内存操作，框架线程立即返回，不阻塞系统 TTS 调度）。
        //   耗时处理（音色路由 / 预处理 / 对话分段 / 合成）全部在 synthExecutor 工作线程执行，
        //   避免外部 App speak() 等待 onStart 回调超时 → 整套文本重发 → 队列积压 → 听感"循环读"。
        val rawVoiceName = request.voiceName?.takeIf { it.isNotBlank() } ?: ""
        val rate = request.speechRate
        val volumeRaw = request.params?.getFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME) ?: 100f
        val pitchRaw = request.pitch
        val useExternal = AppPrefs.isExternalParamsEnabled()

        // ★ 队列优化：不再入自建队列，直接在框架合成线程同步执行（排队/串行由框架管理）。
        //   段合成池若被 onStop/onDestroy 关闭（防重入），原地重建即可——本请求的合成仍需它。
        synchronized(requestStateLock) {
            if (synthPool.isShutdown) {
                MttsLog.w(TAG, "synthPool was shutdown, rebuilding...")
                synthPool = java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
                    Thread(r, "mtts-seg-synth").apply { isDaemon = true }
                }
            }
        }
        val myGen = synchronized(requestStateLock) {
            generation
        }
        // ★ 新请求开始：复位停止标记（仅当代际一致——onStop 已递增过代际的旧请求不在此列，
        //   它们靠 generation != myGen 退出；否则停止后所有新请求都会被残留的 stoppedFlag 秒杀，
        //   外部 App 重发 → 立即中断 → 再重发 → 请求洪水）。
        // ★ zv-fix87：自建播放管线已删除，不再需要 cancelPendingPlayStop / pausedByStop
                if (generation == myGen) stoppedFlag = false
        var started = false
        var hasSpeechAudio = false
        var bgmHadError = false
            // ★ 每个请求分配唯一序号 #N，贯穿本章内所有日志，便于按请求追踪生命周期
            val reqNo = reqCounter.incrementAndGet()
            val reqT0 = android.os.SystemClock.elapsedRealtime()
            // ★ 立即 callback.start：旧实现要等预处理+BGM prepare+首段合成全部
            //   完成才 start，冷启动首句耗时最长，外部阅读器等不到 onStart
            //   会超时跳到下一句，表现为「第一句不见了，后面的能听到」。
            //   先 start 并给框架 20ms 静音占位，真实音频仍走自建管线。
            if (callback.start(24000, AudioFormat.ENCODING_PCM_16BIT, 1) != TextToSpeech.SUCCESS) {
                MttsLog.w(TAG, "REQ #$reqNo ✗ callback.start 失败（入口）")
                return
            }
            started = true
            try {
                val sil = silencePcm(20)
                callback.audioAvailable(sil, 0, sil.size)
            } catch (_: Throwable) {
            }
            // ★ zv-fix98i：记录调用方身份（解决「stop 有没有发」分不清是哪个客户端的问题）
            val caller = resolveCaller(request)
            lastCaller = caller
            lastRequestAt = android.os.SystemClock.elapsedRealtime()
            MttsLog.i(TAG, "REQ #$reqNo recv caller=$caller text=\"${rawText.replace("\"", "'")}\" voice=$rawVoiceName")
            // ★ zv-fix87：配置同步与 BGM 混音统一走 AudioMix（与应用内链路同一实现）
            AudioMix.syncConfig()
            try {
                // ★ 发热修复：按需获取 WakeLock，合成完即释放，不长期占锁
                acquireLocks(myGen)
                // ★ zv-fix91：BGM 独立音轨同步开门（内部有代际校验，早于首个 chunk 生效）
                startBgmPlayer(myGen)
                // ★ zv-fix91：空闲定时器已废除——BGM 启停只由请求与 onStop/onDestroy 决定。
                // ★ 延时路由 + 预处理全部移到工作线程（框架线程已立即返回，不再阻塞）
                // ★ zv-fix90：外部参数回归 AOSP 标准绝对语义（废除「首次值锚定为 1x」的相对跟随）。
                //   旧锚定规则会把用户在客户端预设的绝对值吃掉：用户设 2x → 客户端首发 rate=200
                //   → 被锚定为基准 1x → 听到正常语速，表现为「外部参数没有生效」。
                //   标准语义（AOSP TextToSpeech 规范）：speechRate 100=1x / pitch 100=±0 / 音量 1.0=1x。
                //   兼容非标准客户端：rate 在 1..24 视为直接倍率（如 2 → 2x）；音量 >1.5 视为百分制。
                // 语速（绝对值即语义）
                val speed = if (rate in 1..24) rate.toFloat().coerceIn(0.25f, 4f)
                            else (rate / 100f).coerceIn(0.25f, 4f)
                // 音量（0..1 浮点为标准；>1.5 按百分制换算）
                val volume = run {
                    val v = if (volumeRaw > 1.5f) volumeRaw / 100f else volumeRaw
                    if (v <= 0f) 1f else v.coerceIn(0f, 2f)
                }
                // 音调（100 = ±0）
                val pitch = ((pitchRaw - 100) / 100f).coerceIn(-1f, 1f)
                val appSpeed = AppPrefs.getGlobalSpeed() ?: 1f
                val appPitch = AppPrefs.getGlobalPitch() ?: 0f
                val appVolume = AppPrefs.getGlobalVolume() ?: 1f
                val finalSpeed = if (useExternal) speed else appSpeed.coerceIn(0.25f, 4f)
                val finalPitch = if (useExternal) pitch else appPitch.coerceIn(-1f, 1f)
                // ★ 补齐全局音量：与语速/音调对称，使用外部开关关闭时改用本 app 全局音量
                val finalVolume = if (useExternal) volume else appVolume.coerceIn(0f, 2f)
                // ★ zv-fix98n：BGM/音效跟随 TTS 音量 —— 本轮有效语音音量写入混音倍率，
                //   BgmPlayer（独立音轨）/音效混入的增益会乘上该值。
                SoundEffectManager.ttsVolume = finalVolume

                // 多引擎路由（走音色缓存）
                val rawVoice = if (rawVoiceName.isNotBlank()) rawVoiceName
                    else {
                        // ★ 系统默认音色兜底顺序：用户显式设置 > 引擎默认列表首个 > 硬编码
                        com.mtts.app.util.AppPrefs.getSystemDefaultVoice().takeIf { it.isNotBlank() }
                            ?.let { pref ->
                                val (e, _) = resolveVoice(pref)
                                if (e != null) pref else null
                            }
                            ?: com.mtts.app.util.TtsVoicesCache.get(
                                engines.firstOrNull { it.code == "microsoft" } ?: engines.first()
                            ).firstOrNull()?.shortName ?: "zh-CN-YunxiNeural"
                    }
                val (engine, voiceName) = resolveVoice(rawVoice)
                val targetEngine = engine ?: engines.firstOrNull { it.code == "microsoft" }
                    ?: engines.firstOrNull()
                if (targetEngine == null) {
                    MttsLog.w(TAG, "REQ #$reqNo ✗ 无可用引擎")
                    bgmHadError = true
                    try { callback.error() } catch (_: Throwable) {}
                    return
                }
                val finalVoice = voiceName.ifBlank {
                    com.mtts.app.util.TtsVoicesCache.get(targetEngine).firstOrNull()?.shortName
                        ?: "zh-CN-YunxiNeural"
                }
                val engineForJob = targetEngine

                // ★ 接受小说/任意文本：预处理（文字替换/多音字）+ 对话功能分段（全部走缓存音色）
                val txt = rawText
                val result = TextPreprocessor.process(txt)
                // ★ 音效：关键词触发 → 自动注入 ⟨sfx:名字⟩ 标记（在关键词处）
                //    与 MainViewModel 的 effectiveSfxNames/At 保持一致的抑制逻辑：
                //    最长优先 + 反屏蔽词（单字）+ 关键词冷静期 + 随机概率 + 音效冷静期
                val text0 = result.text
                val text = if (AppPrefs.isSfxEnabled()) {
                    var t = text0
                    val sfxMap = AppPrefs.loadSfxMap().toMap()
                    SoundEffectManager.sfxMap = sfxMap
                    val rnd = tsRandom  // 共享实例
                    val blockedWords = AppPrefs.loadSfxBlockedWords()
                    val pool = HashMap<String, MutableList<String>>()
                    for ((kw, name) in AppPrefs.loadSfxKeywords()) {
                        if (kw.isNotBlank() && sfxMap.containsKey(name)) {
                            pool.getOrPut(kw) { mutableListOf() }.add(name)
                        }
                    }
                    // 按关键词长度降序（最长优先）
                    val sortedKws = pool.keys.sortedByDescending { it.length }
                    val occupied = BooleanArray(t.length) { false }
                    val now = android.os.SystemClock.elapsedRealtime()
                    for (kw in sortedKws) {
                        val cands = pool[kw] ?: continue
                        val isSingle = kw.length == 1
                        val prob = if (isSingle) TS_SFX_SINGLE_CHAR_PROB else TS_SFX_MULTI_CHAR_PROB
                        var idx = t.indexOf(kw)
                        while (idx >= 0) {
                            // 位置占用检查
                            var overlap = false
                            for (i in idx until idx + kw.length) {
                                if (i < occupied.size && occupied[i]) { overlap = true; break }
                            }
                            if (overlap) { idx = t.indexOf(kw, idx + kw.length); continue }
                            // 反屏蔽词（仅单字）
                            if (isSingle && isInBlockedWordTs(t, idx, blockedWords)) {
                                idx = t.indexOf(kw, idx + kw.length); continue
                            }
                            // 关键词冷静期
                            val kwLast = tsLastKwTriggerAt[kw] ?: 0L
                            if (now - kwLast < TS_SFX_KW_REPEAT_WINDOW_MS) {
                                idx = t.indexOf(kw, idx + kw.length); continue
                            }
                            // 随机概率
                            if (rnd.nextFloat() > prob) {
                                idx = t.indexOf(kw, idx + kw.length); continue
                            }
                            // 音效冷静期 / 同类锁
                            val pickName = cands[rnd.nextInt(cands.size)]
                            val cat = TextPreprocessor.sfxCategoryOf(pickName)
                            val lockMs = sfxCategoryLockMs()
                            // lockMs = 0 表示关闭同类锁（设置页可设 0）
                            if (lockMs > 0) {
                                val sfxLast = tsLastSfxPlayAt[pickName] ?: 0L
                                if (now - sfxLast < lockMs) {
                                    idx = t.indexOf(kw, idx + kw.length); continue
                                }
                                // ★ 同类音效锁：门/雨/雷/脚步… 同一类只响一次
                                val catLast = tsLastSfxCategoryAt[cat] ?: 0L
                                if (now - catLast < lockMs) {
                                    idx = t.indexOf(kw, idx + kw.length); continue
                                }
                            }
                            // 通过全部抑制 → 注入标记
                            t = t.substring(0, idx) + kw + TextPreprocessor.SFX_PREFIX + pickName + TextPreprocessor.SFX_SUFFIX + t.substring(idx + kw.length)
                            // 注意：注入后 t 长度变了，occupied 需要重建或偏移
                            // 简化：标记占用区间（原始 kw 部分），注入的标记不参与后续 indexOf 匹配
                            for (i in idx until idx + kw.length) {
                                if (i < occupied.size) occupied[i] = true
                            }
                            tsLastKwTriggerAt[kw] = now
                            tsLastSfxPlayAt[pickName] = now
                            tsLastSfxCategoryAt[cat] = now
                            idx = t.indexOf(kw, idx + kw.length + TextPreprocessor.SFX_PREFIX.length + pickName.length + TextPreprocessor.SFX_SUFFIX.length)
                        }
                    }
                    t
                } else text0
                val dialogSegs = com.mtts.app.util.DialogFeature.process(text, { ec ->
                    val eng = EngineRegistry.get(ec)
                    if (eng != null) com.mtts.app.util.TtsVoicesCache.get(eng) else emptyList()
                }, engineForJob.code, finalVoice, engineForJob.code, finalVoice)
                val dialogue: List<com.mtts.app.util.DialogSeg> = dialogSegs ?: listOf(
                    com.mtts.app.util.DialogSeg(text, true, "", engineForJob.code, finalVoice, finalSpeed, finalVolume, finalPitch))
                // ★ 拦截提示：对话功能把克隆/sherpa 换掉时，日志里必须留痕。
                //   否则用户「配了克隆音色却听到微软声音」，从日志完全看不出原因。
                if (dialogSegs != null && !AppPrefs.isDialogHeavyEngineUnlocked()) {
                    val swapped = dialogue.map { it.engineCode }.toSet()
                        .filter { it.isNotBlank() && !AppPrefs.isHeavyEngine(it) }
                    if (AppPrefs.isHeavyEngine(engineForJob.code)) {
                        MttsLog.w(TAG, "REQ #$reqNo ⚠️ 对话功能已拦截重引擎 ${engineForJob.code} → " +
                            "改用 ${swapped.joinToString("/").ifBlank { "默认" }}（测速解锁后才可直用）")
                    }
                }

                // -- 请求起始：一行概括本轮完整的输入/路由/输出参数 --
                MttsLog.i(TAG, "REQ #$reqNo start  text=\"$txt\"  voice=${engineForJob.code}:$finalVoice  " +
                        "segments=${dialogue.size}  speed=${"%.2f".format(finalSpeed)}  volume=${"%.2f".format(finalVolume)}  " +
                        "pitch=${"%.2f".format(finalPitch)}  external=$useExternal")

                // ★ 流式输出：每段合成完立即写 callback.audioAvailable，不再全部缓冲
                //   原实现在 outBuf 里拼接所有段 + 停顿，再 start + 分块 audioAvailable，
                //   导致进度显示严重滞后于实际合成速度。现在改为「合成一段→输出一段」，
                //   配合系统 TTS 的进度指示器，能实时反映播放位置。
                // 注意：callback.start 需在首次 audioAvailable 之前调用一次
                val block = 8192
                var totalBytes = 0L

                // 写 PCM 分块辅助（保证单块 <= 8192；返回 false 表示已停止/失败）
                fun writeChunk(data: ByteArray, off: Int, len: Int): Boolean {
                    if (len <= 0) return true
                    if (!started) {
                        if (callback.start(24000, AudioFormat.ENCODING_PCM_16BIT, 1) != TextToSpeech.SUCCESS) {
                            MttsLog.w(TAG, "REQ #$reqNo ✗ callback.start 失败")
                            bgmHadError = true
                            return false
                        }
                        started = true
                    }
                    var pos = off
                    val end = off + len
                    while (pos < end) {
                        // ★ 停止响应（块级）：外部 App 停止/翻页/中途改语速重发 speak() 时，onStop() 会递增代际；
                        //   → 正在写块的任务必须立即中断，把剩余音频全部丢弃，
                        //   否则当前这整段会完整交给框架 AudioTrack 播完 → 听感"关闭了还在朗读"，
                        //   且与新请求合成的音频串接叠加 → "朗读错位"。
                        //   用代际而非 stoppedFlag：即使新请求已把 stoppedFlag 复位，旧任务仍能感知被废弃。
                        if (generation != myGen) {
                            MttsLog.w(TAG, "REQ #$reqNo ⏹ 块写中断（代际已变，丢弃剩余 ${(end - pos) / 1024}KB）")
                            return false
                        }
                        val cur = minOf(block, end - pos)
                        val chunk = data.copyOfRange(pos, pos + cur)
                        if (callback.audioAvailable(chunk, 0, cur) != TextToSpeech.SUCCESS) {
                            MttsLog.w(TAG, "REQ #$reqNo ✗ 音频输出被中断 offset=$totalBytes")
                            bgmHadError = true
                            callback.done()
                            return false
                        }
                        totalBytes += cur
                        pos += cur
                    }
                    return true
                }

                // ★★ 合成/输出双管线解耦
                //   旧结构：单线程「合成段N → 阻塞写 callback.audioAvailable（等 AudioTrack 消费）→ 合成段N+1」，
                //   合成时间被排在播放之后，段间出现空洞，done() 被推到整句播完，翻页必须等上一句收尾。
                //   新结构：合成线程只负责「产出 PCM」，输出线程只负责「写 callback」，两者通过有界队列解耦。
                //   → 输出被背压阻塞时，合成继续往后跑；合成慢时，输出线程阻塞在队列取数据。
                //   队列只保留少量数据（避免一次占用几十 MB），同时保证合成不早于输出太远。
                class SegPrep(
                    val seg: com.mtts.app.util.DialogSeg,
                    val engine: TtsEngine,
                    val voice: String,
                    val speed: Float,
                    val volume: Float,
                    val pitch: Float,
                    val pauses: List<Int>,
                    val cleanText: String
                )

                val buildPrep: (com.mtts.app.util.DialogSeg) -> SegPrep = { seg ->
                    val segEngine = EngineRegistry.get(seg.engineCode) ?: engineForJob
                    val segVoice = seg.voice.ifBlank {
                        com.mtts.app.util.TtsVoicesCache.get(segEngine).firstOrNull()?.shortName ?: finalVoice
                    }
                    val volMark0 = TextPreprocessor.extractVol(seg.text)
                    val pitMark0 = TextPreprocessor.extractPitchAdjust(seg.text)
                    val segSpeed0 = (finalSpeed * seg.speed).coerceIn(0.25f, 4f)
                    // ★ 对话响度一致化：分段归一化目标只用「用户显式音量设置」
                    //   （per-voice → 全局 → 默认 1.0 = 统一基准 18000），不再回退 config 出厂音量——
                    //   各引擎 config 出厂响度差异极大（微软 2.0 / 百度 1.2），
                    //   混播时会把「出厂差异」放大成「对白比旁白/朗读小」。
                    val segUserVol = AppPrefs.getVoiceVolume(segVoice)
                        ?: AppPrefs.getGlobalVolume()
                        ?: 1f
                    val segVolume0 = (finalVolume * segUserVol * seg.volume * volMark0).coerceIn(0f, 2f)
                    val segPitch0 = (finalPitch + seg.pitch + pitMark0).coerceIn(-1f, 1f)
                    SegPrep(
                        seg = seg,
                        engine = segEngine,
                        voice = segVoice,
                        speed = segSpeed0,
                        volume = segVolume0,
                        pitch = segPitch0,
                        pauses = TextPreprocessor.extractPauses(seg.text),
                        cleanText = TextPreprocessor.stripAllMarkers(seg.text)
                    )
                }

                // 输出端：按序交付的 PCM 片段（含停顿静音）。
                // ★ 注意：LinkedBlockingQueue 不允许 null 元素，不能用 null 做结束标记。
                //   用 producerDone 标志 + 队列空 判定结束。
                val outQueue = java.util.concurrent.LinkedBlockingQueue<ByteArray>(4)
                val producerDone = java.util.concurrent.atomic.AtomicBoolean(false)
                // ★ 是否产出过「真正的语音」（不含纯停顿静音）——用于空音频保护判定
                val producedSpeech = java.util.concurrent.atomic.AtomicBoolean(false)

                // ★ 可中断投递：输出端提前 return 后，队列不再有人消费，
                //   裸 put 会让生产线程永久阻塞在满队列上（线程泄漏）。
                //   改成带超时的 offer 轮询，并在每轮检查停止/代际。
                //   返回 false 表示应结束生产。
                val putChunk: (ByteArray) -> Boolean = { bytes ->
                    var ok = true
                    while (true) {
                        if (stoppedFlag || generation != myGen || Thread.currentThread().isInterrupted) {
                            ok = false
                            break
                        }
                        if (outQueue.offer(bytes, 100, java.util.concurrent.TimeUnit.MILLISECONDS)) break
                    }
                    ok
                }

                // ── 生产者：顺序合成→后处理→入队（有界队列满时自然阻塞，与输出节奏自适应）
                val producer = java.util.concurrent.CompletableFuture.runAsync({
                    try {
                        for ((idx, seg) in dialogue.withIndex()) {
                            if (stoppedFlag || generation != myGen) break
                            if (seg.text.isBlank()) continue
                            val prep = buildPrep(seg)
                            if (prep.cleanText.isBlank()) {
                                // 纯停顿段：只投递静音（不算「有语音」）
                                var alive = true
                                for (ms in prep.pauses) if (!putChunk(silencePcm(ms))) { alive = false; break }
                                if (!alive) break
                                continue
                            }
                            val logText = prep.cleanText.replace("\\", "\\\\")
                                .replace("\"", "\\\"").replace("\r", " ").replace("\n", " ")
                            MttsLog.d(TAG, "REQ #$reqNo seg[${idx + 1}/${dialogue.size}] ${if (seg.isSpeech) "对白" else "旁白"} " +
                                    "speaker=${seg.speaker}  eng=${prep.engine.code}:${prep.voice}  " +
                                    "speed=${"%.2f".format(prep.speed)} vol=${"%.2f".format(prep.volume)} pitch=${"%.2f".format(prep.pitch)}  " +
                                    "text=\"$logText\"")
                            var segPcm = try {
                                runBlocking { prep.engine.synthesize(prep.cleanText, prep.voice, prep.speed, 1.0f, prep.pitch) }
                            } catch (ex: Exception) {
                                MttsLog.w(TAG, "REQ #$reqNo seg[${idx + 1}] ✗ 合成失败: ${ex.message}")
                                ByteArray(0)
                            }
                            if (segPcm.isEmpty() && generation == myGen && !stoppedFlag) {
                                // 首段/旁白段音色被屏蔽、引擎与音色不匹配或冷启动
                                // 首次合成为空时，不能静默跳过整句：用默认引擎音色重试。
                                MttsLog.w(TAG, "REQ #$reqNo seg[${idx + 1}] 空音频，用默认 ${engineForJob.code}:$finalVoice 重试")
                                segPcm = try {
                                    runBlocking {
                                        engineForJob.synthesize(prep.cleanText, finalVoice, prep.speed, 1.0f, prep.pitch)
                                    }
                                } catch (ex: Exception) {
                                    MttsLog.w(TAG, "REQ #$reqNo seg[${idx + 1}] ✗ 默认音色重试失败: ${ex.message}")
                                    ByteArray(0)
                                }
                            }
                            MttsLog.i(TAG, "REQ #$reqNo seg[${idx + 1}] synth bytes=${segPcm.size} " +
                                "elapsed=${android.os.SystemClock.elapsedRealtime() - reqT0}ms")
                            if (stoppedFlag || generation != myGen) break
                            if (segPcm.isEmpty()) {
                                var alive = true
                                for (ms in prep.pauses) if (!putChunk(silencePcm(ms))) { alive = false; break }
                                if (!alive) break
                                continue
                            }
                            // 统一重采样到 24kHz（系统 TTS 框架固定 24kHz / 16bit / 单声道）
                            val segRate = voiceSampleRate(prep.engine, prep.voice)
                            val unified = if (segRate == 24000) segPcm
                                          else PcmResampler.resample16BitMono(segPcm, segRate, 24000)
                            val balanced0 = PcmResampler.balanceVolume16BitMono(unified, prep.volume, maxGain = 8.0f)
                            // 段内 ⟨sfx:名⟩ 音效混入
                            val balanced = run {
                                var pcmBytes = balanced0
                                if (AppPrefs.isSfxEnabled()) {
                                    val sfxItems = TextPreprocessor.extractSfxAt(seg.text)
                                    if (sfxItems.isNotEmpty()) {
                                        var samples = ByteArrayToShorts(pcmBytes)
                                        for (item in sfxItems) {
                                            val sfx = SoundEffectManager.getSfxPcm(this@TtsService, item.name)
                                            if (sfx != null) {
                                                val at = ((samples.size - 1) * item.at - 4800).toInt()
                                                    .coerceIn(0, samples.size - 1)
                                                samples = SoundEffectManager.mixSfx(samples, at, sfx, SoundEffectManager.sfxVolume)
                                            }
                                        }
                                        pcmBytes = ShortsToBytes(samples)
                                    }
                                }
                                pcmBytes
                            }
                            if (balanced.isNotEmpty()) {
                                producedSpeech.set(true)
                                if (!putChunk(balanced)) break
                            }
                            var alive = true
                            for (ms in prep.pauses) if (!putChunk(silencePcm(ms))) { alive = false; break }
                            if (!alive) break
                        }
                    } catch (_: InterruptedException) {
                        // 输出端已退出，生产者随之结束
                    } catch (ex: Exception) {
                        MttsLog.w(TAG, "REQ #$reqNo 生产者异常结束: ${ex.message}")
                    } finally {
                        producerDone.set(true)
                    }
                }, synthPool)

                // ── 输出端：官方写法——真实 PCM 全量交给框架 callback。
                //   speak 场景框架负责播放（audioAvailable 阻塞写=天然流控），
                //   synthesizeToFile 场景框架负责写 WAV 文件（不外放）。
                //   自建 AudioTrack 旁路已取消：不再 enqueuePlay，不再自己背压。
                var producedAny = false
                var producedBytes = 0L
                val maxBuf = try { callback.maxBufferSize } catch (_: Throwable) { 8192 }
                    .coerceAtLeast(1024)
                while (true) {
                    if (generation != myGen) {
                        MttsLog.w(TAG, "REQ #$reqNo ⏹ 停止中断（剩余段跳过）")
                        producer.cancel(true)
                        // 代际已变：说明是新请求/真停止。此处不 flush，
                        // 由新请求的 cancelPendingPlayStop / onStop 统一处理。
                        return
                    }
                    // ★ 结束判定：生产者已完成 且 队列已排空
                    if (producerDone.get() && outQueue.isEmpty()) break
                    val chunk = try {
                        outQueue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        continue
                    } ?: continue
                    if (chunk.isEmpty()) continue
                    // 首次投递前给框架发个 20ms 静音，让框架的播放器正常 start
                    if (!started) {
                        if (callback.start(24000, AudioFormat.ENCODING_PCM_16BIT, 1) != TextToSpeech.SUCCESS) {
                            MttsLog.w(TAG, "REQ #$reqNo ✗ callback.start 失败")
                            bgmHadError = true
                            producer.cancel(true)
                            return
                        }
                        started = true
                        try {
                            val sil = silencePcm(20)
                            callback.audioAvailable(sil, 0, sil.size)
                            totalBytes += sil.size
                        } catch (_: Throwable) {
                        }
                    }
                    if (!producedAny) {
                        MttsLog.i(TAG, "REQ #$reqNo first-pcm bytes=${chunk.size} " +
                            "elapsed=${android.os.SystemClock.elapsedRealtime() - reqT0}ms")
                    }
                    // ★ zv-fix91：BGM 已是独立音轨（BgmPlayer），语音流不再混音，
                    //   直接把引擎 PCM 交给框架——省掉每块的 ShortArray 混算。
                    // ★ 官方写法：真实音频全部交给框架（不 enqueuePlay / 不自建播放）
                    var off = 0
                    while (off < chunk.size) {
                        val n = minOf(maxBuf, chunk.size - off)
                        val ret = try {
                            callback.audioAvailable(chunk, off, n)
                        } catch (t: Throwable) {
                            MttsLog.w(TAG, "REQ #$reqNo audioAvailable 异常: ${t.message}")
                            TextToSpeech.ERROR
                        }
                        if (ret != TextToSpeech.SUCCESS) {
                            MttsLog.w(TAG, "REQ #$reqNo ✗ 框架拒收音频（offset=$off），停止输出")
                            producer.cancel(true)
                            return
                        }
                        off += n
                    }
                    producedAny = true
                    producedBytes += chunk.size
                }
                if (producedAny) hasSpeechAudio = true
                if (generation != myGen || stoppedFlag) {
                    MttsLog.w(TAG, "REQ #$reqNo ⏹ 请求结束前已停止，不报告正常完成")
                    return
                }
                if (!hasSpeechAudio) {
                    // ★ 空音频（如省略号→逗号后仍可能产出静音）：不当错误处理，
                    //   不停 BGM，不调 callback.error()（否则外部 App 会重发请求导致死循环）。
                    //   正常 done 让外部 App 翻页继续下一句。
                    // ★★ 防回环静默：断网/引擎故障时每句都空 → done → 外部 App 翻页 → 又空 →
                    //   又 done …… 整本书被无声快速翻完。连续 ≥3 句空音频改报 error 让外部 App 停止。
                    consecutiveEmptyReqs++
                    MttsLog.w(TAG, "REQ #$reqNo ✗ 未输出任何语音 → 静默完成，不停 BGM (连续空=$consecutiveEmptyReqs)")
                    if (!started) {
                        if (callback.start(24000, AudioFormat.ENCODING_PCM_16BIT, 1) != TextToSpeech.SUCCESS) {
                            return
                        }
                        started = true
                    }
                    if (consecutiveEmptyReqs >= 3) {
                        MttsLog.e(TAG, "REQ #$reqNo ✗✗ 连续 $consecutiveEmptyReqs 句空音频，疑似引擎故障 → 上报 error")
                        consecutiveEmptyReqs = 0
                        bgmHadError = true
                        callback.error()
                        return
                    }
                    callback.done()
                    return
                }
                consecutiveEmptyReqs = 0
                MttsLog.i(TAG, "REQ #$reqNo done  bytes=$producedBytes  " +
                        "dur=${producedBytes * 1000L / (24000 * 2L)}ms  voice=${engineForJob.code}:$finalVoice")
                // ★ zv-fix91：正常完成后 BGM 保持播放（独立音轨完全跟随 TTS，
                //   句间空隙/翻页间隙不断），由 onStop()/onDestroy() 暂停。
                //   ★ zv-fix98：但部分客户端（输入法/阅读器）说完话从不调 onStop，
                //   BGM 会永远播下去 → 恢复空闲兜底（30s，新请求到来即取消；
                //   翻页间隙远小于 30s，不会复发「断句」老问题）。
                scheduleBgmIdleWatchdog()
                if (isPreview) {
                    GetSampleTextActivity.clearPreview()
                }
// ★ 官方写法：不做自建背压，done 由框架流控自然到达（audioAvailable
                //   在 speak 场景会阻塞到播放消费完，天然节流；文件场景写完即回）。
                callback.done()
                MttsLog.i(TAG, "REQ #$reqNo done→框架已返回（真实音频已全量交框架）bytes=$producedBytes")
            } catch (e: Exception) {
                // ★ RejectedExecutionException（synthPool 已 terminated，onDestroy 后外部 App 仍在发请求）
                //   不当异常处理——不停 BGM，不调 callback.error()，直接静默退出
if (e is java.util.concurrent.RejectedExecutionException) {
                    MttsLog.w(TAG, "REQ #$reqNo ⏹ 合成线程池已关闭，静默丢弃 [$rawText]")
                    try { if (started) callback.done() } catch (_: Throwable) {}
                    return
                }

                MttsLog.e(TAG, "REQ #$reqNo ✗ 异常终止: ${e.message ?: "exception"} [$rawText]", e)
                bgmHadError = true
                try {
                    // ★ 已 start 过就不能再 start（会异常）；直接 done 收尾
                    if (started) {
                        callback.done()
                    } else if (callback.start(24000, AudioFormat.ENCODING_PCM_16BIT, 1) == TextToSpeech.SUCCESS) {
                        callback.error()
                    }
                } catch (_: Throwable) {}
        } finally {
            // 合成完成/异常/停止后立即释放锁；异常与无语音路径的 BGM 在此收尾。
            if (bgmHadError) stopBgmPlayer(myGen)
            releaseLocks(myGen)
        }
    }

    override fun onStop() {
        // ★ zv-fix98i：STOP 日志附带最近一次请求的调用方（onStop 无法直接拿到 caller，
        //   用 lastCaller 归属；间隔 >5s 视为归属不可靠，标注 ?）
        val elapsed = android.os.SystemClock.elapsedRealtime() - lastRequestAt
        val who = if (elapsed <= 5_000L) lastCaller else "$lastCaller?"
        MttsLog.i(TAG, "STOP 收到外部停止（caller=$who）→ 代际递增 + 延时停播放（给翻页留接续窗口）")
        synchronized(requestStateLock) {
            stoppedFlag = true
            userStopped = true
            lastStopTime = android.os.SystemClock.elapsedRealtime()
            generation++
            stopBgmPlayer()
            releaseLocks()
            // ★ 不再 shutdownNow 合成线程池：
            //   阅读器翻页常见时序是 recv(#N) → stop() → start(#N)，
            //   若此处关池，#N 在入口重建之后才提交任务 → RejectedExecutionException
            //   → 请求被静默丢弃 → 阅读器等超时 → 报「TTS 引擎不可用」。
            //   停止语义由 stoppedFlag + generation++ 完整承担（旧请求在段边界自行退出），
            //   池本身是常驻守护线程，服务整个生命周期内保留即可。
        }
        // ★ zv-fix87：官方写法下没有自建 AudioTrack，停止语义完全由
        //   stoppedFlag + generation++ 承担（框架自身会停掉它的播放器/WAV）。
    }
}
