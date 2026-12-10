package com.mtts.app.engine

import android.content.Context
import android.net.Uri
import com.mtts.app.util.MttsLog
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 克隆音色的导入 / 导出（语音包格式 v1）。
 *
 * === 格式定义：一个音色 = 一个 zip，里面只有两个文件 ===
 *
 *   我的音色.zvpack  (zip)
 *   ├── voice.json   元数据
 *   └── ref.wav      参考音频（24kHz / 16bit / 单声道 PCM）
 *
 * voice.json 长这样，字段全部可选（缺了就用默认值），方便手工编辑：
 *
 *   {
 *     "format": "mtts-clone-voice",
 *     "version": 1,
 *     "name": "步非烟",
 *     "refText": "不过随心而动，随意而行，如烟似雾，了无痕迹。",
 *     "steps": 4,
 *     "sampleRate": 24000
 *   }
 *
 * === 为什么这么设计 ===
 *
 * 之前试过照抄 CloneTTS 的 SharedPreferences + uuid 目录结构，那套东西有 4 个文件、
 * 元数据藏在 XML 里的一层 JSON 字符串里，还要处理 " 转义。
 * 结果是：改一个字段要开专门的编辑器，出问题极难排查，跨客户端解析还得复刻对方的类结构。
 *
 * 现在两个文件、一个平铺 JSON，任何人都能用记事本改。
 * "能被别人看懂"比"和某个特定 App 兼容"更重要。
 *
 * === 兼容性 ===
 *
 * - 导入同时识别本格式和 CloneTTS 的 zip（见 [importFrom] 里的分支），
 *   所以用户从 CloneTTS 迁过来不用转换。
 * - 导出只出本格式：因为本格式信息更完整（CloneTTS 的字段我们这边没有对应概念）。
 */
object CloneVoicePortable {
    private const val TAG = "CloneVoiceIO"

    private const val F_VOICE = "voice.json"
    private const val F_WAV = "ref.wav"
    private const val FORMAT_ID = "mtts-clone-voice"
    private const val VERSION = 1

    /** 建议的导出文件名后缀（供 UI 拼名字用） */
    const val EXT = ".zvpack"

    // ==================== 导出 ====================

    /**
     * 导出单个音色到 [target]。
     * @return 是否成功
     */
    fun exportOne(ctx: Context, voice: CloneVoiceStore.CloneVoice, target: Uri): Boolean {
        val read = CloneVoiceStore.readWav(voice.refWav)
        if (read == null) {
            MttsLog.w(TAG, "导出失败，音频读不出来: ${voice.name}")
            return false
        }
        val (pcm, rate, _) = read
        // 统一存 24kHz，接收方不必猜采样率
        val pcm24k = if (rate != 24000)
            com.mtts.app.util.PcmResampler.resample16BitMono(pcm, rate, 24000)
        else pcm
        val wavBytes = CloneVoiceStore.pcmToWav(pcm24k, 24000)

        val meta = JSONObject().apply {
            put("format", FORMAT_ID)
            put("version", VERSION)
            put("name", voice.name)
            put("refText", voice.refText)
            put("steps", voice.steps)
            put("sampleRate", 24000)
        }

        return try {
            ctx.contentResolver.openOutputStream(target)?.use { os ->
                ZipOutputStream(os.buffered()).use { zip ->
                    zip.putNextEntry(ZipEntry(F_VOICE))
                    zip.write(meta.toString(2).toByteArray(Charsets.UTF_8))
                    zip.closeEntry()

                    zip.putNextEntry(ZipEntry(F_WAV))
                    zip.write(wavBytes)
                    zip.closeEntry()
                }
            }
            MttsLog.i(TAG, "已导出音色: ${voice.name}")
            true
        } catch (t: Throwable) {
            MttsLog.e(TAG, "导出失败: ${t.message}", t)
            false
        }
    }

    // ==================== 导入 ====================

    data class ImportResult(
        val imported: Int,
        val skipped: Int,
        val warnings: List<String>,
        val errors: List<String>,
    ) {
        val ok: Boolean get() = imported > 0
        fun summary(): String = buildString {
            append("导入 $imported 个")
            if (skipped > 0) append("，跳过 $skipped 个")
            if (warnings.isNotEmpty()) { append("\n"); append(warnings.joinToString("\n")) }
            if (errors.isNotEmpty()) { append("\n"); append(errors.joinToString("\n")) }
        }
    }

