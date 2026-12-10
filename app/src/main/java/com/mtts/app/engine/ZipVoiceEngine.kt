package com.mtts.app.engine

import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsZipVoiceModelConfig
import com.mtts.app.util.AppPrefs
import com.mtts.app.util.MttsLog
import java.io.File

/**
 * ZipVoice 零样本音色克隆（基于 sherpa-onnx）。
 *
 * 模型目录要求（sherpa-onnx-zipvoice-distill-int8-zh-en-emilia）：
 *   encoder.int8.onnx / decoder.int8.onnx / tokens.txt / lexicon.txt
 *   espeak-ng-data/（目录）
 * 声码器：vocos_24khz.onnx（单独文件）
 *
 * 输出固定 24kHz 单声道 PCM16 —— 与 mtts 现有管线一致。
 *
 * ⚠️ ZipVoice 需要「参考音频 + 参考文本」，两者必须严格对应；
 *    文本不匹配会明显降低音质。参考音频建议 24kHz mono PCM16、3~10 秒。
 *
 * API 要点（sherpa-onnx 2.0.3）：
 *   - 构造 OfflineTts 需要 AssetManager（不使用 assets 时传 context.assets 即可）
 *   - 克隆必须走 generateWithConfig(text, GenerationConfig)，普通 generate() 不支持参考音频
 */
object ZipVoiceEngine {
    private const val TAG = "ZipVoice"

    /** ZipVoice 输出固定 24kHz 单声道 PCM16（与 vocos_24khz 声码器一致） */
    private const val OUTPUT_SAMPLE_RATE = 24_000

    private var tts: OfflineTts? = null
    private var loadedKey: String? = null

    // lexicon 词条键缓存（路径+mtime → 键集合），用于 OOV 英文词的逐字母回退
    @Volatile
    private var lexKeyCache: Pair<Pair<String, Long>, Set<String>>? = null

    /**
     * native 生成调用的互斥锁。
     *
     * ⚠️ ONNX Runtime 的 session 不是线程安全的：预热线程（warmUpAsync）和
     *    试听/播放线程若同时调 generateWithConfig，会互相踩坏 session 内部状态，
     *    表现为「返回空音频 / 直接没声音」。
     *    这里把整个「加载 + 生成」串行化，保证同一时刻只有一个 native 会话。
     */
    private val nativeLock = Any()

    /**
     * ★ 英文词条内置：官方 zipvoice lexicon.txt 只收录汉字拼音，**没有任何英文词条**，
     * 于是 native 端对英文整词 OOV 丢弃（英文念不出、单字母也念不出）。
     * 这里把随 APK 打包的 assets/zipvoice/en_lexicon.txt（CMUdict → IPA，12.4 万词 + 26 个字母名）
     * 合并进模型的 lexicon.txt。
     *
     * 设计要点：
     *   - 只追加「模型 lexicon 里还没有」的词条，中文词条一条不动；
     *   - 用「已合并」标记文件记录 en_lexicon 的版本，重装/重下模型后会自动再补一次；
     *   - 直接写在原文件上（sherpa 端按路径读，无需额外配置）。
     */
    private const val EN_LEX_ASSET = "zipvoice/en_lexicon.txt"
    private const val EN_LEX_MARK = ".en_lexicon.version"

