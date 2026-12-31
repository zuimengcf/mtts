package com.mtts.app.util

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * 音效管理 —— 长音频 BGM 循环混音 + 短音效触发。
 *
 * 设计：
 *  - BGM：用户从设备选择的音频文件（mp3/ogg/wav...）。
 *    ★ zv-fix89 起为「持久转码」模型：MediaCodec 尽量完整解码一次 → 转成
 *    24kHz/16bit/单声道 PCM 落盘（files/soundfx_cache/<md5>.pcm）→ 之后每次启动
 *    直接 mmap 该文件做混音。Java 堆占用 ≈ 0（映射页为干净文件页，内核可随时回收），
 *    冷启动毫秒级热身；源文件被替换/修改后时效戳失效，自动重新解码转码。
 *  - 音效：短音频文件，文本预处理阶段按标记 ⟨sfx:名字⟩ 触发，也支持设置页试听。
 *    音效在标记位置与语音 PCM 混合（内存缓存，体量小）。
 *
 * 解码：MediaExtractor + MediaCodec，输出重采样到 24000Hz/16bit/单声道（与 TTS 输出一致）。
 */
object SoundEffectManager {

    private const val TAG = "SoundFx"
    const val TARGET_RATE = 24000

    /** BGM 当前选择（文件路径），空 = 未启用 */
    @Volatile var bgmPath: String = ""
    /** BGM 音量 0f..1f */
    @Volatile var bgmVolume: Float = 0.3f
    /** 音效音量 0f..1f */
    @Volatile var sfxVolume: Float = 0.8f
    /** 音效总开关 */
    @Volatile var sfxEnabled: Boolean = true
    /** ★ zv-fix98n：BGM/音效跟随 TTS 音量的倍率。各播放链路在开始朗读时写入当轮
     *  有效 TTS 音量（外部 params volume / 全局音量 / 对话主音色音量），混音时与
     *  bgmVolume/sfxVolume 相乘 —— 让背景乐和音效随语音音量一起缩放。默认 1 不缩放。 */
    @Volatile var ttsVolume: Float = 1f
    /** BGM 总开关 */
    @Volatile var bgmEnabled: Boolean = false

    // ---------------- 解码缓存 ----------------

    private val sfxCache = java.util.concurrent.ConcurrentHashMap<String, ShortArray>()

    /** 音效注册表：标记名 → 文件路径（由 AppPrefs 加载） */
    @Volatile var sfxMap: Map<String, String> = emptyMap()

    // ---------------- BGM 持久转码缓存（zv-fix89） ----------------

    /** 落盘文件布局：magic(6B) + sampleCount(int32) + 源时效戳(UTF) + PCM(int16 LE × N) */
    private val BGM_MAGIC = "MTBG24".toByteArray(Charsets.US_ASCII)
    private const val BGM_CACHE_DIR = "soundfx_cache"

    /** BGM 解码时长上限（秒）：尽量完整解码（常见整首歌都 < 6 分钟），600s 只防御
     *  误选超长音频（如整本有声书）的一次性解码内存峰值；OOM 自动降级 60s 重试。
     *  注意截断必须按「源采样率 × 秒数」换算，写死 24000×600 会在 48kHz 源上只截出 5 分钟。 */
    private const val MAX_BGM_SECONDS = 600

    /** 当前生效的 BGM 源（mmap 落盘缓存 / 内存回退）。播放路径只读引用，构建/替换在预热线程。 */
    @Volatile private var bgmSource: BgmSource? = null
    @Volatile private var bgmSourcePath: String = ""
    private val bgmSourceLock = Any()

