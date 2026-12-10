package com.mtts.app.engine

import com.mtts.app.util.MttsLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 克隆音色（克隆音色包）管理。
 *
 * 每个克隆音色 = 一个目录，存放：
 *   ├── ref.wav      参考音频（24kHz mono PCM16，建议 3~10 秒）
 *   ├── ref.txt      参考音频对应的文字（必须逐字对应，否则音色失真）
 *   └── meta.json    元信息（名称、创建时间、时长、steps 等）
 *
 * 目录约定：{filesDir 外部私有}/zipvoice/voices/<id>/
 *   —— 与模型目录（zipvoice/models）分离，卸载/换模型不影响用户音色。
 *
 * 为什么参考文本必须精确：ZipVoice 是零样本 TTS，它把「参考音频 +
 * 参考文本」一起编码成条件，用来推断音素与声学的对应关系。文本错一个字，
 * 音素时长对齐就会错位，克隆出的音色会飘、会有杂音。
 */
object CloneVoiceStore {
    private const val TAG = "CloneVoice"

    private val root: File?
        get() = VoicePackageManager.root?.parentFile?.let { File(it, "zipvoice/voices") }

    val rootDir: File?
        get() = root

    /** 一个克隆音色的全部信息 */
    data class CloneVoice(
        val id: String,
        val name: String,
        val refWav: File,
        val refText: String,
        val durationMs: Long,
        val createdAt: Long,
        val steps: Int = 4,
        /** 该音色专属 guidance（音色相似度）。没有「跟随全局」——每个音色都独立持有 */
        val guidance: Float = 1.8f,
        /** 该音色专属 tShift（时间偏移）。同上，独立持有 */
        val tShift: Float = 0.5f,
    ) {
        /** 供 TtsEngine 使用的 voice 标识 */
        val voiceId: String get() = "clone::$id"
        /** 参考音频的绝对路径，便于诊断 */
        val wavPath: String get() = refWav.absolutePath
    }
    init {
        root?.mkdirs()
    }

    /**
     * 生成不重名的显示名。
     *
     * 名称虽然不参与寻址（voiceId 是唯一 id），但重名会让用户分不清哪条是哪条，
     * 导出时还会生成同名文件。这里统一做「重名 → 追加 (2)(3)…」处理。
     *
     * @param base 期望的名称
     * @param excludeId 排除自身（编辑时用），不传则比较全部
     */
    fun uniqueName(base: String, excludeId: String? = null): String {
        val wanted = base.trim().ifBlank { "未命名" }
        val existing = list()
            .filter { excludeId == null || it.id != excludeId.removePrefix("clone::") }
            .map { it.name }
            .toSet()
        if (wanted !in existing) return wanted
        var n = 2
        while ("$wanted ($n)" in existing) n++
        return "$wanted ($n)"
    }


    /** 扫描全部克隆音色，按创建时间倒序 */
    fun list(): List<CloneVoice> {
        val dir = root ?: return emptyList()
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { f -> f.isDirectory }
            ?.mapNotNull { load(it) }
            ?.sortedByDescending { it.createdAt }
            ?: emptyList()
    }

    /** 按 id 或 voiceId 查找 */
    fun find(idOrVoiceId: String): CloneVoice? {
        val id = idOrVoiceId.removePrefix("clone::")
        val dir = root ?: return null
        val d = File(dir, id)
        if (!d.isDirectory) return null
        return load(d)
    }

    private fun load(d: File): CloneVoice? {
        val wav = File(d, "ref.wav")
        val txt = File(d, "ref.txt")
        if (!wav.isFile || !txt.isFile) {
            MttsLog.w(TAG, "克隆音色不完整，跳过: ${d.name}")
            return null
        }
        val text = try {
            txt.readText().trim()
        } catch (t: Throwable) {
            return null
        }
        if (text.isBlank()) return null

        var name = d.name
        var createdAt = wav.lastModified()
        // ★ 独立参数默认值：4 步 / 1.8 相似度 / 0.5 偏移。每个音色都持有自己的值，
        //   没有「跟随全局」——meta.json 里缺字段（老音色）时也用这套默认。
        var steps = 4
        var guidance = 1.8f
        var tShift = 0.5f
        val meta = File(d, "meta.json")
        if (meta.isFile) {
            try {
                val j = JSONObject(meta.readText())
                name = j.optString("name", name)
                createdAt = j.optLong("createdAt", createdAt)
                steps = j.optInt("steps", 4)
                guidance = j.optDouble("guidance", 1.8).toFloat()
                tShift = j.optDouble("tShift", 0.5).toFloat()
            } catch (t: Throwable) {
                MttsLog.w(TAG, "meta.json 解析失败: ${t.message}")
            }
        }
        return CloneVoice(
            id = d.name,
            name = name,
            refWav = wav,
            refText = text,
            durationMs = wavDurationMs(wav),
            createdAt = createdAt,
            steps = steps,
            guidance = guidance,
            tShift = tShift,
        )
    }