    /** 确保某个模型目录的 lexicon.txt 已合并英文词条；成功或无需处理时返回 true。 */
    fun ensureEnglishLexicon(dir: File): Boolean {
        val lex = File(dir, "lexicon.txt")
        if (!lex.isFile) return false
        val ctx = appCtx
        if (ctx == null) {
            MttsLog.w(TAG, "appCtx 未注入，跳过英文词条合并")
            return false
        }
        val assetVersion = try {
            // ★ 用「asset 大小 + 包版本」做版本号：available() 单独用不可靠（可能返回压缩前/后值），
            //   但配合 APK 版本号足以区分「换了词表」与「同一份词表」。
            val size = ctx.assets.open(EN_LEX_ASSET).use { ins ->
                val buf = ByteArray(8192); var n = 0L
                while (true) { val r = ins.read(buf); if (r < 0) break; n += r }
                n
            }
            val pkgVer = try {
                ctx.packageManager.getPackageInfo(ctx.packageName, 0).let {
                    @Suppress("DEPRECATION") it.versionCode.toString()
                }
            } catch (_: Throwable) { "0" }
            "$size@$pkgVer@$EN_LEX_ASSET"
        } catch (t: Throwable) {
            MttsLog.w(TAG, "英文词表 asset 不可读: ${t.message}")
            return false
        }
        val mark = File(dir, EN_LEX_MARK)
        if (mark.isFile && mark.readText().trim() == assetVersion) return true
        return try {
            val existing = HashSet<String>(200_000)
            lex.forEachLine { line ->
                val w = line.trim().substringBefore(' ').lowercase()
                if (w.isNotEmpty()) existing.add(w)
            }
            var added = 0
            // ★ 必须 append 模式：覆盖会把 6.8 万条中文词条全部抹掉
            java.io.FileOutputStream(lex, true).bufferedWriter(Charsets.UTF_8).use { out ->
                out.newLine()
                ctx.assets.open(EN_LEX_ASSET).bufferedReader().useLines { lines ->
                    for (line in lines) {
                        val t = line.trim()
                        if (t.isEmpty()) continue
                        val w = t.substringBefore(' ')
                        if (w.isEmpty() || w in existing) continue
                        out.write(t); out.newLine()
                        existing.add(w); added++
                    }
                }
            }
            mark.writeText(assetVersion)
            MttsLog.i(TAG, "英文词条已合并进 ${dir.name}/lexicon.txt：新增 $added 条")
            true
        } catch (t: Throwable) {
            MttsLog.w(TAG, "英文词条合并失败: ${t.message}")
            false
        }
    }

    /** Application 里注入的 context（assets 访问用） */
    @Volatile
    var appCtx: android.content.Context? = null

    /** 读 lexicon 全部键（小写）。失败返回空集合 */
    private fun lexiconKeys(dir: File): Set<String> {
        val f = File(dir, "lexicon.txt")
        val key = f.absolutePath to (if (f.isFile) f.lastModified() else 0L)
        lexKeyCache?.let { if (it.first == key) return it.second }
        val set = try {
            f.useLines { lines ->
                HashSet<String>(190_000).also { s ->
                    for (line in lines) {
                        val w = line.trim().substringBefore(' ').lowercase()
                        if (w.isNotEmpty()) s.add(w)
                    }
                }
            }
        } catch (t: Throwable) {
            MttsLog.w(TAG, "lexicon 键缓存读取失败: ${t.message}")
            emptySet()
        }
        lexKeyCache = key to set
        return set
    }