    /**
     * 解码音频文件到 24kHz/16bit/单声道 PCM。
     * 支持 mp3 / ogg / wav / m4a / flac 等系统 MediaCodec 可解格式。
     * @param maxDurationSec 解码时长上限（秒，0 = 不限制）；BGM 传 MAX_BGM_SECONDS（600，OOM 降级 60），
     *        按源采样率换算后截断，保证无论源是 44.1k/48k 都能完整解码出对应时长
     */
    fun decodeToPcm24k(ctx: Context, path: String, maxDurationSec: Int = 0): ShortArray? {
        if (path.isBlank()) return null
        try {
            val extractor = MediaExtractor()
            extractor.setDataSource(path)
            var trackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIdx = i
                    format = f
                    break
                }
            }
            if (trackIdx < 0 || format == null) {
                extractor.release()
                return null
            }
            extractor.selectTrack(trackIdx)
            val srcMime = format.getString(MediaFormat.KEY_MIME)!!
            val srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val srcChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            // ★ 上限按源采样率换算（如 600s × 48kHz = 28,800,000 样本），重采样回 24k 后仍是完整对应时长
            val maxSrcSamples = if (maxDurationSec > 0) srcRate * maxDurationSec else 0
            val codec = MediaCodec.createDecoderByType(srcMime)
            codec.configure(format, null, null, 0)
            codec.start()

            // 逐块累积到可变缓冲（避免 ArrayList<Short> 每元素装箱 + addAll 拷贝的双重开销）：
            //   之前用 ArrayList<Short> + mono.toList()，一首 4 分钟的歌在装箱阶段就 OOM。
            val chunks = ArrayList<ShortArray>(64)
            var totalSamples = 0
            var earlyEof = false
            val info = MediaCodec.BufferInfo()
            var sawInputEOS = false
            var sawOutputEOS = false
            var timeout = 10_000L

            while (!sawOutputEOS && timeout > 0) {
                if (!sawInputEOS) {
                    val inIdx = codec.dequeueInputBuffer(timeout)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val sz = extractor.readSampleData(buf, 0)
                        if (sz < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInputEOS = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, timeout)
                when {
                    outIdx >= 0 -> {
                        val ob = codec.getOutputBuffer(outIdx)!!
                        // PCM16 交错 → 混单声道
                        val shorts = ob.order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val frames = info.size / 2 / srcChannels
                        var mono = ShortArray(0)
                        if (frames > 0) {
                            mono = ShortArray(frames)
                            var sIdx = 0
                            for (f in 0 until frames) {
                                var acc = 0
                                for (c in 0 until srcChannels) {
                                    acc += shorts.get(sIdx + f * srcChannels + c)
                                }
                                mono[f] = (acc / srcChannels).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                            }
                        }
                        // 达到上限：截断并提前结束解码（上限已在源采样率域换算，时长语义不随采样率漂移）
                        if (maxSrcSamples > 0 && totalSamples + mono.size >= maxSrcSamples) {
                            chunks.add(mono.copyOf(maxSrcSamples - totalSamples))
                            totalSamples = maxSrcSamples
                            earlyEof = true
                            sawOutputEOS = true
                        } else {
                            if (mono.isNotEmpty()) chunks.add(mono)
                            totalSamples += mono.size
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (!earlyEof && info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) sawOutputEOS = true
                    }
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> timeout -= 100
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {}
                }
            }
            try { codec.stop() } catch (_: Throwable) {}
            try { codec.release() } catch (_: Throwable) {}
            extractor.release()

            // 拼接 chunks（重采样前在源采样率上拼接，体量最小）
            var pcm = ShortArray(totalSamples)
            var off = 0
            for (c in chunks) { System.arraycopy(c, 0, pcm, off, c.size); off += c.size }
            chunks.clear()

            // 重采样到 24kHz（★ zv-fix89：直接走 ShortArray 版核心，省去两次整段字节拷贝，
            //   长音频一次性解码的内存峰值大约减半）
            if (srcRate != TARGET_RATE && pcm.isNotEmpty()) {
                pcm = PcmResampler.resample16BitMonoShorts(pcm, srcRate, TARGET_RATE)
            }
            MttsLog.i(TAG, "decoded $path → ${pcm.size} samples ($srcRate Hz → $TARGET_RATE Hz)")
            return pcm
        } catch (t: Throwable) {
            MttsLog.e(TAG, "decode failed $path: ${t.message}")
            return null
        }
    }

