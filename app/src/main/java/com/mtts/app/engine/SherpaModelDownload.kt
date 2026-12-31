package com.mtts.app.engine

import android.content.Context
import com.mtts.app.util.MttsLog
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * sherpa-onnx 模型下载管理器：
 *  Piper（chaowen / xiaoya）、Matcha、Kokoro、MeloTTS 均从
 *  k2-fsa/sherpa-onnx 官方 release 下载 tar.bz2，解压到 voice/sherpa/<id>/。
 *  不再内置任何模型（开源仓库只含代码，模型按需在线安装）。
 */
object SherpaModelDownload {

    // ★ 源卡死快速识别：connect 短（换源快），read 适中（兼顾慢速稳定源）
    private const val CONNECT_TIMEOUT_MS = 8000L
    private const val READ_TIMEOUT_MS = 60_000L
    // ★ 探测用超短超时：HEAD/断点探测几秒即可判定，别拖累切源
    private const val PROBE_TIMEOUT_MS = 8000L

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            // ★ 强制 HTTP/1.1：h2 连接复用被服务端掐断时报 "Unexpected end of stream"，
            //   大文件长下载走 h2 几乎必踩，禁用后该错误基本消失
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .build()
    }
    // ★ 探测客户端（downloadComplete / 源可达性探测），connect/read 都短，快速判定可用性
    private val probeClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .build()
    }

    data class RemoteFile(
        val url: String,               // GitHub release 地址（tar.bz2 或单文件）
        val asIsName: String? = null,  // 非空=直接落 name；空=按 tar.bz2 解压
        val hfUrl: String? = null      // HF 镜像直链（优先快速通道，失败回落 GitHub）
    )

    data class ModelItem(
        val id: String,
        val label: String,
        val desc: String,
        val family: String,
        val files: List<RemoteFile>,
        val verify: List<String>,
        // ★ HF 国内镜像逐文件下载：repo内路径 → 本地目标文件名（优先快源，失败回落 GitHub tar.bz2）
        val hfFiles: List<Pair<String, String>> = emptyList(),
        // ★ 整包 zip 直链（自有 HF 仓库）：一个包即一套完整模型（onnx + tokens + lexicon + 声码器）。
        //   非空时 install 走 installZipVoiceFromZip，忽略 hfFiles / files。
        val zipUrl: String? = null,
        // ★ 落盘根：null = voice/sherpa/<id>（TTS 模型）；
        //   "asr" = zipvoice/asr/<id>（ASR 模型，AsrEngine 只扫这个目录）。
        val rootKind: String? = null
    )

    private const val BASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download"
    // ★ 自有 HF 仓库（zuimengqm/zipvoice-distill-zh-en-emilia）整包 zip 直链前缀。
    //   走 hf-mirror（国内可直连、支持 Range），失败回落到 huggingface.co。
    private const val ZIP_BASE = "https://hf-mirror.com/zuimengqm/zipvoice-distill-zh-en-emilia/resolve/main/"
    // ★ HF 国内镜像（hf-mirror.com，实测 206 断点续传 + ~1.7MB/s），优先快速通道
    private const val HF = "https://hf-mirror.com"

    /** 可下载模型目录（按 id 排序稳定） */
    val models: List<ModelItem> = listOf(
        ModelItem(
            id = "piper-chaowen",
            label = "Piper 超文（中文）",
            desc = "22050Hz 单音色 · 纯中文（超文 CC0 数据集）· 约 58MB",
            family = "vits",
            files = listOf(
                RemoteFile("$BASE/tts-models/vits-piper-zh_CN-chaowen-medium.tar.bz2")
            ),
            verify = listOf("zh_CN-chaowen-medium.onnx", "lexicon.txt", "tokens.txt"),
            hfFiles = listOf(
                // piper 超文: csukuangfj2/vits-piper-zh_CN-chaowen-medium（HF 快源）
                "csukuangfj2/vits-piper-zh_CN-chaowen-medium/zh_CN-chaowen-medium.onnx" to "zh_CN-chaowen-medium.onnx",
                "csukuangfj2/vits-piper-zh_CN-chaowen-medium/zh_CN-chaowen-medium.onnx.json" to "zh_CN-chaowen-medium.onnx.json",
                "csukuangfj2/vits-piper-zh_CN-chaowen-medium/tokens.txt" to "tokens.txt",
                "csukuangfj2/vits-piper-zh_CN-chaowen-medium/lexicon.txt" to "lexicon.txt",
                "csukuangfj2/vits-piper-zh_CN-chaowen-medium/date.fst" to "date.fst",
                "csukuangfj2/vits-piper-zh_CN-chaowen-medium/number.fst" to "number.fst",
                "csukuangfj2/vits-piper-zh_CN-chaowen-medium/phone.fst" to "phone.fst"
            )
        ),
        ModelItem(
            id = "piper-xiaoya",
            label = "Piper 小雅（中文）",
            desc = "22050Hz 单音色 · 纯中文（小雅 Non-commercial 数据集）· 约 58MB",
            family = "vits",
            files = listOf(
                RemoteFile("$BASE/tts-models/vits-piper-zh_CN-xiao_ya-medium.tar.bz2")
            ),
            verify = listOf("zh_CN-xiao_ya-medium.onnx", "lexicon.txt", "tokens.txt"),
            hfFiles = listOf(
                // piper 小雅: csukuangfj2/vits-piper-zh_CN-xiao_ya-medium（HF 快源）
                "csukuangfj2/vits-piper-zh_CN-xiao_ya-medium/zh_CN-xiao_ya-medium.onnx" to "zh_CN-xiao_ya-medium.onnx",
                "csukuangfj2/vits-piper-zh_CN-xiao_ya-medium/zh_CN-xiao_ya-medium.onnx.json" to "zh_CN-xiao_ya-medium.onnx.json",
                "csukuangfj2/vits-piper-zh_CN-xiao_ya-medium/tokens.txt" to "tokens.txt",
                "csukuangfj2/vits-piper-zh_CN-xiao_ya-medium/lexicon.txt" to "lexicon.txt",
                "csukuangfj2/vits-piper-zh_CN-xiao_ya-medium/date.fst" to "date.fst",
                "csukuangfj2/vits-piper-zh_CN-xiao_ya-medium/number.fst" to "number.fst",
                "csukuangfj2/vits-piper-zh_CN-xiao_ya-medium/phone.fst" to "phone.fst"
            )
        ),
        ModelItem(
            id = "matcha-zh-baker",
            label = "Matcha 中文",
            desc = "22050Hz 单音色 · 声学 75MB + 声码器 54MB · 纯中文（英文 OOV 丢弃）",
            family = "matcha",
            files = listOf(
                RemoteFile("$BASE/tts-models/matcha-icefall-zh-baker.tar.bz2"),
                RemoteFile("$BASE/vocoder-models/vocos-22khz-univ.onnx", "vocos-22khz-univ.onnx")
            ),
            verify = listOf("model-steps-3.onnx", "vocos-22khz-univ.onnx", "tokens.txt"),
            hfFiles = listOf(
                // matcha: csukuangfj/matcha-icefall-zh-baker
                "csukuangfj/matcha-icefall-zh-baker/model-steps-3.onnx" to "model-steps-3.onnx",
                "csukuangfj/matcha-icefall-zh-baker/tokens.txt" to "tokens.txt",
                "csukuangfj/matcha-icefall-zh-baker/lexicon.txt" to "lexicon.txt",
                // vocos 声码器: k2-fsa/sherpa-onnx-models
                "k2-fsa/sherpa-onnx-models/vocoder-models/vocos-22khz-univ.onnx" to "vocos-22khz-univ.onnx"
            )
        ),
        ModelItem(
            id = "kokoro-multi-lang-v1_1",
            label = "Kokoro v1.1（103 音色）",
            desc = "24000Hz · 中英多说话人 · int8 量化版",
            family = "kokoro",
            files = listOf(
                RemoteFile("$BASE/tts-models/kokoro-int8-multi-lang-v1_1.tar.bz2")
            ),
            verify = listOf("model.int8.onnx", "voices.bin", "tokens.txt", "G_kokoro.json"),
            hfFiles = listOf(
                // kokoro: csukuangfj/kokoro-int8-multi-lang-v1_1
                "csukuangfj/kokoro-int8-multi-lang-v1_1/model.int8.onnx" to "model.int8.onnx",
                "csukuangfj/kokoro-int8-multi-lang-v1_1/voices.bin" to "voices.bin",
                "csukuangfj/kokoro-int8-multi-lang-v1_1/tokens.txt" to "tokens.txt",
                "csukuangfj/kokoro-int8-multi-lang-v1_1/lexicon-zh.txt" to "lexicon-zh.txt",
                "csukuangfj/kokoro-int8-multi-lang-v1_1/lexicon-us-en.txt" to "lexicon-us-en.txt"
            )
        ),
        ModelItem(
            // ★ ASR 语音识别（克隆录音自动转文字）。
            //   以前这套模型既没打包进 APK，也没有下载入口 —— 别人装完 App 后
            //   「ASR 未就位」，只能自己往 Android/data 里手工塞文件。
            //   现在正式纳入下载列表，落到 zipvoice/asr/<id>/（AsrEngine 只扫这里）。
            id = "asr-zipformer-ctc-zh-int8",
            label = "语音识别 ASR（中文）",
            desc = "16000Hz · 中英混说 · int8 量化 · 约 26MB（克隆时自动把录音转成文字）",
            family = "asr",
            files = emptyList(),
            verify = listOf("model.int8.onnx", "tokens.txt"),
            rootKind = "asr",
            hfFiles = listOf(
                // csukuangfj/sherpa-onnx-streaming-zipformer-small-ctc-zh-int8-2025-04-01
                "csukuangfj/sherpa-onnx-streaming-zipformer-small-ctc-zh-int8-2025-04-01/model.int8.onnx" to "model.int8.onnx",
                "csukuangfj/sherpa-onnx-streaming-zipformer-small-ctc-zh-int8-2025-04-01/tokens.txt" to "tokens.txt",
                "csukuangfj/sherpa-onnx-streaming-zipformer-small-ctc-zh-int8-2025-04-01/bbpe.model" to "bbpe.model"
            )
        ),
        ModelItem(
            // ZipVoice int8 量化版：clone 任务的基座模型（fp32 也靠它补 lexicon/espeak/声码器）。
            // HF 直链逐文件下；encoder/decoder/tokens 来自 k2-fsa/ZipVoice zipvoice_distill_int8，
            // lexicon/espeak-ng-data/声码器 HF 无对应仓库，装完自动从镜像仓补齐（见 installFinish）。
            id = "zipvoice-distill-int8",
            label = "ZipVoice int8（克隆·基座）",
            desc = "24000Hz · 中英克隆 · int8 量化（快速档）· 整包约 186MB",
            family = "zipvoice",
            files = emptyList(),
            verify = listOf("encoder.onnx", "decoder.onnx", "tokens.txt", "lexicon.txt"),
            // ★ 自有 HF 仓库整包（encoder/decoder/tokens/lexicon/vocos 五件齐备，平铺无嵌套）
            zipUrl = ZIP_BASE + "zv-int8.zip",
            hfFiles = emptyList()
        ),
        ModelItem(
            // ZipVoice fp32 非量化版：官方 GitHub release 455MB 单包太大且 GitHub 不可达，
            // 改从 HF k2-fsa/ZipVoice 逐文件下（hf-mirror 206 断点续传）。
            // 注意 HF 侧文件名与 sherpa 命名不同：text_encoder→encoder，fm_decoder→decoder。
            // lexicon/espeak/声码器 HF 无对应仓库，装完自动从已装 int8 目录补齐（见 installFinish）。
            id = "zipvoice-distill-fp32",
            label = "ZipVoice fp32（克隆·非量化）",
            desc = "24000Hz · 中英克隆 · fp32 非量化（音质上限更高，速度慢约4倍）· 整包约 551MB",
            family = "zipvoice",
            files = emptyList(),
            verify = listOf("encoder.onnx", "decoder.onnx", "tokens.txt", "lexicon.txt"),
            zipUrl = ZIP_BASE + "zv-fp32.zip",
            hfFiles = emptyList()
        ),
        ModelItem(
            id = "vits-melo-tts-zh_en",
            label = "MeloTTS 中英",
            desc = "44100Hz 单音色 · 中英混读 · MIT 许可",
            family = "vits",
            files = listOf(
                RemoteFile("$BASE/tts-models/vits-melo-tts-zh_en.tar.bz2")
            ),
            verify = listOf("lexicon.txt", "tokens.txt"),
            hfFiles = listOf(
                // melo-zh_en: csukuangfj/vits-melo-tts-zh_en
                "csukuangfj/vits-melo-tts-zh_en/model.int8.onnx" to "model.int8.onnx",
                "csukuangfj/vits-melo-tts-zh_en/tokens.txt" to "tokens.txt",
                "csukuangfj/vits-melo-tts-zh_en/lexicon.txt" to "lexicon.txt"
            )
        ),
        // ★★ zv-fix99：mili-tts 离线神经语音（4.5M 参数 · 单音色 4.82MiB · Apache-2.0 可商用）
        //   模型是 GGUF，推理走 libmili_jni.so；落盘到 voice/mili/（rootKind="mili"）。
        //   三个声音 + 一个神经多音字前端（可选，装了更准），合计约 16MB。
        ModelItem(
            id = "mili-suqing",
            label = "mili 苏晴（女声）",
            desc = "24000Hz · 离线神经语音 4.5M 参数 · Apache-2.0 · 4.82MiB",
            family = "mili",
            files = emptyList(),
            verify = listOf("mili-tts-zh-suqing-q8_0.gguf"),
            hfFiles = listOf(
                "kevinzhow/mili-tts/mili-tts-zh/mili-tts-zh-suqing-q8_0.gguf" to "mili-tts-zh-suqing-q8_0.gguf"
            ),
            rootKind = "mili"
        ),
        ModelItem(
            id = "mili-linxi",
            label = "mili 林溪（女声）",
            desc = "24000Hz · 离线神经语音 4.5M 参数 · Apache-2.0 · 4.82MiB",
            family = "mili",
            files = emptyList(),
            verify = listOf("mili-tts-zh-linxi-q8_0.gguf"),
            hfFiles = listOf(
                "kevinzhow/mili-tts/mili-tts-zh/mili-tts-zh-linxi-q8_0.gguf" to "mili-tts-zh-linxi-q8_0.gguf"
            ),
            rootKind = "mili"
        ),
        ModelItem(
            id = "mili-luchuan",
            label = "mili 陆川（男声）",
            desc = "24000Hz · 离线神经语音 4.5M 参数 · Apache-2.0 · 4.82MiB",
            family = "mili",
            files = emptyList(),
            verify = listOf("mili-tts-zh-luchuan-q8_0.gguf"),
            hfFiles = listOf(
                "kevinzhow/mili-tts/mili-tts-zh/mili-tts-zh-luchuan-q8_0.gguf" to "mili-tts-zh-luchuan-q8_0.gguf"
            ),
            rootKind = "mili"
        ),
        ModelItem(
            id = "mili-yomi-zh",
            label = "mili 多音字前端（推荐）",
            desc = "2.86MiB · 神经多音字/停顿预测，多音字正确率 93.7%→98.5%",
            family = "mili",
            files = emptyList(),
            verify = listOf("mili-yomi-zh-q8_0.gguf"),
            hfFiles = listOf(
                "kevinzhow/mili-tts/mili-yomi-zh/mili-yomi-zh-q8_0.gguf" to "mili-yomi-zh-q8_0.gguf"
            ),
            rootKind = "mili"
        )
    )

    /** Kokoro v1.1 103 说话人名册（sid 顺序，官方模型页核对） */
    private val kokoroSpeakersJson: String by lazy {
        val names = listOf(
            "af_maple", "af_sol", "bf_vale",
            "zf_001", "zf_002", "zf_003", "zf_004", "zf_005", "zf_006", "zf_007", "zf_008",
            "zf_017", "zf_018", "zf_019", "zf_021", "zf_022", "zf_023", "zf_024", "zf_026",
            "zf_027", "zf_028", "zf_032", "zf_036", "zf_038", "zf_039", "zf_040", "zf_042",
            "zf_043", "zf_044", "zf_046", "zf_047", "zf_048", "zf_049", "zf_051", "zf_059",
            "zf_060", "zf_067", "zf_070", "zf_071", "zf_072", "zf_073", "zf_074", "zf_075",
            "zf_076", "zf_077", "zf_078", "zf_079", "zf_083", "zf_084", "zf_085", "zf_086",
            "zf_087", "zf_088", "zf_090", "zf_092", "zf_093", "zf_094", "zf_099",
            "zm_009", "zm_010", "zm_011", "zm_012", "zm_013", "zm_014", "zm_015", "zm_016",
            "zm_020", "zm_025", "zm_029", "zm_030", "zm_031", "zm_033", "zm_034", "zm_035",
            "zm_037", "zm_041", "zm_045", "zm_050", "zm_052", "zm_053", "zm_054", "zm_055",
            "zm_056", "zm_057", "zm_058", "zm_061", "zm_062", "zm_063", "zm_064", "zm_065",
            "zm_066", "zm_068", "zm_069", "zm_080", "zm_081", "zm_082", "zm_089", "zm_091",
            "zm_095", "zm_096", "zm_097", "zm_098", "zm_100"
        )
        check(names.size == 103) { "kokoro speakers must be 103, got ${names.size}" }
        val sb = StringBuilder("{\"speakers\":[")
        names.forEachIndexed { i, n ->
            if (i > 0) sb.append(',')
            sb.append('"').append(n).append('"')
        }
        sb.append("]}")
        sb.toString()
    }

    /** 目标模型目录：voice/sherpa/<id>/ ；ASR 模型落 zipvoice/asr/<id>/ */
    fun modelDir(ctx: Context, item: ModelItem): File {
        // ★ ASR 必须落到 AsrEngine.asrRoot()（zipvoice/asr），它只扫那个目录。
        //   放到 voice/sherpa 下等于下了也用不上。
        if (item.rootKind == "asr") {
            val root = AsrEngine.asrRoot()
                ?: File(ctx.getExternalFilesDir(null), "zipvoice/asr")
            return File(root, item.id)
        }
        // ★ zv-fix99：mili 模型直接落 voice/mili/（MiliEngine 扫描该目录下的 *.gguf，不再分子目录）
        if (item.rootKind == "mili") {
            return VoicePackageManager.externalEngineDir("mili")
                ?: File(ctx.getExternalFilesDir(null), "voice/mili")
        }
        val root = VoicePackageManager.externalEngineDir("sherpa")
            ?: File(ctx.getExternalFilesDir(null), "voice/sherpa")
        return File(root, item.id)
    }

    /**
     * 模型真实落盘目录。
     *
     * ★ ZipVoice 整包 zip 走的是 ZipVoiceEngine.modelRoot()（…/zipvoice/models/<id>），
     *   而普通模型走 voice/sherpa/<id>。这两个目录完全不同 —— 之前
     *   isInstalled / uninstall / installedSizeMB 一律只看 modelDir()，
     *   于是 ZipVoice 下载完成后仍显示「未安装」、点卸载删的是个空目录。
     */
    fun targetDir(ctx: Context, item: ModelItem): File =
        if (item.family == "zipvoice" && item.zipUrl != null) {
            ZipVoiceEngine.modelRoot()?.let { File(it, item.id) } ?: modelDir(ctx, item)
        } else {
            modelDir(ctx, item)
        }

    /** 是否已完整安装（关键文件齐全） */
    fun isInstalled(ctx: Context, item: ModelItem): Boolean {
        val dir = targetDir(ctx, item)
        if (!item.verify.all { File(dir, it).isFile }) return false
        // ★ ZipVoice 额外要求声码器：优先模型目录内，其次 models 根目录共用那一份。
        if (item.family == "zipvoice") {
            fun hasVoc(d: File?): Boolean = d?.listFiles { f ->
                f.isFile && f.extension.equals("onnx", true) && f.name.contains("vocos", true)
            }?.isNotEmpty() == true
            if (!hasVoc(dir) && !hasVoc(dir.parentFile)) return false
        }
        return true
    }

    /** 已安装模型体积（MB） */
    fun installedSizeMB(ctx: Context, item: ModelItem): String {
        val dir = targetDir(ctx, item)
        // ★ zv-fix99：mili 多条目共用 voice/mili 目录，只统计本条目的 gguf，避免显示成全家桶大小
        if (item.rootKind == "mili") {
            val bytes = item.verify.sumOf { n -> File(dir, n).let { if (it.isFile) it.length() else 0L } }
            return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0)
        }
        val bytes = if (dir.isDirectory) dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } else 0L
        return String.format(java.util.Locale.ROOT, "%.0f MB", bytes / 1024.0 / 1024.0)
    }

    /** 卸载（删除整个模型目录） */
    fun uninstall(ctx: Context, item: ModelItem): Boolean {
        // ZipVoice 先把可能占用的引擎释放掉，否则文件被 ORT 句柄占着删不干净
        if (item.family == "zipvoice") {
            try { ZipVoiceEngine.release() } catch (_: Throwable) {}
        }
        // ★ zv-fix99：mili 多个条目共用 voice/mili 目录，只删自己的文件，不能整目录删
        if (item.rootKind == "mili") {
            try { MiliEngineNative.release() } catch (_: Throwable) {}
            val dir = targetDir(ctx, item)
            var ok = true
            for (name in item.verify) {
                val f = File(dir, name)
                if (f.isFile && !f.delete()) ok = false
            }
            return ok
        }
        return targetDir(ctx, item).deleteRecursively()
    }

    /** 下载并安装模型到 voice/sherpa/<id>/；成功后返回提示文本 */
    fun install(ctx: Context, item: ModelItem, onProgress: (Float) -> Unit): String {
        // ★ OOM 防护：下载前释放全部常驻模型（Kokoro/Matcha/Melo 的 ORT session + 词典 + voices），
        //   腾出堆空间给下载缓冲与 OkHttp HTTP/2 SegmentPool，避免叠爆堆导致 UNCAUGHT OutOfMemoryError。
        SherpaOnnxEngine.releaseAllModels()
        val dir = modelDir(ctx, item)
        dir.mkdirs()

        // ★ 下载全程挂进度通知：178MB / 526MB 要下几分钟，用户切走后
        //   Compose 进度条看不见，只能靠通知栏判断是在下还是卡住了。
        //   进度回调经过这里统一折算成百分比 + 已下体积文案。
        ModelDownloadNotifier.progress(ctx, item.label, 0, "准备中…")
        val notified: (Float) -> Unit = { p ->
            val pct = (p * 100).toInt().coerceIn(0, 100)
            // p 到 1.0 表示下载完成、进入解包；解包阶段体积不再变化
            if (p < 1f) {
                ModelDownloadNotifier.progress(ctx, item.label, pct, "$pct%")
            } else {
                ModelDownloadNotifier.progress(
                    ctx, item.label, 100, "下载完成，正在解压安装…", unpacking = true,
                )
            }
            onProgress(p)
        }

        return try {
            val msg = installInner(ctx, item, dir, notified)
            ModelDownloadNotifier.success(ctx, item.label, msg)
            msg
        } catch (t: Throwable) {
            ModelDownloadNotifier.failed(
                ctx, item.label, t.message ?: "下载中断，请检查网络后重试",
            )
            throw t
        }
    }

    private fun installInner(
        ctx: Context,
        item: ModelItem,
        dir: File,
        onProgress: (Float) -> Unit,
    ): String {
        // ★ ZipVoice 走自有 HF 仓库整包 zip（一个包就是一套完整模型，含 lexicon + 声码器），
        //   不再拼零散文件、不再依赖 gh-proxy/GitHub 的 tar.bz2。
        if (item.family == "zipvoice" && item.zipUrl != null) {
            return installZipVoiceFromZip(ctx, item, item.zipUrl, onProgress)
        }
        // 其余模型：HF 国内镜像逐文件下载（快源，实测 ~1.7MB/s + 206 断点续传）。
        //   已彻底移除 GitHub 下载回退：GitHub 及其所有代理镜像在本机网络均 DNS 解析失败
        //   （日志铁证 Unable to resolve host），反复探测只会白等超时并叠爆堆引发 OOM。
        if (item.hfFiles.isEmpty()) {
            MttsLog.w("SherpaDl", "model ${item.id} has no HF mapping, cannot download")
            throw RuntimeException("${item.label} 未配置下载源（HF 仓库缺失）")
        }
if (!installFromHf(ctx, item, dir, onProgress)) {
            throw RuntimeException("${item.label} 从 HF 镜像下载失败，请检查网络后重试")
        }
        return installFinish(ctx, item, onProgress)
    }

    /** HF 逐文件下载到目标目录；全部成功返回 true，任一失败删除已下文件返回 false。 */
    private fun installFromHf(ctx: Context, item: ModelItem, dir: File, onProgress: (Float) -> Unit): Boolean {
        MttsLog.d("SherpaDl", "HF mirror download start: ${item.id} (${item.hfFiles.size} files)")
        val cacheDir = File(ctx.cacheDir, "sherpa_dl").apply { mkdirs() }
        val n = item.hfFiles.size
        var doneFiles = 0
        for ((repoPath, targetName) in item.hfFiles) {
            // repoPath 形如 "owner/repo/sub/file.onnx" → resolve 直链（首两段是 owner/repo）
            val segs = repoPath.split('/')
            val resolver = if (segs.size >= 3) {
                "${segs[0]}/${segs[1]}/resolve/main/${segs.drop(2).joinToString("/")}"
            } else repoPath
            val hfUrl = "$HF/$resolver"
            val localName = targetName.substringAfterLast('/')
            val tmp = File(cacheDir, "hf_$localName.part")
            try {
                var p0 = doneFiles.toFloat() / n
                val needFetch = !(tmp.isFile && tmp.length() > 0 && downloadComplete(hfUrl, tmp))
                if (needFetch) {
                    MttsLog.d("SherpaDl", "HF fetch: $localName (have ${if (tmp.isFile) tmp.length() else 0L})")
                    // ★ 大文件（>8MB）一律走分块短连接：decoder 124MB 走长连接必被掐断
                    downloadChunked(hfUrl, tmp) { p -> onProgress(p0 + p / n) }
                } else {
                    MttsLog.d("SherpaDl", "HF reuse: $localName (${tmp.length()}B)")
                    onProgress(p0 + 1f / n)
                }
                val dest = File(dir, targetName)
                dest.parentFile?.mkdirs()
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
                doneFiles++
                onProgress(doneFiles.toFloat() / n)
            } catch (t: Throwable) {
                MttsLog.w("SherpaDl", "HF download failed for $localName: ${t.message}")
                try { tmp.delete() } catch (_: Throwable) {}
                // ★ 保留 dir 里已成功下好的文件，下次只补缺件（之前整目录删导致反复全量重下）
                throw RuntimeException("${item.label}：$localName 下载失败（${t.message}）", t)
            }
        }
        return true
    }

    /** 收尾：Kokoro 自动生成名册 + zipvoice 补齐挪位 + 校验缺失回滚。 */
    private fun installFinish(ctx: Context, item: ModelItem, onProgress: (Float) -> Unit = {}): String {
        val dir = modelDir(ctx, item)
        // ZipVoice：HF 只提供 encoder/decoder/tokens，其余从已装 int8 模型目录补齐，
        // 然后把整个目录挪到 ZipVoiceEngine.modelRoot()（扫描根），否则引擎看不到。
        if (item.family == "zipvoice") {
            val zvRoot = ZipVoiceEngine.modelRoot()
                ?: throw RuntimeException("ZipVoice 模型根不可用")
            if (item.id == "zipvoice-distill-int8") {
                // int8 条目：完整单包（gh-proxy 直链 109MB，含 lexicon/espeak-ng-data/vocos/voices），
                // 解包提取缺失件后与 HF 已下的 onnx 合并。
                val ghUrl = "https://gh-proxy.com/https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/sherpa-onnx-zipvoice-distill-int8-zh-en-emilia.tar.bz2"
                val cacheDir = File(ctx.cacheDir, "sherpa_dl").apply { mkdirs() }
                val tbz = File(cacheDir, "zipvoice_int8_full.tar.bz2")
                // ★ 总是走分块下载：内部会 HEAD 对比总大小，已下满则立即返回、未下满则从断点续；
                //   绝不再凭"文件存在"就当成完整包（半截包解压必报 Unexpected end of stream）。
                downloadChunked(ghUrl, tbz, onProgress)
                val exDir = File(cacheDir, "zipvoice_int8_ex")
                exDir.deleteRecursively(); exDir.mkdirs()
                try {
                    extractTarBz2(tbz, exDir)
                } catch (t: Throwable) {
                    // 解包失败 → 残包不可信，删掉让下次重新分块下载
                    MttsLog.w("SherpaDl", "extract failed, drop corrupt archive: ${t.message}")
                    try { tbz.delete() } catch (_: Throwable) {}
                    throw t
                }
                // 从完整包提取缺失文件
                for (name in listOf("lexicon.txt", "tokens.txt")) {
                    if (!File(dir, name).isFile) {
                        val src = File(exDir, name)
                        if (src.isFile) src.copyTo(File(dir, name), overwrite = true)
                    }
                }
                // ★ encoder/decoder 兜底：HF 逐文件若失败，从完整包里补（含 int8 后缀命名映射）
                val encSrc = exDir.walkTopDown().firstOrNull { it.isFile && it.name.equals("encoder.int8.onnx", true) }
                    ?: exDir.walkTopDown().firstOrNull { it.isFile && it.name.equals("text_encoder_int8.onnx", true) }
                if (encSrc != null && !File(dir, "encoder.int8.onnx").isFile) {
                    encSrc.copyTo(File(dir, "encoder.int8.onnx"), overwrite = true)
                }
                val decSrc = exDir.walkTopDown().firstOrNull { it.isFile && it.name.equals("decoder.int8.onnx", true) }
                    ?: exDir.walkTopDown().firstOrNull { it.isFile && it.name.equals("fm_decoder_int8.onnx", true) }
                if (decSrc != null && !File(dir, "decoder.int8.onnx").isFile) {
                    decSrc.copyTo(File(dir, "decoder.int8.onnx"), overwrite = true)
                }
                val espSrc = exDir.walkTopDown().firstOrNull { it.isDirectory && it.name == "espeak-ng-data" }
                if (espSrc != null && !File(dir, "espeak-ng-data").isDirectory) {
                    espSrc.copyRecursively(File(dir, "espeak-ng-data"), overwrite = true)
                }
                val vocSrc = exDir.walkTopDown().firstOrNull {
                    it.isFile && it.name.contains("vocos", true) && it.extension.equals("onnx", true)
                }
                vocSrc?.let { if (!File(dir, it.name).isFile) it.copyTo(File(dir, it.name), overwrite = true) }
                // ★ 最终校验：encoder/decoder/vocos 必须配齐，否则报错回滚，不留半套模型
                val haveEnc = dir.walkTopDown().any { it.isFile && it.name.startsWith("encoder", true) && it.extension.equals("onnx", true) }
                val haveDec = dir.walkTopDown().any { it.isFile && it.name.startsWith("decoder", true) && it.extension.equals("onnx", true) }
                // 声码器：本目录内有，或 zipvoice/models 根目录已有共享副本
                val haveVoc = dir.walkTopDown().any { it.isFile && it.name.contains("vocos", true) && it.extension.equals("onnx", true) } ||
                    (zvRoot.listFiles { f -> f.isFile && f.name.contains("vocos", true) && f.extension.equals("onnx", true) }?.isNotEmpty() == true)
                tbz.delete(); exDir.deleteRecursively()
                if (!haveEnc || !haveDec || !haveVoc) {
                    dir.deleteRecursively()
                    val miss = buildList {
                        if (!haveEnc) add("encoder")
                        if (!haveDec) add("decoder")
                        if (!haveVoc) add("vocos 声码器")
                    }
                    throw RuntimeException("int8 包校验失败：缺 ${miss.joinToString("+")}，已回滚（可重试）")
                }
            } else {
                // fp32：从已装 int8 目录补 lexicon / espeak-ng-data / 声码器
                val int8 = ZipVoiceEngine.availableModels().firstOrNull { !it.dir.name.contains("fp32") }
                    ?: throw RuntimeException("请先安装 ZipVoice int8 模型（fp32 需复用其词典与声码器）")
                val lex = File(int8.dir, "lexicon.txt")
                if (lex.isFile) lex.copyTo(File(dir, "lexicon.txt"), overwrite = true)
                val esp = File(int8.dir, "espeak-ng-data")
                if (esp.isDirectory && !File(dir, "espeak-ng-data").isDirectory) {
                    esp.copyRecursively(File(dir, "espeak-ng-data"), overwrite = true)
                }
                File(dir, "vocos_24khz.onnx").let { voc ->
                    if (!voc.isFile) int8.vocoder.copyTo(voc, overwrite = true)
                }
            }
            // 挪到 zipvoice 模型扫描根：voice/zipvoice/models/<id>
            val dest = File(zvRoot, item.id)
            if (dest.exists()) dest.deleteRecursively()
            zvRoot.mkdirs()
            if (!dir.renameTo(dest)) {
                dir.copyRecursively(dest, overwrite = true)
                dir.deleteRecursively()
            }
            return "安装完成：${item.label}（已放入 ${dest.name}，关闭「使用 int8 量化模型」即可启用）"
        }
        // Kokoro：官方包无说话人名册 → 自动生成 G_kokoro.json
        if (item.family == "kokoro" && !File(dir, "G_kokoro.json").isFile) {
            File(dir, "G_kokoro.json").writeText(kokoroSpeakersJson)
        }
        // 校验，失败回滚
        val missing = item.verify.filter { !File(dir, it).isFile }
        if (missing.isNotEmpty()) {
            MttsLog.d("SherpaDl", "verify failed, rollback model=${item.id} missing=${missing.joinToString()}")
            // ★ zv-fix99：mili 多条目共用 voice/mili 目录，回滚只能删自己的文件
            if (item.rootKind == "mili") item.verify.forEach { File(dir, it).delete() }
            else dir.deleteRecursively()
            throw RuntimeException("模型文件缺失，已回滚：${missing.joinToString()}")
        }
        MttsLog.d("SherpaDl", "install ok model=${item.id} dir=${dir.path}")
        return "安装完成：${item.label}"
    }

    /**
     * ZipVoice 整包安装：从自有 HF 仓库下载 zip（含 encoder/decoder/tokens/lexicon/vocos），
     * 解压并校验后整体移到 zipvoice/models/<id>/。
     *
     * 为什么改成整包：此前靠「HF 零散 onnx + gh-proxy 的 109MB tar.bz2 补 lexicon」两段拼装，
     * 长连接反复被掐断、HEAD 探测被代理拒，失败点极多。整包只有一个下载任务，且 lexicon
     * 与声码器都在包内，不再依赖设备上的历史遗留文件。
     */
    private fun installZipVoiceFromZip(ctx: Context, item: ModelItem, rawUrl: String, onProgress: (Float) -> Unit): String {
        val zvRoot = ZipVoiceEngine.modelRoot() ?: throw RuntimeException("ZipVoice 模型根不可用")
        val cacheDir = File(ctx.cacheDir, "sherpa_dl").apply { mkdirs() }
        val zipFile = File(cacheDir, "${item.id}.zip")
        val url = hfDownloadUrl(rawUrl)
        MttsLog.d("SherpaDl", "zipvoice zip install: ${item.id} <- $url")

        // ★★ 残包自动重下。
        //   实测过一次真实的坑：上一次下载中途被打断，文件长度被 setLength 预撑到完整大小，
        //   于是 downloadChunked 认为「已下完」直接返回，解压到一半报
        //   `invalid entry CRC (expected 0xfe68dc1f but got 0x759b1f2d)`，
        //   用户必须再点一次下载才能恢复 —— 白等 3 分钟的下载。
        //
        //   这里做最多两轮：第一轮若解压失败，删包重下再来一次。
        var attempt = 0
        while (true) {
            attempt++
            try {
                // 下载占进度 0..0.85；已下满则内部直接返回，不重复下载
                downloadChunked(url, zipFile) { p -> onProgress(p * 0.85f) }
            } catch (t: Throwable) {
                // 下满整包前失败 → 保留分块文件供续传（downloadChunked 已按块对齐），这里只补上下文
                throw RuntimeException("${item.label} 整包下载失败（${t.message}）", t)
            }
            onProgress(0.88f)
            val exDir = File(cacheDir, "${item.id}_ex")
            exDir.deleteRecursively(); exDir.mkdirs()
            try {
                unzipTo(zipFile, exDir)
            } catch (t: Throwable) {
                MttsLog.w("SherpaDl", "unzip failed (attempt $attempt), drop archive: ${t.message}")
                try { zipFile.delete() } catch (_: Throwable) {}
                exDir.deleteRecursively()
                if (attempt < 2) {
                    // 残包已删 → 下一轮会从头重下，不必让用户再点一次
                    MttsLog.i("SherpaDl", "残包已删除，自动重新下载（第 2 轮）")
                    continue
                }
                throw RuntimeException(
                    "${item.label} 解压失败（${t.message}），已删残包，请再试一次", t
                )
            }
            break
        }
        val exDir = File(cacheDir, "${item.id}_ex")
        onProgress(0.95f)
        // zip 内若有顶层目录，把文件拉平到 exDir
        flattenOnnx(exDir)
        // 校验必需五件
        val need = listOf("encoder.onnx", "decoder.onnx", "tokens.txt", "lexicon.txt")
        val miss = need.filter { !File(exDir, it).isFile }
        var voc = exDir.listFiles { f -> f.isFile && f.name.contains("vocos", true) && f.extension.equals("onnx", true) }?.firstOrNull()
        // ★ 声码器兜底：zip 若没带 vocos，而 models 根目录已有一份（之前手动放的/别的包带的），
        //   直接共用那一份即可 —— 与 ZipVoiceEngine.findVocoder 的「模型目录 → models 根」查找顺序一致。
        if (voc == null) {
            val shared = File(zvRoot, "vocos_24khz.onnx").takeIf { it.isFile }
                ?: zvRoot.listFiles { f ->
                    f.isFile && f.extension.equals("onnx", true) && f.name.contains("vocos", true)
                }?.sortedBy { it.name }?.firstOrNull()
            if (shared != null) {
                MttsLog.i("SherpaDl", "zip 未含声码器，复用 models 根目录的 ${shared.name}")
                voc = shared
            }
        }
        if (miss.isNotEmpty() || voc == null) {
            exDir.deleteRecursively()
            val m = miss.toMutableList().also { if (voc == null) it.add("vocos*.onnx") }
            throw RuntimeException("${item.label} 整包缺件：${m.joinToString()}，已回滚（请重新下载）")
        }
        // 落到扫描根
        val dest = File(zvRoot, item.id)
        zvRoot.mkdirs()
        if (dest.exists()) dest.deleteRecursively()
        if (!exDir.renameTo(dest)) {
            exDir.copyRecursively(dest, overwrite = true)
            exDir.deleteRecursively()
        }
        try { zipFile.delete() } catch (_: Throwable) {}
        onProgress(1f)
        MttsLog.d("SherpaDl", "zipvoice zip install ok: ${dest.absolutePath}")
        return "安装完成：${item.label}（已放入 ${dest.name}）"
    }

    /** hf-mirror 直链；若给定的是 huggingface.co，优先改写到镜像。 */
    private fun hfDownloadUrl(url: String): String =
        if (url.contains("huggingface.co")) url.replace("https://huggingface.co", HF) else url

    /** 解压 zip 到目录（带 zip-slip 防护）。 */
    private fun unzipTo(zip: File, out: File) {
        val outCanon = out.canonicalFile.path
        java.util.zip.ZipInputStream(zip.inputStream().buffered(1 shl 16)).use { zis ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val e = zis.nextEntry ?: break
                val name = e.name
                if (name.startsWith('/') || name.contains("..")) { zis.closeEntry(); continue }
                val dest = File(out, name)
                if (!dest.canonicalFile.path.startsWith(outCanon + File.separator) && dest.canonicalFile.path != outCanon) {
                    zis.closeEntry(); continue
                }
                if (e.isDirectory) { dest.mkdirs(); zis.closeEntry(); continue }
                dest.parentFile?.mkdirs()
                FileOutputStream(dest).use { fos ->
                    var r: Int
                    while (zis.read(buf).also { r = it } > 0) fos.write(buf, 0, r)
                }
                zis.closeEntry()
            }
        }
    }

    /** 把子目录里的模型文件移到根层（兼容带顶层目录的 zip）。 */
    private fun flattenOnnx(dir: File) {
        val root = dir.listFiles()?.map { it.name }?.toSet() ?: return
        if (root.contains("encoder.onnx") && root.contains("decoder.onnx")) return
        val moved = dir.walkTopDown()
            .filter { it.isFile && it.parentFile != dir }
            .toList()
        for (f in moved) {
            val target = File(dir, f.name)
            if (target.exists()) continue
            try {
                Files.move(f.toPath(), target.toPath())
            } catch (_: Throwable) {
                f.copyTo(target, overwrite = true); f.delete()
            }
        }
    }

    /** 判断 part 文件是否已下载完整。遍历镜像源，任一源确认完整即复用。
     *
     *  ★ HF 的 LFS 文件是 302 跳到真实存储的，302 本身不带 Content-Length。
     *    OkHttp 默认跟随重定向，但 tokens.txt 这类小文件即便跟随也可能拿不到长度，
     *    所以这里补一层 Range 探测：从 Content-Range 尾部解析总长。
     *    都不行就返回 false —— 宁可重下一遍，也不能拿一个长度碰巧相等的坏文件当真。 */
    private fun downloadComplete(url: String, part: File): Boolean {
        val partLen = part.length()
        if (partLen <= 0L) return false
        for (cand in mirrorCandidates(url)) {
            // ① HEAD（跟随重定向）
            try {
                val req = Request.Builder().url(cand).head().build()
                probeClient.newCall(req).execute().use { resp ->
                    val total = resp.header("Content-Length")?.toLongOrNull()
                    if (total != null && total > 0 && partLen == total) return true
                }
            } catch (_: Throwable) {}
            // ② HEAD 失败/无长度 → Range: bytes=0-0，从 Content-Range 尾取总长
            try {
                val req = Request.Builder().url(cand).header("Range", "bytes=0-0").build()
                probeClient.newCall(req).execute().use { resp ->
                    val cr = resp.header("Content-Range")
                    val total = cr?.substringAfterLast('/')?.trim()?.toLongOrNull()
                    if (total != null && total > 0 && partLen == total) return true
                    // 服务端忽略 Range 回 200 → Content-Length 就是总大小
                    if (resp.code == 200) {
                        val len = resp.header("Content-Length")?.toLongOrNull()
                        if (len != null && len > 0 && partLen == len) return true
                    }
                }
            } catch (_: Throwable) {}
        }
        return false
    }

    /** 源健康快速探测：短超时 GET Range 试一个字节，确认该源可达（返回 2xx/206）才保留下载。
     *  ★ 避免一个个源串行等满超时才切，先一次性挑出可达源。 */
    private fun probeSource(url: String): Boolean {
        return try {
            val req = Request.Builder().url(url)
                .header("Range", "bytes=0-3")
                .build()
            probeClient.newCall(req).execute().use { resp ->
                resp.isSuccessful  // 2xx/3xx(206) 都算可达
            }
        } catch (_: Throwable) {
            false
        }
    }

    /** 下载候选列表：仅返回原始 URL。
     *  ★ 已移除 GitHub 及所有加速代理：当前所有模型均走 HF 国内镜像（hf-mirror.com），
     *    GitHub 系在本机网络 DNS 解析失败（日志铁证），加候选只会白探死源并叠爆堆酿成 OOM。 */
    private fun mirrorCandidates(url: String): List<String> = listOf(url)

    /** OkHttp 流式下载到文件，回调 0..1 进度。遍历镜像候选源，任意源成功即完成。
     *  ★ 先并行探测各源可达性，只对可达源做真实下载，避免失效源拖满超时。
     *  ★ append=true 时支持断点续传：从已有 part 末尾继续，发 Range 头。 */
    private fun download(url: String, to: File, append: Boolean, onProgress: (Float) -> Unit) {
        val allCandidates = mirrorCandidates(url)
        // 一次性探测所有候选源可达性（官方源优先保留；探测只花几个短超时）
        val reachable = allCandidates.filter { probeSource(it) }
        MttsLog.d("SherpaDl", "sources reachable: ${reachable.size}/${allCandidates.size}")
        if (reachable.isEmpty()) {
            // 全不可达 → 仍按原候选串行尝试一次，避免探测误判漏掉可用源
            fallbackDownload(allCandidates, to, append, onProgress)
            return
        }
        fallbackDownload(reachable, to, append, onProgress)
    }

    /** 串行尝试候选源列表，失败自动切下一个；全部失败抛异常。 */
    private fun fallbackDownload(candidates: List<String>, to: File, append: Boolean, onProgress: (Float) -> Unit) {
        var lastErr: Throwable? = null
        for ((i, cand) in candidates.withIndex()) {
            if (i > 0) MttsLog.d("SherpaDl", "mirror fallback → $cand")
            // ★ 每个源最多 5 次重试，失败后从已下字节断点续传，网络闪断不再导致整个下载报废
            for (attempt in 1..5) {
                try {
                    if (attempt > 1) MttsLog.d("SherpaDl", "retry #$attempt from $cand (resume @${to.length()})")
                    downloadOnce(cand, to, append, onProgress)
                    return
                } catch (t: Throwable) {
                    lastErr = t
                    MttsLog.w("SherpaDl", "download failed from $cand (attempt $attempt): ${t.message}")
                    // 已下到不少字节 → 等一下再续传重试，而不是立刻放弃
                    if (to.length() > 0 && attempt < 5) {
                        try { Thread.sleep(1500L * attempt) } catch (_: InterruptedException) {}
                    }
                }
            }
        }
        throw RuntimeException("所有下载源均失败: ${lastErr?.message ?: "未知错误"}")
    }

    /** ★★ 分块下载：先 HEAD 拿总大小，然后按 8MB 块逐块 Range 拉取、追加写。
     *  大文件长连接必被代理掐断（Unexpected end of stream / connection abort），
     *  改成短连接分块后：单块失败只重试该块（最多 5 次），已下块落盘保留、跨调用续传。 */
    private fun downloadChunked(url: String, to: File, onProgress: (Float) -> Unit) {
        val CHUNK = 8L * 1024 * 1024
        val MAX_RETRY = 5
        // ★ 并行连接数。hf-mirror 对单连接限速明显（实测 743KB/s），
        //   4 条并行能接近 2.5~3MB/s；再多收益递减且容易触发对端限流。
        val PARALLEL = 4
        // HEAD 拿总大小（跟随重定向到真实文件源）
        var total = -1L
        var lastProbeErr: String? = null
        for (i in 1..3) {
            if (total > 0) break
            try {
                val req = Request.Builder().url(url).head().build()
                client.newCall(req).execute().use { resp ->
                    val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    if (len > 0) total = len
                    else lastProbeErr = "HEAD code=${resp.code} len=${resp.header("Content-Length")}"
                }
            } catch (t: Throwable) {
                // ★ 以前这里是空 catch，探测为什么失败完全查不到，只能看到笼统的
                //   「HEAD 与 Range 探测均失败」。现在把原因记下来。
                lastProbeErr = "HEAD 异常: ${t.javaClass.simpleName}: ${t.message}"
            }
        }
        // ★ HEAD 兜底：不少镜像/网关对 HEAD 返回 405/403 或干脆断开（hf-mirror 常见）。
        //   改用 GET + Range: bytes=0-0，从 Content-Range 尾部（形如 "bytes 0-0/186115221"）解析总长。
        if (total <= 0) {
            for (i in 1..3) {
                if (total > 0) break
                try {
                    val req = Request.Builder().url(url).header("Range", "bytes=0-0").build()
                    client.newCall(req).execute().use { resp ->
                        val cr = resp.header("Content-Range")
                        val fromCr = cr?.substringAfterLast('/')?.trim()?.toLongOrNull() ?: -1L
                        if (fromCr > 0) total = fromCr
                        else {
                            val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                            // 200 全量响应时 Content-Length 就是总大小
                            if (resp.code == 200 && len > 1) total = len
                            else lastProbeErr = "Range 探测 code=${resp.code} " +
                                "Content-Range=${cr ?: "-"} len=${resp.header("Content-Length") ?: "-"}"
                        }
                    }
                } catch (t: Throwable) {
                    lastProbeErr = "Range 探测异常: ${t.javaClass.simpleName}: ${t.message}"
                }
            }
        }
        if (total <= 0) {
            // ★★ 探测不到总大小不该等于「下载失败」。
            //
            //   以前这里直接抛异常，于是只要 HEAD 和 Range 探测都拿不到长度
            //   （网关拦 HEAD、重定向链路丢掉 Content-Length、探测超时……），
            //   哪怕文件其实能正常下载，也会被判定失败。
            //   现在退化成「流式整份下载」：不需要预先知道大小，边收边写。
            //   对 ASR 的 26MB 模型完全够用；只有明显的大文件才要求分块能力。
            MttsLog.w("SherpaDl", "无法探测总大小（${lastProbeErr ?: "原因未知"}），退回流式整份下载")
            downloadStreamWhole(url, to, onProgress)
            return
        }
        MttsLog.d("SherpaDl", "chunked download start: total=${total}B chunks=${(total + CHUNK - 1) / CHUNK}")
        // ★★ 完成标记：`<zip>.done` 存在才认为这份文件是完整可信的。
        //
        //   为什么不能只看长度：下面用了 setLength(total) 把文件预撑到目标大小，
        //   于是「中途被打断」和「已经下完」在长度上完全一样。
        //   实测踩过一次：残包长度正好等于总长 → 被判为已下完 → 直接去解压 →
        //   `invalid entry CRC (expected 0xfe68dc1f but got 0x759b1f2d)`，
        //   而这 3 分钟的下载本来是可以避免重来的。
        //
        //   标记里记总大小，源文件变了（重新上传）也不会误用旧包。
        val doneMark = File(to.parentFile, to.name + ".done")
        // 记录「下一个待下块的起始偏移」。每块下完就更新，所以这个值本身总是可信的，
        // 不像文件长度那样可能因为 setLength 预撑而虚高。
        val progMark = File(to.parentFile, to.name + ".part")
        val markOk = try {
            doneMark.isFile && doneMark.readText().trim() == total.toString()
        } catch (_: Throwable) { false }
        if (!markOk) {
            try { doneMark.delete() } catch (_: Throwable) {}
            // 有进度标记 → 从记录的位置续传，不用白扔已下的块
            val resumeAt = try {
                if (progMark.isFile) progMark.readText().trim().toLongOrNull() ?: 0L else 0L
            } catch (_: Throwable) { 0L }
            if (resumeAt <= 0L) {
                // 连进度都没有 → 这份文件不可信，清空重下
                try { if (to.exists()) to.delete() } catch (_: Throwable) {}
                try { progMark.delete() } catch (_: Throwable) {}
            } else {
                // 恢复到记录的位置：把预撑出来的尾巴截掉，长度就等于真实已下字节
                try {
                    java.io.RandomAccessFile(to, "rw").use { it.setLength(resumeAt) }
                } catch (_: Throwable) {}
            }
        }
        // 已有部分文件 → 从已下位置续传（仅在标记缺失但有长度时不用，上面已清空）
        var done = to.length().coerceIn(0L, total)
        // 对齐到块边界（避免半块起始）
        if (done > 0 && done < total && done % CHUNK != 0L) done -= done % CHUNK
        val raf = java.io.RandomAccessFile(to, "rw").use { /* 先建文件 */ }
        java.io.RandomAccessFile(to, "rw").use { raf2 ->
            raf2.setLength(total)

            // ★★ 多线程并行下载。
            //   原来单线程逐块拉，实测约 743KB/s（本机经代理），178MB 要 4 分钟、526MB 要 12 分钟。
            //   hf-mirror 对单连接限速，并行 4 条连接能接近翻倍。
            //
            //   安全性：每个线程用独立的 RandomAccessFile + 独立 OkHttp 连接，
            //   各写各的字节区间（offset..end 互不重叠），不需要锁。
            //   RandomAccessFile 不保证线程安全的只是文件指针（seek+write 之间的竞争），
            //   所以必须每个线程自己 open 一份句柄，绝不能共享 raf2。
            val chunkCount = ((total - done + CHUNK - 1) / CHUNK).toInt().coerceAtLeast(0)
            if (chunkCount == 0) {
                onProgress(1f)
                MttsLog.d("SherpaDl", "chunked download already complete: ${to.length()}/$total")
                return
            }
            // 进度标记从当前续传点开始；每块下完更新为已确认的最远连续位置
            try { progMark.writeText(done.toString()) } catch (_: Throwable) {}
            // 线程数：4 条起步；总块数少于 4 就按块数走，避免空转
            val threads = minOf(PARALLEL, chunkCount)
            MttsLog.d("SherpaDl", "parallel download: $threads threads, $chunkCount chunks, resume@$done")

            // 已完成的块计数（原子），用于进度与全局失败标记
            val doneChunks = java.util.concurrent.atomic.AtomicInteger(0)
            // ★ 每块是否已完成。并行下块是乱序完成的，续传点必须是
            //   「从前往后第一个未完成的块」，不能拿完成数量乘 CHUNK 去算 ——
            //   那样会在中间有空洞时把续传点推过头，导致那一段永远是空洞。
            val chunkDone = java.util.concurrent.atomic.AtomicIntegerArray(chunkCount)
            val firstErr = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
            // ★ 局部变量不能用 @Volatile（Kotlin 只允许注解在类属性上），
            //   而 lambda 捕获的局部变量必须是可共享可见的，这里用 AtomicBoolean。
            val aborted = java.util.concurrent.atomic.AtomicBoolean(false)

            val pool = java.util.concurrent.Executors.newFixedThreadPool(threads)
            try {
                for (t in 0 until threads) {
                    pool.execute {
                        // ★ 每个线程独立的文件句柄，避免 seek/write 竞争
                        val rafT = try {
                            java.io.RandomAccessFile(to, "rw")
                        } catch (e: Throwable) {
                            firstErr.compareAndSet(null, e)
                            return@execute
                        }
                        rafT.use { rafW ->
                            var idx = t
                            while (idx < chunkCount && !aborted.get() && firstErr.get() == null) {
                                val start = done + idx.toLong() * CHUNK
                                val end = minOf(start + CHUNK - 1, total - 1)
                                var ok = false
                                for (attempt in 1..MAX_RETRY) {
                                    if (aborted.get() || firstErr.get() != null) break
                                    val okThis: Boolean = try {
                                        val req = Request.Builder().url(url)
                                            .header("Range", "bytes=$start-$end")
                                            .build()
                                        client.newCall(req).execute().use { resp ->
                                            // ★ 200 = 服务端忽略了 Range、回整份文件。
                                            //   小文件（如 ASR 的 tokens.txt 13KB、bbpe.model 255KB）
                                            //   在 hf-mirror 上就是这样：带 Range 也回 200 + 全量。
                                            //   实测 tokens.txt 回 200/13366B，bbpe.model 回 206/255180B，
                                            //   同一个仓库里两种行为都有 —— 以前这里只认 206，
                                            //   于是 tokens.txt 必定失败，整个 ASR 下载被判失败。
                                            if (!resp.isSuccessful)
                                                throw RuntimeException("HTTP ${resp.code}（Range $start-$end）")
                                            val whole = resp.code == 200
                                            rafW.seek(start)
                                            var pos = start
                                            resp.body?.byteStream()?.use { src ->
                                                val buf = ByteArray(256 * 1024)
                                                val limit = end + 1
                                                while (pos < limit) {
                                                    // 200 全量：只读到本块末尾就停（后面属于别的块）
                                                    // 206：读满到块尾
                                                    val want = minOf(buf.size.toLong(), limit - pos).toInt()
                                                    val n = src.read(buf, 0, want)
                                                    if (n < 0) break
                                                    rafW.write(buf, 0, n)
                                                    pos += n
                                                }
                                            }
                                            if (pos != end + 1) {
                                                // 200 全量但数据不足一块 → 说明文件本身比预期短，
                                                // 记错误；206 时则是断流，同样要重试。
                                                throw RuntimeException(
                                                    "块不完整：${pos}/${end + 1}${if (whole) "（服务端返回 200 全量）" else ""}"
                                                )
                                            }
                                        }
                                        true
                                    } catch (e: Throwable) {
                                        MttsLog.w("SherpaDl", "chunk $start-$end failed (attempt $attempt): ${e.message}")
                                        if (attempt < MAX_RETRY) {
                                            try { Thread.sleep(1000L * attempt) } catch (_: InterruptedException) {}
                                        }
                                        false
                                    }
                                    if (okThis) { ok = true; break }
                                }
                                if (!ok) {
                                    firstErr.compareAndSet(null, RuntimeException(
                                        "分块下载失败 @$start（已重试 $MAX_RETRY 次）"
                                    ))
                                    break
                                }
                                // 一个块下完 → 标记、累加完成数并回报进度
                                chunkDone.set(idx, 1)
                                val n = doneChunks.incrementAndGet()
                                onProgress(((done.toFloat() + n.toLong() * CHUNK) / total).coerceIn(0f, 1f))
                                // 更新续传点：从前往后第一个未完成的块
                                var lead = 0
                                while (lead < chunkCount && chunkDone.get(lead) == 1) lead++
                                try {
                                    progMark.writeText((done + lead.toLong() * CHUNK).toString())
                                } catch (_: Throwable) {}
                                // 跳到本线程负责的下一个块（线程 t 处理 t, t+threads, ...）
                                idx += threads
                            }
                        }
                    }
                }
                pool.shutdown()
                // 等待全部线程结束（或首个错误）
                while (!pool.awaitTermination(500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    if (firstErr.get() != null) {
                        aborted.set(true)
                        pool.shutdownNow()
                    }
                }
            } catch (e: Throwable) {
                aborted.set(true)
                pool.shutdownNow()
                firstErr.compareAndSet(null, e)
            }
            firstErr.get()?.let { throw it }
        }
        // ★ 全部块下完才写标记：有这一步，下次进来才能确信这份文件是完整可信的
        try {
            doneMark.writeText(total.toString())
        } catch (t: Throwable) {
            MttsLog.w("SherpaDl", "写完成标记失败: ${t.message}")
        }
        MttsLog.d("SherpaDl", "chunked download done: ${to.length()}/$total")
    }

    /**
     * 流式整份下载（不预先知道总大小）。
     *
     * 用于 HEAD / Range 都探测不到 Content-Length 的环境 —— 此时无法分块，
     * 但文件本身完全能下载。边收边写、按累计字节数回调进度（百分比未知时
     * 用 0..0.99 的渐进值，收完置 1）。
     *
     * 断点续传不适用（不知道总量就无法验证"已下部分"是否完整），
     * 所以每次都从头流式取；成功后才写 .done 标记。
     */
    private fun downloadStreamWhole(url: String, to: File, onProgress: (Float) -> Unit) {
        val doneMark = File(to.parentFile, to.name + ".done")
        try { doneMark.delete() } catch (_: Throwable) {}
        var lastErr: String? = null
        for (attempt in 1..3) {
            try {
                val req = Request.Builder().url(url).build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful)
                        throw RuntimeException("HTTP ${resp.code}")
                    // 若服务端这次给了长度，就按真实比例报进度
                    val total = resp.body?.contentLength() ?: -1L
                    FileOutputStream(to, false).use { out ->
                        resp.body?.byteStream()?.use { src ->
                            val buf = ByteArray(256 * 1024)
                            var written = 0L
                            var lastReport = 0L
                            while (true) {
                                val n = src.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                written += n
                                if (written - lastReport >= 1024 * 1024) {
                                    lastReport = written
                                    val p = if (total > 0) {
                                        (written.toFloat() / total).coerceIn(0f, 0.99f)
                                    } else {
                                        // 没有总量：按 20MB 估算，最多报到 0.99，收完再置 1
                                        (written / (20L * 1024 * 1024).toFloat()).coerceIn(0f, 0.99f)
                                    }
                                    onProgress(p)
                                }
                            }
                        }
                    }
                }
                if (to.length() <= 0L) throw RuntimeException("下载到 0 字节")
                try { doneMark.writeText(to.length().toString()) } catch (_: Throwable) {}
                onProgress(1f)
                MttsLog.d("SherpaDl", "stream whole done: ${to.length()}B")
                return
            } catch (t: Throwable) {
                lastErr = "${t.javaClass.simpleName}: ${t.message}"
                MttsLog.w("SherpaDl", "stream whole failed (attempt $attempt): $lastErr")
                if (attempt < 3) {
                    try { Thread.sleep(1500L * attempt) } catch (_: InterruptedException) {}
                }
            }
        }
        throw RuntimeException("流式下载失败（$lastErr）")
    }

    /** 单源下载实现（含断点续传）；失败抛异常由上层切下一个镜像源。 */
    private fun downloadOnce(url: String, to: File, append: Boolean, onProgress: (Float) -> Unit) {
        // 渐进式真实的已下载基线（续传起始点）
        val baseLen = if (append) to.length().coerceAtLeast(0L) else 0L
        val attempt = Request.Builder().url(url)
            .apply { if (append && baseLen > 0) header("Range", "bytes=$baseLen-") }
            .build()
        client.newCall(attempt).execute().use { resp ->
            // 206 = 服务端接受续传；200 = 不支持 Range（覆盖全量重新下载）
            val rangeOk = resp.code == 206 && append && baseLen > 0
            if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code} 下载失败")
            val total = resp.body?.contentLength() ?: -1L
            val offset = if (rangeOk) baseLen else 0L
            // 续传 → 追加写；服务端返回 200 全量 → 覆盖写
            val writeAppend = rangeOk
            FileOutputStream(to, writeAppend).use { out ->
                resp.body?.byteStream()?.use { src ->
                    val buf = ByteArray(256 * 1024)
                    var written = offset
                    var lastReport = written
                    while (true) {
                        val n = src.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        written += n
                        // ★ 每 1MB 才回调一次进度：降低 Compose 重组频率，长下载更稳
                        if (written - lastReport >= 1024 * 1024) {
                            lastReport = written
                            val denom = if (rangeOk && total > 0) baseLen + total else total
                            if (denom > 0) onProgress((written.toFloat() / denom).coerceIn(0f, 1f))
                        }
                    }
                    val denom = if (rangeOk && total > 0) baseLen + total else total
                    if (denom > 0) onProgress((written.toFloat() / denom).coerceIn(0f, 1f))
                }
            }
        }
    }

    /** 解压 tar.bz2 到目标目录，自动剥离共同顶层目录 */
    private fun extractTarBz2(tarFile: File, outDir: File) {
        val tmpDir = File(outDir.parentFile, "${outDir.name}.tmp").apply { deleteRecursively(); mkdirs() }
        try {
            var topLevel: String? = null
            val tmpCanonical = tmpDir.canonicalFile
            TarArchiveInputStream(BZip2CompressorInputStream(tarFile.inputStream().buffered())).use { tin ->
                var entry: TarArchiveEntry? = tin.nextTarEntry
                while (entry != null) {
                    val entryName = entry.name
                    require(entryName.isNotEmpty() && !entryName.contains('\\')) { "非法 TAR 路径：$entryName" }
                    require(!File(entryName).isAbsolute &&
                        !entryName.matches(Regex("^[A-Za-z]:/.*"))) { "非法 TAR 绝对路径：$entryName" }
                    val parts = entryName.split('/')
                    require(parts.none { it == ".." }) { "非法 TAR 路径穿越：$entryName" }
                    require(parts.drop(1).dropLastWhile { it.isEmpty() }.none { it.isEmpty() }) {
                        "非法 TAR 路径：$entryName"
                    }
                    require(!entry.isSymbolicLink && !entry.isLink) { "TAR 不允许链接条目：$entryName" }
                    require(entry.isDirectory || entry.isFile) { "不支持的 TAR 条目：$entryName" }

                    val top = parts.first()
                    if (topLevel == null) topLevel = top
                    require(top == topLevel) { "TAR 包含不同顶层目录：$entryName" }
                    val relParts = parts.drop(1).dropLastWhile { it.isEmpty() }
                    if (relParts.isNotEmpty()) {
                        val relPath = relParts.joinToString("/")
                        // ★ 只取必需件：lexicon/tokens + encoder/decoder + 声码器 vocos（必需，不是可选）；
                        //   espeak-ng-data / voices / test_wavs 解压极慢（数万小文件）且已不被 v2.0.0+ 使用，全部跳过。
                        val wanted = relPath == "lexicon.txt" || relPath == "tokens.txt" ||
                            (relPath.endsWith(".onnx") && relParts.size == 1) ||
                            (relPath.endsWith(".onnx") && relPath.contains("vocos", true))
                        if (!wanted) {
                            // 跳过内容，但仍需消费流以推进解压
                            if (entry.isFile) {
                                var left = entry.size
                                while (left > 0) {
                                    val skipped = tin.skip(left)
                                    if (skipped <= 0) break
                                    left -= skipped
                                }
                            }
                            entry = tin.nextTarEntry
                            continue
                        }
                        val dest = File(tmpDir, relParts.joinToString(File.separator))
                        require(dest.canonicalFile.path == tmpCanonical.path ||
                            dest.canonicalFile.path.startsWith(tmpCanonical.path + File.separator)) {
                            "非法 TAR 目标路径：$entryName"
                        }
                        require(!Files.isSymbolicLink(dest.toPath())) { "TAR 目标不允许符号链接：$entryName" }
                        if (entry.isDirectory) dest.mkdirs()
                        else {
                            dest.parentFile?.mkdirs()
                            FileOutputStream(dest).use { out -> tin.copyTo(out) }
                        }
                    }
                    entry = tin.nextTarEntry
                }
            }
            // 搬到目标目录；递归复制，避免顶层目录的 copyTo 只复制目录元数据。
            val outCanonical = outDir.canonicalFile
            tmpDir.listFiles()?.forEach { copyTreeSafely(it, File(outDir, it.name), outCanonical) }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun copyTreeSafely(source: File, target: File, outCanonical: File) {
        require(!Files.isSymbolicLink(source.toPath())) { "不允许搬运符号链接：${source.path}" }
        require(!Files.isSymbolicLink(target.toPath())) { "不允许覆盖符号链接：${target.path}" }
        require(target.canonicalFile.path == outCanonical.path ||
            target.canonicalFile.path.startsWith(outCanonical.path + File.separator)) {
            "非法 TAR 目标路径：${target.path}"
        }
        if (source.isDirectory) {
            target.mkdirs()
            source.listFiles()?.forEach { copyTreeSafely(it, File(target, it.name), outCanonical) }
        } else if (source.isFile) {
            target.parentFile?.mkdirs()
            source.copyTo(target, overwrite = true)
        } else {
            throw IllegalArgumentException("不支持的 TAR 条目：${source.path}")
        }
    }
}