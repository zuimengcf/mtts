package com.mtts.app.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Rule
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.SentimentSatisfied
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.VideocamOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.mtts.app.engine.EngineCategory
import com.mtts.app.engine.EngineRegistry
import com.mtts.app.engine.TtsEngine
import com.mtts.app.engine.Voice
import com.mtts.app.util.AppPrefs
import com.mtts.app.util.DialogCharacter
import com.mtts.app.util.DialogEmotion
import com.mtts.app.util.DialogFeature
import com.mtts.app.util.DialogNarrator
import com.mtts.app.util.DialogSeg
import com.mtts.app.util.DialogVoiceGroup
import com.mtts.app.util.HIGH_FREQ_THRESHOLD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 对话功能子页 */
enum class DialogFeaturePage(val label: String) {
    NARRATOR("旁白"),
    CHARACTER("角色"),
    VOICE_GROUP("声音分组"),
    EMOTION("情感"),
    WHOLE_BOOK("全本分析")     // ★ zv-fix94：全本人物分析
}

/** 收集某引擎的全部音色（供发声人多选列表） */
private suspend fun collectEngineVoices(): List<Pair<TtsEngine, List<Voice>>> {
    val out = ArrayList<Pair<TtsEngine, List<Voice>>>()
    for (engine in EngineRegistry.all()) {
        val vs = withContext(Dispatchers.IO) {
            runCatching { engine.listVoices() }.getOrDefault(emptyList())
        }
        if (vs.isNotEmpty()) out.add(engine to vs)
    }
    return out
}

private fun dialogEngineCategoryIcon(category: EngineCategory) = when (category) {
    EngineCategory.ONLINE -> Icons.Default.Cloud
    EngineCategory.RULE -> Icons.Default.Rule
    EngineCategory.OFFLINE -> Icons.Default.AudioFile
}

/**
 * 引擎选择卡片 —— 对话功能内统一引擎选择器。
 * 卡头显示「已选/总数 (0/N)」+ 引擎名 + 展开箭头；默认收纳，点击展开竖向音色列表。
 * 展开区内内容（勾选/单选）由调用方通过 content 提供。
 */
@Composable
private fun DialogEnginePickerCard(
    engine: TtsEngine,
    voices: List<Voice>,
    selectedCount: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        shape = MaterialTheme.shapes.large
    ) {
        Column(Modifier.padding(vertical = 4.dp)) {
            // ===== 引擎卡头（点击展开/收起）=====
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggle)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(dialogEngineCategoryIcon(engine.category), null,
                     tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(engine.name, style = MaterialTheme.typography.titleMedium,
                         color = MaterialTheme.colorScheme.onSurface)
                    Spacer(Modifier.height(1.dp))
                    Text("${voices.size} 个音色", style = MaterialTheme.typography.bodySmall,
                         color = MaterialTheme.colorScheme.secondary)
                }
                // 已选/总数：0/N
                Text(
                    "$selectedCount/${voices.size}",
                    style = MaterialTheme.typography.titleSmall,
                    color = if (selectedCount > 0) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.width(4.dp))
                Icon(
                    if (expanded) Icons.Default.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            // ===== 展开：竖向音色列表 =====
            if (expanded) {
                Spacer(Modifier.height(2.dp))
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant,
                    modifier = Modifier.padding(horizontal = 14.dp)
                )
                Spacer(Modifier.height(4.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    if (voices.isEmpty()) {
                        Text("该引擎暂无音色", style = MaterialTheme.typography.bodySmall,
                             color = MaterialTheme.colorScheme.secondary,
                             modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp))
                    } else {
                        content()
                    }
                }
            }
        }
    }
}

/**
 * 克隆 / sherpa 在对话功能中被拦截的说明卡。
 *
 * ★ 为什么必须有这张卡：这两个引擎在对话功能里会被静默回退成普通引擎
 *   （见 DialogFeature.safeEngine）。用户配了克隆音色却听到微软的声音，
 *   如果没有说明，第一时间会认为是功能坏了。
 *
 * 未解锁：警示色，写明「已被拦截」+ 如何解锁 + 去测速按钮
 * 已解锁：正常色，写明「已允许使用」
 */
@Composable
fun HeavyEngineInterceptCard() {
    var unlocked by remember { mutableStateOf(AppPrefs.isDialogHeavyEngineUnlocked()) }

    // 每次进入页面重读一次（用户可能刚在克隆页跑完测速回来）
    LaunchedEffect(Unit) {
        unlocked = AppPrefs.isDialogHeavyEngineUnlocked()
    }

    val warnBg = MaterialTheme.colorScheme.errorContainer
    val warnFg = MaterialTheme.colorScheme.onErrorContainer
    val okBg = MaterialTheme.colorScheme.secondaryContainer
    val okFg = MaterialTheme.colorScheme.onSecondaryContainer

    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = if (unlocked) okBg else warnBg),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        shape = MaterialTheme.shapes.large
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (unlocked) "✅" else "⚠️",
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (unlocked) "克隆 / sherpa 已允许用于对话功能"
                    else "克隆 / sherpa 在对话功能中已被拦截",
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (unlocked) okFg else warnFg
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                if (unlocked) {
                    "本机测速达标（RTF ≤ %.1f），对话功能可正常使用克隆与 sherpa 音色。"
                        .format(AppPrefs.DIALOG_HEAVY_ENGINE_RTF_LIMIT)
                } else {
                    "对话功能会把正文拆成多段逐段合成，克隆与 sherpa 单段耗时较高，" +
                        "一段长文可能要等几十秒。因此在对话功能里它们会被自动替换成普通引擎" +
                        "（通常是微软）—— 你配的音色不会变，但朗读声音不是克隆音色。\n\n" +
                        "解锁方式：到「克隆音色」页跑一次实时测速，RTF ≤ %.1f 即自动解锁。"
                        .format(AppPrefs.DIALOG_HEAVY_ENGINE_RTF_LIMIT)
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (unlocked) okFg else warnFg
            )
            if (!unlocked) {
                Spacer(Modifier.height(10.dp))
                Text(
                    "被拦截的引擎：克隆（zipvoice）、sherpa",
                    style = MaterialTheme.typography.labelSmall,
                    color = warnFg.copy(alpha = 0.75f)
                )
            }
        }
    }
}

