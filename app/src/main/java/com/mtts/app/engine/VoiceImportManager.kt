package com.mtts.app.engine

import android.content.Context
import android.net.Uri
import com.mtts.app.util.MttsLog
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * 语音包导入器 —— 通过 SAF 选择的 zip 压缩包解压到应用外部私有目录
 * （Android/data/com.mtts.app/files/voice，即 [VoicePackageManager.root]）。
 *
 * 解压目标结构（与引擎约定一致）：
 *   voice/microsoft/<voiceShortName>/...   微软嵌入式语音模型
 *   voice/sougou/lib/arm64-v8a/...         搜狗等外部引擎 .so + 资源
 *
 * 安全：
 *   - 仅使用正规安卓路径（getExternalFilesDir），不触碰 /sdcard
 *   - 校验 zip 条目路径，防 Zip Slip（路径穿越）
 *   - 先在与发布目录同一文件系统的临时目录中完整解压，再发布
 *
 * 发布不是跨多个目录的全局原子操作；但发布过程失败时会尽力回滚本次已经发布的
 * 顶层目录/文件，并保留原安装。进程崩溃恢复不由此类保证。
 */
object VoiceImportManager {
    private val importLock = Any()

    /** 音色清单文件名（同名的不能直接覆盖，要合并） */
    private const val CONFIG_YAML = "config.yaml"

    /** 解压根目录：Android/data/<pkg>/files/voice */
    fun importRoot(context: Context): File {
        val root = VoicePackageManager.root
            ?: File(context.getExternalFilesDir(null), "voice")
        root.mkdirs()
        return root
    }

    /**
     * 把一个 zip 语音包解压到 voice 根目录。
     *
     * 多引擎语音包共用一个 voice 根。zip 内的顶层 config.yaml / engines.yaml
     * 是“引擎级元数据”，为避免不同引擎相互覆盖，把它们归属到对应引擎目录：
     *   voice/<engineCode>/config.yaml、voice/<engineCode>/engines.yaml
     * （引擎 code 从 zip 内 engines.yaml 的 engines[].code 解析）。
     * 其余资源（模型/acoustic/dict/lib/avatar 等）照常解压到 voice 根。
     *
     * @return 成功解压并发布的文件数
     * @throws IllegalArgumentException 非法路径（Zip Slip）
     */
    fun importZip(context: Context, uri: Uri): Int = synchronized(importLock) {
        val root = importRoot(context).absoluteFile
        MttsLog.d("VoiceImp", "importZip", mapOf("uri" to uri.toString()))

        // 预扫描 zip 内 engines.yaml，确定本语音包归属的引擎 code。
        // 平铺微软/百度等旧包仍保留原有的元数据归位和根目录兼容语义。
        val engineCode = findEngineCode(context, uri)
        val temp = createTempDirectory(root)
        var count = 0
        var preserveTemp = false
        try {
            count = extractToTemp(context, uri, temp, engineCode)
            if (count == 0) throw IllegalArgumentException("语音包为空（不含文件）")
            publishWholeTopLevelEntries(root, temp)
            MttsLog.d("VoiceImp", "importZip done", mapOf("files" to count, "engineCode" to engineCode))
            count
        } catch (t: Throwable) {
            // publishWholeTopLevelEntries 已经在失败时回滚；这里负责清掉未发布的暂存内容。
            preserveTemp = (t as? PublishException)?.preserveBackup == true
            MttsLog.w("VoiceImp", "importZip failed: ${t.message}")
            throw t
        } finally {
            // 回滚恢复失败时，备份是唯一可恢复的旧包，必须连同其目录保留。
            if (!preserveTemp && temp.exists()) temp.deleteRecursively()
        }
    }

    private fun createTempDirectory(root: File): File {
        // root 的父目录与 root 同文件系统，避免 rename 发布时跨设备失败。
        val parent = root.parentFile ?: throw IllegalStateException("语音包根目录无父目录")
        parent.mkdirs()
        repeat(10) {
            val candidate = File(parent, ".voice-import-${UUID.randomUUID()}")
            if (candidate.mkdir()) return candidate
        }
        throw IllegalStateException("无法创建语音包暂存目录")
    }

