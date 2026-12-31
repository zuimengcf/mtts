package com.mtts.app.ui

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.mtts.app.util.AppPrefs
import com.mtts.app.util.BookCharacterStat
import com.mtts.app.util.DialogCharacter
import com.mtts.app.util.DialogFeature
import com.mtts.app.util.HIGH_FREQ_THRESHOLD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ★ zv-fix95：按编码智能解码 txt 字节。
 *
 * 中文小说 txt 大量是 GBK/GB18030。旧实现用 `bufferedReader(UTF_8)` 硬读，
 * GBK 文本会被解成一片 U+FFFD 乱码（isBlank() 还是 false，所以不报错），
 * 结果 NER 与所有规则都匹配不到任何东西 → UI 报「未识别到人物」。
 *
 * 顺序：BOM → 严格 UTF-8（畸形字节即抛）→ 回退 GB18030（GBK/GB2312 的超集）。
 */
private fun decodeBookBytes(bytes: ByteArray): String {
    if (bytes.isEmpty()) return ""
    // ① BOM
    if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte())
        return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
    if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte())
        return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
    if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte())
        return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
    // ② 严格 UTF-8（遇到非法字节就抛，不静默替换成 U+FFFD）
    val strict = try {
        val dec = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        dec.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    } catch (_: Throwable) { null }
    if (strict != null) return strict
    // ③ 回退 GB18030（兼容 GBK / GB2312）
    return try {
        String(bytes, java.nio.charset.Charset.forName("GB18030"))
    } catch (_: Throwable) {
        String(bytes, Charsets.UTF_8)
    }
}

/**
 * ★ zv-fix94：全本人物分析页。
 *
 * 用法：选择一本 txt 小说（SAF 打开文件）→ 后台按章节切块、逐块识别说话人 →
 * 汇总成「人物表」：说话次数 / 全本提及 / 出现章节数 / 首末章节 / 推测性别 / 年龄段，
 * 勾选后一键批量注册为角色（自动挂上对应声音分组）。
 */
