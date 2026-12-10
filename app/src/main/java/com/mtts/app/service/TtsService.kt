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

    // ══════════════════════════════════════════════════════════════════════════
    // ★★ 自建播放管线 —— 让 callback.done() 立即返回（翻页停顿的真正解法）
    //
    //  根因：框架的 PlaybackSynthesisCallback.audioAvailable() 是**阻塞写**。
    //        音频写进框架 AudioTrack，缓冲一满就阻塞，直到这段被播放消费。
    //        因此 onSynthesizeText 写完最后一块的时刻 ≈ 整句快播完的时刻，
    //        callback.done() 被必然推迟到句尾；阅读器等 done 才翻页 → 页间空洞。
    //
    //  日志实证（REQ #4）：三段音频 1.05s 全部合成完（12:34:54.241），
    //        done 却到 12:35:06.932 才发出，晚 12.7s ≈ 整句播放时长(13.5s)。
    //
    //  对策：音频不再交给框架播放，攒进本服务的 AudioTrack 连续播放；
    //        框架只被告知「这句已合成完毕」（write 20ms 静音 + done 立刻返回）。
    //        阅读器立刻翻页并送来下一句，而上一句的声音还在我们的队列里播
    //        → 翻页无缝，且下一句合成与上一句播放并行。
    // ══════════════════════════════════════════════════════════════════════════
    private val playQueue = java.util.concurrent.LinkedBlockingQueue<ByteArray>(128)
    private val playLock = Any()
    @Volatile private var playGeneration = 0

    /**
     * 已入队但尚未播放的字节数（播放背压用）。
     *
     * ★ 为什么需要它：本服务在合成完就立即 callback.done()，阅读器收到即翻页。
     *   没有背压时，阅读器会以「合成速度」而不是「播放速度」翻页 ——
     *   实测 11 秒内连发 24 个请求（REQ #15→#38），每句真实音频 2~6 秒，
     *   几十秒音频全堆在 playQueue 里，表现为「无限申请下一句」。
     */
    @Volatile private var pendingPlayBytes: Long = 0

    /**
     * 已写入 AudioTrack 的总字节数（累计，单调递增）。
     *
     * ★ 与 [headBase] 配合计算「已写未播」：
     *   未播字节 = writtenBytes − (playbackHeadPosition 相对基线的增量)
     */
    @Volatile private var writtenBytes: Long = 0

    /**
     * 累计「已入队」的字节数（含仍压在 [playQueue] 里、播放线程还没取走的部分）。
     *
     * ★★ 这是背压的正确分子。
     *
     * 只统计 [writtenBytes] 是错的：请求在 `done()` 前调用背压时，本句音频
     * 大概率还堆在 playQueue 里没被播放线程写出，此时 writtenBytes 仍为 0，
     * backlogPlayMs() 会误判「毫无积压」并立即放行 —— 背压彻底失效，
     * 表现为「第一句还没读完就翻到下一页」。
     *
     * 用「已入队 − 已播」才能覆盖 queue + AudioTrack 缓冲的全部待播音频。
     */
    @Volatile private var enqueuedBytes: Long = 0

    /**
     * 播放头基线（帧）。
     *
     * AudioTrack 在 flush / 重建后 playbackHeadPosition 会回到 0，
     * 而 [writtenBytes] 是累计值。若不对齐，会算出「未播 = 全部历史写入量」，
     * 背压就会永远卡住。每次 flush / 重建时把基线设为当时的播放头位置。
     */
    @Volatile private var headBaseFrames: Long = 0

    private var audioTrack: android.media.AudioTrack? = null
    private var playThread: Thread? = null
    @Volatile private var playRunning = false
    private val playHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var pendingPlayStop: Runnable? = null

    /** 惰性创建并复用 AudioTrack（24kHz/16bit/单声道，MODE_STREAM 连续播放） */
    private fun ensureAudioTrack(): android.media.AudioTrack? {
        audioTrack?.let {
            if (it.state == android.media.AudioTrack.STATE_INITIALIZED) {
                // ★ 关键修复：scheduleStopPlayback → stopPlaybackNow() 会把 Track pause 掉。
                //   之后复用同一个 Track 时如果不恢复播放，playbackHeadPosition 永远不动，
                //   积压量恒定不降 —— 背压会立刻放弃（护栏①），done 秒回，
                //   阅读器立刻翻页，表现为「第一句还没读完就跑到下一页」。
                if (it.playState != android.media.AudioTrack.PLAYSTATE_PLAYING) {
                    try {
                        it.play()
                        MttsLog.d(TAG, "AudioTrack 复用：从暂停态恢复播放")
                    } catch (_: Throwable) {
                    }
                }
                return it
            }
        }
        return try {
            val minBuf = android.media.AudioTrack.getMinBufferSize(
                24000,
                android.media.AudioFormat.CHANNEL_OUT_MONO,
                android.media.AudioFormat.ENCODING_PCM_16BIT
            )
            val bufBytes = if (minBuf > 0) maxOf(minBuf * 2, 24000 * 2) else 24000 * 2 * 2
            val track = android.media.AudioTrack.Builder()
                .setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    android.media.AudioFormat.Builder()
                        .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(24000)
                        .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(android.media.AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bufBytes)
                .build()
            track.play()
            audioTrack = track
            // 新建的 AudioTrack 播放头从 0 开始，重置计数基线（否则未播量会被算错）
            resetPlayCounters()
            track
        } catch (t: Throwable) {
            MttsLog.e(TAG, "AudioTrack 创建失败: ${t.message}")
            null
        }
    }

    /** 启动常驻播放线程（跨请求持续存活，保证句与句之间不断流） */
    private fun ensurePlayThread() {
        synchronized(playLock) {
            if (playThread?.isAlive == true) return
            playRunning = true
            val t = Thread({
                MttsLog.d(TAG, "播放线程启动")
                while (playRunning) {
                    val chunk = try {
                        playQueue.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        null
                    } ?: continue
                    if (chunk.isEmpty()) continue
                    // 代际快照：stopPlaybackNow 会递增 playGeneration 并清队列
                    val gen = playGeneration
                    val track = ensureAudioTrack()
                    if (track == null) {
                        playQueue.clear()
                        continue
                    }
                    var off = 0
                    while (off < chunk.size && playRunning && gen == playGeneration) {
                        val n = try {
                            track.write(chunk, off, chunk.size - off)
                        } catch (t2: Throwable) {
                            MttsLog.w(TAG, "AudioTrack.write 异常: ${t2.message}")
                            -1
                        }
                        if (n <= 0) break
                        off += n
                        writtenBytes += n
                        // ★ 关键：不能在这里把 pendingPlayBytes 扣掉。
                        //   write() 成功只代表数据进了 AudioTrack 的缓冲，还没播出去。
                        //   缓冲能吞下好几秒音频，若在这里扣除，pendingPlayBytes 会立刻归零，
                        //   背压形同虚设（表现为阅读器仍然抢先合成 2 句左右）。
                        //   真实进度由 awaitPlayBackpressure 里的 playbackHeadPosition 计算。
                    }
                }
                MttsLog.d(TAG, "播放线程退出")
            }, "mtts-playback").apply { isDaemon = true }
            playThread = t
            t.start()
        }
    }

    /** 投递一段 PCM 到播放队列 */
    private fun enqueuePlay(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        ensurePlayThread()
        pendingPlayBytes += pcm.size
        enqueuedBytes += pcm.size
        if (!playQueue.offer(pcm)) {
            // 极端情况（队列满）：丢最旧的保实时，避免内存膨胀
            val dropped = playQueue.poll()
            if (dropped != null) {
                pendingPlayBytes = (pendingPlayBytes - dropped.size).coerceAtLeast(0L)
                // 丢弃的块同样要从「已入队」里扣掉，否则积压会永久虚高
                enqueuedBytes = (enqueuedBytes - dropped.size).coerceAtLeast(0L)
            }
            playQueue.offer(pcm)
        }
    }

    /** 取消「延时停止」——新请求到达说明不是真停止，继续无缝播放 */
    private fun cancelPendingPlayStop() {
        pendingPlayStop?.let { playHandler.removeCallbacks(it) }
        pendingPlayStop = null
    }

    /**
     * 延时停止播放。
     *
     * 不立即掐断的原因：部分阅读器翻页时会先 stop() 再 speak() 下一页，
     * 若 stop 即 flush，翻页处必然断一次。给一个短窗口，
     * 期间来了新请求就取消停止、接着播；真停止则窗口后 flush。
     */
    private fun scheduleStopPlayback(delayMs: Long = 400L) {
        cancelPendingPlayStop()
        val r = Runnable { stopPlaybackNow() }
        pendingPlayStop = r
        playHandler.postDelayed(r, delayMs)
    }

    /**
     * 等「已写入 AudioTrack 但还没播出去」的音频，缩到 [PLAY_AHEAD_MS] 以内。
     *
     * ★ 为什么用 playbackHeadPosition 而不是自己累加：
     *   AudioTrack.write() 只要能写就返回成功，数据会堆在播放缓冲里。
     *   缓冲通常能装 1~2 秒，加上 write 很快，如果按「写入即消耗」统计，
     *   积压值会立刻归零 —— 背压完全失效，阅读器仍然会抢跑两三句。
     *
     *   真正代表播放进度的是 playbackHeadPosition（已经播了多少帧）。
     *   未播量 = 已写入总帧数 - 已播帧数。
     *
     * @param myGen 本请求的代际快照，代际变化（新 stop/新请求）立即退出
     */
    private fun awaitPlayBackpressure(myGen: Int, reqNo: Int) {
        var waited = false
        val t0 = System.currentTimeMillis()
        var lastLogged = 0L
        var lastHead = -1L
        var stalledSince = 0L
        // ★ 诊断日志：每次进来都记录当时的积压，便于确认背压真的在工作
        MttsLog.d(TAG, "REQ #$reqNo 背压检查 未播=${backlogPlayMs()}ms 阈值=${PLAY_AHEAD_MS}ms " +
            "已入队=${enqueuedBytes / 2}帧 播放头=${audioTrack?.playbackHeadPosition ?: -1}")
        while (true) {
            if (generation != myGen || stoppedFlag) return
            val track = audioTrack
            if (track == null) return
            // ★ 护栏一：AudioTrack 处于暂停/未播放状态时播放头不会前进，
            //   继续等就是死循环。这种情况只可能出现在「已停止」的路径上，
            //   交给生成代际判断，这里直接放行即可。
            if (track.playState != android.media.AudioTrack.PLAYSTATE_PLAYING) return
            val backlogMs = backlogPlayMs()
            if (backlogMs <= PLAY_AHEAD_MS) break
            // ★ 护栏：播放头停滞（2 秒没有前进）说明播放链路已停摆，
            //   不能拿它当节流依据，直接放行。
            //
            //   ⚠️ 这是唯一的提前放行条件，且它只在「播放真的不动了」时触发。
            //   正常播放时播放头持续推进，此处永远不会触发，因此本函数
            //   会老老实实等到本句播完 —— 即「读完再请求下一句」。
            val head = try { track.playbackHeadPosition.toLong() } catch (_: Throwable) { -1L }
            if (head != lastHead) {
                lastHead = head
                stalledSince = 0L
            } else {
                val nowMs = System.currentTimeMillis()
                if (stalledSince == 0L) stalledSince = nowMs
                else if (nowMs - stalledSince > 2_000L) {
                    MttsLog.w(TAG, "REQ #$reqNo 背压放弃：播放头停滞 2s，未播=${backlogMs}ms")
                    return
                }
            }
            if (!waited) {
                waited = true
                MttsLog.d(TAG, "REQ #$reqNo 播放背压：未播 ${backlogMs}ms > ${PLAY_AHEAD_MS}ms，等播放消化")
            }
            // 积压很大时拉长轮询间隔，避免空转耗电
            val sleepMs = if (backlogMs > 3_000L) 50L else 20L
            try {
                Thread.sleep(sleepMs)
            } catch (_: InterruptedException) {
                return
            }
            val now = System.currentTimeMillis()
            if (now - lastLogged > 5_000) {
                lastLogged = now
                MttsLog.d(TAG, "REQ #$reqNo 背压等待中 未播=${backlogPlayMs()}ms")
            }
        }
        if (waited) {
            MttsLog.d(TAG, "REQ #$reqNo 背压解除 等了 ${System.currentTimeMillis() - t0}ms " +
                "未播=${backlogPlayMs()}ms")
        }
    }

    /**
     * 当前还有多少毫秒音频「已交给 AudioTrack 但尚未播出」。
     *
     * = 已写入总帧数 − playbackHeadPosition（已播帧数）
     * AudioTrack 被 flush/重建时归零。
     */
    private fun backlogPlayMs(): Long {
        val track = audioTrack ?: return 0L
        // ★★ 用「累计入队」而非「累计写入」作为分子：
        //   调用点是在 done() 之前，此时本句音频可能还压在 playQueue 里没被
        //   播放线程写出，writtenBytes 为 0 → 会误判「无积压」而直接放行。
        val queued = enqueuedBytes
        if (queued <= 0) return 0L
        val headFrames = try {
            track.playbackHeadPosition.toLong().coerceAtLeast(0L)
        } catch (_: Throwable) {
            return 0L
        }
        // 相对基线的已播帧数（AudioTrack flush 后播放头归零，基线负责对齐）
        val playedFrames = (headFrames - headBaseFrames).coerceAtLeast(0L)
        val queuedFrames = queued / 2  // 16bit 单声道
        val remainFrames = (queuedFrames - playedFrames).coerceAtLeast(0L)
        return remainFrames * 1000L / 24000L
    }

    /** 播放头与新写入量的对齐点（flush / 重建 AudioTrack 后调用） */
    private fun resetPlayCounters() {
        try {
            headBaseFrames = audioTrack?.playbackHeadPosition?.toLong()?.coerceAtLeast(0L) ?: 0L
        } catch (_: Throwable) {
            headBaseFrames = 0L
        }
        writtenBytes = 0L
        pendingPlayBytes = 0L
        // ★ 队列已清空/播放头已归零，累计入队量必须同步归零，
        //   否则 flush 后 backlog 会算成「全部历史」→ 背压永久卡住。
        enqueuedBytes = 0L
    }

    /** 立即停止播放并清空队列 */
    private fun stopPlaybackNow() {
        synchronized(playLock) {
            playGeneration++
            playQueue.clear()
            try {
                audioTrack?.pause()
                audioTrack?.flush()
            } catch (_: Throwable) {
            }
            // flush 后播放头归零，必须重设基线，否则未播量会算成历史总量
            resetPlayCounters()
        }
    }

    /** 彻底释放播放资源（onDestroy 用） */
    private fun releasePlayback() {
        cancelPendingPlayStop()
        synchronized(playLock) {
            playGeneration++
            playQueue.clear()
            playRunning = false
            playThread?.interrupt()
            playThread = null
            try {
                audioTrack?.pause()
                audioTrack?.flush()
                audioTrack?.release()
            } catch (_: Throwable) {
            }
            audioTrack = null
            resetPlayCounters()
        }
    }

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

    // ★ 外部参数自适应锚点（用户规则：首次收到的值=基准 1x，之后按相对变化调整）
    //   不猜外部语义（200/0.5/100 一律首次锚定为基准=1x），外部怎么调我们按 当前值/基准 跟着调
    @Volatile private var extRateBase = 0f
    @Volatile private var extVolBase = 0f
    @Volatile private var extPitchBase = 0f
    private val paramBaseLock = Any()

    /** 首次收到外部参数时锚定基准（并发安全，只锚一次） */
    private fun anchorExternalParams(rate: Float, vol: Float, pitch: Float) {
        synchronized(paramBaseLock) {
            if (extRateBase <= 0f && rate > 0f) extRateBase = rate
            if (extVolBase <= 0f && vol > 0f) extVolBase = vol
            if (extPitchBase <= 0f && pitch > 0f) extPitchBase = pitch
        }
    }

    // ★ BGM：独立 MediaPlayer（与语音 PCM 管线解耦，系统混音器并行输出）。
    //   原逐句 PCM 混入方案会在首段混音时同步整首解码（44.1kHz 源可拖 18 秒+），
    //   直接卡死输出线程 → 外部调用第一句长时间无声。
    @Volatile
    private var bgmPlayer: android.media.MediaPlayer? = null
    @Volatile
    private var bgmPlayerPath: String? = null
    private val bgmLock = Any()
    private var bgmPlayerGeneration = -1

    // ★ BGM 空闲自动停止（根治"试听后 BGM 延迟关闭 / 外部朗读停发请求 BGM 不关"）：
    //   不依赖 onStop()/GET_SAMPLE_TEXT 标志位（都可能不来/失效）。
    //   每次合成请求完成时重置定时器；若超过 BGM_IDLE_TIMEOUT_MS 无新请求 → 自动停 BGM。
    //   外部阅读器跨句朗读间隔通常 <3s，翻页连续；5s 空闲阈值足以区分"跨句"与"朗读结束"。
    private val bgmIdleTimer = java.util.Timer("mtts-bgm-idle", true)
    @Volatile
    private var bgmIdleTask: java.util.TimerTask? = null

    /** 重置 BGM 空闲定时器（每次合成请求完成时调用）：N 秒内无新请求则自动停 BGM。 */
    private fun restartBgmIdleTimer(requestGeneration: Int, preview: Boolean) {
        synchronized(bgmLock) {
            bgmIdleTask?.cancel()
            bgmIdleTask = null
            // 只有 BGM 在播才需要兜底定时器；没播就不用
            if (bgmPlayer == null) return
        }
        bgmIdleTask = object : java.util.TimerTask() {
            override fun run() {
                MttsLog.i(TAG, "BGM 空闲超时（" + BGM_IDLE_TIMEOUT_MS / 1000 + "s 无新请求）→ 自动停止" +
                        if (preview) "（系统试听场景）" else "（外部朗读结束）")
                stopBgmPlayer(requestGeneration)
            }
        }
        try {
            bgmIdleTimer.schedule(bgmIdleTask, BGM_IDLE_TIMEOUT_MS)
        } catch (_: Throwable) {}
    }

    /** 取消 BGM 空闲定时器（onStop/onDestroy/stopBgmPlayer 时调用，避免定时器残留） */
    private fun cancelBgmIdleTimer() {
        synchronized(bgmLock) {
            bgmIdleTask?.cancel()
            bgmIdleTask = null
        }
    }

    /** 启动独立 BGM；准备过程不持锁，代际校验阻止 onStop 后迟到的播放器启动。 */
    private fun startBgmPlayer(requestGeneration: Int) {
        if (generation != requestGeneration) return
        // ★ 用户已停止时不重启 BGM（防止 onDestroy/onStop 后外部 App 又 speak() 导致 BGM 复活）
        if (userStopped) return
        if (!AppPrefs.isBgmEnabled()) { stopBgmPlayer(requestGeneration); return }
        val path = AppPrefs.getBgmPath()
        if (path.isBlank()) { stopBgmPlayer(requestGeneration); return }
        val vol = AppPrefs.getBgmVolume()

        // 同一文件复用并同步音量；路径变化时先摘除旧播放器，再在锁外准备新实例。
        var oldPlayer: android.media.MediaPlayer? = null
        synchronized(bgmLock) {
            if (generation != requestGeneration) return
            val current = bgmPlayer
            if (current != null && bgmPlayerPath == path) {
                try {
                    current.setVolume(vol, vol)
                    return
                } catch (t: Throwable) {
                    MttsLog.w(TAG, "bgm player volume update failed: ${t.message}")
                }
            }
            oldPlayer = bgmPlayer
            bgmPlayer = null
            bgmPlayerPath = null
            bgmPlayerGeneration = -1
        }
        releaseBgmPlayer(oldPlayer)

        var candidate: android.media.MediaPlayer? = null
        try {
            val mp = android.media.MediaPlayer()
            candidate = mp
            mp.setDataSource(path)
            mp.setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            mp.isLooping = true
            mp.setVolume(vol, vol)
            mp.prepare()
            val installed = synchronized(bgmLock) {
                if (generation != requestGeneration) {
                    false
                } else {
                    mp.start()
                    bgmPlayer = mp
                    bgmPlayerPath = path
                    bgmPlayerGeneration = requestGeneration
                    true
                }
            }
            if (!installed) {
                try { mp.release() } catch (_: Throwable) {}
                candidate = null
                return
            }
            candidate = null // ownership transferred to bgmPlayer
            MttsLog.d(TAG, "bgm player start $path")
        } catch (t: Throwable) {
            MttsLog.e(TAG, "bgm player failed: ${t.message}")
            try { candidate?.release() } catch (_: Throwable) {}
        }
    }

    /** 停止并释放独立 BGM；请求收尾只可停止自己这一代启动的播放器。 */
    private fun stopBgmPlayer(requestGeneration: Int? = null) {
        val mp = synchronized(bgmLock) {
            if (requestGeneration != null && bgmPlayerGeneration != requestGeneration) return
            val current = bgmPlayer
            bgmPlayer = null
            bgmPlayerPath = null
            bgmPlayerGeneration = -1
            current
        }
        releaseBgmPlayer(mp)
    }

    private fun releaseBgmPlayer(mp: android.media.MediaPlayer?) {
        if (mp == null) return
        try { mp.stop() } catch (_: Throwable) {}
        try { mp.release() } catch (_: Throwable) {}
        MttsLog.d(TAG, "bgm player stop")
    }

    companion object {
        private const val CHANNEL_ID = "mtts_tts_service"
        private const val NOTIF_ID = 0x54445453 // 'TDTS'
        // 前台服务类型：媒体播放（合成输出被当作媒体播放）
        private const val FGS_TYPE_MEDIA_PLAYBACK =
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        // ★ WakeLock 超时 5 分钟（单次合成最多几十秒，5 分钟足够兜底；旧值 20 分钟过长）
        private const val WAKE_LOCK_TIMEOUT_MS = 300_000L

        // ★ BGM 空闲自动停止阈值：最后一次合成完成后等待这么久，仍无新请求 → 自动停 BGM。
        //   外部阅读器跨句朗读间隔通常 <3s（翻页连续）；5s 足以区分"跨句"与"朗读结束"。
        //   onStop() 正常路径会立即停 BGM，此阈值只兜底"阅读器停发请求但未调 onStop()"的场景。
        private const val BGM_IDLE_TIMEOUT_MS = 5_000L

        /**
         * 播放预读窗口（毫秒）—— 即「提前多久去申请下一句」。
         *
         * 语义：`done()` 会在「待播音频 ≤ 本值」时返回，而不是等整句播完。
         * 这样阅读器会在当前句播完前几百毫秒就发来下一句请求，
         * 下一句的合成（几百毫秒到几秒）正好被这段窗口吸收，句间不断流。
         *
         * 取值权衡：
         *   - 0    → 严格「读完再请求下一句」，句间必然出现合成空档
         *   - 500  → 提前半秒，刚好够覆盖合成耗时，又不足以让页码跑到声音前面
         *   - 1500 → 实测会提前一句多，用户能听出音画不同步
         *
         * ★ 注意：这里的「待播音频」统计的是「已入队（含 playQueue 中未写出的）
         *   − 已播帧数」，不是「已写入 AudioTrack」的量。后者在 done() 时刻
         *   通常还是 0，会导致本窗口形同虚设。
         */
        private const val PLAY_AHEAD_MS = 250L

        /**
         * 单次背压等待的硬上限。
         *
         * @deprecated 已不再使用。实时（读完再请求下一句）模式下不能有硬上限，
         *   否则长句会在播完之前被放行，导致页码跑到声音前面。
         *   防死循环改由「播放头停滞 2s」这一条件负责。
         */
        @Deprecated("实时模式下不再使用")
        private const val PLAY_BACKPRESSURE_MAX_MS = 3_000L

        // ★ BGM 复活修复：跨实例持久化停止标志。
        //   onDestroy 后服务被重建，实例变量丢失 → 新实例 userStopped=false → BGM 复活。
        //   放 companion object 里，新旧实例共享同一份标志。
        @Volatile
        private var userStopped = false
        @Volatile
        private var lastStopTime = 0L
    }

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
            cancelBgmIdleTimer()
            stopBgmPlayer()
            releaseLocks()
            synthPool.shutdownNow()
        }
        releasePlayback()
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
        // ★ 新请求到达：取消上一次 done 之后挂上的「延时停止」，接着无缝播放
                cancelPendingPlayStop()
                if (generation == myGen) stoppedFlag = false
        var started = false
        var hasSpeechAudio = false
        var bgmHadError = false
            // ★ 每个请求分配唯一序号 #N，贯穿本章内所有日志，便于按请求追踪生命周期
            val reqNo = reqCounter.incrementAndGet()
            // ★ 音效：同步最新配置到 SoundEffectManager（BGM/音效开关、音量、注册表）
            SoundEffectManager.bgmEnabled = AppPrefs.isBgmEnabled()
            SoundEffectManager.bgmPath = AppPrefs.getBgmPath()
            SoundEffectManager.bgmVolume = AppPrefs.getBgmVolume()
            SoundEffectManager.sfxEnabled = AppPrefs.isSfxEnabled()
            SoundEffectManager.sfxVolume = AppPrefs.getSfxVolume()
            SoundEffectManager.sfxMap = AppPrefs.loadSfxMap().toMap()
            try {
                // ★ 发热修复：按需获取 WakeLock，合成完即释放，不长期占锁
                acquireLocks(myGen)
                // ★ BGM：prepare 在后台队列线程做；代际失效时不会在 onStop 后迟到启动。
                startBgmPlayer(myGen)
                // ★ 新请求开始：取消上一请求留下的空闲定时器（避免上个请求完成时设置的
                //   5s 定时器在本次请求合成中途触发，误停 BGM）；本次完成后会重新设置。
                cancelBgmIdleTimer()
                // ★ 延时路由 + 预处理全部移到工作线程（框架线程已立即返回，不再阻塞）
                // ★ 外部参数自适应（用户规则：不猜语义，锚定基准后按相对变化跟随）
                //   首条规则：无论外部初始参数是什么（200/0.5/100/…），首次收到的值 = 基准 1x，正常输出；
                //   外部之后有调整 → 我们按 当前值/基准 跟着调（语速/音量/音调三条都如此）。
                anchorExternalParams(rate.toFloat(), volumeRaw, pitchRaw.toFloat())
                // 语速：纯比值（首次任意值=1x；之后按相对比例走）
                val speed = if (useExternal && extRateBase > 0f)
                                (rate / extRateBase).coerceIn(0.25f, 4f)
                            else (rate / 100f).coerceIn(0.25f, 4f)
                // 音量：同样纯比值（首次任意值=1x 基准；外部调到 1.5x 我们就 1.5x）
                //   100 分制与 0..1 float 制都兼容（比值与单位无关）
                val volume = if (useExternal && extVolBase > 0f && volumeRaw > 0f)
                                (volumeRaw / extVolBase).coerceIn(0f, 2f)
                            else {
                                val volumeNorm = if (volumeRaw > 1.5f) volumeRaw / 100f else volumeRaw
                                if (volumeNorm <= 0f) 1f else volumeNorm.coerceIn(0f, 2f)
                            }
                // 音调：同样锚定 -> 倍率（首次=0 基准；外部调到 1.2x → +0.2）
                val pitch = if (useExternal && extPitchBase > 0f)
                                ((pitchRaw / extPitchBase) - 1f).coerceIn(-1f, 1f)
                            else ((pitchRaw - 100) / 100f).coerceIn(-1f, 1f)
                val appSpeed = AppPrefs.getGlobalSpeed() ?: 1f
                val appPitch = AppPrefs.getGlobalPitch() ?: 0f
                val appVolume = AppPrefs.getGlobalVolume() ?: 1f
                val finalSpeed = if (useExternal) speed else appSpeed.coerceIn(0.25f, 4f)
                val finalPitch = if (useExternal) pitch else appPitch.coerceIn(-1f, 1f)
                // ★ 补齐全局音量：与语速/音调对称，使用外部开关关闭时改用本 app 全局音量
                val finalVolume = if (useExternal) volume else appVolume.coerceIn(0f, 2f)

                // 多引擎路由（走音色缓存）
                val rawVoice = if (rawVoiceName.isNotBlank()) rawVoiceName
                    else com.mtts.app.util.TtsVoicesCache.get(
                        engines.firstOrNull { it.code == "microsoft" } ?: engines.first()
                    ).firstOrNull()?.shortName ?: "zh-CN-YunxiNeural"
                val (engine, voiceName) = resolveVoice(rawVoice)
                val targetEngine = engine ?: engines.firstOrNull { it.code == "microsoft" }
                    ?: engines.firstOrNull()
                if (targetEngine == null) {
                    MttsLog.w(TAG, "REQ #$reqNo ✗ 无可用引擎")
                    bgmHadError = true
                    if (callback.start(24000, AudioFormat.ENCODING_PCM_16BIT, 1) == TextToSpeech.SUCCESS) callback.error()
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
                }, engineForJob.code, finalVoice)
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
                            val segPcm = try {
                                runBlocking { prep.engine.synthesize(prep.cleanText, prep.voice, prep.speed, 1.0f, prep.pitch) }
                            } catch (ex: Exception) {
                                MttsLog.w(TAG, "REQ #$reqNo seg[${idx + 1}] ✗ 合成失败跳过: ${ex.message}")
                                ByteArray(0)
                            }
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

                // ── 输出端：把 PCM 投给自己的 AudioTrack 播放链路，并让框架立刻收尾
                //   ★ 关键：不调用 callback.audioAvailable 播放真实音频，
                //     只给框架一小段静音占位（保证 start/done 时序合法），
                //     这样 done() 在本请求合成完就返回，阅读器立即翻页。
                var producedAny = false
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
                    enqueuePlay(chunk)
                    producedAny = true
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
                MttsLog.i(TAG, "REQ #$reqNo done  bytes=$totalBytes  " +
                        "dur=${totalBytes * 1000L / (24000 * 2L)}ms  voice=${engineForJob.code}:$finalVoice")
                // 正常完成后 BGM 保持播放（外部朗读每句一次请求，跨句必须连续）；
                // 由 onStop() 或异常/无语音路径（finally 的 bgmHadError）负责停止。
                // ★ BGM 空闲自动停止兜底：每次请求完成都重置空闲定时器，
                //   超过 BGM_IDLE_TIMEOUT_MS 仍无新请求 → 自动停 BGM。
                //   覆盖三类场景：
                //   ① 系统试听（GET_SAMPLE_TEXT 只触发一次，后续多次试听不再有标志位）→ 试听间隙/结束自动停
                //   ② 外部阅读器停发请求但未调 onStop() → 不再无限播到 onDestroy
                //   ③ onStop() 正常路径仍立即停（见 onStop），定时器只是兜底
                if (isPreview) {
                    MttsLog.d(TAG, "REQ #$reqNo 系统试听 → 重置空闲定时器（${BGM_IDLE_TIMEOUT_MS / 1000}s 后自动停）")
                    GetSampleTextActivity.clearPreview()
                }
                restartBgmIdleTimer(myGen, isPreview)
                // ★★ 播放节流：等播放队列消化到预读窗口以内，再回报 done。
                //
                //   为什么必须放在 done() 之前：
                //   外部阅读器是「收到 done 就翻页」的。若 done 立刻返回，页码就按
                //   合成速度往前跳，而声音按播放速度走 —— 表现为「第一句还没读完
                //   已经跑到下一页」。所以 done 的时机必须被播放进度约束住。
                //
                //   为什么现在不会变成「无限加载」：
                //   旧实现是 while(true) 且只认播放头，而 scheduleStopPlayback 的
                //   400ms 延时停止会 pause() AudioTrack，播放头随即冻结，
                //   积压值永远降不下来 → 循环永不出 → done 永不返回 →
                //   阅读器超时重发 → 请求风暴。
                //   现在 awaitPlayBackpressure 带了三重护栏：
                //     ① Track 非 PLAYSTATE_PLAYING 立即放行
                //     ② 播放头停滞超过 1s 立即放行
                //     ③ 总等待超过 PLAY_BACKPRESSURE_MAX_MS 立即放行
                //   任何异常态都在有限时间内放行，done 必定返回。
                awaitPlayBackpressure(myGen, reqNo)
                callback.done()
                MttsLog.i(TAG, "REQ #$reqNo done→框架已返回（音频仍在自建管线播放）bytes=$totalBytes")
                // ★ 兜底：若之后没有新请求（真实结束/用户停止），延时 flush 播放队列。
                //   新请求到来会 cancelPendingPlayStop()，因此翻页不会被打断。
                scheduleStopPlayback()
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
        MttsLog.i(TAG, "STOP 收到外部停止 → 代际递增 + 延时停播放（给翻页留接续窗口）")
        synchronized(requestStateLock) {
            stoppedFlag = true
            userStopped = true
            lastStopTime = android.os.SystemClock.elapsedRealtime()
            generation++
            cancelBgmIdleTimer()
            stopBgmPlayer()
            releaseLocks()
            synthPool.shutdownNow()
        }
        // ★ 不立即 flush：部分阅读器翻页流程是 stop() → speak() 下一页。
        //   给 400ms 接续窗口，新请求一到就取消停止、继续播；
        //   真停止则窗口后 flush 清队列。
        scheduleStopPlayback(400L)
    }
}