    /**
     * 新建一个克隆音色。
     *
     * @param name     显示名称
     * @param wavPcm16 参考音频 PCM16 小端（单声道，24kHz）
     * @param refText  参考音频对应文字
     * @param skipTrim 传入的音频**已经是按当前长度截断过、且 refText 与之逐字对应**，
     *                 此时不再二次截断。UI 的「先截断→试听→再保存」流程走这个分支，
     *                 避免拿完整音频去裁剪短文本导致音素对齐错位。
     * @return 新建的克隆音色；失败返回 null
     */
    fun create(
        name: String,
        wavPcm16: ByteArray,
        sampleRate: Int,
        refText: String,
        // ★ 默认 4 步（全项目统一）。以前这里是 2，导致「存为克隆音色」这条
        //   不显式传 steps 的路径悄悄落成 2 步 —— 用户看到默认 4 却全是 2 步。
        steps: Int = 4,
        skipTrim: Boolean = false,
    ): CloneVoice? {
        val dir = root ?: run {
            MttsLog.e(TAG, "语音根目录不可用")
            return null
        }
        if (wavPcm16.isEmpty()) {
            MttsLog.w(TAG, "参考音频为空")
            return null
        }
        if (refText.isBlank()) {
            MttsLog.w(TAG, "参考文本为空")
            return null
        }
        // 统一转成 24kHz（ZipVoice 期望值）
        val pcm24k = if (sampleRate != 24000)
            com.mtts.app.util.PcmResampler.resample16BitMono(wavPcm16, sampleRate, 24000)
        else wavPcm16

        val id = "cv_" + System.currentTimeMillis().toString(36)
        val d = File(dir, id)
        if (!d.mkdirs()) {
            MttsLog.e(TAG, "创建目录失败: ${d.absolutePath}")
            return null
        }
        return try {
            // ★ 截断只做一次。
            //   常规入口（导入语音包/老界面）：这里按滑块长度截断。
            //   UI 的「选音频→截断→试听→保存」流程已经截好了，skipTrim=true 直接落盘，
            //   否则会拿完整音频去裁剪短文本，音素对齐必错。
            val outPcm: ByteArray
            val outText: String
            val trimmedFlag: Boolean
            val origMs: Long
            val usedMs: Long
            val textSource: String
            if (skipTrim) {
                outPcm = pcm24k
                outText = refText.trim()
                trimmedFlag = true
                origMs = pcm24k.size / 2 * 1000L / 24000
                usedMs = origMs
                textSource = "UI已截断"
            } else {
                val t = RefAudioTrimmer.trim(pcm24k, 24000, refText.trim())
                outPcm = t.pcm
                outText = t.refText
                trimmedFlag = t.trimmed
                origMs = t.origMs
                usedMs = t.usedMs
                textSource = t.textSource
            }

            val wav = File(d, "ref.wav")
            wav.writeBytes(pcmToWav(outPcm, 24000))
            File(d, "ref.txt").writeText(outText)

            File(d, "meta.json").writeText(
                JSONObject().apply {
                    // ★ 重名自动加 (2)(3) 后缀，避免列表里两条同名分不清
                    put("name", uniqueName(name.ifBlank { id }))
                    put("createdAt", System.currentTimeMillis())
                    put("durationMs", wavDurationMs(wav))
                    put("steps", steps)
                    put("sampleRate", 24000)
                    // 截断记录：便于诊断
                    put("trimmed", trimmedFlag)
                    put("origMs", origMs)
                    put("trimMs", usedMs)
                    put("trimTextSource", textSource)
                }.toString(2)
            )
            MttsLog.i(TAG, "已创建克隆音色 $id ($name) " +
                "最终 ${usedMs}ms（$textSource）")
            load(d)
        } catch (t: Throwable) {
            MttsLog.e(TAG, "创建失败: ${t.message}", t)
            d.deleteRecursively()
            null
        }
    }

    fun delete(idOrVoiceId: String): Boolean {
        val id = idOrVoiceId.removePrefix("clone::")
        val dir = root ?: return false
        val d = File(dir, id)
        if (!d.isDirectory) return false
        val ok = d.deleteRecursively()
        MttsLog.i(TAG, "删除克隆音色 $id -> $ok")
        return ok
    }

    fun rename(idOrVoiceId: String, newName: String): Boolean =
        update(idOrVoiceId, name = newName)