    /** 正在预热的 BGM 文件（single-flight：同一文件同时只预热一次，防并发双重解码） */
    private val bgmDecodingInFlight: MutableSet<String> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    /** 转码缓存文件：files/soundfx_cache/<md5(源路径)>.pcm */
    private fun bgmDiskCacheFile(ctx: Context, srcPath: String): File {
        val key = java.security.MessageDigest.getInstance("MD5")
            .digest(srcPath.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(File(ctx.filesDir, BGM_CACHE_DIR), "$key.pcm")
    }

    /** 源文件时效戳：换文件/改文件后自动失效重建 */
    private fun sourceStamp(src: File): String =
        try { "${src.length()}:${src.lastModified()}" } catch (_: Throwable) { "x" }

    /** 打开 24kHz PCM 落盘缓存为 mmap 只读源。文件不存在/格式不符/源已变化 → null。
     *  映射建立后即可关闭 fd（POSIX：映射随 buffer 存活到 GC，不受 fd 关闭影响）。 */
    private fun openBgmDiskSource(cacheFile: File, srcFile: File?): BgmSource? {
        if (!cacheFile.isFile || cacheFile.length() < 16L) return null
        return try {
            RandomAccessFile(cacheFile, "r").use { raf ->
                val magic = ByteArray(BGM_MAGIC.size)
                raf.readFully(magic)
                if (!magic.contentEquals(BGM_MAGIC)) return null
                val sampleCount = raf.readInt()
                if (sampleCount <= 0 || sampleCount > MAX_BGM_SECONDS * TARGET_RATE) return null
                val stamp = raf.readUTF()
                if (srcFile != null && stamp != sourceStamp(srcFile)) return null
                val dataOffset = raf.filePointer
                if (cacheFile.length() < dataOffset + sampleCount * 2L) return null
                BgmSource.map(raf.channel, dataOffset, sampleCount)
            }
        } catch (t: Throwable) {
            MttsLog.w(TAG, "bgm disk-cache open failed: ${t.message}")
            null
        }
    }

    /** 写落盘缓存（tmp + rename 原子替换；同时清理旧 BGM 的孤儿缓存，目录里只留当前一首）。 */
    private fun writeBgmDiskCache(cacheFile: File, srcFile: File?, pcm: ShortArray) {
        try {
            cacheFile.parentFile?.mkdirs()
            val tmp = File(cacheFile.parentFile, cacheFile.name + ".tmp")
            DataOutputStream(BufferedOutputStream(tmp.outputStream())).use { dout ->
                dout.write(BGM_MAGIC)
                dout.writeInt(pcm.size)
                dout.writeUTF(if (srcFile != null) sourceStamp(srcFile) else "-")
                val bb = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                bb.asShortBuffer().put(pcm)
                dout.write(bb.array())
            }
            if (tmp.renameTo(cacheFile)) {
                cacheFile.parentFile?.listFiles()?.forEach { f ->
                    if (f.isFile && f.absolutePath != cacheFile.absolutePath &&
                        (f.name.endsWith(".pcm") || f.name.endsWith(".tmp"))
                    ) f.delete()
                }
                MttsLog.i(
                    TAG, "bgm transcoded → ${cacheFile.name} " +
                    "(${pcm.size} samples, ${"%.1f".format(pcm.size * 2 / 1048576f)}MB)"
                )
            } else {
                tmp.delete()
            }
        } catch (t: Throwable) {
            MttsLog.w(TAG, "bgm disk-cache write failed: ${t.message}")
            try { File(cacheFile.parentFile, cacheFile.name + ".tmp").delete() } catch (_: Throwable) {}
        }
    }

    /** 替换当前 BGM 源（旧映射随 GC 释放；混音线程持有的旧引用依然可读，无锁安全） */
    private fun setBgmSource(path: String, src: BgmSource) {
        synchronized(bgmSourceLock) {
            bgmSource = src
            bgmSourcePath = path
        }
    }

    /** 播放路径专用：取当前 BGM 源（零存储 IO、零解码）。未预热好 → null（本块不混 BGM，好了自动接入）。 */
    fun acquireBgmSource(path: String): BgmSource? {
        if (path.isBlank()) return null
        synchronized(bgmSourceLock) {
            return if (bgmSourcePath == path) bgmSource else null
        }
    }

    /** 后台预热（single-flight）。★ 仅供后台线程调用，播放路径严禁调用（含存储 IO/解码）。
     *  zv-fix89 流程：落盘缓存命中 → mmap + 页预热（毫秒级）；
     *  未命中 → 尽量完整解码（≤600s，OOM 降级 60s）→ 转码落盘 → mmap（一次性成本，永久复用）。 */
    fun warmupBgm(ctx: Context, path: String) {
        if (path.isBlank()) return
        if (!bgmDecodingInFlight.add(path)) return
        try {
            synchronized(bgmSourceLock) { if (bgmSourcePath == path && bgmSource != null) return }
            val srcFile = File(path)
            val cacheFile = bgmDiskCacheFile(ctx, path)
            // ① 磁盘转码缓存命中（每次启动都走这条，毫秒级）
            openBgmDiskSource(cacheFile, srcFile)?.let { src ->
                src.warmPages()
                setBgmSource(path, src)
                MttsLog.i(TAG, "bgm ready from disk-cache (${src.sampleCount} samples)")
                return
            }
            // ② 未命中：全量解码 → 转码落盘 → mmap（每个 BGM 文件只发生一次）
            var pcm = decodeToPcm24k(ctx, path, MAX_BGM_SECONDS)
            if (pcm == null || pcm.isEmpty()) {
                MttsLog.w(TAG, "bgm full decode failed/empty → retry 60s cap")
                pcm = decodeToPcm24k(ctx, path, 60)
            }
            if (pcm == null || pcm.isEmpty()) return // 放弃：BGM 静默缺席，不影响语音
            writeBgmDiskCache(cacheFile, srcFile, pcm)
            val src = openBgmDiskSource(cacheFile, srcFile) ?: BgmSource.fromMemory(pcm)
            src.warmPages()
            setBgmSource(path, src)
            MttsLog.i(TAG, "bgm ready: ${src.sampleCount} samples (${if (src.isMapped) "mmap" else "memory-fallback"})")
        } catch (t: Throwable) {
            MttsLog.w(TAG, "bgm warmup failed: ${t.message}")
        } finally {
            bgmDecodingInFlight.remove(path)
        }
    }

    /** 获取（并缓存）音效 PCM。失败返回 null。 */
    fun getSfxPcm(ctx: Context, name: String): ShortArray? {
        val path = sfxMap[name] ?: return null
        return sfxCache.getOrPut(path) { decodeToPcm24k(ctx, path) ?: ShortArray(0) }
            .takeIf { it.isNotEmpty() }
    }

    /**
     * 把 BGM 循环混入语音 PCM（都是 24kHz/16bit/单声道）。
     * @param startSample BGM 起始样本偏移（跨段连续推进），超出长度则取模循环。
     * ★ zv-fix89：bgm 改为 BgmSource（mmap 磁盘缓存 / 内存回退），混音热路径零存储 IO、零堆驻留。
     */
    fun mixBgm(voice: ShortArray, bgm: BgmSource, startSample: Int, bgmGain: Float): ShortArray {
        if (bgm.sampleCount <= 0) return voice
        // ★ zv-fix98n：BGM 增益跟随 TTS 音量（倍率 clamp 0..2，与语音链路口径一致）
        val g = (bgmGain * ttsVolume).coerceIn(0f, 2f)
        val out = ShortArray(voice.size)
        var b = ((startSample % bgm.sampleCount) + bgm.sampleCount) % bgm.sampleCount
        for (i in voice.indices) {
            if (b >= bgm.sampleCount) b = 0
            val mixed = voice[i] + (bgm.at(b) * g).toInt()
            out[i] = mixed.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            b++
        }
        return out
    }

    /**
     * 在语音 PCM 的指定样本位置混入音效 PCM。
     * 音效超出语音长度则截断（不扩展输出长度，避免 TTS 时长不可控）。
     */
    fun mixSfx(voice: ShortArray, atSample: Int, sfx: ShortArray, sfxGain: Float): ShortArray {
        if (sfx.isEmpty()) return voice
        // ★ zv-fix98n：音效增益跟随 TTS 音量（倍率 clamp 0..2，与语音链路口径一致）
        val g = (sfxGain * ttsVolume).coerceIn(0f, 2f)
        val out = voice.copyOf()
        var sIdx = 0
        var pos = atSample
        while (pos < out.size && sIdx < sfx.size) {
            val mixed = out[pos] + (sfx[sIdx] * g).toInt()
            out[pos] = mixed.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            pos++
            sIdx++
        }
        return out
    }

    /** 清空缓存（文件变更/换 BGM/内存提示时调用）。
     *  ★ 24kHz 落盘转码缓存（磁盘文件）保留 —— 那是持久资产，下次启动毫秒级热身；
     *    这里只丢弃堆内引用（BGM 源 + 音效 PCM）。 */
    fun clearCache() {
        synchronized(bgmSourceLock) {
            bgmSource = null
            bgmSourcePath = ""
        }
        sfxCache.clear()
    }

    /** 试听音效：用 MediaPlayer 播放文件（独立于 TTS 管线） */
    fun preview(ctx: Context, path: String, onDone: () -> Unit = {}): MediaPlayer? {
        return try {
            val mp = MediaPlayer()
            mp.setDataSource(path)
            mp.setOnCompletionListener {
                it.release()
                onDone()
            }
            mp.prepare()
            mp.setVolume(sfxVolume, sfxVolume)
            mp.start()
            mp
        } catch (t: Throwable) {
            MttsLog.e(TAG, "preview failed $path: ${t.message}")
            onDone()
            null
        }
    }

    /**
     * BGM PCM 数据源（24kHz/16bit/单声道）。
     *  - mmap 模式：映射落盘转码缓存的 PCM 区，Java 堆占用 ≈ 0；页面为干净文件页，
     *    内存压力下内核直接回收，再次访问自动从存储补页（对混音透明）。
     *  - memory 模式：落盘失败时的回退，整段驻留堆（小概率路径）。
     * 线程安全：只读结构，无锁并发读安全；源被替换后，混音线程持有的旧映射
     * 依然有效（POSIX：映射内存随 buffer 存活到 GC，文件被换/删不影响已映射的 inode），
     * 所以无需在混音路径加锁。
     */
    class BgmSource private constructor(
        private val buf: ByteBuffer?,      // mmap 模式（LITTLE_ENDIAN，绝对 index = 样本序号）
        private val mem: ShortArray?,      // memory 回退模式
        val sampleCount: Int
    ) {
        val isMapped: Boolean get() = buf != null

        /** 第 i 个样本（混音热路径 O(1)） */
        fun at(i: Int): Short = if (buf != null) buf.getShort(i * 2) else mem!![i]

        /** 预热页面（预热线程调用一次；之后混音路径全部命中页缓存，不再碰存储） */
        fun warmPages() { (buf as? MappedByteBuffer)?.load() }

        companion object {
            /** mmap 打开 [offset, offset+sampleCount*2) 的 PCM 区；失败返回 null */
            internal fun map(ch: FileChannel, offset: Long, sampleCount: Int): BgmSource? {
                return try {
                    val b = ch.map(FileChannel.MapMode.READ_ONLY, offset, sampleCount * 2L)
                    b.order(ByteOrder.LITTLE_ENDIAN)
                    BgmSource(b, null, sampleCount)
                } catch (_: Throwable) { null }
            }

            internal fun fromMemory(pcm: ShortArray): BgmSource = BgmSource(null, pcm, pcm.size)
        }
    }
}