    /**
     * OOV 英文逐字母回退：lexicon 查不到的纯英文字母串，拆成单字母（每个字母
     * 都是 lexicon 里的字母名条目，如 j→dʒ eɪ）。保留中英文混排与数字标点。
     */
    private fun expandOovEnglish(text: String, dir: File): String {
        val keys = lexiconKeys(dir)
        if (keys.isEmpty()) return text
        val sb = StringBuilder(text.length + 16)
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            if (c.isLetter() && c.code < 128) {
                // 收集连续英文字母段
                var j = i
                while (j < n && text[j].isLetter() && text[j].code < 128) j++
                val word = text.substring(i, j).lowercase()
                if (word in keys) {
                    sb.append(text, i, j)
                } else {
                    MttsLog.i(TAG, "OOV 英文词「$word」→ 逐字母朗读")
                    // 分隔符必须同时满足两个条件：
                    //   ① 阻止 native 的 MergeCharactersIntoWords 把单字母重新并成词；
                    //   ② 不能是 IsChunkBoundary 的字符，否则会被切句、产生听完一顿的停顿。
                    // - 空格：被 native 直接丢掉，且相邻单字符会被合并回 mtts → 不行。
                    // - '.' / ',' / ';' / ':'：都在 IsChunkBoundary 里，会把字母流切句，
                    //   实测 ',' 得到「mtt 停顿 s」「m.t」「t.s」这类断读 → 不行。
                    // - '-'：不是 chunk boundary；MergeCharactersIntoWords 把它单独拆成一个词，
                    //   TokenizeText 里它既无词条也无 CJK，静默跳过、不产生 token，
                    //   于是 m / t / t / s 四个字母名连读，无额外停顿。→ 采用
                    for (k in i until j) {
                        if (k > i) sb.append('-')
                        sb.append(text[k].lowercaseChar())
                    }
                }
                i = j
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    /**
     * 模型根目录：{filesDir 外部私有}/zipvoice/models/
     * 内部按模型名分子目录，每个子目录是一套 ZipVoice 模型。
     */
    fun modelRoot(): File? =
        VoicePackageManager.root?.parentFile?.let { File(it, "zipvoice/models") }

    /** 一套已就位的 ZipVoice 模型（模型目录 + 声码器） */
    data class ModelSet(val dir: File, val vocoder: File) {
        val key: String get() = "${dir.absolutePath}|${vocoder.absolutePath}"
    }

    /**
     * 扫描可用的模型组合。
     *
     * 约定：
     *   models/<任意名字>/            → 含 encoder/decoder/tokens/lexicon/espeak-ng-data
     *   models/<任意名字>/vocos*.onnx → 声码器（也可放在 models/ 根下共用）
     *
     * 声码器查找顺序：模型目录内 → models 根目录 → 兼容旧布局（zipvoice 根目录）
     */
    fun availableModels(): List<ModelSet> {
        val root = modelRoot() ?: return emptyList()
        if (!root.isDirectory) return emptyList()
        val sharedVocoder = findVocoder(root)
        val out = ArrayList<ModelSet>()
        for (d in root.listFiles { f -> f.isDirectory } ?: emptyArray()) {
            val voc = findVocoder(d) ?: sharedVocoder ?: continue
            if (isModelReady(d, voc)) out += ModelSet(d, voc)
        }
        // 兼容旧布局：模型目录直接放在 zipvoice/ 下
        VoicePackageManager.root?.parentFile?.let { base ->
            val legacy = File(base, "zipvoice")
            val voc = findVocoder(legacy)
            if (voc != null) {
                for (d in legacy.listFiles { f -> f.isDirectory } ?: emptyArray()) {
                    if (d.name == "models" || d.name == "voices") continue
                    if (out.any { it.dir == d }) continue
                    if (isModelReady(d, voc)) out += ModelSet(d, voc)
                }
            }
        }
        return out
    }

    /** 在目录里找一个声码器（vocos*.onnx） */
    private fun findVocoder(dir: File): File? {
        if (!dir.isDirectory) return null
        return dir.listFiles { f ->
            f.isFile && f.extension.equals("onnx", true) && f.name.contains("vocos", true)
        }?.sortedBy { it.name }?.firstOrNull()
    }

    /**
     * 默认模型（第一个可用的）。
     *
     * @param preferInt8 true=优先含 int8 配对的目录；false=优先含非量化配对的目录。
     *   注意：多个模型目录并存时（如 int8 与 fp32 各一个目录），只靠 findOnnxPair
     *   的目录内配对偏好不够——若选中的目录里只有另一种精度，会退回该目录的
     *   唯一配对，导致开关失效。这里在目录层面就按精度过滤。
     */
    // ★ 精度统一入口：所有「默认参数」都读 AppPrefs（zv_use_int8 开关）。
    //   之前部分调用点（测速/试听/状态显示）不传 preferInt8，走硬编码默认 true，
    //   导致关了开关仍加载 int8 —— 现在默认值直接跟随开关。
    fun isInt8Preferred(): Boolean = AppPrefs.isZipVoiceInt8()

    fun defaultModel(preferInt8: Boolean = isInt8Preferred()): ModelSet? {
        val all = availableModels()
        if (all.isEmpty()) return null
        if (preferInt8) return all.firstOrNull()
        return all.firstOrNull { findOnnxPair(it.dir, false)?.quantized == false }
            ?: all.firstOrNull()
    }

    /**
     * 成对的 encoder/decoder 模型文件。
     *
     * int8 与非量化版的差别：
     *   int8  → decoder 124MB，速度快，真机实测 RTF 0.42
     *   fp32  → decoder 477MB，音质理论更好，但内存占用翻 4 倍
     * 两者文件名只差 `.int8` 中缀，所以不能写死，必须扫描。
     */
    data class OnnxPair(val encoder: File, val decoder: File) {
        /** 是否为量化模型 */
        val quantized: Boolean get() {
            if (encoder.name.contains("int8", true) || decoder.name.contains("int8", true)) return true
            if (encoder.name.contains("fp32", true) || decoder.name.contains("fp32", true)) return false
            // ★ 文件名不带精度标识（如导入 zip 里直接叫 encoder.onnx / decoder.onnx）：
            //   按体积兜底 —— int8 decoder 约 124MB，fp32 decoder 约 477MB，取 250MB 为界。
            val size = decoder.length()
            return size in 1..(250L * 1024 * 1024)
        }
    }

    /**
     * 在模型目录里找一对 encoder/decoder。
     *
     * 规则：
     *   1. 只配对「同量化等级」的文件——int8 的 encoder 必须配 int8 的 decoder，
     *      混搭会在加载时报维度/算子不匹配。
     *   2. 两者都存在时按 [preferInt8] 选，默认 int8（体积 1/4，真机 RTF 0.42）。
     */
    fun findOnnxPair(dir: File, preferInt8: Boolean = isInt8Preferred()): OnnxPair? {
        if (!dir.isDirectory) return null
        fun pick(prefix: String): List<File> =
            dir.listFiles { f ->
                f.isFile && f.extension.equals("onnx", true) &&
                    f.name.startsWith(prefix, true)
            }?.toList() ?: emptyList()

        val encoders = pick("encoder")
        val decoders = pick("decoder")
        if (encoders.isEmpty() || decoders.isEmpty()) return null

        var best: OnnxPair? = null
        var bestScore = 0
        for (e in encoders) {
            for (d in decoders) {
                val eQ = e.name.contains("int8", true)
                val dQ = d.name.contains("int8", true)
                // 禁止混搭：仅当一个明确标 int8、另一个明确标非 int8（含 fp32）时拒绝；
                // 未带精度标识的文件名视为可配（导入 zip 常直接叫 encoder.onnx / decoder.onnx）。
                val eTagged = eQ || e.name.contains("fp32", true)
                val dTagged = dQ || d.name.contains("fp32", true)
                if (eTagged && dTagged && eQ != dQ) continue
                val score = if (preferInt8) {
                    if (eQ) 2 else 1
                } else {
                    if (eQ) 1 else 2
                }
                if (score > bestScore) {
                    bestScore = score
                    best = OnnxPair(e, d)
                }
            }
        }
        return best
    }

    /** 探测 ZipVoice 模型是否就绪（供引擎列表判断可用性） */
    fun isModelReady(dir: File, vocoder: File): Boolean {
        if (!dir.isDirectory || !vocoder.isFile) return false
        if (findOnnxPair(dir) == null) return false
        if (!File(dir, "tokens.txt").isFile) return false
        // espeak-ng-data 自 sherpa-onnx v2.0.0 起被忽略（不再参与文本处理），不作为必要条件
        return File(dir, "lexicon.txt").isFile
    }

    /**
     * 默认推理线程数。
     *
     * ONNX Runtime 的 CPU EP 在大核数量内基本线性加速；SM8550 这类 1+4+3
     * 大小核的机器给 4 只用到中核，给到 6 能吃到部分超大核。
     * 上限取 6：再多会和播放/UI 线程抢核，反而抖动。
     */
    private val DEFAULT_THREADS: Int =
        Runtime.getRuntime().availableProcessors().coerceIn(2, 6)

    /**
     * 惰性加载（缓存）。多次调用只在目录/线程数变化时重建。
     *
     * ⚠️ 必须给 OfflineTts 传 assetManager = null：
     *    sherpa-onnx 一旦收到非空 AssetManager 就走 assets 读取路径，
     *    此时给它绝对路径会直接 FATAL ABORT 杀进程
     *    （日志："Please set assetManager to null when you load model files from the SD card"）。
     *    我们的模型全部在外部存储，所以一律传 null。
     *
     * @param preferInt8 true=int8（快，RTF 0.42）；false=非量化（慢约 4 倍，音质理论更好）
     * @return null 表示模型不完整或加载失败
     */
    @Synchronized
    fun ensureLoaded(
        dir: File,
        vocoder: File,
        numThreads: Int = DEFAULT_THREADS,
        preferInt8: Boolean = isInt8Preferred(),
    ): OfflineTts? {
        if (!isModelReady(dir, vocoder)) {
            MttsLog.w(TAG, "模型不完整: ${dir.absolutePath}")
            return null
        }
        val pair = findOnnxPair(dir, preferInt8) ?: run {
            MttsLog.w(TAG, "缺少可配对的 encoder/decoder: ${dir.absolutePath}")
            return null
        }
        // ★ 载入前先补齐英文词条（幂等：合并过一次就跳过）。这样模型被重新下载/导入后，
        //   下次加载会自动再补，英文与单字母朗读能力不会因换模型而丢失。
        ensureEnglishLexicon(dir)
        val key = "${dir.absolutePath}|${vocoder.absolutePath}|$numThreads|${pair.decoder.name}"
        tts?.let { if (loadedKey == key) return it }
        // 配置变化先释放旧的
        release()
        return try {
            val config = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    zipvoice = OfflineTtsZipVoiceModelConfig(
                        encoder = pair.encoder.absolutePath,
                        decoder = pair.decoder.absolutePath,
                        vocoder = vocoder.absolutePath,
                        tokens = File(dir, "tokens.txt").absolutePath,
                        lexicon = File(dir, "lexicon.txt").absolutePath,
                        dataDir = File(dir, "espeak-ng-data").absolutePath,
                    ),
                    numThreads = numThreads,
                    // 打开 native 侧诊断日志：TokenizeText / Lexicon matched / OOV word skipped
                    // 会经 logcat tag=sherpa-onnx 输出，FileLog.captureLogcat 可抓取
                    debug = true,
                    provider = "cpu",
                ),
                maxNumSentences = 1,
            )
            val t0 = System.currentTimeMillis()
            val engine = OfflineTts(null, config)
            val cost = System.currentTimeMillis() - t0
            tts = engine
            loadedKey = key
            MttsLog.i(TAG, "加载完成 ${cost}ms  threads=$numThreads  " +
                "模型=${pair.decoder.name}  int8=${pair.quantized}  " +
                "sampleRate=${engine.sampleRate()}")
            engine
        } catch (t: Throwable) {
            MttsLog.e(TAG, "加载失败: ${t.message}", t)
            null
        }
    }

