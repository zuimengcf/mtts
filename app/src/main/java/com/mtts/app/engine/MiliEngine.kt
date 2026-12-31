package com.mtts.app.engine

import com.mtts.app.util.MttsLog
import com.mtts.app.util.PcmResampler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.File

/**
 * ★ zv-fix99：mili-tts 离线神经语音引擎（4.5M 参数 / 单音色 ~5MB / Apache-2.0）。
 *
 * 推理全在纯 Rust 原生库（libmili_jni.so，来自 kevinzhow/chibi_tts_flutter 的 chibi_tts_ffi
 * 经 mili-jni 的 JNI 薄壳转接）。模型是 GGUF，放在 `voice/mili/` 下：
 *
 *   voice/mili/mili-tts-zh-suqing-q8_0.gguf     ← 苏晴（女）
 *   voice/mili/mili-tts-zh-linxi-q8_0.gguf      ← 林溪（女）
 *   voice/mili/mili-tts-zh-luchuan-q8_0.gguf    ← 陆川（男）
 *   voice/mili/mili-yomi-zh-q8_0.gguf           ← 可选：神经多音字/停顿前端
 *
 * 文件名解析：`mili-tts-zh-<voice>-<quant>.gguf` → 音色 shortName = `<voice>`；
 * 同一 voice 有多个量化档时按 q8_0 > f16 > q4_1 优先。
 *
 * 采样率 24000 Hz（模型输出固定 24k 单声道 PCM16），与 mtts 管线一致。
 */
class MiliEngine : TtsEngine {
    override val code = "mili"
    override val name = "mili 离线神经语音"
    override val category = EngineCategory.OFFLINE

    override val status: EngineStatus
        get() = if (ttsModels().isEmpty()) EngineStatus.NEEDS_CONFIG else EngineStatus.READY

    private fun root(): File? = VoicePackageManager.externalEngineDir("mili")

    /** 扫描 voice/mili 下的 TTS 模型：voice 名 → gguf 文件 */
    private fun ttsModels(): Map<String, File> {
        val dir = root() ?: return emptyMap()
        if (!dir.isDirectory) return emptyMap()
        val files = dir.listFiles { f -> f.isFile && f.extension.equals("gguf", true) } ?: return emptyMap()
        // 量化偏好：q8_0 最好，其次 f16，最后 q4_1（同 voice 只保留一份）
        fun quantRank(n: String): Int = when {
            n.contains("q8_0", true) -> 0
            n.contains("f16", true) -> 1
            n.contains("q4_1", true) -> 2
            else -> 3
        }
        val best = LinkedHashMap<String, Pair<Int, File>>()
        for (f in files) {
            val n = f.name
            // 排除 yomi 模型（它不绑定具体 voice）
            if (n.contains("yomi", true)) continue
            val m = Regex("mili-tts-zh-([a-zA-Z0-9_]+)-").find(n) ?: continue
            val voice = m.groupValues[1].lowercase()
            val rank = quantRank(n)
            val cur = best[voice]
            if (cur == null || rank < cur.first) best[voice] = rank to f
        }
        return best.mapValues { it.value.second }
    }

    private fun yomiModel(): File? {
        val dir = root() ?: return null
        val cands = dir.listFiles { f -> f.isFile && f.extension.equals("gguf", true) && f.name.contains("yomi", true) }
            ?: return null
        // 有 q8_0 用 q8_0，否则取第一个
        return cands.firstOrNull { it.name.contains("q8_0", true) } ?: cands.firstOrNull()
    }

    override suspend fun listVoices(): List<Voice> {
        val models = ttsModels()
        if (models.isEmpty()) return emptyList()
        // 音色名映射：suqing/linxi/luchuan → 中文显示名
        return models.keys.map { v ->
            val meta = MiliEngineNative.VOICE_META[v]
            Voice(
                shortName = v,
                name = meta?.first ?: v,
                locale = "zh-CN",
                gender = meta?.second ?: "",
                param = "mili · ${models[v]?.let { "%.1f".format(java.util.Locale.ROOT, it.length() / 1024.0 / 1024.0) } ?: "?"}MB",
                desc = "离线神经语音 · 4.5M 参数 · 24kHz",
                sampleRate = 24000,
            )
        }
    }