    private fun extractToTemp(context: Context, uri: Uri, temp: File, engineCode: String?): Int {
        var count = 0
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("无法读取语音包")
        input.use {
            ZipInputStream(it.buffered()).use { zis ->
                var entry: ZipEntry? = zis.nextEntry
                while (entry != null) {
                    val name = entry!!.name
                    if (name.isBlank()) {
                        zis.closeEntry()
                        entry = zis.nextEntry
                        continue
                    }
                    if (name.startsWith("/") || name.startsWith("\\") || name.contains('\\')) {
                        throw IllegalArgumentException("非法语音包路径: $name")
                    }
                    val parts = name.split('/')
                    if (parts.any { it == "." || it == ".." || it == ".backups" }) {
                        throw IllegalArgumentException("非法或保留语音包路径: $name")
                    }
                    val clean = name
                    val relocated = if (engineCode != null && !clean.contains('/')) {
                        when (clean) {
                            "config.yaml", "engines.yaml" -> "$engineCode/$clean"
                            else -> null
                        }
                    } else null
                    val destRel = relocated ?: clean
                    if (destRel.isBlank() || destRel.split('/').any { it == ".backups" }) {
                        throw IllegalArgumentException("非法或保留语音包路径: $name")
                    }
                    val target = File(temp, destRel).normalize()
                    val tempPath = temp.absolutePath
                    if (target.absolutePath != tempPath &&
                        !target.absolutePath.startsWith(tempPath + File.separator)
                    ) {
                        throw IllegalArgumentException("非法语音包路径: $name")
                    }
                    if (entry!!.isDirectory) {
                        if (!target.mkdirs() && !target.isDirectory) {
                            throw IllegalStateException("无法创建语音包目录: $name")
                        }
                    } else {
                        target.parentFile?.mkdirs()
                        FileOutputStream(target).use { out -> zis.copyTo(out) }
                        count++
                        MttsLog.d("VoiceImp", "  -> $destRel")
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        }
        return count
    }

    /**
     * 把暂存目录递归合并到 voice 根目录。
     *
     * ★ 为什么必须递归：
     *   同引擎多语音包的冲突点可能在很深的层级。实测百度语音包：
     *     bdetts/90013/acoustic/<发音人>.voc.dat   ← 所有发音人都躺在这一层
     *   只合并第一层（bdetts）时，第二层 90013 已存在就被整体替换，
     *   acoustic/ 下几十个旧发音人全被清空 —— 正是用户遇到的「音色全被覆盖」。
     *
     *   递归到文件级别后，只有真正同名的文件才会被替换（比如同一个发音人的
     *   升级版数据），其余一律保留。
     *
     * 规则：
     *   - staged 与 dest 都是目录 → 递归合并各自子项
     *   - 其余情况（叶子文件 / 目标不存在 / 类型不同）→ 备份后整项替换
     *
     * 每个被覆盖的目标都先备份，任一步失败都删除本次新值并恢复备份。
     */
    private fun publishWholeTopLevelEntries(root: File, temp: File) {
        val entries = temp.listFiles()?.sortedBy { it.name }
            ?: throw IllegalStateException("无法读取语音包暂存目录")
        if (entries.any { it.name == ".backups" }) {
            throw IllegalArgumentException("语音包包含保留路径: .backups")
        }
        if (entries.isEmpty()) throw IllegalArgumentException("语音包为空（不含文件）")
        val backupDir = File(temp, ".backups")
        val states = mutableListOf<PublishedEntry>()
        try {
            for (staged in entries) {
                mergeInto(staged, File(root, staged.name), File(backupDir, staged.name), states)
            }
        } catch (t: Throwable) {
            val rollbackErrors = mutableListOf<String>()
            for (item in states.asReversed()) {
                if (item.published && item.destination.exists() && !item.destination.deleteRecursively()) {
                    rollbackErrors += "删除新值失败: ${item.destination.absolutePath}"
                }
            }
            for (item in states.asReversed()) {
                if (item.backedUp) {
                    if (!item.backup.exists() || !item.backup.renameTo(item.destination)) {
                        rollbackErrors += "恢复旧值失败，备份: ${item.backup.absolutePath}"
                    }
                }
            }
            if (rollbackErrors.isNotEmpty()) {
                throw PublishException(
                    "发布失败，回滚失败；请保留备份目录 ${backupDir.absolutePath}：${rollbackErrors.joinToString()}",
                    true,
                    t
                )
            }
            if (backupDir.exists() && !backupDir.deleteRecursively()) {
                throw PublishException("发布失败且无法清理备份目录: ${backupDir.absolutePath}", true, t)
            }
            throw t
        }
        // 已全部发布成功。备份清理可能只完成一部分，不能再据此回滚新包。
        // 清理失败仅告警，外层 finally 会再次尝试删除暂存目录。
        if (backupDir.exists() && !backupDir.deleteRecursively()) {
            MttsLog.w("VoiceImp", "无法清理旧包备份: ${backupDir.absolutePath}")
        }
    }
/**
     * 递归合并一个暂存项到目标位置。
     *
     * @param staged  暂存目录/文件（在 temp 下）
     * @param dest    目标位置（在 voice 根下）
     * @param backup  该目标对应的备份位置（在 temp/.backups 下，保持同名相对路径）
     */
    private fun mergeInto(
        staged: File,
        dest: File,
        backup: File,
        states: MutableList<PublishedEntry>,
    ) {
        // ── 两边都是目录 → 递归合并，旧包独有的子项原样保留 ──
        if (staged.isDirectory && dest.isDirectory) {
            val children = staged.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                mergeInto(child, File(dest, child.name), File(backup, child.name), states)
            }
            return
        }
        // ── 叶子文件 / 目标不存在 / 类型不同 → 备份后整项替换 ──
        // ★ 例外：config.yaml 是音色清单，同名直接覆盖会把旧包的发音人「藏起来」
        //   （文件还在 acoustic/ 下，但不在清单里就等于不存在）。
        //   这里改成只追加式合并，并做解析校验。
        if (dest.isFile && staged.isFile &&
            dest.name.equals(CONFIG_YAML, ignoreCase = true)
        ) {
            mergeConfigAndPublish(staged, dest)
            return
        }
        val state = PublishedEntry(dest, backup, staged, false, false)
        states += state
        if (dest.exists() || dest.isSymbolicLinkCompat()) {
            state.hadOld = true
            backup.parentFile?.mkdirs()
            if (!dest.renameTo(backup)) {
                throw IllegalStateException("无法备份原语音包: ${dest.absolutePath}")
            }
            state.backedUp = true
        }
        dest.parentFile?.mkdirs()
        if (!staged.renameTo(dest)) {
            throw IllegalStateException("无法发布语音包: ${dest.absolutePath}")
        }
        state.published = true
    }
/**
     * 把新包的音色清单合并进旧 config.yaml（**只追加，绝不重建原内容**）。
     *
     * 为什么不能重建：上一版把整个文件重新拼出来，结果缩进层级变了，
     * SnakeYAML 报 `while scanning a simple key`，两个包的音色全部读不出来。
     * YAML 的块层级对缩进极度敏感，`- !!org.nobody...` 后面的字段必须保持
     * 原来的相对缩进。所以这里只做「在现有文件末尾插入缺失的音色块」，
     * 原有行一个字节都不动。
     *
     * 安全网：合并结果先写临时文件，用引擎真正的解析器 [VoicePackageConfig]
     * 验证音色数不少于合并前，通过才落盘。任何一步不通过就保留旧文件不动
     * —— 宁可新音色不出现，也不能把旧音色弄丢。
     */
    private fun mergeConfigAndPublish(staged: File, dest: File) {
        val newText = runCatching { staged.readText() }.getOrNull() ?: run {
            staged.delete()
            return
        }

        // 旧文件不存在或本来就解析不出音色（例如之前被写坏）→ 直接用新包覆盖
        if (!dest.isFile) {
            publishFile(staged, dest)
            return
        }
        val oldText = runCatching { dest.readText() }.getOrNull() ?: run {
            staged.delete()
            return
        }
        val oldCount = countVoices(dest)
        if (oldCount <= 0) {
            MttsLog.w("VoiceImp", "旧 config.yaml 无法解析，直接用新包覆盖")
            publishFile(staged, dest)
            return
        }

        val merged = mergeConfigText(oldText, newText)
        if (merged == null || merged == oldText) {
            // 不需要合并（新包音色已全部存在），或格式无法识别 → 保留旧文件
            MttsLog.d("VoiceImp", "config.yaml 无需合并或无法合并，保留原文件")
            staged.delete()
            return
        }

        // ★ 校验：合并结果必须能被真实解析器读出音色，且不少于合并前的数量
        val tmp = File(dest.parentFile, "${dest.name}.merge-check")
        val ok = try {
            tmp.writeText(merged)
            countVoices(tmp) >= oldCount
        } catch (t: Throwable) {
            false
        } finally {
            tmp.delete()
        }
        if (!ok) {
            MttsLog.w("VoiceImp", "config.yaml 合并结果校验失败，保留原文件（新音色未加入）")
            staged.delete()
            return
        }

        runCatching { dest.writeText(merged) }.onFailure {
            MttsLog.w("VoiceImp", "config.yaml 写入失败: ${it.message}")
            staged.delete()
            return
        }
        MttsLog.d("VoiceImp", "config.yaml 已合并（旧音色 $oldCount 个保留 + 新增）")
        staged.delete()
    }

    /** 用真实解析器数一下这份 config.yaml 能读出多少音色 */
    private fun countVoices(f: File): Int = runCatching { countVoicesInternal(f) }.getOrDefault(0)

    private fun countVoicesInternal(f: File): Int {
        val text = runCatching { f.readText() }.getOrNull() ?: return 0
        val engines = Regex("^([A-Za-z0-9_\\-]+):\\s*$", RegexOption.MULTILINE)
            .findAll(text).map { it.groupValues[1] }.distinct().toList()
        if (engines.isEmpty()) return 0
        var total = 0
        for (e in engines) total += VoicePackageConfig.parseSpeakers(f, e).size
        return total
    }

    /** 普通的单文件发布（备份 → rename） */
    private fun publishFile(staged: File, dest: File) {
        dest.parentFile?.mkdirs()
        if (dest.exists()) {
            val bak = File(staged.parentFile, "${staged.name}.old")
            dest.renameTo(bak)
            bak.delete()
        }
        if (!staged.renameTo(dest)) {
            MttsLog.w("VoiceImp", "config.yaml 发布失败: ${dest.absolutePath}")
            staged.delete()
        }
    }

    /**
     * 只追加式合并：保留 [oldText] 全部原始行，把 [newText] 里旧文件没有的
     * 音色块插到对应引擎段的末尾。
     *
     * 返回 null 表示无法处理（调用方保留旧文件）。
     */
    private fun mergeConfigText(oldText: String, newText: String): String? {
        val newBlocks = parseSpeakerBlocks(newText)
        if (newBlocks.isEmpty()) return null
        val oldBlocks = parseSpeakerBlocks(oldText)

        val headerRe = Regex("^([A-Za-z0-9_\\-]+):")
        val lines = oldText.lines().toMutableList()

        for ((engine, blocks) in newBlocks) {
            val existing = oldBlocks[engine]?.map { it.code }?.toSet() ?: emptySet()
            val missing = blocks.filter { it.code !in existing }
            if (missing.isEmpty()) continue

            // 定位旧文件里该引擎段的起点
            var start = -1
            for (k in lines.indices) {
                val l = lines[k]
                if (l.isBlank() || l.first().isWhitespace()) continue
                val m = headerRe.find(l) ?: continue
                if (m.groupValues[1] == engine) {
                    start = k
                    break
                }
            }
            if (start < 0) {
                // 旧文件里没有这个引擎 → 整段追加到文件末尾
                if (lines.isNotEmpty() && lines.last().isNotBlank()) lines.add("")
                lines.add("$engine:")
                for (b in missing) lines.addAll(b.lines)
                continue
            }
            // 找该段的结束行：下一个顶格出现的 key（非列表项）
            var end = lines.size
            for (k in start + 1 until lines.size) {
                val l = lines[k]
                if (l.isBlank() || l.first().isWhitespace() || l.startsWith("-")) continue
                if (headerRe.containsMatchIn(l)) {
                    end = k
                    break
                }
            }
            // 插到段内最后一个非空行之后，避免把尾部空行挤到新块前面
            var ins = end
            while (ins > start + 1 && lines[ins - 1].isBlank()) ins--
            val toAdd = ArrayList<String>()
            for (b in missing) toAdd.addAll(b.lines)
            lines.addAll(ins.coerceIn(0, lines.size), toAdd)
        }
        return lines.joinToString("\n")
    }

    /** 一个音色块：code + 原始行（保留缩进，供原样回插） */
    private data class SpeakerBlock(val code: String, val lines: List<String>)

    /** 解析出 engine -> 音色块，块内行文本原样保留 */
    private fun parseSpeakerBlocks(text: String): LinkedHashMap<String, MutableList<SpeakerBlock>> {
        val out = LinkedHashMap<String, MutableList<SpeakerBlock>>()
        val lines = text.lines()
        val headerRe = Regex("^([A-Za-z0-9_\\-]+):")
        var cur: String? = null
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.isNotBlank() && !line.first().isWhitespace() && !line.startsWith("-")) {
                val m = headerRe.find(line)
                if (m != null) {
                    cur = m.groupValues[1]
                    out.getOrPut(cur!!) { mutableListOf() }
                    i++
                    continue
                }
            }
            val eng = cur
            if (eng != null && (line.startsWith("- ") || line.trim() == "-")) {
                val block = mutableListOf(line)
                i++
                while (i < lines.size) {
                    val l = lines[i]
                    if (l.startsWith("- ") || l.trim() == "-") break
                    if (l.isNotBlank() && !l.first().isWhitespace() && headerRe.containsMatchIn(l)) break
                    block.add(l)
                    i++
                }
                val code = block.asSequence()
                    .map { it.trim() }
                    .firstOrNull { it.startsWith("code:") }
                    ?.removePrefix("code:")?.trim()?.trim('"', '\'')
                    ?.takeIf { it.isNotEmpty() }
                if (code != null) out.getOrPut(eng) { mutableListOf() }.add(SpeakerBlock(code, block))
                continue
            }
            i++
        }
        return out
    }