/** 对话功能主入口 —— 总开关 + 四个子功能卡片 */
@Composable
fun DialogFeatureHome(vm: MainViewModel) {
    var enabled by remember { mutableStateOf(AppPrefs.isDialogFeatureEnabled()) }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            "朗读时识别说话人并分配音色。各子功能独立开关、独立配置。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        // 总开关
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            shape = MaterialTheme.shapes.large
        ) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("启用对话功能", style = MaterialTheme.typography.bodyLarge)
                    Text(if (enabled) "已启用：朗读时识别说话人并按规则分配音色"
                         else "关闭后整段用当前引擎朗读",
                         style = MaterialTheme.typography.bodySmall,
                         color = MaterialTheme.colorScheme.secondary)
                }
                Switch(checked = enabled, onCheckedChange = {
                    enabled = it
                    AppPrefs.setDialogFeatureEnabled(it)
                })
            }
        }

        // ★ 克隆 / sherpa 拦截说明
        //
        //   这两个引擎在对话功能里会被静默回退成普通引擎。如果不说清楚，
        //   用户听到的是微软的声音、配的是克隆音色，会直接当成 bug。
        //   所以这里常驻一张说明卡：未解锁=警示色，已解锁=正常色。
        HeavyEngineInterceptCard()

        // 旁白
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            shape = MaterialTheme.shapes.large
        ) {
            SettingsRowItem(
                icon = Icons.Default.RecordVoiceOver,
                title = "旁白",
                desc = "为旁白叙述指定音色，可多选轮询朗读",
                onClick = { vm.openDialogFeaturePage(DialogFeaturePage.NARRATOR) }
            )
        }
        // 角色
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            shape = MaterialTheme.shapes.large
        ) {
            SettingsRowItem(
                icon = Icons.Default.Person,
                title = "角色",
                desc = "识别说话人，让每个角色稳定用固定音色朗读",
                onClick = { vm.openDialogFeaturePage(DialogFeaturePage.CHARACTER) }
            )
        }
        // 声音分组
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            shape = MaterialTheme.shapes.large
        ) {
            SettingsRowItem(
                icon = Icons.Default.People,
                title = "声音分组",
                desc = "按类型组织音色，让角色从分组装载声音",
                onClick = { vm.openDialogFeaturePage(DialogFeaturePage.VOICE_GROUP) }
            )
        }
        // 情感
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            shape = MaterialTheme.shapes.large
        ) {
            SettingsRowItem(
                icon = Icons.Default.SentimentSatisfied,
                title = "情感",
                desc = "按匹配规则调整语速音量，或切换发言人",
                onClick = { vm.openDialogFeaturePage(DialogFeaturePage.EMOTION) }
            )
        }
        // ★ zv-fix94：全本人物分析
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            shape = MaterialTheme.shapes.large
        ) {
            SettingsRowItem(
                icon = Icons.Default.AudioFile,
                title = "全本分析",
                desc = "导入整本小说，按章节统计全部人物（性别 / 年龄段 / 章节跨度）并批量注册",
                onClick = { vm.openDialogFeaturePage(DialogFeaturePage.WHOLE_BOOK) }
            )
        }
    }
}

/** 对话功能二级页打包器（根据子页枚举渲染对应页面） */
@Composable
fun DialogFeaturePageContent(vm: MainViewModel, page: DialogFeaturePage) {
    when (page) {
        DialogFeaturePage.NARRATOR -> NarratorContent(vm)
        DialogFeaturePage.CHARACTER -> CharacterContent(vm)
        DialogFeaturePage.VOICE_GROUP -> VoiceGroupContent(vm)
        DialogFeaturePage.EMOTION -> EmotionContent(vm)
        DialogFeaturePage.WHOLE_BOOK -> WholeBookContent(vm)   // ★ zv-fix94
    }
}

// ==================== 旁白 ====================

