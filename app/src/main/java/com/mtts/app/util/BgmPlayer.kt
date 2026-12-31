package com.mtts.app.util

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack

/**
 * ★ zv-fix91：系统 TTS 链路的 BGM 独立播放器（MultiTTS 同款架构）。
 *
 * 架构：BGM 不再混入语音 PCM（那会让 BGM 跟着句间空隙一起断），改用独立
 * AudioTrack 音轨与框架播放的语音并行。音源复用 zv-fix89 的落盘转码缓存
 * （SoundEffectManager.acquireBgmSource → mmap，播放路径零解码、零存储 IO）。
 *
 * 生命周期（★ 完全跟随 TTS，无空闲超时）：
 *  - 语音请求开始 → start()：首次拉起播放线程并起播；曾被 pause 则从原位置续播
 *  - onStop()/异常 → stop()：暂停（播放头位置保留，不回零、不销毁）
 *  - onDestroy → release()：彻底释放线程与轨道
 *
 * 与应用内朗读（MainViewModel → AudioMix 混音链路）互不影响。
 *
 * ★ zv-fix92（修崩溃）：锁与 wait/notifyAll 必须是【同一个对象】，否则抛
 * IllegalMonitorStateException 直接把 mtts-bgm-player / SynthThread 打死。
 * 这里只保留一个监视器 lock（java.lang.Object —— Kotlin 只有这个静态类型能调 wait），
 * 全文件所有 synchronized / wait / notifyAll 一律用它；播放线程加 try/catch，
 * 任何异常只记日志退出，不再让进程被杀。
 *
 * ★ zv-fix93（修静音）：
 *  1) 源未就绪时主动补一次后台预热（节流 2s）——TTS 侧已不调 AudioMix.warmupAsync，
 *     而 SoundEffectManager.clearCache() 会被 onTrimMemory/onLowMemory 触发，
 *     旧版只 sleep 死等 → 清了缓存就永久静音；
 *  2) 全局缓存被清时，沿用本类持有的同路径旧 mmap 引用（不因 acquireBgmSource 返回
 *     null 就断音）；路径切换才丢弃旧引用。
 */
object BgmPlayer {
    private const val TAG = "BgmPlayer"
    private const val RATE = 24000
    /** 每轮混写的块长（样本）：100ms @24kHz */
    private const val CHUNK_SAMPLES = 2400
    /** AudioTrack 缓冲：1 秒（首播自然预热，WRITE_BLOCKING 提供背压） */
    private const val BUF_BYTES = 24000 * 2

    /** ★ 唯一监视器：synchronized(lock) / lock.wait() / lock.notifyAll() 全部用它 */
    private val lock = Object()

    private var appCtx: android.content.Context? = null
    private var track: AudioTrack? = null
    private var thread: Thread? = null
    @Volatile private var running = false       // 播放线程存活
    @Volatile private var playing = false       // 语义状态：应否出声（跟随 TTS）
    @Volatile private var posSamples: Long = 0L // BGM 循环位置（跨 pause 保留）
    private var cachedSource: SoundEffectManager.BgmSource? = null
    private var cachedPath: String = ""
    /** ★ zv-fix93：源未就绪时重新预热的节流时间戳（elapsedRealtime） */
    private var lastWarmupAsk = 0L

    /** 语音请求开始：确保 BGM 在播（首次启动线程；pause 态则原位恢复） */
    fun start(context: android.content.Context) {
        if (!AppPrefs.isBgmEnabled()) return
        if (AppPrefs.getBgmPath().isBlank()) return
        var newThread = false
        var resumed = false
        synchronized(lock) {
            appCtx = context.applicationContext
            val wasPlaying = playing
            playing = true
            if (running) {
                lock.notifyAll()
                resumed = !wasPlaying
            } else {
                running = true
                newThread = true
                val t = Thread({ loop() }, "mtts-bgm-player")
                t.isDaemon = true
                thread = t
                t.start()
            }
        }
        if (newThread) MttsLog.d(TAG, "bgm start（独立音轨）")
        else if (resumed) MttsLog.d(TAG, "bgm resume（原位续播）")
    }

    /** onStop：暂停（位置保留，下次请求原位续播） */
    fun stop() {
        var changed = false
        synchronized(lock) {
            if (playing) {
                playing = false
                lock.notifyAll()
                changed = true
            }
        }
        if (changed) MttsLog.d(TAG, "bgm pause（位置保留）")
    }

    /** onDestroy：彻底释放 */
    fun release() {
        val tr: AudioTrack?
        synchronized(lock) {
            playing = false
            running = false
            lock.notifyAll()
            tr = track
            track = null
            thread = null
        }
        try { tr?.pause() } catch (_: Throwable) {}
        try { tr?.flush() } catch (_: Throwable) {}
        try { tr?.release() } catch (_: Throwable) {}
        MttsLog.d(TAG, "bgm released")
    }

