package com.mtts.app.engine

import com.mtts.app.util.AppPrefs
import com.mtts.app.util.MttsLog
import com.mtts.app.util.PcmResampler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn

/**
 * ZipVoice 零样本克隆引擎。
 *
 * 引擎 code = "zipvoice"。音色列表来自 [CloneVoiceStore]（用户录制的克隆音色）。
 *
 * 与 sherpa 引擎的区别：
 *  - sherpa：内置/导入的固定音色（VITS/Melo/Piper/Kokoro/Matcha）
 *  - zipvoice：任意音色克隆，只要有 3~10 秒干净录音 + 对应文字
 *
 * 可用性判断：[status] 动态返回 —— 模型和至少一个克隆音色都就位才算 READY。
 *
 * ⚠️ 模型有 180MB，加载后常驻内存。这里不做常驻预热，第一次合成会慢 2~3 倍，
 *    由调用方（TtsService / UI）在合适时机调 [warmUpAsync]。
 */
class ZipVoiceEngineImpl : TtsEngine {
    private val TAG = "ZipVoiceEng"

    override val code = "zipvoice"
    override val name = "ZipVoice克隆"
    override val category = EngineCategory.OFFLINE

    override val status: EngineStatus
        get() {
            val model = ZipVoiceEngine.defaultModel()
                ?: return EngineStatus.NEEDS_CONFIG
            return if (CloneVoiceStore.list().isEmpty())
                EngineStatus.NEEDS_CONFIG   // 有模型但没有音色
            else EngineStatus.READY
        }

    override suspend fun listVoices(): List<Voice> {
        return CloneVoiceStore.list().map { cv ->
            Voice(
                shortName = cv.voiceId,
                name = cv.name,
                locale = "zh-CN",
                gender = "",
                param = "克隆 · ${cv.durationMs / 1000}s 参考音频",
                desc = "零样本克隆音色",
                sampleRate = 24000,
            )
        }
    }

    override suspend fun synthesize(
        text: String,
        voice: String,
        speed: Float,
        volume: Float,
        pitch: Float,
    ): ByteArray {
        MttsLog.d(TAG, "synthesize", mapOf(
            "text" to MttsLog.full(text), "voice" to voice, "speed" to speed))

        val voiceId = voice.ifBlank {
            CloneVoiceStore.list().firstOrNull()?.voiceId
                ?: throw RuntimeException("还没有克隆音色，请先录制一个")
        }
        val spd = speed.coerceIn(0.5f, 2.0f)
        val useInt8 = AppPrefs.isZipVoiceInt8()
        // ★ 不再读全局 steps/guidance/tShift：参数完全由每个音色独立持有
        //   （默认 4 步 / 1.8 / 0.5，存在 meta.json），在音色卡片设置里改。
        val seg = normalizeForClone(text)
        if (seg.isBlank()) throw RuntimeException("合成文本为空")
        val t0 = System.currentTimeMillis()
        val pcm = ZipVoiceEngine.synthesizeWithClone(
            voiceId = voiceId,
            text = seg,
            speed = spd,
            preferInt8 = useInt8,
            minWords = NO_SPLIT,
            maxWords = NO_SPLIT,
        )
        MttsLog.i(TAG, "整段合成 ${System.currentTimeMillis() - t0}ms len=${seg.length}")

        var out = pcm
        if (pitch != 0f) {
            val ratio = (1f + pitch).coerceIn(0.5f, 2.0f)
            if (ratio != 1f) {
                out = PcmResampler.pitchShift16BitMono(out, 24000, ratio)
            }
        }
        if (volume > 0f && volume != 1.0f) {
            out = PcmResampler.gain16BitMono(out, volume)
        }
        return out
    }