    private class PublishException(message: String, val preserveBackup: Boolean, cause: Throwable? = null) :
        IllegalStateException(message, cause)

    private data class PublishedEntry(
        val destination: File,
        val backup: File,
        val staged: File,
        var hadOld: Boolean,
        var backedUp: Boolean,
        var published: Boolean = false
    )

    // File.isSymbolicLink 在部分 Android API 级别不可用；导入根本身不应含链接，
    // 这里只把链接视作已有目标，避免覆盖时留下不可预期内容。
    private fun File.isSymbolicLinkCompat(): Boolean = try {
        java.nio.file.Files.isSymbolicLink(toPath())
    } catch (_: Throwable) {
        false
    }

    /** 预扫描 zip 内的 engines.yaml，解析其 engines[].code（首个）作为引擎归属。 */
    private fun findEngineCode(context: Context, uri: Uri): String? {
        var code: String? = null
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                ZipInputStream(input.buffered()).use { zis ->
                    var entry: ZipEntry? = zis.nextEntry
                    while (entry != null && code == null) {
                        if (!entry!!.isDirectory && entry!!.name.removePrefix("/").endsWith("engines.yaml")) {
                            code = VoicePackageConfig.parseEngineCodesFromString(
                                zis.readBytes().toString(Charsets.UTF_8)
                            ).firstOrNull()
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }
        } catch (e: Exception) {
            MttsLog.w("VoiceImp", "findEngineCode failed: ${e.message}")
        }
        return code
    }

    /** 已导入语音包信息 */
    data class PackInfo(
        val name: String,
        val path: String,
        val fileCount: Int,
        val sizeMB: String
    )

    /** 扫描 voice 根目录下已导入的引擎/语音包目录（顶层子目录名） */
    fun importedPacks(context: Context): List<PackInfo> {
        val root = importRoot(context)
        val dirs = root.listFiles { f -> f.isDirectory } ?: return emptyList()
        return dirs.map { dir ->
            val files = dir.walkTopDown().filter { it.isFile }.toList()
            val sizeBytes = files.sumOf { it.length() }
            PackInfo(
                name = dir.name,
                path = dir.absolutePath,
                fileCount = files.size,
                sizeMB = String.format(java.util.Locale.ROOT, "%.1f", sizeBytes / 1024.0 / 1024.0)
            )
        }.sortedBy { it.name }
    }

    /** 删除一个已导入的语音包目录 */
    fun deletePack(context: Context, name: String): Boolean = synchronized(importLock) {
        val root = importRoot(context)
        val target = File(root, name)
        if (!target.isDirectory) return false
        val ok = target.deleteRecursively()
        MttsLog.d("VoiceImp", "deletePack", mapOf("name" to name, "ok" to ok))
        return ok
    }
}
