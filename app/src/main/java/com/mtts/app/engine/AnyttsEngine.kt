package com.mtts.app.engine

import com.mtts.app.util.MttsLog
import com.mtts.app.util.PcmResampler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/**
 * ★ anytts-zh 离线超轻量中文神经语音引擎（纯 C99 · 零 malloc · 24kHz）。
 *
 * 上游：https://github.com/rgrluo/anytts-zh （Apache-2.0）
 * 架构衍生自 kantiai/kanti-tts（Apache-2.0）。本项目使用 `m_q4` 量化档（3.09 MiB 单文件成品，
 * 权重已随 libanytts_jni.so 编入 APK，无需下载模型 → 引擎始终可用）。
 *
 * ⚠️ 授权边界：预训练女声权重基于 BZNSYP（标贝）非商业科研语料，**仅限非商业科研使用**。
 *    引擎/前端/训练代码为 Apache-2.0；商用需自行用合规语料重训。
 *
 * ⚠️ 语言能力：仅纯普通话中文（20,902 汉字 + 4,448 多音字词表、数字/年份/百分比/变调）。
 *    不支持英文音素 —— 遇到 ASCII 字母时这里转成中文音近字朗读（"OK"→"欧开"、"TTS"→"提提艾斯"），
 *    与 sherpa Piper 的口径一致。
 */
class AnyttsEngine : TtsEngine {
    override val code = "anytts"
    override val name = "anytts 超轻量神经语音"
    override val category = EngineCategory.OFFLINE

    override val status: EngineStatus
        get() = if (AnyttsNative.ensureLoaded()) EngineStatus.READY else EngineStatus.NEEDS_CONFIG

    override suspend fun listVoices(): List<Voice> = listOf(
        Voice(
            shortName = DEFAULT_VOICE,
            name = "anytts 女声",
            locale = "zh-CN",
            gender = "female",
            param = "anytts · m_q4 · 3.1MB",
            desc = "离线超轻量神经语音 · 纯 C99 零 malloc · 24kHz · 仅中文（英文转音近字）",
            sampleRate = SAMPLE_RATE,
        )
    )

    override suspend fun synthesize(
        text: String,
        voice: String,
        speed: Float,
        volume: Float,
        pitch: Float
    ): ByteArray = withContext(Dispatchers.Default) {
        val clean = normalizeForAnytts(text)
        if (clean.isBlank()) throw RuntimeException("anytts 文本为空")

        val spd = (speed.takeIf { it > 0f } ?: 1f).coerceIn(0.5f, 2.0f)
        val t0 = System.currentTimeMillis()
        var pcm = AnyttsNativeEngine.synth(clean, spd, SEED)
        MttsLog.d(
            "AnyttsEng",
            "synth ok bytes=${pcm.size} speed=$spd elapsed=${System.currentTimeMillis() - t0}ms"
        )

        if (pitch != 0f) {
            val ratio = (1f + pitch).coerceIn(0.5f, 2.0f)
            if (ratio != 1f) pcm = PcmResampler.pitchShift16BitMono(pcm, SAMPLE_RATE, ratio)
        }
        if (volume > 0f && volume != 1.0f) {
            pcm = PcmResampler.gain16BitMono(pcm, volume)
        }
        pcm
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
        if (!AnyttsNative.ensureLoaded()) return
        Thread {
            try {
                AnyttsNativeEngine.ensureInit()
                MttsLog.d("AnyttsEng", "warmup ok")
            } catch (t: Throwable) {
                MttsLog.w("AnyttsEng", "warmup failed: ${t.message}")
            }
        }.apply { isDaemon = true; name = "anytts-warmup" }.start()
    }

    companion object {
        const val DEFAULT_VOICE = "zh"
        const val SAMPLE_RATE = 24000

        /** 固定种子 → 同一句文本输出可复现（与 upstream CLI 的 SEED 一致）。 */
        private const val SEED = 0x5EED1234

        /**
         * 英文字母 → 中文音近字（按英文字母名称的国内通用读法）。
         *
         * 注意：不能用「一」（一在四声前会变调成二声，字母连读时音调会飘），改用同音的「伊」；
         * 这里所有字都避开 anytts G2P 的变调触发字（一 / 不 / 三声连读）。
         */
        private val LETTER_TO_CN: Map<Char, String> = mapOf(
            'a' to "诶", 'b' to "比", 'c' to "西", 'd' to "迪", 'e' to "伊", 'f' to "艾弗",
            'g' to "吉", 'h' to "艾尺", 'i' to "爱", 'j' to "杰", 'k' to "开", 'l' to "艾勒",
            'm' to "艾姆", 'n' to "恩", 'o' to "欧", 'p' to "皮", 'q' to "丘", 'r' to "阿尔",
            's' to "艾斯", 't' to "提", 'u' to "优", 'v' to "维", 'w' to "达不溜", 'x' to "艾克斯",
            'y' to "歪", 'z' to "贼"
        )

        /**
         * 把文本转成 anytts 能念的普通话：
         *  - ASCII 字母 → 逐字母中文音近字（anytts 没有英文音素，不转会被 G2P 直接丢弃）；
         *  - 其它不受支持的字符（如 emoji、日文假名）→ 换成空格，避免 G2P 落空。
         * 数字 / 小数点 / 百分号 / 存储单位 / 中文标点由 anytts G2P 原生处理，原样保留。
         */
        fun normalizeForAnytts(text: String): String {
            val sb = StringBuilder(text.length + 16)
            for (ch in text) {
                when {
                    ch.isWhitespace() -> sb.append(' ')
                    ch.code < 128 && ch.isLetter() -> {
                        val cn = LETTER_TO_CN[ch.lowercaseChar()]
                        if (cn != null) sb.append(cn) else sb.append(' ')
                    }
                    ch.code < 128 -> sb.append(ch)                    // ASCII 数字/标点
                    isHan(ch) -> sb.append(ch)                        // 汉字
                    isZhPunctOrDigit(ch) -> sb.append(ch)             // 中文标点、全角数字等
                    else -> sb.append(' ')
                }
            }
            return sb.toString().trim()
        }

        private fun isHan(ch: Char): Boolean = ch.code in 0x4E00..0x9FFF

        private fun isZhPunctOrDigit(ch: Char): Boolean = when (ch) {
            '，', '。', '？', '！', '：', '；', '、', '（', '）', '“', '”', '‘', '’', '—', '…', '·' -> true
            in '０'..'９' -> true
            in '％'..'．' -> true
            else -> false
        }
    }
}