    override fun synthesizeStream(text: String, voice: String): Flow<AudioEvent> = channelFlow {
        try {
            val voiceId = voice.ifBlank {
                CloneVoiceStore.list().firstOrNull()?.voiceId
                    ?: throw RuntimeException("还没有克隆音色，请先录制一个")
            }
            val useInt8 = AppPrefs.isZipVoiceInt8()
            // ★ 不再读全局 steps/guidance/tShift：参数完全由每个音色独立持有
            //   （默认 4 步 / 1.8 / 0.5，存在 meta.json），在音色卡片设置里改。
            val seg = normalizeForClone(text)
            if (seg.isBlank()) { send(AudioEvent.TurnEnd); return@channelFlow }

            // ★★ 智能分包：切点由 Kotlin 决定，只认句号，绝不在句子中间下刀。
            //
            //   原做法是把整段文本丢给 native，靠 min_words/max_words 两个
            //   固定阈值间接控制切点。但阈值是常量、文本是变量，必然出错：
            //   min 偏小 → 块边界落在逗号上（句子被切断）；max 触发 → 硬切
            //   在句中。而且 min 数的是 token 数不是字数，中英混排下更不准。
            //
            //   现在改成：SentencePacker 先按句界切句、再贪心打包成块，
            //   每块本身就是一个或多个【完整句子】。逐块送 native 合成，
            //   块内让 native 整段生成（min/max 设成极大值 → 不合并也不硬切），
            //   从而块内语流连贯、块间边界落在标点上。
            //
            //   首块目标 26 字 → 尽快出声；后续 46 字 → 保住连贯。
            val chunks = SentencePacker.pack(seg)
            if (chunks.isEmpty()) { send(AudioEvent.TurnEnd); return@channelFlow }

            MttsLog.i(TAG, "分包 ${chunks.size} 块 总字=${seg.length} 明细=" +
                chunks.joinToString(" | ") { "${it.length}字" })

            var chunksOut = 0
            var firstChunkMs = -1L
            val t0 = System.currentTimeMillis()

            for ((ci, part) in chunks.withIndex()) {
                if (part.isBlank()) continue
                val ct = System.currentTimeMillis()
                var partChunks = 0
                // ★ 合成是实时任务，必须高于后台线程（jieba 预热、日志落盘等）。
                //   否则一旦有后台任务抢核，RTF 会从 0.75 飙到 6.92，播放立刻断粮。
                val prevPri = android.os.Process.getThreadPriority(android.os.Process.myTid())
                try {
                    android.os.Process.setThreadPriority(
                        android.os.Process.THREAD_PRIORITY_DISPLAY
                    )
                } catch (_: Throwable) {}
                try {
                    ZipVoiceEngine.synthesizeWithClone(
                    voiceId = voiceId,
                    text = part,
                    preferInt8 = useInt8,
                    // ★ 不要传 NO_SPLIT！那是「整块一次生成、只吐一次」，
                    //   会让块内完全没有渐进输出：上一块播完、下一块还在算，
                    //   中间就是一段静音 —— 听感上「hello 之后卡一下」。
                    //
                    //   这里留空 → native 用它自己的默认 min/max，
                    //   即「按标点切 + 合并成句级块 + 逐句回调」，
                    //   块内能持续吐音频，播放就不中断。
                    //   句界本来就已经由 SentencePacker 保证了，不必再压它。
                    minWords = null,
                    maxWords = null,
                    onChunk = { samples ->
                        val pcm = ZipVoiceEngine.toPcm16(samples)
                        if (pcm.isNotEmpty()) {
                            chunksOut++
                            partChunks++
                            if (firstChunkMs < 0) firstChunkMs = System.currentTimeMillis() - t0
                            // callback 跑在 native 线程，用 trySend 非阻塞交给 flow。
                            // ★ 必须配 .buffer(UNLIMITED)（见下方 flowOn 处）：播放侧
                            //   AudioTrack.write 会阻塞（缓冲满时），期间 channelFlow 无人消费，
                            //   有界通道下 trySend 会静默丢弃音频 —— 实测「回调 4 段、实收 3 段」，
                            //   丢的那段造成语流断层、听感就是「卡一下」。
                            val r = trySend(AudioEvent.Chunk(pcm))
                            if (r.isFailure) {
                                MttsLog.w(TAG, "音频段投递失败（已丢 ${pcm.size}B）: ${r.exceptionOrNull()?.message}")
                            }
                        }
                    },
                )
                } finally {
                    try {
                        android.os.Process.setThreadPriority(prevPri)
                    } catch (_: Throwable) {}
                }
                MttsLog.d(TAG, "块#${ci + 1}/${chunks.size} ${part.length}字 " +
                    "耗时=${System.currentTimeMillis() - ct}ms 回调=$partChunks")
            }

            MttsLog.i(TAG, "流式完成 ${System.currentTimeMillis() - t0}ms chunks=$chunksOut " +
                "首块=${if (firstChunkMs >= 0) "${firstChunkMs}ms" else "-"}")
            send(AudioEvent.TurnEnd)
        } catch (t: Throwable) {
            MttsLog.e(TAG, "stream 失败: ${t.message}", t)
            send(AudioEvent.Error(t.message ?: "合成失败"))
        }
    }
    // ★ 无界缓冲：播放侧 AudioTrack.write 阻塞期间不会丢音频段。
    //   ZipVoice 一段音频最多几十 KB，整句也就几百 KB，无界不会撑爆内存；
    //   而丢一段就等于句中缺字 + 语流断裂，代价远大于这点内存。
    .buffer(Channel.UNLIMITED)
    .flowOn(Dispatchers.Default)