    /**
     * 合成克隆语音。
     *
     * @param text          要朗读的文本
     * @param refSamples    参考音频采样点（float, [-1,1]）
     * @param refSampleRate 参考音频采样率（建议 24000）
     * @param refText       参考音频对应的文字（必须对应！）
     * @param numSteps      flow-matching 迭代步数；2 更快，4 音质更好
     * @param speed         语速倍率
     * @return 24kHz 单声道 PCM16 字节；失败返回 null
     */
    fun synthesize(
        dir: File,
        vocoder: File,
        text: String,
        refSamples: FloatArray,
        refSampleRate: Int,
        refText: String,
        numSteps: Int = 2,
        speed: Float = 1.0f,
        numThreads: Int = DEFAULT_THREADS,
        preferInt8: Boolean = isInt8Preferred(),
        guidanceScale: Float? = null,
        tShift: Float? = null,
        minWords: Int? = null,
        maxWords: Int? = null,
        onChunk: ((FloatArray) -> Unit)? = null,
    ): ByteArray? {
        val engine = ensureLoaded(dir, vocoder, numThreads, preferInt8) ?: return null
        if (text.isBlank() || refText.isBlank()) {
            MttsLog.w(TAG, "文本或参考文本为空")
            return null
        }
        // OOV 英文逐字母回退（如「jkll」→「j.k.l.l」，字母名由 lexicon 提供发音）
        val spoken = expandOovEnglish(text, dir)
        // 串行化整个 native 会话：预热线程与试听/播放线程不能同时生成
        synchronized(nativeLock) {
        return try {
            val t0 = System.currentTimeMillis()
            MttsLog.i(TAG, "合成开始 len=${spoken.length} 文本=「${spoken.take(60)}」 参考=「${refText.take(40)}」")
            // guidanceScale / tShift 没有独立的 Java 字段，只能经 extra map 传给 C++。
            // key 名与 sherpa-onnx 的 lighting 参数一一对应（已从 .so 符号表核实）。
            val extra = HashMap<String, String>()
            guidanceScale?.let { extra["guidance_scale"] = it.toString() }
            tShift?.let { extra["t_shift"] = it.toString() }
            // 控制 native 端切句粒度：把多个短句合并成更大的生成块，
            // 减少 flow-matching 的调用次数（每次调用都有固定开销）
            minWords?.let { extra["min_words_in_sentence"] = it.toString() }
            maxWords?.let { extra["max_words_in_sentence"] = it.toString() }

            val cfg = GenerationConfig(
                speed = speed,
                referenceAudio = refSamples,
                referenceSampleRate = refSampleRate,
                referenceText = refText,
                numSteps = numSteps,
                extra = extra,
            )
            // ★ 一次性把全文交给 native：参考音频的 mel 特征与 encoder 前向
            //   只算一次，内部按标点切句后逐句生成；不再在 Kotlin 侧切句导致
            //   N 次重复编码（这是长句慢的主因）。
            val audio = if (onChunk != null) {
                // ⚠️ 必须用 Java 的 ZipChunkCallback —— JNI 要求回调方法签名为
                //   invoke([F)Ljava/lang/Integer;（装箱返回），Kotlin 的 lambda /
                //   object 表达式都生不出这个签名，会导致 SIGABRT 闪退。
                //
                // ★ callback 模式下 generateWithConfigAndCallback 的「返回值」并不完整
                //   （实测返回值 6.5s 而实际回调累计 9.2s），所以流式路径的时长与 RTF
                //   必须用回调累计值统计，不能用返回值。
                var chunkSamples = 0L
                var chunkCount = 0
                engine.generateWithConfigAndCallback(
                    spoken, cfg,
                    ZipChunkCallback { samples ->
                        chunkSamples += samples.size
                        chunkCount++
                        onChunk(samples)
                    }
                )
                val costMs = System.currentTimeMillis() - t0
                // ZipVoice 输出固定 24kHz（见类注释）
                val durMs = chunkSamples * 1000L / OUTPUT_SAMPLE_RATE
                val rtf = if (durMs > 0) costMs.toFloat() / durMs else 0f
                MttsLog.i(TAG, "流式合成 ${costMs}ms 音频=${durMs}ms RTF=${"%.2f".format(rtf)} steps=$numSteps " +
                    "chunks=$chunkCount")
                // ★ 流式路径：音频已经通过 onChunk 全部下发，这里返回空数组而非 null。
                //   返回 null 会被上层当成「合成失败」抛异常（见 synthesizeWithClone 的
                //   `?: throw`），而空数组能让它正常返回、不误报。
                return ByteArray(0)
            } else {
                engine.generateWithConfig(spoken, cfg)
            }
            val cost = System.currentTimeMillis() - t0
            val pcm = floatToPcm16(audio.samples)
            val durMs = if (audio.sampleRate > 0)
                audio.samples.size * 1000L / audio.sampleRate else 0L
            val rtf = if (durMs > 0) cost.toFloat() / durMs else 0f
            MttsLog.i(TAG, "合成 ${cost}ms 音频=${durMs}ms RTF=%.2f steps=$numSteps".format(rtf))
            pcm
        } catch (t: Throwable) {
            MttsLog.e(TAG, "合成失败: ${t.message}", t)
            null
        }
        }
    }