/** 旁白页：多选引擎音色 → 旁白列表 */
@Composable
fun NarratorContent(vm: MainViewModel) {
    var narrators by remember { mutableStateOf(AppPrefs.loadNarrators()) }
    var allVoices by remember { mutableStateOf(emptyList<Pair<TtsEngine, List<Voice>>>()) }
    // 默认收纳：当前展开的引擎 code（null=全部收起）
    var expandedEng by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        allVoices = collectEngineVoices()
    }
    val currentKeys = narrators.map { "${it.engineCode}:${it.voice}" }.toSet()

    fun save(list: List<DialogNarrator>) {
        narrators = list
        AppPrefs.saveNarrators(list)
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            SectionCard(
                title = "旁白音色（多选）",
                subtitle = "为旁白叙述指定音色，多选则轮询分配。不选则用当前引擎默认音色。"
            ) {
                if (narrators.isEmpty()) {
                    Text("尚未选择旁白音色。", style = MaterialTheme.typography.bodySmall,
                         color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(6.dp))
                }
                narrators.forEachIndexed { i, n ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        val eng = EngineRegistry.get(n.engineCode)
                        Text("旁白${i + 1}", style = MaterialTheme.typography.labelSmall,
                             color = MaterialTheme.colorScheme.primary, modifier = Modifier.width(56.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                if (n.voice.isBlank()) "未选"
                                else com.mtts.app.util.TtsVoicesCache.readableName(n.engineCode, n.voice),
                                style = MaterialTheme.typography.bodyMedium)
                            Text(
                                (eng?.name ?: n.engineCode) + if (n.voice.isNotBlank()) " · ${n.voice}" else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary)
                        }
                        IconButton(onClick = { save(narrators.filterIndexed { j, _ -> j != i }) }) {
                            Icon(Icons.Default.Delete, "删除", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
        item {
            SectionCard(title = "选择引擎", subtitle = "按引擎选择旁白音色，可多选") {
                if (allVoices.isEmpty()) {
                    Text("暂无引擎", style = MaterialTheme.typography.bodySmall,
                         color = MaterialTheme.colorScheme.secondary)
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        allVoices.forEach { (eng, voices) ->
                            val selectedCount = voices.count { v ->
                                "${eng.code}:${v.shortName}" in currentKeys
                            }
                            DialogEnginePickerCard(
                                engine = eng,
                                voices = voices,
                                selectedCount = selectedCount,
                                expanded = expandedEng == eng.code,
                                onToggle = { expandedEng = if (expandedEng == eng.code) null else eng.code }
                            ) {
                                voices.forEach { v ->
                                    val key = "${eng.code}:${v.shortName}"
                                    val checked = key in currentKeys
                                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(checked = checked, onCheckedChange = {
                                            val updated = if (checked) narrators.filterNot { it.engineCode == eng.code && it.voice == v.shortName }
                                                          else narrators + DialogNarrator(eng.code, v.shortName)
                                            save(updated)
                                        })
                                        Column(Modifier.weight(1f)) {
                                            Text(v.name.ifBlank { v.shortName }, style = MaterialTheme.typography.bodyMedium)
                                            Text("${v.shortName} · ${v.gender.ifBlank { "未知" }}",
                                                 style = MaterialTheme.typography.bodySmall,
                                                 color = MaterialTheme.colorScheme.secondary)
                                        }
                                        IconButton(onClick = { vm.previewVoice(eng, v.shortName) },
                                                   modifier = Modifier.size(32.dp)) {
                                            Icon(Icons.Filled.PlayArrow, "试听${v.name}", tint = MaterialTheme.colorScheme.primary,
                                                 modifier = Modifier.size(18.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// ==================== 声音分组 ====================

/** 声音分组页：按类型组织音色 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun VoiceGroupContent(vm: MainViewModel) {
    var groups by remember { mutableStateOf(AppPrefs.loadVoiceGroups()) }
    var newName by remember { mutableStateOf("") }
    var newGender by remember { mutableStateOf("女") }
    var newAge by remember { mutableStateOf("") }      // ★ zv-fix94：新增分组的年龄段
    var expandedIdx by remember { mutableStateOf(-1) }       // 展开的分组索引
    var expandedEng by remember { mutableStateOf<String?>(null) }  // 展开的引擎卡（null=全部收起）
    var allVoices by remember { mutableStateOf(emptyList<Pair<TtsEngine, List<Voice>>>()) }

    // 一次性加载所有引擎音色（供每个分组绑定）
    LaunchedEffect(Unit) {
        allVoices = collectEngineVoices()
        // 首次进入：无任何分组时自动补上内置 4 组，保证每个分组都能展开绑定音色
        if (groups.isEmpty()) {
            val builtin = listOf(
                DialogVoiceGroup("女", "女"),
                DialogVoiceGroup("男", "男"),
                DialogVoiceGroup("老", "老"),
                DialogVoiceGroup("少", "少")
            )
            groups = builtin
            AppPrefs.saveVoiceGroups(builtin)
        }
    }

    fun save(list: List<DialogVoiceGroup>) {
        groups = list
        AppPrefs.saveVoiceGroups(list)
    }

    fun updateGroup(idx: Int, updated: DialogVoiceGroup) {
        val list = groups.toMutableList()
        list[idx] = updated
        save(list)
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            SectionCard(
                title = "声音分组",
                subtitle = "按性别等类型组织音色。每个分组可勾选多个音色，角色朗读时按角色名稳定分配其中一个；未绑定则按性别自动挑选。女/男/老/少内置组同样可删除。"
            ) {
                if (groups.isEmpty()) {
                    Text("暂无分组。下方会自动提供 4 个内置分组。",
                         style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                }
                groups.forEachIndexed { i, g ->
                    val expanded = expandedIdx == i
                    // ★ zv-fix98e：严格两行布局 —— 第1行=身份（徽标+名+箭头），第2行=属性（胶囊组+删除）
                    Column(Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                        .clickable { expandedIdx = if (expanded) -1 else i }
                        .animateContentSize()
                        .padding(horizontal = 12.dp, vertical = 10.dp)) {
                        // ── 第1行：身份区 ──
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier.size(34.dp).clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(g.name.take(1), style = MaterialTheme.typography.titleSmall,
                                     color = MaterialTheme.colorScheme.primary)
                            }
                            Spacer(Modifier.width(10.dp))
                            Text(g.name, style = MaterialTheme.typography.titleMedium,
                                 color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                            Icon(
                                if (expanded) Icons.Default.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                null, tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        // ── 第2行：属性区（仅展开前显示，展开后由详情区接管）──
                        if (!expanded) {
                            Spacer(Modifier.height(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                // 类型胶囊（性别·年龄）
                                Text(
                                    g.gender + if (g.ageGroup.isNotBlank()) "·${g.ageGroup}" else "",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(MaterialTheme.colorScheme.secondaryContainer)
                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                // 音色数徽章
                                Text(
                                    if (g.voices.isNotEmpty()) "${g.voices.size} 音色" else "自动",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (g.voices.isNotEmpty()) MaterialTheme.colorScheme.onPrimary
                                            else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(
                                            if (g.voices.isNotEmpty()) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.surfaceVariant
                                        )
                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                                Spacer(Modifier.weight(1f))
                                IconButton(onClick = {
                                    val updated = groups.filterIndexed { j, _ -> j != i }
                                    expandedIdx = -1
                                    save(updated)
                                }, modifier = Modifier.size(28.dp)) {
                                    Icon(Icons.Default.Delete, "删除",
                                         tint = MaterialTheme.colorScheme.error.copy(alpha = 0.6f),
                                         modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                    if (expanded) {
                        Column(Modifier.fillMaxWidth().padding(start = 12.dp, top = 2.dp, bottom = 4.dp)) {
                            Text("勾选音色（可多选，角色朗读时按角色名稳定分配其中一个）",
                                 style = MaterialTheme.typography.labelMedium,
                                 color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.height(4.dp))
                            if (allVoices.isEmpty()) {
                                Text("未找到可用音色，请先导入语音包或检查引擎状态。",
                                     style = MaterialTheme.typography.bodySmall,
                                     color = MaterialTheme.colorScheme.error)
                            }
                            // 每个引擎卡片：多选取
                            allVoices.forEach { (eng, engVs) ->
                                val selCount = engVs.count { v ->
                                    g.voices.any { it.first == eng.code && it.second == v.shortName }
                                }
                                DialogEnginePickerCard(
                                    engine = eng,
                                    voices = engVs,
                                    selectedCount = selCount,
                                    expanded = expandedEng == eng.code,
                                    onToggle = {
                                        expandedEng = if (expandedEng == eng.code) null else eng.code
                                    }
                                ) {
                                    engVs.forEach { v ->
                                        val key = "${eng.code}:${v.shortName}"
                                        val checked = g.voices.any { it.first == eng.code && it.second == v.shortName }
                                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically) {
                                            Checkbox(checked = checked, onCheckedChange = {
                                                val adding = !checked
                                                val newVoices = if (checked) {
                                                    g.voices.filterNot { it.first == eng.code && it.second == v.shortName }
                                                } else {
                                                    g.voices + (eng.code to v.shortName)
                                                }
                                                // ★ 性别自动检测：勾选音色时按其 gender 自动设置分组性别
                                                val autoGender = if (adding) {
                                                    when (v.gender.trim().lowercase()) {
                                                        "male", "男" -> "男"
                                                        "female", "女" -> "女"
                                                        else -> g.gender
                                                    }
                                                } else g.gender
                                                updateGroup(i, g.copy(voices = newVoices, gender = autoGender))
                                            })
                                            Column(Modifier.weight(1f)) {
                                                Text(v.name.ifBlank { v.shortName }, style = MaterialTheme.typography.bodyMedium)
                                                Text("${v.shortName} · ${v.gender.ifBlank { "未知" }}",
                                                     style = MaterialTheme.typography.bodySmall,
                                                     color = MaterialTheme.colorScheme.secondary)
                                            }
                                            IconButton(onClick = { vm.previewVoice(eng, v.shortName) },
                                                       modifier = Modifier.size(32.dp)) {
                                                Icon(Icons.Filled.PlayArrow, "试听${v.name}", tint = MaterialTheme.colorScheme.primary,
                                                     modifier = Modifier.size(18.dp))
                                            }
                                        }
                                    }
                                }
                            }
                            // 清除按钮（清除分组全部绑定，回到按性别自动挑选）
                            if (g.voices.isNotEmpty()) {
                                Spacer(Modifier.height(4.dp))
                                TextButton(onClick = { updateGroup(i, g.copy(voices = emptyList())) },
                                    modifier = Modifier.align(Alignment.End)) {
                                    Text("清除全部绑定（回到自动按性别）", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
        }
        item {
            SectionCard(title = "新增分组", subtitle = "输入分组名并选择类型与年龄段（创建后仍可在上方单独绑定音色）") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newName, onValueChange = { newName = it },
                        modifier = Modifier.weight(1f), label = { Text("分组名（如 中年女）") }, singleLine = true
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Spacer(Modifier.height(8.dp))
                // 性别
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("女", "男").forEach { gen ->
                        FilterChip(
                            selected = newGender == gen,
                            onClick = { newGender = gen },
                            label = { Text(gen) }
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                // ★ zv-fix94：年龄段
                Text("年龄段（可选）", style = MaterialTheme.typography.labelMedium,
                     color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(2.dp))
                // ★ zv-fix98h：FlowRow 换行 —— 普通 Row 里 5 个 chip 在窄屏被挤压变形
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(0.dp)
                ) {
                    com.mtts.app.util.AGE_GROUPS.forEach { a ->
                        FilterChip(
                            selected = newAge == a,
                            onClick = { newAge = if (newAge == a) "" else a },
                            label = { Text(a) }
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                AppPrimaryButton(
                    text = "＋ 新增分组",
                    onClick = {
                        val name = newName.trim()
                        if (name.isNotEmpty() && groups.none { it.name == name }) {
                            save(groups + DialogVoiceGroup(name, newGender, ageGroup = newAge))
                            newName = ""; newAge = ""
                        }
                    },
                    modifier = Modifier.fillMaxWidth(), icon = Icons.Default.Add
                )
            }
        }
        // ★ zv-fix94：从详细预设创建声音分组
        item {
            SectionCard(
                title = "从预设创建",
                subtitle = "按「性别 × 年龄段 × 用途」给出的详细预设，一键建组。同名分组已存在时跳过；建好后到上方展开绑定具体音色。"
            ) {
                com.mtts.app.util.DialogFeature.VOICE_GROUP_PRESETS.forEach { p ->
                    val exists = groups.any { it.name == p.name }
                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(p.name, style = MaterialTheme.typography.bodyMedium,
                                     color = if (exists) MaterialTheme.colorScheme.onSurfaceVariant
                                             else MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(6.dp))
                                Text("· ${p.gender} · ${p.ageGroup}",
                                     style = MaterialTheme.typography.labelSmall,
                                     color = MaterialTheme.colorScheme.secondary)
                            }
                            Text(p.hint, style = MaterialTheme.typography.labelSmall,
                                 color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (exists) {
                            Text("已建", style = MaterialTheme.typography.labelSmall,
                                 color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            TextButton(onClick = {
                                save(groups + DialogVoiceGroup(p.name, p.gender, ageGroup = p.ageGroup))
                            }) { Text("创建") }
                        }
                    }
                }
            }
        }
    }
}

// ==================== 角色 ====================

/** 角色页：识别说话人 → 分配固定音色（从分组装载/手动指定） */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun CharacterContent(vm: MainViewModel) {
    var characters by remember { mutableStateOf(AppPrefs.loadCharacters()) }
    var groups by remember { mutableStateOf(AppPrefs.loadVoiceGroups()) }
    var allVoices by remember { mutableStateOf(emptyList<Pair<TtsEngine, List<Voice>>>()) }
    var editingIdx by remember { mutableStateOf(-1) }
    var editing by remember { mutableStateOf<DialogCharacter?>(null) }
    // 抽象角色（朗读积累中，未注册）
    var abstractRoles by remember { mutableStateOf(AppPrefs.loadAbstractRoles()) }
    var filterCategory by remember { mutableStateOf("") }
    // ★ zv-fix98：折叠的分组名集合 —— 默认全部收起（收纳性：点开分组才见卡片列表）
    var collapsedGroups by remember {
        mutableStateOf((AppPrefs.loadVoiceGroups().map { it.name } + listOf("未分组")).toSet())
    }
    // ★ zv-fix98：临时角色区（未满5次）展开开关，默认折叠
    var tempOpen by remember { mutableStateOf(false) }
    // ★ zv-fix98：回到页面时重读 —— 朗读期间满5次自动转正 / 新积累的临时角色能即时出现
    //   （旧版只在进入页面读一次，朗读中注册的正式角色在列表上永远不出现 → 用户以为「5次激活没成功」）
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                characters = AppPrefs.loadCharacters()
                abstractRoles = AppPrefs.loadAbstractRoles()
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    // ★ zv-fix95：批量把「未分组」归入某个分组的输入
    var bulkCat by remember { mutableStateOf("") }
    // ★ zv-fix94：过期相关
    var expireDays by remember { mutableStateOf(AppPrefs.getCharExpireDays()) }
    var autoExpire by remember { mutableStateOf(AppPrefs.isCharAutoExpireEnabled()) }
    var showExpired by remember { mutableStateOf(false) }
    var expiredMsg by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val nowMs = remember { System.currentTimeMillis() }

    LaunchedEffect(Unit) { allVoices = collectEngineVoices() }

    fun save(list: List<DialogCharacter>) {
        characters = list
        AppPrefs.saveCharacters(list)
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            SectionCard(
                title = "角色（说话人）",
                subtitle = "配置说话人：名字 + 所属声音分组。朗读时识别说话人并分配对应音色，稳定不变。角色分【自动分配】（朗读满${HIGH_FREQ_THRESHOLD}次注册，按分组自动装载音色）与【手动分配】（手动指定固定音色）。"
            ) {
                // ★ zv-fix98f：「新增角色」提到卡片最上方（原在列表底部，要翻到底才能点到）
                AppPrimaryButton(
                    text = "新增角色",
                    onClick = {
                        editingIdx = -1
                        editing = DialogCharacter(name = "新角色", group = groups.firstOrNull()?.name ?: "女", manual = false)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    icon = Icons.Default.Add
                )
                Spacer(Modifier.height(10.dp))
                if (characters.isEmpty()) {
                    Text("暂无正式角色。朗读时新说话人会先积累为抽象角色（满${HIGH_FREQ_THRESHOLD}次自动注册）；批量识别请到「全本分析」页。",
                         style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                }
                // ↑ ★ zv-fix96 修复：上面这个 `}` 原本被错放在分组筛选块之后，
                //   导致「有角色时」筛选 chips 与「未分组归入」整块不渲染（zv-fix95 重排括号留下的）。
// ★ zv-fix96：分组统一 —— 筛选走【声音分组】（角色的 group），不再有「人物分组」概念
                val allCategories = (groups.map { it.name } + characters.map { it.group.trim() })
                    .filter { it.isNotEmpty() }.distinct().sorted()
                if (allCategories.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("分组：", style = MaterialTheme.typography.labelMedium,
                             color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(4.dp))
                        FilterChip(selected = filterCategory.isEmpty(), onClick = { filterCategory = "" },
                                   label = { Text("全部") })
                        allCategories.forEach { cat ->
                            Spacer(Modifier.width(4.dp))
                            FilterChip(selected = filterCategory == cat,
                                       onClick = { filterCategory = if (filterCategory == cat) "" else cat },
                                       label = { Text(cat) })
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                }
                // ★ zv-fix95：把「未分组」的一键归到某个分组（修复老数据全是平铺的情况）
                val ungroupedCount = characters.count { it.group.trim().isEmpty() }
                if (ungroupedCount > 0) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = bulkCat, onValueChange = { bulkCat = it },
                            label = { Text("分组名（选已有分组或新建，如 少女）") }, singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(6.dp))
                        TextButton(onClick = {
                            val c = bulkCat.trim()
                            if (c.isNotEmpty()) {
                                // 若该分组不存在，顺带创建一个（保证分组 / 角色同源）
                                if (groups.none { it.name == c }) {
                                    val newGroups = groups + DialogVoiceGroup(c, "女")
                                    groups = newGroups
                                    AppPrefs.saveVoiceGroups(newGroups)
                                }
                                save(characters.map {
                                    if (it.group.trim().isEmpty()) it.copy(group = c) else it
                                })
                                expiredMsg = "已把 $ungroupedCount 个未分组角色归到「$c」。"
                            }
                        }, enabled = bulkCat.isNotBlank()) { Text("归入") }
                    }
                    Spacer(Modifier.height(4.dp))
                }
                // ★ zv-fix94：过期判定开关 + 批量清理
                // ★ zv-fix98g：横向滚动 —— 4 个 chip + 标签在窄屏溢出，「不过期」被裁没了
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("过期天数", style = MaterialTheme.typography.labelMedium,
                         color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(6.dp))
                    listOf(7, 30, 90, 0).forEach { d ->
                        FilterChip(selected = expireDays == d, onClick = {
                            expireDays = d
                            AppPrefs.setCharExpireDays(d)
                        }, label = { Text(if (d == 0) "不过期" else "${d}天") })
                        Spacer(Modifier.width(4.dp))
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = autoExpire, onCheckedChange = {
                        autoExpire = it
                        AppPrefs.setCharAutoExpireEnabled(it)
                    })
                    Spacer(Modifier.width(6.dp))
                    Text("朗读时自动把过期角色折叠到「已过期」区",
                         style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                }
                if (expiredMsg.isNotBlank()) {
                    Text(expiredMsg, style = MaterialTheme.typography.bodySmall,
                         color = MaterialTheme.colorScheme.primary)
                }
                // 已过期的角色（按上次使用时间折叠；关闭自动折叠时全部当正常显示）
                val expiredList = if (autoExpire) characters.filter { AppPrefs.isCharacterExpired(it, nowMs) }
                                  else emptyList()
                val activeList = if (autoExpire) characters.filterNot { AppPrefs.isCharacterExpired(it, nowMs) }
                                 else characters
                // ★ 只显示未屏蔽的角色；被屏蔽的收纳到底部折叠区
                val visibleList = if (filterCategory.isBlank()) activeList
                                  else activeList.filter { it.group.trim() == filterCategory }
                // ★ zv-fix96：角色按【声音分组】分区收纳（与声音分组页同一套）
                val grouped = visibleList.groupBy { it.group.trim().ifBlank { "未分组" } }
                val groupOrder = grouped.keys.sortedWith(
                    compareBy<String> { it == "未分组" }.thenBy { it })
                groupOrder.forEach { gname ->
                    val listInGroup = grouped[gname] ?: emptyList()
                    val collapsed = gname in collapsedGroups
                    // ★ zv-fix98e：两行分组头 —— 第1行=身份（徽标+名+箭头），第2行=统计（人数胶囊）
                    Column(Modifier.fillMaxWidth().padding(top = 8.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.07f))
                        .clickable {
                            collapsedGroups = if (collapsed) collapsedGroups - gname
                                              else collapsedGroups + gname
                        }
                        .animateContentSize()
                        .padding(horizontal = 12.dp, vertical = 10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier.size(34.dp).clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(gname.take(1), style = MaterialTheme.typography.titleSmall,
                                     color = MaterialTheme.colorScheme.primary)
                            }
                            Spacer(Modifier.width(10.dp))
                            Text(gname, style = MaterialTheme.typography.titleMedium,
                                 color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                            // ★ zv-fix98g：人数徽章回归第一行（箭头左侧），不再藏到第二行
                            Text(
                                "${listInGroup.size} 人",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(MaterialTheme.colorScheme.primary)
                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Icon(
                                if (collapsed) Icons.AutoMirrored.Filled.KeyboardArrowRight
                                else Icons.Default.KeyboardArrowDown,
                                null, tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
// ★ zv-fix95：分组折叠时不渲染该组卡片。
                    //   注意：不能用 return@forEach —— Composable lambda 内的非局部返回会触发
                    //   Compose 编译器 IR lowering 内部错误（Non-mapped local declaration），必须用 if 包裹。
                    if (!collapsed) {
                    listInGroup.forEach { c ->
                        val i = characters.indexOf(c)
                        Card(
                            Modifier.fillMaxWidth().padding(start = 6.dp, top = 4.dp, bottom = 4.dp)
                                .animateContentSize(),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                            ),
                            shape = MaterialTheme.shapes.medium
                        ) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                // ★ 左侧角色首字圆徽（性别色）
                                Box(
                                    Modifier.size(36.dp).clip(CircleShape)
                                        .background(
                                            if (c.ageGroup.contains("女") || c.group.contains("女"))
                                                MaterialTheme.colorScheme.tertiary.copy(alpha = 0.22f)
                                            else MaterialTheme.colorScheme.secondary.copy(alpha = 0.22f)
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        c.name.take(1),
                                        style = MaterialTheme.typography.titleMedium,
                                        color = if (c.ageGroup.contains("女") || c.group.contains("女"))
                                            MaterialTheme.colorScheme.tertiary
                                        else MaterialTheme.colorScheme.secondary
                                    )
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(c.name, style = MaterialTheme.typography.bodyLarge)
                                        Spacer(Modifier.width(6.dp))
                                        // 手动/自动 标签胶囊
                                        Text(
                                            if (c.manual) "手动" else "自动",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (c.manual) MaterialTheme.colorScheme.primary
                                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(50))
                                                .background(
                                                    (if (c.manual) MaterialTheme.colorScheme.primary
                                                     else MaterialTheme.colorScheme.onSurfaceVariant)
                                                        .copy(alpha = 0.12f)
                                                )
                                                .padding(horizontal = 6.dp, vertical = 1.dp)
                                        )
                                        if (c.ageGroup.isNotBlank()) {
                                            Spacer(Modifier.width(4.dp))
                                            Text(c.ageGroup, style = MaterialTheme.typography.labelSmall,
                                                 color = MaterialTheme.colorScheme.secondary)
                                        }
                                    }
                                    val eng = if (c.engineCode.isNotBlank()) EngineRegistry.get(c.engineCode) else null
                                    Text(
                                        if (c.voice.isNotBlank())
                                            "${eng?.name ?: c.engineCode} · " +
                                                com.mtts.app.util.TtsVoicesCache.displayWithCode(c.engineCode, c.voice)
                                        else "跟随分组「${c.group.ifBlank { "未分组" }}」音色",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                TextButton(onClick = { editingIdx = i; editing = c }) { Text("编辑") }
                                TextButton(onClick = {
                                    // 删除角色时同步清掉抽象计数，防止朗读时残留计数导致角色自动复活
                                    com.mtts.app.util.AppPrefs.removeAbstractRole(c.name)
                                    save(characters.filterIndexed { j, _ -> j != i })
                                }) {
                                    Text("删除", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                    }   // ← if (!collapsed)
                }
                // ★ zv-fix94：已过期折叠区
                if (expiredList.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { showExpired = !showExpired }) {
                            Text(if (showExpired) "收起已过期（${expiredList.size}）" else "展开已过期（${expiredList.size}）",
                                 color = MaterialTheme.colorScheme.error)
                        }
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = {
                            val n = AppPrefs.purgeExpiredCharacters()
                            for (c in expiredList) AppPrefs.removeAbstractRole(c.name)
                            characters = AppPrefs.loadCharacters()
                            expiredMsg = "已删除 $n 个过期角色。"
                        }) { Text("清除过期角色", color = MaterialTheme.colorScheme.error) }
                    }
                    if (showExpired) {
                        expiredList.forEach { c ->
                            val i = characters.indexOf(c)
                            Card(
                                Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.25f)
                                ),
                                shape = MaterialTheme.shapes.medium
                            ) {
                                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(c.name, style = MaterialTheme.typography.bodyMedium)
                                        val days = AppPrefs.daysSinceUsed(c, nowMs)
                                        Text("已 ${days} 天未朗读", style = MaterialTheme.typography.labelSmall,
                                             color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    TextButton(onClick = {
                                        AppPrefs.refreshCharacter(c.name)
                                        characters = AppPrefs.loadCharacters()
                                        expiredMsg = "已刷新「${c.name}」的使用时间。"
                                    }) { Text("刷新") }
                                    TextButton(onClick = {
                                        AppPrefs.removeAbstractRole(c.name)
                                        save(characters.filterIndexed { j, _ -> j != i })
                                        expiredMsg = "已删除 ${c.name}。"
                                    }) { Text("删除", color = MaterialTheme.colorScheme.error) }
                                }
                            }
                        }
                    }
                }
// ★ zv-fix98：临时角色区（未满5次的朗读积累）—— 默认折叠收纳，防止无效角色刷屏
                if (abstractRoles.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Spacer(Modifier.height(4.dp))
                    Row(Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.secondary.copy(alpha = 0.07f))
                        .clickable { tempOpen = !tempOpen }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            if (tempOpen) Icons.Default.KeyboardArrowDown
                            else Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            null, tint = MaterialTheme.colorScheme.secondary
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("临时角色",
                             style = MaterialTheme.typography.labelLarge,
                             color = MaterialTheme.colorScheme.onSurface)
                        Spacer(Modifier.width(8.dp))
                        Text("${abstractRoles.size}",
                             style = MaterialTheme.typography.labelSmall,
                             color = MaterialTheme.colorScheme.onSecondaryContainer,
                             modifier = Modifier
                                 .clip(RoundedCornerShape(50))
                                 .background(MaterialTheme.colorScheme.secondaryContainer)
                                 .padding(horizontal = 8.dp, vertical = 2.dp))
                        Spacer(Modifier.weight(1f))
                        Text("未满${HIGH_FREQ_THRESHOLD}次自动收录", style = MaterialTheme.typography.labelSmall,
                             color = MaterialTheme.colorScheme.onSurfaceVariant)
                        TextButton(onClick = {
                            abstractRoles.forEach { com.mtts.app.util.AppPrefs.removeAbstractRole(it.name) }
                            abstractRoles = emptyList()
                        }) { Text("清空", color = MaterialTheme.colorScheme.error) }
                    }
                    if (tempOpen) {
                        abstractRoles.forEach { r ->
                            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 2.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text("${r.name}（${r.gender}）", Modifier.weight(1f),
                                     style = MaterialTheme.typography.bodySmall)
                                // n/5 进度点
                                Text("${r.count}/${HIGH_FREQ_THRESHOLD}",
                                     style = MaterialTheme.typography.labelSmall,
                                     color = MaterialTheme.colorScheme.secondary)
                                Spacer(Modifier.width(8.dp))
                                // 迷你进度条
                                Box(Modifier.size(width = 48.dp, height = 5.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)) {
                                    Box(Modifier.fillMaxWidth(r.count.toFloat() / HIGH_FREQ_THRESHOLD)
                                        .height(5.dp)
                                        .clip(RoundedCornerShape(50))
                                        .background(MaterialTheme.colorScheme.secondary))
                                }
                                IconButton(onClick = {
                                    com.mtts.app.util.AppPrefs.removeAbstractRole(r.name)
                                    abstractRoles = abstractRoles.filterNot { it.name == r.name }
                                }) {
                                    Icon(Icons.Default.Delete, "删除", tint = MaterialTheme.colorScheme.error)
                                }
                          }
                       }
                    }
                }
            }
        }
    }
    // 角色编辑对话框
    editing?.let { cur ->
        var name by remember { mutableStateOf(cur.name) }
        var group by remember { mutableStateOf(cur.group) }
        var engineCode by remember { mutableStateOf(cur.engineCode) }
        var voice by remember { mutableStateOf(cur.voice) }
        var useFixed by remember { mutableStateOf(cur.voice.isNotBlank() || cur.engineCode.isNotBlank()) }
        // ★ zv-fix94：年龄段（★ zv-fix96 起不再有「人物分组」，分组即上方所选的声音分组）
        var ageGroup by remember { mutableStateOf(cur.ageGroup) }
        // 手动指定音色时：当前展开的引擎卡（默认收；编辑已有固定音色时默认展开该引擎）
        var fixedExpandedEng by remember { mutableStateOf(if (useFixed) { engineCode } else null) }

        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(if (editingIdx == -1) "新增角色" else "编辑角色") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = name, onValueChange = { name = it },
                        label = { Text("角色名（如 莉可 / 苍宫月）") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth())
                    // 选择声音分组（★ zv-fix96：分组只有这一套，角色就归在哪个声音分组里）
                    Text("声音分组", style = MaterialTheme.typography.titleSmall)
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        (groups.ifEmpty { listOf(DialogVoiceGroup("女", "女"), DialogVoiceGroup("男", "男"), DialogVoiceGroup("老", "老"), DialogVoiceGroup("少", "少")) })
                            .forEach { g ->
                                FilterChip(selected = group == g.name, onClick = { group = g.name }, label = { Text(g.name) })
                            }
                    }
                    // ★ zv-fix94：年龄段
                    Text("年龄段", style = MaterialTheme.typography.titleSmall)
                    // ★ zv-fix98h：FlowRow 换行（同新增分组处）
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(0.dp)
                    ) {
                        com.mtts.app.util.AGE_GROUPS.forEach { a ->
                            FilterChip(selected = ageGroup == a,
                                       onClick = { ageGroup = if (ageGroup == a) "" else a },
                                       label = { Text(a) })
                        }
                    }
                    // 手动指定固定音色 开关（打开后该角色转为「手动分配」；关闭=自动分配按分组装载）
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = useFixed, onCheckedChange = { useFixed = it })
                        Spacer(Modifier.width(8.dp))
                        Text("手动指定固定音色（转为手动分配）", style = MaterialTheme.typography.bodyMedium)
                    }
                    if (useFixed) {
                        // 引擎 + 音色（卡片式：默认收纳，点击展开竖列单选）
                        Text("选择引擎", style = MaterialTheme.typography.titleSmall)
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            allVoices.forEach { (eng, engVs) ->
                                DialogEnginePickerCard(
                                    engine = eng,
                                    voices = engVs,
                                    selectedCount = if (engineCode == eng.code && voice.isNotBlank()) 1 else 0,
                                    expanded = fixedExpandedEng == eng.code,
                                    onToggle = {
                                        fixedExpandedEng = if (fixedExpandedEng == eng.code) null else eng.code
                                    }
                                ) {
                                    engVs.forEach { v ->
                                        val isSel = voice == v.shortName && engineCode == eng.code
                                        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically) {
                                            Checkbox(checked = isSel, onCheckedChange = {
                                                engineCode = eng.code
                                                voice = v.shortName
                                                // ★ 性别自动检测：选中音色时按其 gender 自动切换对应分组
                                                when (v.gender.trim().lowercase()) {
                                                    "male", "男" -> group = "男"
                                                    "female", "女" -> group = "女"
                                                }
                                            })
                                            Column(Modifier.weight(1f)) {
                                                Text(v.name.ifBlank { v.shortName }, style = MaterialTheme.typography.bodyMedium)
                                                Text("${v.shortName} · ${v.gender.ifBlank { "未知" }}",
                                                     style = MaterialTheme.typography.bodySmall,
                                                     color = MaterialTheme.colorScheme.secondary)
                                            }
                                            IconButton(onClick = { vm.previewVoice(eng, v.shortName) },
                                                       modifier = Modifier.size(32.dp)) {
                                                Icon(Icons.Filled.PlayArrow, "试听${v.name}", tint = MaterialTheme.colorScheme.primary,
                                                     modifier = Modifier.size(18.dp))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (group.isNotBlank() && !useFixed) {
                        Text("将按分组「$group」的性别自动装载音色（女→Female、男/老→Male）。",
                             style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    // ★ zv-fix94：保留上次使用字段（编辑不应把过期统计清零）
                    val keep = if (editingIdx >= 0) characters.getOrNull(editingIdx) else null
                    val base = DialogCharacter(
                        name = name.trim().ifBlank { "未命名" }, group = group,
                        ageGroup = ageGroup,
                        lastUsedAt = keep?.lastUsedAt ?: cur.lastUsedAt,
                        useCount = keep?.useCount ?: cur.useCount)
                    val fixedNew = if (useFixed) {
                        // 手动指定固定音色 → 标记为「手动分配」（此后用户对该角色就是手动管理）
                        val engCode = engineCode.ifBlank { allVoices.firstOrNull()?.first?.code ?: "microsoft" }
                        base.copy(engineCode = engCode, voice = voice, manual = true)
                    } else {
                        // 仅选分组 → 保持「自动分配」（按分组自动装载音色）
                        base.copy(manual = false)
                    }
                    val updated = if (editingIdx == -1) characters + fixedNew
                                  else characters.mapIndexed { i, c -> if (i == editingIdx) fixedNew else c }
                    save(updated)
                    editing = null
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("取消") } }
        )
    }
}

// ==================== 情感 ====================

/** 情感页：正则规则 → 调速/换发言人 */
@Composable
fun EmotionContent(vm: MainViewModel) {
    var emotions by remember { mutableStateOf(AppPrefs.loadEmotions()) }
    var allVoices by remember { mutableStateOf(emptyList<Pair<TtsEngine, List<Voice>>>()) }
    var testIn by remember { mutableStateOf("床前明月光，疑是地上霜。举头望明月，低头思故乡。") }
    var testOut by remember { mutableStateOf<List<DialogSeg>>(emptyList()) }
    var editingIdx by remember { mutableStateOf(-1) }
    var editing by remember { mutableStateOf<DialogEmotion?>(null) }

    LaunchedEffect(Unit) { allVoices = collectEngineVoices() }

    fun save(list: List<DialogEmotion>) {
        emotions = list
        AppPrefs.saveEmotions(list)
    }
    fun runTest() {
        val defaultEng = allVoices.firstOrNull()?.first?.code ?: "microsoft"
        val defaultVoice = allVoices.firstOrNull()?.second?.firstOrNull()?.shortName ?: ""
        testOut = DialogFeature.preview(testIn, { ec ->
            allVoices.firstOrNull { it.first.code == ec }?.second ?: emptyList()
        }, defaultEng, defaultVoice)
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            SectionCard(
                title = "情感规则",
                subtitle = "用正则匹配文本特征，命中后调整语速/音量/音调，或切换发言人。"
            ) {
                if (emotions.isEmpty()) {
                    Text("暂无情感规则。点击「新增情感」添加。",
                         style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                }
                emotions.forEachIndexed { i, e ->
                    Card(
                        Modifier.fillMaxWidth().padding(vertical = 3.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                        ),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(e.name, style = MaterialTheme.typography.bodyLarge)
                                Text("正则: ${e.regex.ifBlank { "(空)" }}  ·  语速 ×${e.speed} 音量 ×${e.volume}",
                                     style = MaterialTheme.typography.bodySmall,
                                     color = MaterialTheme.colorScheme.secondary, fontFamily = FontFamily.Monospace)
                            }
                            TextButton(onClick = { editingIdx = i; editing = e }) { Text("编辑") }
                            TextButton(onClick = { save(emotions.filterIndexed { j, _ -> j != i }) }) {
                                Text("删除", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
                TextButton(onClick = {
                    editingIdx = -1
                    editing = DialogEmotion(name = "新情感", regex = "床前明月光", speed = 0.7f)
                }) {
                    Icon(Icons.Default.Add, null, tint = MaterialTheme.colorScheme.primary)
                    Text(" 新增情感")
                }
            }
        }
        item {
            SectionCard(title = "测试", subtitle = "输入文本，预览情感规则命中结果") {
                OutlinedTextField(value = testIn, onValueChange = { testIn = it },
                    modifier = Modifier.fillMaxWidth(), label = { Text("测试文本") })
                Spacer(Modifier.height(8.dp))
                Row {
                    AppPrimaryButton(text = "预览", onClick = { runTest() }, modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    AppOutlinedButton(text = "试听", onClick = {
                        runTest()
                        if (testOut.isNotEmpty()) {
                            val first = testOut.firstOrNull { it.isSpeech } ?: testOut.first()
                            vm.playText(first.text)
                        }
                    }, modifier = Modifier.weight(1f))
                }
                if (testOut.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text("结果：", style = MaterialTheme.typography.labelSmall)
                    Spacer(Modifier.height(2.dp))
                    testOut.forEach { seg ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(if (seg.isSpeech) "对白" else "旁白",
                                 style = MaterialTheme.typography.labelSmall,
                                 color = if (seg.isSpeech) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary,
                                 modifier = Modifier.width(48.dp))
                            if (seg.speaker.isNotBlank()) {
                                Text(seg.speaker, style = MaterialTheme.typography.labelSmall,
                                     color = MaterialTheme.colorScheme.tertiary, modifier = Modifier.width(64.dp))
                            }
                            Text(seg.text, style = MaterialTheme.typography.bodySmall,
                                 color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }

    editing?.let { cur ->
        var name by remember { mutableStateOf(cur.name) }
        var regex by remember { mutableStateOf(cur.regex) }
        var speed by remember { mutableStateOf(cur.speed.toString()) }
        var volume by remember { mutableStateOf(cur.volume.toString()) }
        var pitch by remember { mutableStateOf(cur.pitch.toString()) }
        var engineCode by remember { mutableStateOf(cur.engineCode) }
        var voice by remember { mutableStateOf(cur.voice) }
        var useVoice by remember { mutableStateOf(cur.voice.isNotBlank() || cur.engineCode.isNotBlank()) }
        // 切换发言人时：当前展开的引擎卡（默认收；编辑已有固定音色时默认展开该引擎）
        var emotionExpandedEng by remember { mutableStateOf(if (useVoice) { engineCode } else null) }

        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(if (editingIdx == -1) "新增情感" else "编辑情感") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = name, onValueChange = { name = it },
                        label = { Text("名称（如 诗句）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = regex, onValueChange = { regex = it },
                        label = { Text("匹配正则（如 床前明月光|疑似地上霜）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("语速 ×", style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.width(6.dp))
                        OutlinedTextField(value = speed, onValueChange = { speed = it },
                            modifier = Modifier.width(90.dp).height(56.dp),
                            label = { Text("<1 慢 >1 快") }, singleLine = true)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("音量 ×", style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.width(6.dp))
                        OutlinedTextField(value = volume, onValueChange = { volume = it },
                            modifier = Modifier.width(90.dp).height(56.dp), singleLine = true)
                        Spacer(Modifier.width(8.dp))
                        Text("音调", style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.width(6.dp))
                        OutlinedTextField(value = pitch, onValueChange = { pitch = it },
                            modifier = Modifier.width(90.dp).height(56.dp), singleLine = true)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = useVoice, onCheckedChange = { useVoice = it })
                        Spacer(Modifier.width(8.dp))
                        Text("切换发言人", style = MaterialTheme.typography.bodyMedium)
                    }
                    if (useVoice) {
                        Text("选择引擎", style = MaterialTheme.typography.titleSmall)
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            allVoices.forEach { (eng, engVs) ->
                                DialogEnginePickerCard(
                                    engine = eng,
                                    voices = engVs,
                                    selectedCount = if (engineCode == eng.code && voice.isNotBlank()) 1 else 0,
                                    expanded = emotionExpandedEng == eng.code,
                                    onToggle = {
                                        emotionExpandedEng = if (emotionExpandedEng == eng.code) null else eng.code
                                    }
                                ) {
                                    engVs.forEach { v ->
                                        val isSel = voice == v.shortName && engineCode == eng.code
                                        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically) {
                                            Checkbox(checked = isSel, onCheckedChange = {
                                                engineCode = eng.code
                                                voice = v.shortName
                                            })
                                            Column(Modifier.weight(1f)) {
                                                Text(v.name.ifBlank { v.shortName }, style = MaterialTheme.typography.bodyMedium)
                                                Text("${v.shortName} · ${v.gender.ifBlank { "未知" }}",
                                                     style = MaterialTheme.typography.bodySmall,
                                                     color = MaterialTheme.colorScheme.secondary)
                                            }
                                            IconButton(onClick = { vm.previewVoice(eng, v.shortName) },
                                                       modifier = Modifier.size(32.dp)) {
                                                Icon(Icons.Filled.PlayArrow, "试听${v.name}", tint = MaterialTheme.colorScheme.primary,
                                                     modifier = Modifier.size(18.dp))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val eNew = DialogEmotion(
                        name = name.trim().ifBlank { "未命名" },
                        regex = regex.trim(),
                        engineCode = if (useVoice) engineCode else "",
                        voice = if (useVoice) voice else "",
                        speed = speed.toFloatOrNull() ?: 1f,
                        volume = volume.toFloatOrNull() ?: 1f,
                        pitch = pitch.toFloatOrNull() ?: 0f
                    )
                    val updated = if (editingIdx == -1) emotions + eNew
                                  else emotions.mapIndexed { i, e -> if (i == editingIdx) eNew else e }
                    save(updated)
                    editing = null
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("取消") } }
        )
    }
}