    /**
     * 文本归一化。
     *
     * 切句交给 native：它会按标点切分、再用 min/max_words 合并短句，
     * 而且在同一次 Generate 里参考音频特征只编码一次。
     * 这里只做空白规整，保留标点（标点是 native 切句的依据）。
     */
    private fun normalizeForClone(text: String): String =
        text.replace(Regex("[ \\t\\r\\n]+"), " ").trim()

    private companion object {
        /**
         * 传给 native 的「不要切」哨兵值 —— **仅用于非流式路径**。
         *
         * 非流式（[synthesize]）要的是一整块 PCM，所以必须让 native
         * 原样整段生成、只吐一次，否则它会按标点切、按 max 硬切，
         * 把句子劈成几段再拼回来，纯属多余开销。
         *
         * ★ 流式（[synthesizeStream]）**绝不能**传这个值：
         *   那会让整块一次算完才吐，块内毫无渐进输出。上一块音频播完后
         *   只能干等下一块算完，听感就是明显的静音卡顿。
         */
        const val NO_SPLIT = 9999
    }

    /** 后台预热：在 App 空闲时调，让第一次真实合成不至于慢 3 倍 */
    override fun warmUpAsync() {
        // 已有预热在进行就不重复起线程（避免冷启动时被调多次）
        if (!warming.compareAndSet(false, true)) return
        Thread {
            try {
                val model = ZipVoiceEngine.defaultModel(AppPrefs.isZipVoiceInt8()) ?: return@Thread
                val voice = CloneVoiceStore.list().firstOrNull() ?: return@Thread
                val wav = CloneVoiceStore.readWav(voice.refWav) ?: return@Thread
                val (rawPcm, rawRate, _) = wav
                // 预热直接用 ref.wav —— 它建档时已截好，就是真实合成读到的同一份
                val pcm = rawPcm
                val samples = FloatArray(pcm.size / 2).also { arr ->
                    for (i in arr.indices) {
                        val lo = pcm[i * 2].toInt() and 0xFF
                        val hi = pcm[i * 2 + 1].toInt()
                        arr[i] = (((hi shl 8) or lo)) / 32768f
                    }
                }
                val t0 = System.currentTimeMillis()
                ZipVoiceEngine.warmUp(
                    dir = model.dir,
                    vocoder = model.vocoder,
                    refSamples = samples,
                    refSampleRate = rawRate,
                    refText = voice.refText,
                    preferInt8 = AppPrefs.isZipVoiceInt8(),
                )
                MttsLog.i(TAG, "预热完成 ${System.currentTimeMillis() - t0}ms")
            } catch (t: Throwable) {
                MttsLog.w(TAG, "预热失败: ${t.message}")
            } finally {
                warming.set(false)
            }
        }.apply { isDaemon = true; name = "zipvoice-warmup" }.start()
    }

    private val warming = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 释放模型占用的内存（切换引擎 / 低内存时调） */
    fun release() {
        ZipVoiceEngine.release()
        MttsLog.i(TAG, "模型已释放")
    }
}