    /**
     * 编辑音色元信息：名称 / 参考文本 / steps / guidance / tShift。
     * 传 null 表示保持不变；guidance/tShift 需要清除时传 NULL_MARKER 特殊值（见 updateParam）。
     * 参考文本写到 ref.txt，其余写 meta.json。
     */
    fun update(
        idOrVoiceId: String,
        name: String? = null,
        refText: String? = null,
        steps: Int? = null,
        guidance: Float? = null,
        tShift: Float? = null,
    ): Boolean {
        val id = idOrVoiceId.removePrefix("clone::")
        val dir = root ?: return false
        val d = File(dir, id)
        if (!d.isDirectory) return false
        return try {
            if (refText != null) {
                if (refText.isBlank()) return false
                File(d, "ref.txt").writeText(refText.trim())
            }
            val meta = File(d, "meta.json")
            if (name != null || steps != null || guidance != null || tShift != null) {
                val j = if (meta.isFile) JSONObject(meta.readText()) else JSONObject()
                if (name != null) j.put("name", uniqueName(name, excludeId = id))
                if (steps != null) j.put("steps", steps)
                if (guidance != null) j.put("guidance", guidance)
                if (tShift != null) j.put("tShift", tShift)
                meta.writeText(j.toString(2))
            }
            true
        } catch (t: Throwable) {
            MttsLog.e(TAG, "更新失败: ${t.message}")
            false
        }
    }

    // ============ WAV 工具 ============

    /** 读 WAV → (PCM16 数据, 采样率, 声道数)。支持 8/16bit、单/双声道，双声道自动下混 */
    fun readWav(f: File): Triple<ByteArray, Int, Int>? {
        return try {
            RandomAccessFile(f, "r").use { raf ->
                val len = raf.length().toInt()
                val head = ByteArray(minOf(len, 65536))
                raf.readFully(head)
                val buf = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
                if (len < 44 || String(head, 0, 4, Charsets.US_ASCII) != "RIFF") {
                    MttsLog.w(TAG, "非 WAV: ${f.name}")
                    return null
                }
                var pos = 12
                var rate = 24000
                var channels = 1
                var bits = 16
                var dataOff = -1
                var dataLen = 0
                while (pos + 8 <= head.size) {
                    val id = String(head, pos, 4, Charsets.US_ASCII)
                    val sz = buf.getInt(pos + 4)
                    if (id == "fmt ") {
                        channels = buf.getShort(pos + 10).toInt()
                        rate = buf.getInt(pos + 12)
                        bits = buf.getShort(pos + 22).toInt()
                    } else if (id == "data") {
                        dataOff = pos + 8
                        dataLen = if (sz <= 0 || dataOff + sz > len) len - dataOff else sz
                        break
                    }
                    pos += 8 + sz + (sz and 1)
                    if (pos > head.size) break
                }
                if (dataOff < 0) {
                    MttsLog.w(TAG, "WAV 无 data 块: ${f.name}")
                    return null
                }
                val data = ByteArray(dataLen)
                raf.seek(dataOff.toLong())
                raf.readFully(data)

                // 转成 16bit
                val pcm16 = when (bits) {
                    16 -> data
                    8 -> ByteArray(data.size) { i ->
                        (((data[i].toInt() and 0xFF) - 128) shl 8).toByte()
                    }
                    else -> {
                        MttsLog.w(TAG, "不支持 ${bits}bit WAV，按 16bit 处理")
                        data
                    }
                }
                // 下混为单声道
                val mono = if (channels > 1) downmix(pcm16, channels) else pcm16
                Triple(mono, rate, 1)
            }
        } catch (t: Throwable) {
            MttsLog.e(TAG, "读 WAV 失败: ${t.message}", t)
            null
        }
    }