    private fun loop() {
        var tr: AudioTrack? = null
        try {
            tr = createTrack()
            if (tr == null) return
            synchronized(lock) { track = tr }
            val chunk = ShortArray(CHUNK_SAMPLES)
            while (true) {
                var alive: Boolean
                var play: Boolean
                synchronized(lock) {
                    alive = running
                    play = playing
                }
                if (!alive) break
                if (!play) {
                    try { if (tr.playState == AudioTrack.PLAYSTATE_PLAYING) tr.pause() } catch (_: Throwable) {}
                    synchronized(lock) {
                        if (running && !playing) {
                            try { lock.wait(3000) } catch (_: InterruptedException) {}
                        }
                    }
                    continue
                }
                try { if (tr.playState != AudioTrack.PLAYSTATE_PLAYING) tr.play() } catch (_: Throwable) {}
                val bgm = currentSource()
                if (bgm == null) {
                    // ★ zv-fix93：源未就绪（冷启动首次 / 换文件后 / onTrimMemory 清了缓存）
                    //   → 主动补一次后台预热（节流 2s，warmupBgm 内部有 single-flight 去重）。
                    //   旧版只 sleep 死等，而 TTS 侧已不调 warmupAsync，清了缓存就永久静音。
                    askWarmup()
                    sleepQuiet(100)
                    continue
                }
                val g = AppPrefs.getBgmVolume()
                if (g <= 0f) {
                    sleepQuiet(100)
                    continue
                }
                val startSample = (posSamples % bgm.sampleCount).toInt()
                val mixed = SoundEffectManager.mixBgm(chunk, bgm, startSample, g)
                if (!writeShorts(tr, mixed)) break
                posSamples += mixed.size
            }
        } catch (t: Throwable) {
            // ★ zv-fix92：线程内任何异常只记日志（旧版未捕获 → 直接把进程打死）
            MttsLog.e(TAG, "bgm 播放线程异常（已捕获，不再崩溃）: ${t.message}", t)
        } finally {
            val dead = tr
            if (dead != null) {
                try { dead.pause(); dead.flush() } catch (_: Throwable) {}
            }
            var needRelease = false
            synchronized(lock) {
                if (dead != null && track === dead) {
                    track = null
                    needRelease = true
                }
                thread = null
                running = false
                lock.notifyAll()
            }
            if (needRelease) { try { dead?.release() } catch (_: Throwable) {} }
        }
    }

    /** ★ zv-fix93：源未就绪时主动（节流）触发后台预热。
     *  TTS 侧自 zv-fix91 起不再调 AudioMix.warmupAsync，而这个缓存会被
     *  MttsApplication.onTrimMemory/onLowMemory → clearCache() 清掉 → 清了就永久静音。
     *  这里负责把它补回来：节流 2s，warmupBgm 内部 bgmDecodingInFlight 自带去重。 */
    private fun askWarmup() {
        val ctx = appCtx ?: return
        val path = AppPrefs.getBgmPath()
        if (path.isBlank()) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastWarmupAsk < 2000L) return
        lastWarmupAsk = now
        MttsLog.d(TAG, "bgm 源未就绪 → 触发后台预热 (path=${path.substringAfterLast('/')})")
        try {
            Thread({
                try { SoundEffectManager.warmupBgm(ctx, path) } catch (t: Throwable) {
                    MttsLog.w(TAG, "bgm 补预热失败: ${t.message}")
                }
            }, "mtts-bgm-rewarm").apply { isDaemon = true }.start()
        } catch (t: Throwable) {
            MttsLog.w(TAG, "bgm 补预热线程启动失败: ${t.message}")
        }
    }

    private fun sleepQuiet(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    }

    private fun createTrack(): AudioTrack? = try {
        AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(BUF_BYTES)
            .build()
    } catch (t: Throwable) {
        MttsLog.w(TAG, "AudioTrack create failed: ${t.message}")
        null
    }

    /** 取（并缓存）BGM mmap 源：只读预热结果，绝不触发解码 */
    private fun currentSource(): SoundEffectManager.BgmSource? {
        val path = AppPrefs.getBgmPath()
        if (path.isBlank()) return null
        // ① 预热完成后的权威源优先（zv-fix89 的 mmap 缓存）
        val fresh = SoundEffectManager.acquireBgmSource(path)
        if (fresh != null) {
            cachedSource = fresh
            cachedPath = path
            return fresh
        }
        // ② ★ zv-fix93：全局被 clearCache() 清过（onTrimMemory/onLowMemory）→
        //   本地还持着同一路径的旧 mmap 引用，继续用它（旧版直接 return null → 永久静音）
        if (path == cachedPath) cachedSource?.let { return it }
        // ③ 路径已切换：丢弃旧引用（避免继续持有已换掉的 mmap）
        cachedSource = null
        cachedPath = ""
        return null
    }

    private fun writeShorts(tr: AudioTrack, s: ShortArray): Boolean {
        val bb = java.nio.ByteBuffer.allocate(s.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bb.asShortBuffer().put(s)
        val b = bb.array()
        var off = 0
        while (off < b.size) {
            val n = try {
                tr.write(b, off, b.size - off, AudioTrack.WRITE_BLOCKING)
            } catch (t: Throwable) {
                MttsLog.w(TAG, "track write failed: ${t.message}")
                return false
            }
            if (n < 0) return false
            off += n
        }
        return true
    }
}