@Composable
fun WholeBookContent(vm: MainViewModel) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var bookName by remember { mutableStateOf("") }
    var bookText by remember { mutableStateOf("") }
    var analyzing by remember { mutableStateOf(false) }
    var progressDone by remember { mutableStateOf(0) }
    var progressTotal by remember { mutableStateOf(0) }
    var stats by remember { mutableStateOf<List<BookCharacterStat>>(emptyList()) }
    var checked by remember { mutableStateOf(setOf<String>()) }        // 勾选中的角色名
    var message by remember { mutableStateOf("") }
    var filterText by remember { mutableStateOf("") }
    var showRegistered by remember { mutableStateOf(false) }
    var cancelFlag by remember { mutableStateOf(false) }
    // ★ zv-fix96：分组统一 —— 注册时写入的是【声音分组】名；
    //   留空则按每个角色的性别+年龄段自动挑一个已有声音分组（不再用书名当分组）。
    var groupInput by remember { mutableStateOf("") }
    // ★ zv-fix98f：粘贴文本即时识别弹窗开关（从角色页迁来）
    var detectOpen by remember { mutableStateOf(false) }
    // SAF 选择一个 txt 文件
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri: android.net.Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                message = "读取文件中…"
                val text = withContext(Dispatchers.IO) {
                    ctx.contentResolver.openInputStream(uri)?.use { ins ->
                        // ★ zv-fix95：自动识别 BOM / UTF-8 / GB18030（中文 txt 多为 GBK）
                        decodeBookBytes(ins.readBytes())
                    } ?: ""
                }
                if (text.isBlank()) {
                    message = "文件为空或无法解码，请换一个 txt 文件。"
                    return@launch
                }
                bookText = text
                bookName = uri.lastPathSegment ?: "book.txt"
                stats = emptyList()
                checked = emptySet()
                message = "已读取 ${text.length} 字（约 ${text.length / 500} 章）。点「开始分析」按章节统计全部人物。"
            } catch (t: Throwable) {
                message = "读取失败：${t.message}"
            }
        }
    }

    fun startAnalyze() {
        if (analyzing) return
        if (bookText.isBlank()) {
            message = "请先选择一本 txt 小说。"
            return
        }
        analyzing = true
        cancelFlag = false
        progressDone = 0
        progressTotal = 0
        message = "分析中…"
        scope.launch {
            try {
                // ★ 进度从 IO 线程回调 → 抛到主线程再写 Compose state
                val main = android.os.Handler(android.os.Looper.getMainLooper())
                val res = withContext(Dispatchers.IO) {
                    DialogFeature.analyzeWholeBook(
                        bookText,
                        onProgress = { d, t ->
                            main.post { progressDone = d; progressTotal = t }
                        },
                        onCancel = { cancelFlag }
                    )
                }
                stats = res
                // ★ zv-fix95：默认勾选规则修正。
                //   旧版硬要求 chapters≥3，但「没有章节标题的 txt」整本只有 1 章 →
                //   条件永假 → 一个都不勾，表现就是「识别率太低 / 未识别到人物」。
                //   改成：本数 ≤ 2 时只看说话次数；否则要求 ≥3 章且 ≥阈值次。
                val maxCh = res.maxOfOrNull { it.chapters } ?: 0
                val chReq = if (maxCh <= 2) 1 else 3
                // ★ zv-fix97：默认勾选以说话次数为主，章节条件只防「全书只出现一次」的误判；
                //   归并后低频配角只有真正多次出现才会过阈值（高置信度）。
                checked = res.filter { it.count >= HIGH_FREQ_THRESHOLD && it.chapters >= chReq }
                    .map { it.name }.toSet()
                message = if (res.isEmpty())
                    "未识别到人物。请确认：① txt 是含对话的小说正文（有「说/道/引号对白」）；② 编码是 UTF-8 或 GBK（已自动识别）。"
                else "共识别 ${res.size} 个人物，已默认勾选 ${checked.size} 个（说话≥${HIGH_FREQ_THRESHOLD}次）。"
            } catch (t: Throwable) {
                message = "分析失败：${t.message}"
            } finally {
                analyzing = false
            }
        }
    }

    fun registerChecked() {
        val existing = AppPrefs.loadCharacters().toMutableList()
        val existingNames = existing.map { it.name }.toSet()
        // ★ zv-fix96：角色只挂【声音分组】。填了分组名就统一挂到该分组；
        //   留空则按每个角色的性别+年龄段自动挑一个已有声音分组，兜底用性别当分组名。
        val wantGroup = groupInput.trim()
        var added = 0
        for (st in stats) {
            if (st.name !in checked) continue
            if (st.name in existingNames) continue
            val grp = wantGroup.ifBlank {
                DialogFeature.pickVoiceGroupFor(st.gender, st.ageGroup)?.name ?: st.gender
            }
            existing.add(DialogCharacter(
                name = st.name,
                group = grp,
                manual = false,
                ageGroup = st.ageGroup
            ))
            added++
        }
        if (added > 0) {
            AppPrefs.saveCharacters(existing)
            // 刷新列表上的「已注册」标记 + 已注册计数
            val nowNames = existing.map { it.name }.toSet()
            stats = stats.map { st ->
                if (st.name in nowNames) st.copy(registered = true) else st
            }
        }
        message = "已注册 $added 个新角色（已存在的跳过）。到「角色」页可继续编辑分组/音色。"
    }

    val filtered = remember(stats, filterText, showRegistered) {
        stats.filter { st ->
            (showRegistered || !st.registered) &&
                (filterText.isBlank() || st.name.contains(filterText))
        }
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            SectionCard(
                title = "全本人物分析",
                subtitle = "选一本 txt 小说，按章节切块识别全部人物：说话次数 / 全本提及 / 出现章节跨度 / 性别 / 年龄段。勾选后一键注册为角色（自动挂载对应声音分组）。"
            ) {
                if (bookName.isNotBlank()) {
                    Text("已选：$bookName（${bookText.length} 字）",
                         style = MaterialTheme.typography.bodySmall,
                         color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(6.dp))
                }
                AppPrimaryButton(
                    text = if (bookName.isBlank()) "选择 txt 小说文件" else "重新选择文件",
                    onClick = { picker.launch(arrayOf("text/*")) },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                AppPrimaryButton(
                    text = if (analyzing) "分析中…（点此取消）" else "开始分析",
                    onClick = { if (analyzing) cancelFlag = true else startAnalyze() },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = bookText.isNotBlank()
                )
                if (analyzing && progressTotal > 0) {
                    Spacer(Modifier.height(6.dp))
                    Text("进度 $progressDone / $progressTotal 块",
                         style = MaterialTheme.typography.labelSmall,
                         color = MaterialTheme.colorScheme.secondary)
                }
                if (message.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(message, style = MaterialTheme.typography.bodySmall,
                         color = MaterialTheme.colorScheme.primary)
                }
                // ★ zv-fix98f：粘贴文本即时识别入口（原在「角色」页底部，已迁到这里）
                Spacer(Modifier.height(10.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Spacer(Modifier.height(6.dp))
                TextButton(onClick = { detectOpen = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("自动识别角色（粘贴一段文本）")
                }
            }
        }

        if (stats.isNotEmpty()) {
            item {
                SectionCard(
                    title = "批量操作（已勾选 ${checked.size} / ${filtered.size}）",
                    subtitle = "注册后到「角色」页可编辑声音分组 / 年龄段 / 固定音色；不想要的可在「过期」区批量删除。"
                ) {
                    OutlinedTextField(
                        value = filterText,
                        onValueChange = { filterText = it },
                        label = { Text("按名字筛选") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(6.dp))
                    // ★ zv-fix96：注册时统一挂到哪个【声音分组】（留空=按性别+年龄段自动挑）
                    OutlinedTextField(
                        value = groupInput,
                        onValueChange = { groupInput = it },
                        label = { Text("统一挂到声音分组（留空=按性别/年龄段自动匹配）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !showRegistered,
                            onClick = { showRegistered = false },
                            label = { Text("仅未注册") }
                        )
                        FilterChip(
                            selected = showRegistered,
                            onClick = { showRegistered = true },
                            label = { Text("显示全部") }
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { checked = filtered.map { it.name }.toSet() },
                                   modifier = Modifier.weight(1f)) { Text("全选") }
                        TextButton(onClick = { checked = emptySet() },
                                   modifier = Modifier.weight(1f)) { Text("全不选") }
                        TextButton(onClick = {
                            // ★ zv-fix97：只按说话次数留高频（与新排序一致，不再硬卡 ≥3 章）
                            checked = filtered.filter { it.count >= HIGH_FREQ_THRESHOLD }
                                .map { it.name }.toSet()
                        }, modifier = Modifier.weight(1f)) { Text("只留高频") }
                    }
                    Spacer(Modifier.height(4.dp))
                    AppPrimaryButton(
                        text = "注册勾选的 ${checked.size} 个角色",
                        onClick = { registerChecked() },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = checked.isNotEmpty()
                    )
                }
            }
            items(filtered.size) { i ->
                val st = filtered[i]
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = st.name in checked,
                        onCheckedChange = {
                            checked = if (st.name in checked) checked - st.name else checked + st.name
                        }
                    )
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(st.name, style = MaterialTheme.typography.bodyLarge)
                            Spacer(Modifier.width(6.dp))
                            Text(st.gender, style = MaterialTheme.typography.labelSmall,
                                 color = MaterialTheme.colorScheme.secondary)
                            if (st.ageGroup.isNotBlank()) {
                                Spacer(Modifier.width(4.dp))
                                Text(st.ageGroup, style = MaterialTheme.typography.labelSmall,
                                     color = MaterialTheme.colorScheme.secondary)
                            }
                            if (st.registered) {
                                Spacer(Modifier.width(4.dp))
                                Text("已注册", style = MaterialTheme.typography.labelSmall,
                                     color = MaterialTheme.colorScheme.primary)
                            }
                        }
                        Text(
                            "说话 ${st.count} 次 · 提及 ${st.presence} · ${st.chapters} 章（${st.firstChapter}–${st.lastChapter}）" +
                                if (st.rule.isNotBlank()) " · ${st.rule}" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
            }
        }
    }
    // ★ zv-fix98f：粘贴文本即时识别弹窗（入口在卡片底部）
    if (detectOpen) QuickDetectRoleDialog(onClose = { detectOpen = false })
}
// ==================== ★ zv-fix98f：粘贴文本即时识别（从角色页迁来） ====================
/**
 * 从旧「角色」页迁到全本分析页的「自动识别角色（粘贴小说文本）」弹窗。
 * 原逻辑原样保留：规则 + NER 识别说话人 → 勾选 → 注册为角色（自动挂声音分组）。
 */
@Composable
fun QuickDetectRoleDialog(onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var detectText by remember { mutableStateOf("") }
    var detected by remember { mutableStateOf<List<com.mtts.app.util.DetectedRole>>(emptyList()) }
    var detectMsg by remember { mutableStateOf("") }
    var checkedIdx by remember { mutableStateOf(setOf<Int>()) }
    var detectLoading by remember { mutableStateOf(false) }
    var groupInput by remember { mutableStateOf("") }

    val hasResult = detected.isNotEmpty()
    val mainBtnText = when {
        detectLoading -> "识别中…"
        hasResult -> "加入角色"
        else -> "开始识别"
    }

    fun detectAction() {
        if (detectLoading) return
        if (hasResult) {
            val toAdd = detected.filterIndexed { i, _ -> i in checkedIdx }
            if (toAdd.isEmpty()) { detectMsg = "未勾选任何角色（可点「全选」或勾选具体角色）"; return }
            val characters = AppPrefs.loadCharacters()
            val existing = characters.map { it.name }.filter { it.isNotBlank() }
            fun isDuplicate(n: String): Boolean {
                if (existing.contains(n)) return true
                return existing.any { e ->
                    (e.length < n.length && n.length <= 4 && n.contains(e) && e.length >= 2) ||
                        (n.length < e.length && e.length <= 4 && e.contains(n) && n.length >= 2)
                }
            }
            val wantedGroup = groupInput.trim()
            val newOnes = toAdd.filter { it.name.isNotBlank() && !isDuplicate(it.name) }.map { d ->
                DialogCharacter(
                    name = d.name,
                    group = wantedGroup.ifBlank {
                        DialogFeature.pickVoiceGroupFor(d.gender, d.ageGroup)?.name ?: d.gender
                    },
                    manual = false,
                    ageGroup = d.ageGroup
                )
            }
            val dupNames = toAdd.map { it.name }.filterNot { nm -> newOnes.any { it.name == nm } }
            if (newOnes.isNotEmpty()) AppPrefs.saveCharacters(characters + newOnes)
            detected = detected.filterIndexed { i, _ -> i !in checkedIdx }
            checkedIdx = detected.mapIndexedNotNull { i, d -> if (d.count >= HIGH_FREQ_THRESHOLD) i else null }.toSet()
            detectMsg = "已加入 ${newOnes.size} 个角色" +
                (if (dupNames.isNotEmpty()) "，跳过 ${dupNames.size} 个重复（${dupNames.joinToString("、")}）" else "") +
                "，剩余 ${detected.size} 个未添加"
            return
        }
        if (detectText.isBlank()) { detectMsg = "请先粘贴一段含对话的小说文本。"; return }
        detectLoading = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { DialogFeature.autoDetectCharacters(detectText) }
                detected = result
                checkedIdx = result.mapIndexedNotNull { i, d -> if (d.count >= HIGH_FREQ_THRESHOLD) i else null }.toSet()
                detectMsg = if (result.isEmpty()) "未识别到说话人，请确认文本含「XX说/问/道」句式。"
                            else "识别到 ${checkedIdx.size}/${result.size} 个角色（默认只勾选出现≥${HIGH_FREQ_THRESHOLD}次的高频项），点「加入角色」添加勾选的。"
            } catch (e: Throwable) {
                detectMsg = "识别失败：${e.message}"
            } finally {
                detectLoading = false
            }
        }
    }

    androidx.compose.material3.AlertDialog(
        onDismissRequest = onClose,
        title = { Text("自动识别角色（粘贴文本）") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("粘贴一段含对话的小说文本，自动识别「XX说/问/道」的说话人。识别后勾选需要的角色，再点「加入角色」批量添加。整本分析请用上方「选择 txt 文件」。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(
                    value = groupInput, onValueChange = { groupInput = it },
                    label = { Text("归入声音分组（可选，留空=按性别自动）") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = detectText, onValueChange = { detectText = it },
                    label = { Text("小说文本") }, minLines = 5, maxLines = 8,
                    modifier = Modifier.fillMaxWidth()
                )
                val nerState = com.mtts.app.util.NerOnnx.loadState
                val nerErr = com.mtts.app.util.NerOnnx.loadError
                val nerMs = com.mtts.app.util.NerOnnx.loadMs
                val nerOk = com.mtts.app.util.NerOnnx.isReady
                Text(
                    when {
                        nerOk -> "模型识别：已就绪（${nerMs}ms）"
                        nerState == "失败" -> "模型识别：加载失败（${nerErr ?: "未知原因"}），将只用规则识别"
                        nerState == "加载中…" -> "模型识别：加载中…"
                        nerState.startsWith("已释放") -> "模型识别：已释放（识别时自动重新加载）"
                        else -> "模型识别：未加载（识别时自动加载，空闲 2 分钟自动释放）"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (nerOk) MaterialTheme.colorScheme.primary
                            else if (nerState == "失败") MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (detectMsg.isNotBlank()) {
                    Text(detectMsg, style = MaterialTheme.typography.bodySmall,
                        color = if (detected.isEmpty() && !hasResult) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.primary)
                }
                if (detected.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { checkedIdx = detected.indices.toSet() }, modifier = Modifier.weight(1f)) { Text("全选") }
                        TextButton(onClick = { checkedIdx = emptySet() }, modifier = Modifier.weight(1f)) { Text("全不选") }
                        TextButton(onClick = {
                            checkedIdx = detected.mapIndexedNotNull { i, d -> if (d.count >= HIGH_FREQ_THRESHOLD) i else null }.toSet()
                        }, modifier = Modifier.weight(1f)) { Text("只留高频(≥${HIGH_FREQ_THRESHOLD}次)") }
                    }
                }
                detected.forEachIndexed { i, d ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = i in checkedIdx, onCheckedChange = {
                            checkedIdx = if (i in checkedIdx) checkedIdx - i else checkedIdx + i
                        })
                        Column(Modifier.weight(1f)) {
                            Text(d.name, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                            Text("命中：${d.rule} · 出现 ${d.count} 次", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary)
                        }
                        androidx.compose.material3.IconButton(onClick = {
                            detected = detected.filterIndexed { j, _ -> j != i }
                            checkedIdx = checkedIdx.mapNotNull { if (it == i) null else if (it > i) it - 1 else it }.toSet()
                        }) {
                            androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Filled.Delete, "删除",
                                tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { detectAction() }, enabled = !detectLoading) { Text(mainBtnText) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("关闭") } }
    )
}
