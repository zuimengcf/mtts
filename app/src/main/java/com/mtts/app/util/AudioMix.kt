package com.mtts.app.util

import android.content.Context
import com.mtts.app.MttsApplication

/**
 * ★ zv-fix87：应用内统一音频混音入口。
 *
 * 背景：此前有两条各写一遍的 BGM 混音链路 ——
 *  ① 系统 TTS（TtsService）在「自建播放线程写出前」调 mixBgmInto；
 *  ② 应用内朗读（MainViewModel）在 applySoundFx 里调 SoundEffectManager.mixBgm。
 * 两条链路各有一个 BGM 全局位置、各自同步一遍配置，行为容易漂移。
 *
 * 现在统一为：
 *   应用内朗读（playPcm / playDialog / playStream） → AudioMix
 *   系统 TTS（onSynthesizeText 输出端 → callback.audioAvailable 之前） → AudioMix
 * 同一份配置（AppPrefs）、同一份 BGM 转码缓存（SoundEffectManager 落盘 + mmap 源）、
 * 同一个 BGM 全局循环位置（跨句 / 跨请求 / 跨链路连续）。
 *
 * 官方写法（zv-fix86）下真实 PCM 直接交框架 callback，所以混音必须在
 * "交给框架之前" 完成 —— 输出端拿到 chunk 后先 mixBgm 再 audioAvailable。
 */
object AudioMix {
    const val RATE = 24000

    /** BGM 全局循环位置（样本，24kHz 单声道）：两条链路共用，跨句/跨请求连续 */
    private val bgmPos = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * BGM 混入门控：分「系统 TTS」与「应用内朗读」两路独立开关。
     *  - 系统 TTS：请求开始 allowBgmForTts()；onStop / 空闲超时 / 异常 muteBgmForTts()
     *  - 应用内朗读：startBgmLoop() → allowBgmForApp()；stopBgmLoop() → muteBgmForApp()
     * 两路互不干扰（应用内停止不会掐掉外部阅读器正在播的 BGM，反之亦然）。
     * 与用户设置（AppPrefs.isBgmEnabled）是「与」关系，两者都成立才混入。
     */
    @Volatile private var ttsBgmAllowed = false
    @Volatile private var appBgmAllowed = false

    fun allowBgmForTts() { ttsBgmAllowed = true }
    fun muteBgmForTts() { ttsBgmAllowed = false }
    fun allowBgmForApp() { appBgmAllowed = true }
    fun muteBgmForApp() { appBgmAllowed = false }

    /** 同步 AppPrefs 的音效/BGM 配置到 SoundEffectManager（唯一入口） */
    @Synchronized
    fun syncConfig() {
        SoundEffectManager.bgmEnabled = AppPrefs.isBgmEnabled()
        SoundEffectManager.bgmPath = AppPrefs.getBgmPath()
        SoundEffectManager.bgmVolume = AppPrefs.getBgmVolume()
        SoundEffectManager.sfxEnabled = AppPrefs.isSfxEnabled()
        SoundEffectManager.sfxVolume = AppPrefs.getSfxVolume()
        SoundEffectManager.sfxMap = AppPrefs.loadSfxMap().toMap()
    }

    /** 请求开始时预热 BGM（后台线程 + single-flight 去重，永不阻塞播放路径）：
     *  磁盘转码缓存命中 → mmap 毫秒级就绪；未命中 → 全量解码 + 转码落盘（一次性）。 */
    fun warmupAsync(ctx: Context) {
        if (!AppPrefs.isBgmEnabled()) return
        val path = AppPrefs.getBgmPath()
        if (path.isBlank()) return
        Thread {
            try { SoundEffectManager.warmupBgm(ctx, path) } catch (_: Throwable) {}
        }.apply { isDaemon = true; name = "mtts-bgm-warmup" }.start()
    }

    /** 系统 TTS 链路混入 BGM（门控 = ttsBgmAllowed）。配置由请求入口 syncConfig() 同步一次。 */
    fun mixBgmForTts(pcm24k: ByteArray): ByteArray {
        if (!ttsBgmAllowed) return pcm24k
        return mixBgmCore(pcm24k)
    }

    /** 应用内朗读链路混入 BGM（门控 = appBgmAllowed）。配置由入口/apply 同步。 */
    fun mixBgmForApp(pcm24k: ByteArray): ByteArray {
        if (!appBgmAllowed) return pcm24k
        return mixBgmCore(pcm24k)
    }

    /**
     * BGM 循环混入（24kHz/16bit/单声道 PCM）。
     * ★ zv-fix88：只读预热结果、绝不触发解码 —— 未就绪（冷启动首次/换文件后首句）
     *   时本块不混 BGM 直接返回，预热线程建好后下一段自动接入。
     * ★ zv-fix89：BGM 数据来自「落盘转码缓存 + mmap」——播放路径零存储 IO、
     *   Java 堆占用 ≈ 0；旧实现播放路径同步整首解码，起播被拖住 8 秒。
     */
    private fun mixBgmCore(pcm24k: ByteArray): ByteArray {
        if (pcm24k.isEmpty()) return pcm24k
        if (!SoundEffectManager.bgmEnabled) return pcm24k
        val gain = SoundEffectManager.bgmVolume
        if (gain <= 0f) return pcm24k
        val path = SoundEffectManager.bgmPath
        if (path.isBlank()) return pcm24k
        val bgm = SoundEffectManager.acquireBgmSource(path) ?: return pcm24k
        val samples = bytesToShorts(pcm24k)
        if (samples.isEmpty()) return pcm24k
        val start = (bgmPos.get() % bgm.sampleCount).toInt()
        val mixed = SoundEffectManager.mixBgm(samples, bgm, start, gain)
        bgmPos.addAndGet(samples.size.toLong())
        return shortsToBytes(mixed)
    }

    /** ⟨sfx:名⟩ 音效按位置混入（保持旧行为：位置比例映射，回退 0.2s 对齐开口） */
    fun mixSfx(pcm24k: ByteArray, sfxItems: List<TextPreprocessor.SfxAt>): ByteArray {
        if (!SoundEffectManager.sfxEnabled || sfxItems.isEmpty()) return pcm24k
        val ctx = MttsApplication.ctx() ?: return pcm24k
        var samples = bytesToShorts(pcm24k)
        if (samples.isEmpty()) return pcm24k
        for (item in sfxItems) {
            val sfx = SoundEffectManager.getSfxPcm(ctx, item.name) ?: continue
            val at = ((samples.size - 1) * item.at - 4800).toInt().coerceIn(0, samples.size - 1)
            samples = SoundEffectManager.mixSfx(samples, at, sfx, SoundEffectManager.sfxVolume)
        }
        return shortsToBytes(samples)
    }

    /** 一次完成配置同步 + BGM + sfx（应用内整段播放链路入口，与系统 TTS 同一实现） */
    fun apply(pcm24k: ByteArray, sfxItems: List<TextPreprocessor.SfxAt>): ByteArray {
        syncConfig()
        var out = pcm24k
        if (sfxItems.isNotEmpty()) out = mixSfx(out, sfxItems)
        out = mixBgmForApp(out)
        return out
    }

    private fun bytesToShorts(b: ByteArray): ShortArray {
        val n = b.size / 2
        val out = ShortArray(n)
        val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bb.asShortBuffer().get(out)
        return out
    }

    private fun shortsToBytes(s: ShortArray): ByteArray {
        val bb = java.nio.ByteBuffer.allocate(s.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bb.asShortBuffer().put(s)
        return bb.array()
    }
}