    override suspend fun synthesize(
        text: String, voice: String,
        speed: Float, volume: Float, pitch: Float
    ): ByteArray {
        val models = ttsModels()
        if (models.isEmpty()) throw RuntimeException("mili 模型未安装（voice/mili 下无 gguf）")
        // 未指定或指定了不存在的 voice → 取第一个可用
        val v = if (voice.isNotBlank() && models.containsKey(voice)) voice else models.keys.first()
        val ttsGguf = models[v] ?: throw RuntimeException("mili 找不到音色模型: $voice")
        val yomi = yomiModel()

        val h = MiliEngineNative.acquire(ttsGguf, yomi)
        val spd = speed.coerceIn(0.25f, 4.0f)
        val pitchShift = pitch.coerceIn(-0.5f, 0.5f)
        val t0 = System.currentTimeMillis()
        val wav = MiliNative.nativeSynthesize(h, text, v, spd, pitchShift, 0)
            ?: run {
                val msg = runCatching { MiliNative.nativeLastError() }.getOrNull().orEmpty()
                throw RuntimeException("mili 合成失败: ${msg.ifBlank { "未知错误" }}")
            }
        var pcm = stripWavHeader(wav)
        MttsLog.d("MiliEng", "synth ok voice=$v bytes=${pcm.size} elapsed=${System.currentTimeMillis() - t0}ms")
        if (pcm.isEmpty()) throw RuntimeException("mili 合成未产出音频")

        // 音高已由原生 pitch_shift 处理；音量走 PCM 增益（与其它引擎口径一致）
        if (volume > 0f && volume != 1.0f) {
            pcm = PcmResampler.gain16BitMono(pcm, volume)
        }
        return pcm
    }

    /** 剥掉 44 字节 RIFF 头，只留 PCM16 单声道数据 */
    private fun stripWavHeader(wav: ByteArray): ByteArray {
        // 标准 44 字节头：从"data" chunk 定位数据起点更稳
        if (wav.size < 44) return ByteArray(0)
        var i = 12
        while (i + 8 <= wav.size) {
            val id = String(wav, i, 4, Charsets.US_ASCII)
            if (id == "data") {
                val size = (wav[i + 4].toInt() and 0xFF) or
                    ((wav[i + 5].toInt() and 0xFF) shl 8) or
                    ((wav[i + 6].toInt() and 0xFF) shl 16) or
                    ((wav[i + 7].toInt() and 0xFF) shl 24)
                val start = i + 8
                val end = if (size > 0 && start + size <= wav.size) start + size else wav.size
                return wav.copyOfRange(start, end)
            }
            val sz = (wav[i + 4].toInt() and 0xFF) or
                ((wav[i + 5].toInt() and 0xFF) shl 8) or
                ((wav[i + 6].toInt() and 0xFF) shl 16) or
                ((wav[i + 7].toInt() and 0xFF) shl 24)
            i += 8 + sz + (sz and 1)
        }
        return wav.copyOfRange(44, wav.size)
    }

    override fun synthesizeStream(text: String, voice: String): Flow<AudioEvent> = flow {
        try {
            val data = synthesize(text, voice)
            if (data.isNotEmpty()) emit(AudioEvent.Chunk(data))
            emit(AudioEvent.TurnEnd)
        } catch (e: Exception) {
            emit(AudioEvent.Error(e.message ?: "合成失败"))
        }
    }.flowOn(Dispatchers.IO)

    override fun warmUpAsync() {
        val models = ttsModels()
        if (models.isEmpty()) return
        Thread {
            try {
                val first = models.values.first()
                MiliEngineNative.acquire(first, yomiModel())
                MttsLog.d("MiliEng", "warmup ok")
            } catch (t: Throwable) {
                MttsLog.w("MiliEng", "warmup failed: ${t.message}")
            }
        }.apply { isDaemon = true; name = "mili-warmup" }.start()
    }
}