    /**
     * 高层接口：用指定的克隆音色合成文本。
     *
     * 引擎层只需要提供 text + voiceId + speed，本方法负责：
     *   1. 找模型（默认第一个可用）
     *   2. 从 [CloneVoiceStore] 读参考音频与参考文本
     *   3. 调 sherpa 合成
     *
     * @return 24kHz 单声道 PCM16；失败抛异常（供引擎层包装成用户可读错误）
     */
    @Throws(IllegalStateException::class)
    fun synthesizeWithClone(
        voiceId: String,
        text: String,
        speed: Float = 1.0f,
        numThreads: Int = DEFAULT_THREADS,
        overrideSteps: Int? = null,
        preferInt8: Boolean = isInt8Preferred(),
        guidanceScale: Float? = null,
        tShift: Float? = null,
        minWords: Int? = null,
        maxWords: Int? = null,
        onChunk: ((FloatArray) -> Unit)? = null,
    ): ByteArray {
        if (text.isBlank()) throw IllegalStateException("合成文本为空")
        val model = defaultModel(preferInt8)
            ?: throw IllegalStateException(
                "ZipVoice 模型未就位。请把模型放到 " +
                    "${modelRoot()?.absolutePath ?: "zipvoice/models"} 下"
            )
        val voice = CloneVoiceStore.find(voiceId)
            ?: throw IllegalStateException("克隆音色不存在: $voiceId")
        // ★ 参数完全由音色自己持有（默认 4 步 / 1.8 / 0.5），无全局回退。
        //   调用方显式传参（如测速/试听）时才覆盖音色自身值。
        val effGs = guidanceScale ?: voice.guidance
        val effTs = tShift ?: voice.tShift
        val wav = CloneVoiceStore.readWav(voice.refWav)
            ?: throw IllegalStateException("参考音频读取失败: ${voice.refWav.name}")
        val (rawPcm, rate, _) = wav
        // ★ 参考音频在「建音色」时就已经截断好并写成 ref.wav 了。
        //   合成是高频路径，这里只负责读成品，不再做任何裁剪计算。
        val samples = pcm16ToFloat(rawPcm)
        val out = synthesize(
            dir = model.dir,
            vocoder = model.vocoder,
            text = text,
            refSamples = samples,
            refSampleRate = rate,
            refText = voice.refText,
            numSteps = overrideSteps ?: voice.steps,
            speed = speed,
            numThreads = numThreads,
            preferInt8 = preferInt8,
            guidanceScale = effGs,
            tShift = effTs,
            minWords = minWords,
            maxWords = maxWords,
            onChunk = onChunk,
        ) ?: throw IllegalStateException("ZipVoice 合成失败（详见 logcat tag=ZipVoice）")
        return out
    }