    /**
     * 从 zip 导入。
     *
     * 两种包都认：
     *   A. 本格式 —— 根目录下 voice.json
     *   B. CloneTTS —— shared_prefs/voice_profiles_prefs.xml + files/profiles/<uuid>/prompt.wav
     *
     * 判定方式是"先找 voice.json，没有就试 CloneTTS"，不做文件名猜测。
     */
    fun importFrom(ctx: Context, source: Uri): ImportResult {
        val warnings = ArrayList<String>()
        val errors = ArrayList<String>()

        val tmp = File(ctx.cacheDir, "cv_import_${System.currentTimeMillis()}")
        tmp.mkdirs()

        // 全量解压：zip 条目顺序不保证
        try {
            ctx.contentResolver.openInputStream(source)?.use { ins ->
                ZipInputStream(ins.buffered()).use { z ->
                    var e = z.nextEntry
                    while (e != null) {
                        // 防 zip slip
                        val out = File(tmp, e.name).canonicalFile
                        if (!out.path.startsWith(tmp.canonicalPath + File.separator)) {
                            MttsLog.w(TAG, "跳过可疑路径: ${e.name}")
                            z.closeEntry(); e = z.nextEntry; continue
                        }
                        if (e.isDirectory) out.mkdirs()
                        else {
                            out.parentFile?.mkdirs()
                            out.outputStream().use { z.copyTo(it) }
                        }
                        z.closeEntry()
                        e = z.nextEntry
                    }
                }
            }
        } catch (t: Throwable) {
            tmp.deleteRecursively()
            return ImportResult(0, 0, warnings, listOf("解压失败: ${t.message}"))
        }

        try {
            // ---- A. 本格式 ----
            val metaFile = File(tmp, F_VOICE)
            if (metaFile.isFile) {
                val r = importOwnFormat(tmp, warnings, errors)
                if (r != null) return r
            }
            // ---- B. CloneTTS ----
            val ct = File(tmp, "shared_prefs/voice_profiles_prefs.xml")
            if (ct.isFile) {
                return importCloneTts(tmp, warnings, errors)
            }
            // ---- C. 都不认识 ----
            val wavCount = tmp.walkTopDown()
                .count { it.isFile && it.extension.equals("wav", true) }
            return if (wavCount == 0) {
                ImportResult(0, 0, warnings, listOf("包里没有音频，也没有 $F_VOICE"))
            } else {
                warnings += "无法识别这个包的结构（缺少 $F_VOICE）"
                warnings += "包里找到 $wavCount 个 wav，请用「选音频文件」逐个导入"
                ImportResult(0, wavCount, warnings, errors)
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    /** 本格式导入。返回 null 表示元数据损坏，让调用方继续尝试别的分支 */
    private fun importOwnFormat(
        tmp: File,
        warnings: MutableList<String>,
        errors: MutableList<String>,
    ): ImportResult? {
        val meta = try {
            JSONObject(File(tmp, F_VOICE).readText())
        } catch (t: Throwable) {
            warnings += "voice.json 解析失败: ${t.message}"
            return null
        }

        val name = meta.optString("name").ifBlank { "未命名" }
        val text = meta.optString("refText").trim()
        if (text.isBlank()) {
            return ImportResult(0, 1, listOf("「$name」缺 refText，无法合成"), errors)
        }

        // wav 文件名固定，但也容忍别的名字（只有一个 wav 时直接用）
        var wav = File(tmp, F_WAV)
        if (!wav.isFile) {
            val cands = tmp.walkTopDown()
                .filter { it.isFile && it.extension.equals("wav", true) }
                .toList()
            if (cands.size == 1) {
                wav = cands[0]
            } else {
                return ImportResult(
                    0, 1,
                    listOf("「$name」找不到 $F_WAV（包里有 ${cands.size} 个 wav）"),
                    errors
                )
            }
        }

        val read = CloneVoiceStore.readWav(wav)
        if (read == null) {
            return ImportResult(0, 1, listOf("「$name」音频无法解析"), errors)
        }
        val (pcm, rate, _) = read
        val sec = pcm.size / 2f / rate
        if (sec < 2f) {
            warnings += "「$name」参考音频仅 %.1f 秒，克隆相似度可能不足（建议 5~15 秒）".format(sec)
        }

        val pcm24k = if (rate != 24000)
            com.mtts.app.util.PcmResampler.resample16BitMono(pcm, rate, 24000)
        else pcm

        val cv = CloneVoiceStore.create(
            name = name,
            wavPcm16 = pcm24k,
            sampleRate = 24000,
            refText = text,
            steps = meta.optInt("steps", 4).coerceIn(1, 16),
        )
        return if (cv != null) {
            ImportResult(1, 0, warnings, errors)
        } else {
            errors += "「$name」写入失败"
            ImportResult(0, 1, warnings, errors)
        }
    }

    /** CloneTTS 包导入（兼容老用户的存量数据） */
    private fun importCloneTts(
        tmp: File,
        warnings: MutableList<String>,
        errors: MutableList<String>,
    ): ImportResult {
        val metas = parseCloneTtsProfiles(File(tmp, "shared_prefs/voice_profiles_prefs.xml"))
        if (metas.isEmpty()) {
            return ImportResult(0, 0, warnings, listOf("CloneTTS 包里没有解析出音色"))
        }

        var imported = 0
        var skipped = 0
        for (m in metas) {
            val id = m.optString("id")
            val name = m.optString("name").ifBlank { "未命名" }
            val text = m.optString("promptText").trim()
            if (text.isBlank()) {
                skipped++
                warnings += "「$name」没有参考文本，已跳过"
                continue
            }
            val wav = File(tmp, "files/profiles/$id/prompt.wav")
            if (!wav.isFile) {
                skipped++
                warnings += "「$name」缺少音频，已跳过"
                continue
            }
            val read = CloneVoiceStore.readWav(wav)
            if (read == null) {
                skipped++
                warnings += "「$name」音频无法解析，已跳过"
                continue
            }
            val (pcm, rate, _) = read
            val sec = pcm.size / 2f / rate
            if (sec < 2f) {
                warnings += "「$name」参考音频仅 %.1f 秒，克隆相似度可能不足".format(sec)
            }

            var out = if (rate != 24000)
                com.mtts.app.util.PcmResampler.resample16BitMono(pcm, rate, 24000)
            else pcm
            // CloneTTS 的增益是播放侧乘的，折算进音频避免丢失
            val gain = m.optDouble("gainMultiplier", 1.0).toFloat()
            if (gain > 0f && kotlin.math.abs(gain - 1f) > 0.01f) {
                out = com.mtts.app.util.PcmResampler.gain16BitMono(out, gain)
            }

            val cv = CloneVoiceStore.create(
                name = name,
                wavPcm16 = out,
                sampleRate = 24000,
                refText = text,
                steps = m.optInt("numSteps", 4).coerceIn(1, 16),
            )
            if (cv != null) imported++ else {
                skipped++
                errors += "「$name」写入失败"
            }
        }
        return ImportResult(imported, skipped, warnings, errors)
    }

    /**
     * 从 CloneTTS 的 SharedPreferences XML 里取 profiles_list。
     *
     * 那段内容是被 XML 转义过的一层 JSON，所以要按 XML 实体的字面量做解码。
     * 这里直接把实体字面量写成普通字符串常量 —— 之前用 charArrayOf 拼码值时
     * 踩过"Kotlin 的 charArrayOf 只吃 Char 不吃 Int"的坑，改用字面量反而更稳。
     */
    private fun parseCloneTtsProfiles(xml: File): List<JSONObject> {
        if (!xml.isFile) return emptyList()
        val raw = runCatching { xml.readText() }.getOrNull() ?: return emptyList()
        val m = Regex(
            "<string\\s+name=\"profiles_list\"\\s*>(.*?)</string>",
            RegexOption.DOT_MATCHES_ALL
        ).find(raw) ?: return emptyList()

        val decoded = m.groupValues[1]
            .replace("\u0026lt;", "<")
            .replace("\u0026gt;", ">")
            .replace("\u0026quot;", "\u0022")
            .replace("\u0026apos;", "\u0027")
            .replace("\u0026amp;", "\u0026")
            .trim()
        if (decoded.isBlank()) return emptyList()

        return try {
            val arr = org.json.JSONArray(decoded)
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        } catch (t: Throwable) {
            MttsLog.w(TAG, "profiles_list 解析失败: ${t.message}")
            emptyList()
        }
    }
}