    private fun downmix(pcm: ByteArray, channels: Int): ByteArray {
        val frames = pcm.size / 2 / channels
        val out = ByteArray(frames * 2)
        val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val ob = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            var sum = 0
            for (c in 0 until channels) sum += bb.getShort((i * channels + c) * 2).toInt()
            ob.putShort(i * 2, (sum / channels).toShort())
        }
        return out
    }

    /** PCM16 → 完整 WAV 字节 */
    fun pcmToWav(pcm: ByteArray, rate: Int, channels: Int = 1): ByteArray {
        val bits = 16
        val h = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray(Charsets.US_ASCII))
        h.putInt(36 + pcm.size)
        h.put("WAVE".toByteArray(Charsets.US_ASCII))
        h.put("fmt ".toByteArray(Charsets.US_ASCII))
        h.putInt(16)
        h.putShort(1)
        h.putShort(channels.toShort())
        h.putInt(rate)
        h.putInt(rate * channels * bits / 8)
        h.putShort((channels * bits / 8).toShort())
        h.putShort(bits.toShort())
        h.put("data".toByteArray(Charsets.US_ASCII))
        h.putInt(pcm.size)
        h.put(pcm)
        return h.array()
    }

    /** 从 WAV 文件头推算时长（毫秒） */
    fun wavDurationMs(f: File): Long {
        return try {
            RandomAccessFile(f, "r").use { raf ->
                val head = ByteArray(minOf(raf.length().toInt(), 44))
                raf.readFully(head)
                val buf = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
                if (head.size < 44) return 0
                val channels = buf.getShort(22).toInt().coerceAtLeast(1)
                val rate = buf.getInt(24).coerceAtLeast(1)
                val bits = buf.getShort(34).toInt().coerceAtLeast(8)
                val dataLen = buf.getInt(40)
                val ms = dataLen.toLong() * 1000L / (rate.toLong() * channels * (bits / 8))
                ms
            }
        } catch (t: Throwable) {
            0
        }
    }

    /** 把克隆音色列表导出成 JSON（用于备份/调试） */
    fun exportJson(): String {
        val arr = JSONArray()
        for (v in list()) {
            arr.put(JSONObject().apply {
                put("id", v.id)
                put("name", v.name)
                put("refText", v.refText)
                put("durationMs", v.durationMs)
                put("createdAt", v.createdAt)
            })
        }
        return arr.toString(2)
    }

    /**
     * 首次启动内置官方示例音色。
     *
     * assets/clone_seed/ 下放官方 test_wavs 的三个 wav + prompts.txt
     * （「文件名|参考文本」，文本与官方 prompt.txt 逐字一致）。
     * 用 [create] 走标准落盘流程（ref.wav / ref.txt / meta.json），
     * 推理参数不写 meta → load() 自动用独立默认 4 步 / 1.8 / 0.5（官方参数）。
     * 幂等：只要存在任一「内置_」前缀音色就跳过，用户删了也不复活。
     */
    fun seedBuiltinVoices(ctx: android.content.Context) {
        try {
            val dir = root ?: return
            if (!dir.isDirectory) dir.mkdirs()
            // 幂等标记：用 prefs 记住已播种；同时检查音色是否真的在（用户删了就尊重删除）
            val prefs = ctx.getSharedPreferences("clone_seed", android.content.Context.MODE_PRIVATE)
            // ★ 自动修复：标记为已播种但目录里一个音色都没有（清数据后残留 prefs、迁移丢文件、
            //   或早期版本写坏 ref.txt 导致 load 全部失败）→ 重置标记重新播种，避免"音色凭空消失"。
            if (prefs.getBoolean("seeded", false) && list().isEmpty()) {
                MttsLog.w(TAG, "已播种标记存在但音色列表为空，重置标记重新播种")
                prefs.edit().putBoolean("seeded", false).apply()
            }
            if (!prefs.getBoolean("seeded", false)) {
                val names = ctx.assets.list("clone_seed") ?: emptyArray()
                var created = 0
                for (line in ctx.assets.open("clone_seed/prompts.txt").bufferedReader().readLines()) {
                    if (line.isBlank()) continue
                    val (wav, text) = line.split('|', limit = 2).let { it[0] to it[1] }
                    if (wav !in names) continue
                    val pcm = readWavBytesFromAssets(ctx, "clone_seed/$wav") ?: continue
                    val seedName = "内置_" + wav.removeSuffix(".wav")
                    // 同名已存在（用户可能改过名但留下了）→ 不重复建
                    if (list().any { it.name == seedName }) continue
                    val cv = create(
                        name = seedName,
                        wavPcm16 = pcm,
                        sampleRate = 24000,
                        refText = text.trim(),
                        skipTrim = true,
                    )
                    if (cv != null) created++
                    MttsLog.i(TAG, "内置示例音色 $seedName -> ${cv != null}")
                }
                prefs.edit().putBoolean("seeded", created > 0 || list().isNotEmpty()).apply()
                MttsLog.i(TAG, "内置示例音色播种完成：$created 条")
            }
        } catch (t: Throwable) {
            MttsLog.w(TAG, "内置示例音色播种失败（忽略）: ${t.message}")
        }
    }

    /** 读 assets 里的 wav → PCM16 字节（24kHz mono，官方 test_wavs 本来就是） */
    private fun readWavBytesFromAssets(ctx: android.content.Context, path: String): ByteArray? {
        return try {
            val tmp = File(java.io.File.createTempFile("seed", ".wav", ctx.cacheDir).absolutePath)
            ctx.assets.open(path).use { ins -> tmp.outputStream().use { ins.copyTo(it) } }
            val (pcm, rate, _) = readWav(tmp) ?: return null
            tmp.delete()
            if (rate == 24000) pcm
            else com.mtts.app.util.PcmResampler.resample16BitMono(pcm, rate, 24000)
        } catch (t: Throwable) {
            MttsLog.w(TAG, "assets wav 读取失败 $path: ${t.message}")
            null
        }
    }
}