    /** 预热：首次调用包含图优化和内存分配，慢 2~3 倍，建议 App 启动时异步跑一次 */
    fun warmUp(
        dir: File,
        vocoder: File,
        refSamples: FloatArray,
        refSampleRate: Int,
        refText: String,
        numThreads: Int = DEFAULT_THREADS,
        preferInt8: Boolean = isInt8Preferred(),
    ) {
        try {
            synthesize(
                dir = dir, vocoder = vocoder,
                text = "预热", refSamples = refSamples,
                refSampleRate = refSampleRate, refText = refText,
                numSteps = 2, numThreads = numThreads,
                preferInt8 = preferInt8,
            )
            MttsLog.d(TAG, "预热完成")
        } catch (t: Throwable) {
            MttsLog.w(TAG, "预热失败: ${t.message}")
        }
    }

    @Synchronized
    fun release() {
        try {
            tts?.release()
        } catch (_: Throwable) {
        }
        tts = null
        loadedKey = null
    }

    /** float[-1,1] → PCM16 小端字节 */
    private fun floatToPcm16(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        var i = 0
        for (s in samples) {
            val v = (s.coerceIn(-1f, 1f) * 32767f).toInt()
            out[i++] = (v and 0xFF).toByte()
            out[i++] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** 供外部把 native 回调的 float 采样转成 PCM16 */
    fun toPcm16(samples: FloatArray): ByteArray = floatToPcm16(samples)

    /** PCM16 小端字节 → float[-1,1] */
    private fun pcm16ToFloat(pcm: ByteArray): FloatArray {
        val n = pcm.size / 2
        val out = FloatArray(n)
        for (i in 0 until n) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            val v = (hi shl 8) or lo
            out[i] = v / 32768f
        }
        return out
    }
}