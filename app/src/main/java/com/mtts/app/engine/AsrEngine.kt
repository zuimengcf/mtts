package com.mtts.app.engine

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineZipformer2CtcModelConfig
import com.mtts.app.util.MttsLog
import java.io.File

/**
 * 离线语音识别（ASR）—— 用于给克隆音色自动生成「参考文本」。
 *
 * 为什么需要它：ZipVoice 零样本克隆要求「参考音频 + 逐字对应的文本」。
 * 手动打字既慢又极易错一个字，而错字会直接导致音色飘、有杂音。
 * 用 ASR 自动转录，用户只需改个别错字。
 *
 * 模型：sherpa-onnx-streaming-zipformer-small-ctc-zh（流式 zipformer2 CTC）
 *   目录：{外部私有}/zipvoice/asr/<模型目录>/
 *     model.int8.onnx（或 model.onnx 非量化版）
 *     tokens.txt
 *     bbpe.model（可选，CTC 不需要）
 *
 * ⚠️⚠️ 必须用 OnlineRecognizer，不能用 OfflineRecognizer！
 *
 *   这个模型虽然名字带 "streaming"，但它是 **流式 zipformer2** 结构，
 *   内部把音频按固定 77 帧的 chunk 切分（约 0.77 秒一段）逐块推理，
 *   并携带 encoder 的注意力状态跨 chunk 传递。
 *
 *   如果用 OfflineRecognizer 把整段音频一次喂进去，ONNX 会直接报：
 *     RuntimeError: Got invalid dimensions for input: x
 *      index: 1 Got: 606 Expected: 77
 *   因为流式模型的 encoder 图是按 77 帧写死的（这里 606 = 6 秒 × 101 帧/秒）。
 *
 *   代价是流式模式只能"边听边出"，但对我们没有影响：
 *   参考音频只有 5~15 秒，整段喂完后一次性 decode 完即可。
 *
 * ⚠️ 与 ZipVoice 一样：模型在外部存储，构造时必须传 assetManager = null，
 *    否则 sherpa 会走 assets 路径并 FATAL abort。
 */
object AsrEngine {
    private const val TAG = "Asr"

    /** sherpa 特征提取固定 16kHz / 80 维 mel */
    private const val SAMPLE_RATE = 16000
    private const val FEATURE_DIM = 80

    private var recognizer: OnlineRecognizer? = null
    private var loadedKey: String? = null

    /** ASR 模型根目录 */
    fun asrRoot(): File? =
        VoicePackageManager.root?.parentFile?.let { File(it, "zipvoice/asr") }

    /** 一套可用的 ASR 模型 */
    data class AsrModel(val dir: File, val model: File, val tokens: File) {
        val key: String get() = "${model.absolutePath}|${tokens.absolutePath}"
        /** 是否为量化版本（用于显示） */
        val quantized: Boolean get() = model.name.contains("int8", true)
    }

    /**
     * 扫描可用的 ASR 模型。
     * 优先选 int8（体积小、速度快），没有则选 fp32。
     */
    fun availableModels(): List<AsrModel> {
        val root = asrRoot() ?: return emptyList()
        if (!root.isDirectory) return emptyList()
        val out = ArrayList<AsrModel>()
        val dirs = root.listFiles { f -> f.isDirectory } ?: return emptyList()
        for (d in dirs) {
            val tokens = File(d, "tokens.txt")
            if (!tokens.isFile) continue
            val onnx = d.listFiles { f -> f.extension.equals("onnx", true) }
                ?.sortedWith(compareBy(
                    { !it.name.contains("int8", true) },  // int8 排前
                    { it.name }
                )) ?: continue
            val m = onnx.firstOrNull() ?: continue
            out += AsrModel(d, m, tokens)
        }
        return out.sortedBy { !it.quantized }
    }

    fun defaultModel(): AsrModel? = availableModels().firstOrNull()

    /** 模型是否就位 */
    fun isReady(): Boolean = defaultModel() != null

    @Synchronized
    private fun ensureLoaded(m: AsrModel, numThreads: Int = 2): OnlineRecognizer? {
        recognizer?.let { if (loadedKey == m.key) return it }
        release()
        return try {
            val config = OnlineRecognizerConfig(
                featConfig = FeatureConfig(
                    sampleRate = SAMPLE_RATE,
                    featureDim = FEATURE_DIM,
                ),
                modelConfig = OnlineModelConfig(
                    zipformer2Ctc = OnlineZipformer2CtcModelConfig(
                        model = m.model.absolutePath,
                    ),
                    tokens = m.tokens.absolutePath,
                    numThreads = numThreads,
                    provider = "cpu",
                    debug = false,
                ),
                // 流式识别默认就带端点检测，这里关闭：我们会一次性喂完整段音频
                enableEndpoint = false,
                decodingMethod = "greedy_search",
            )
            val t0 = System.currentTimeMillis()
            val r = OnlineRecognizer(null, config)
            recognizer = r
            loadedKey = m.key
            MttsLog.i(TAG, "加载完成 ${System.currentTimeMillis() - t0}ms " +
                "(${m.model.name}, int8=${m.quantized})")
            r
        } catch (t: Throwable) {
            MttsLog.e(TAG, "加载失败: ${t.message}", t)
            null
        }
    }

    /**
     * 识别一段音频。
     *
     * @param pcm16      PCM16 小端，单声道
     * @param sampleRate 原始采样率（内部会重采样到 16kHz）
     * @return 识别文本；失败返回 null
     */
    fun transcribe(pcm16: ByteArray, sampleRate: Int): String? {
        val m = defaultModel() ?: run {
            MttsLog.w(TAG, "ASR 模型未就位，跳过自动转录")
            return null
        }
        if (pcm16.isEmpty()) return null

        val r = ensureLoaded(m) ?: return null

        return try {
            // sherpa 要 float 且 16kHz
            val pcm16k = if (sampleRate != SAMPLE_RATE)
                com.mtts.app.util.PcmResampler.resample16BitMono(pcm16, sampleRate, SAMPLE_RATE)
            else pcm16
            val f = pcm16ToFloat(pcm16k)

            val t0 = System.currentTimeMillis()
            val stream = r.createStream()
            try {
                stream.acceptWaveform(f, SAMPLE_RATE)
                // 告诉 sherpa 音频结束，否则最后几个 chunk 不会被处理
                stream.inputFinished()
                // 流式：只要还有待处理的数据就继续 decode
                while (r.isReady(stream)) {
                    r.decode(stream)
                }
                val text = r.getResult(stream).text.trim()
                val cost = System.currentTimeMillis() - t0
                val dur = pcm16k.size / 2f / SAMPLE_RATE
                MttsLog.i(TAG, "转写 ${cost}ms 音频=%.2fs 结果: %s".format(dur, text))
                text.ifBlank { null }
            } finally {
                stream.release()
            }
        } catch (t: Throwable) {
            MttsLog.e(TAG, "转写失败: ${t.message}", t)
            null
        }
    }

    /** 识别 WAV 文件（自动解码为 PCM16） */
    fun transcribeWav(wav: File): String? {
        val r = CloneVoiceStore.readWav(wav) ?: return null
        val (pcm, rate, _) = r
        return transcribe(pcm, rate)
    }

    @Synchronized
    fun release() {
        try { recognizer?.release() } catch (_: Throwable) {}
        recognizer = null
        loadedKey = null
    }

    private fun pcm16ToFloat(pcm: ByteArray): FloatArray {
        val n = pcm.size / 2
        val out = FloatArray(n)
        for (i in 0 until n) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            out[i] = (((hi shl 8) or lo)) / 32768f
        }
        return out
    }
}