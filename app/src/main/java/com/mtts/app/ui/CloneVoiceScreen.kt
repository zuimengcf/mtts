package com.mtts.app.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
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
import com.mtts.app.engine.AsrEngine
import com.mtts.app.engine.CloneVoicePortable
import com.mtts.app.engine.CloneVoiceStore
import com.mtts.app.engine.ZipVoiceEngine
import com.mtts.app.util.AppPrefs
import com.mtts.app.util.MttsLog
import com.mtts.app.util.SoundEffectManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 克隆音色管理（设置 → 克隆音色）。
 *
 * 完整流程只有三步：
 *   1. 选一个音频文件（wav/mp3/m4a/flac 都行，内部解码到 24kHz）
 *   2. 自动 ASR 转录出参考文本，用户核对错字
 *   3. 保存 —— 之后这个音色就能在任意引擎选择处使用
 *
 * 设计取舍：
 *   - 不做录音入口，也不申请 RECORD_AUDIO。用户自己准备素材更可控。
 *   - 参考文本自动填但可编辑：ASR 小模型对专有名词必然出错，
 *     强行让它"全自动"会在音质上翻车（文本与音频不对应 → 音色飘）。
 *   - 精度开关只在 int8 / 非量化都有时才真正起作用，见 [ZipVoiceEngine.findOnnxPair]。
 */
@Composable
fun CloneVoiceContent(vm: MainViewModel) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var voices by remember { mutableStateOf(CloneVoiceStore.list()) }
    // 每次进入本页都重新读一遍磁盘，避免"克隆完回来列表不刷新"
    androidx.compose.runtime.LaunchedEffect(Unit) {
        voices = withContext(Dispatchers.IO) { CloneVoiceStore.list() }
    }
    var name by remember { mutableStateOf("我的音色") }
    var refText by remember { mutableStateOf("") }
    var pickedUri by remember { mutableStateOf<Uri?>(null) }
    var pickedName by remember { mutableStateOf("") }
    // ★ 选中音频后解码出来的完整 PCM，截断/试听/保存都基于它，
    //   避免滑块一动就重新解码一遍（解码一次要几十~几百毫秒）
    var fullPcm by remember { mutableStateOf<ByteArray?>(null) }
    // ★ 按当前滑块截断后、可直接播放的临时 wav 文件（试听用）
    var previewWav by remember { mutableStateOf<File?>(null) }
    // 截断后的实际时长（毫秒），用来在界面上告诉用户「会收多少」
    var trimmedMs by remember { mutableStateOf(0L) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    // ★ 模型导入/下载的独立状态：导入按钮在页面中部，通用 status 渲染在下方参考音频区，
    //   用户点完导入看不到任何反馈（误以为"没反应"）。这里单独一份，紧跟按钮显示。
    var importStatus by remember { mutableStateOf("") }
    var importing by remember { mutableStateOf(false) }
    var useInt8 by remember { mutableStateOf(AppPrefs.isZipVoiceInt8()) }
    var warmup by remember { mutableStateOf(AppPrefs.isZipVoiceWarmupEnabled()) }
    var steps by remember { mutableStateOf(AppPrefs.getZipVoiceSteps()) }
    // 参考音频截断长度（毫秒）：0 = 不截断，默认 3000，上限 10000
    var refTrimMs by remember { mutableStateOf(AppPrefs.getZipVoiceRefTrimMs()) }
    var guidance by remember { mutableStateOf(AppPrefs.getZipVoiceGuidance()) }
    var tShift by remember { mutableStateOf(AppPrefs.getZipVoiceTShift()) }

    val model = remember { ZipVoiceEngine.defaultModel() }
    val asr = remember { AsrEngine.defaultModel() }

    // 语音包导入：单个 zvpack / CloneTTS 的 zip 都走这个入口
    // 编辑中的音色（点列表行的「编辑」弹出）
    var editing by remember { mutableStateOf<CloneVoiceStore.CloneVoice?>(null) }
    if (editing != null) {
        EditVoiceDialog(
            voice = editing!!,
            onDismiss = { editing = null },
            onSaved = { editing = null; voices = CloneVoiceStore.list() }
        )
    }
    val importPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            status = "导入中…"
            try {
                val r = withContext(Dispatchers.IO) { CloneVoicePortable.importFrom(ctx, uri) }
                voices = CloneVoiceStore.list()
                status = (if (r.ok) "✅ " else "⚠️ ") + r.summary()
            } catch (t: Throwable) {
                status = "❌ 导入失败: ${t.message}"
            } finally {
                busy = false
            }
        }
    }

// 语音包导出：单个音色 → 一个 zvpack（voice.json + ref.wav）
    // pendingExport 记住"用户要点哪一条导出"，因为 SAF 的回调是异步的
    var pendingExport by remember { mutableStateOf<CloneVoiceStore.CloneVoice?>(null) }
    val exportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri: Uri? ->
        val v = pendingExport
        pendingExport = null
        if (uri == null || v == null) return@rememberLauncherForActivityResult
        scope.launch {
            status = "导出中…"
            val ok = withContext(Dispatchers.IO) { CloneVoicePortable.exportOne(ctx, v, uri) }
            status = if (ok) "✅ 已导出「${v.name}」" else "❌ 导出失败"
        }
    }

    // ★ 模型 zip 导入：解压到 zipvoice/models/<zip名>/。int8 量化包与 fp32 非量化包均支持，
    //   zip 内应有 encoder*.onnx、decoder*.onnx（.int8 后缀=量化版）、tokens.txt、
    //   lexicon.txt。声码器 vocos*.onnx 可在 zip 内或已共享于 models 根目录。
    val modelImportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            importing = true
            status = "导入模型中…（量化/非量化均支持，较大可能需要几分钟）"
            importStatus = "⏳ 导入模型中…（量化/非量化均支持；解压约 190MB/550MB，可能需要几分钟）"
            try {
                val msg = withContext(Dispatchers.IO) {
                    importZipVoiceModel(ctx, uri)
                }
                status = msg
                importStatus = msg
                // 导入成功：按导入包的实际精度自动对齐开关（int8 包→开，fp32 包→关），重建引擎
                if (msg.startsWith("✅")) {
                    val importedInt8 = msg.contains("int8 量化")
                    if (importedInt8 != AppPrefs.isZipVoiceInt8()) {
                        AppPrefs.setZipVoiceInt8(importedInt8)
                        useInt8 = importedInt8
                        withContext(Dispatchers.IO) { ZipVoiceEngine.release() }
                        status = "$msg\n🔄 已自动切换到${if (importedInt8) "int8（快速档）" else "非量化（fp32）"}，下次合成生效"
                        importStatus = status
                    }
                    vm.refreshEngines()
                }
            } catch (t: Throwable) {
                status = "❌ 模型导入失败: ${t.message}"
                importStatus = status
                MttsLog.e("CloneVoiceUI", "model import fail", t)
            } finally {
                busy = false
                importing = false
            }
        }
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
            pickedUri = uri
            pickedName = queryName(ctx, uri)
            // 音色名默认取文件名前 6 个字符（去掉扩展名）
            if (name.isBlank() || name == "我的音色") {
                name = pickedName.substringBeforeLast('.').take(6).ifBlank { "我的音色" }
            }
        // 选中即按滑块截断 → 转写截断后的音频 → 生成可试听的临时 wav
        // 这样滑块是真的在起作用：听到的、识别到的、最后保存的都是同一段音频
        scope.launch {
            busy = true
            status = "解码音频…"
            try {
                val pcm = withContext(Dispatchers.IO) { decodeTo24k(ctx, uri) }
                if (pcm == null) {
                    status = "❌ 解码失败（格式不支持？）"
                } else {
                    fullPcm = pcm
                    val origSec = pcm.size / 2 / 24000f
                    status = "音频 %.1f 秒，截断中…".format(origSec)

                    val prepared = withContext(Dispatchers.IO) {
                        preparePreview(ctx, pcm, refTrimMs)
                    }
                    if (prepared == null) {
                        status = "❌ 截断失败"
                    } else {
                        val (cutPcm, cutMs, wavFile) = prepared
                        previewWav = wavFile
                        trimmedMs = cutMs
                        status = "已截断 %.1f 秒 → %.1f 秒，识别中…"
                            .format(origSec, cutMs / 1000f)

                        // ★ 转写「截断后」的音频，而不是完整音频
                        val text = withContext(Dispatchers.IO) {
                            AsrEngine.transcribe(cutPcm, 24000)
                        }
                        if (text.isNullOrBlank()) {
                            status = "⚠️ 未识别出文本（纯音乐或音量过小）"
                        } else {
                            refText = text
                            status = "✅ 参考音频 %.1f 秒（原 %.1f 秒）\n识别：$text\n" +
                                "可点「试听」确认截断位置是否切在字中间"
                                .format(cutMs / 1000f, origSec)
                        }
                    }
                }
            } catch (t: Throwable) {
                status = "❌ ${t.message}"
                MttsLog.e("CloneVoiceUI", "asr flow fail", t)
            } finally {
                busy = false
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // ---------- 模型状态 ----------
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            )
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (model == null) {
                    Text("⚠️ 主模型未就位", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "请放到 ${ZipVoiceEngine.modelRoot()?.absolutePath}",
                        style = MaterialTheme.typography.bodySmall
                    )
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("✅ ${model.dir.name}", style = MaterialTheme.typography.bodyMedium)
                            val pair = ZipVoiceEngine.findOnnxPair(model.dir, true)
                            Text(
                                "声码器 ${model.vocoder.name}　模型 ${pair?.decoder?.name ?: "??"}",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        // ★ 本地导入（zip / 手动放置）的模型也可卸载；内置 int8 不显示
                        // 目录名含 int8 即视为量化基座模型（如 sherpa-onnx-zipvoice-distill-int8-zh-en-emilia），不允许卸载
                        val isBuiltIn = model.dir.name.contains("int8", true)
                        if (!isBuiltIn) {
                            TextButton(onClick = {
                                scope.launch {
                                    status = "卸载中…"
                                    val ok = withContext(Dispatchers.IO) {
                                        com.mtts.app.engine.ZipVoiceEngine.release()
                                        model.dir.deleteRecursively()
                                    }
                                    status = if (ok && !model.dir.exists()) "🗑 已卸载 ${model.dir.name}"
                                    else "❌ 卸载失败（目录可能被占用）"
                                    vm.refreshEngines()
                                }
                            }) { Text("卸载", color = MaterialTheme.colorScheme.error) }
                        }
                    }
                }
                if (asr == null) {
                    Text(
                        "⚠️ ASR 未就位，无法自动识别文本",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "请放到 ${AsrEngine.asrRoot()?.absolutePath}/<模型目录>/",
                        style = MaterialTheme.typography.bodySmall
                    )
                } else {
                    Text(
                        "✅ ASR ${asr.model.name}",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Spacer(Modifier.padding(4.dp))
AppOutlinedButton(
                    text = "导入模型（zip，量化/非量化均可）",
                    onClick = { modelImportPicker.launch(arrayOf("*/*")) },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !busy
                )
                // ★ 导入状态紧跟按钮：此前只写进下方参考音频区的 status，用户点完看不到任何反馈
                if (importing) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (importStatus.isNotBlank()) {
                    Text(
                        importStatus,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (importStatus.startsWith("❌")) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.primary
                    )
                }
                Text(
                    "zip 内必须放 encoder*.onnx、decoder*.onnx（带不带 .int8 均可）、tokens.txt、lexicon.txt；" +
                        "声码器 vocos*.onnx 属必需件（zip 内自带，或 models 根目录已有一份可共用）。解压到 ${ZipVoiceEngine.modelRoot()?.absolutePath ?: "（存储不可用）"}/",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary
                )
                // ★ fp32 模型 HF 下载（从设置页 Sherpa 下载移过来，只显示 zipvoice 家族）
                CloneVoiceFp32Download(vm = vm, enabled = !busy)
            }
        }
        // ---------- 语音包音色 → 克隆 ----------
        CloneFromVoicePack(vm = vm) { voices = CloneVoiceStore.list() }
        // ---------- 实时测速（原 ZipVoiceTestActivity 的核心功能，内嵌到本页） ----------
        Text(
            "实时测速",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.secondary
        )
        var benchResult by remember { mutableStateOf("") }
        var benchBusy by remember { mutableStateOf(false) }
        var benchWav by remember { mutableStateOf<File?>(null) }
        val benchPlayer = remember { android.media.MediaPlayer() }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppOutlinedButton(
                text = if (benchBusy) "合成中…" else "▶ 运行测速",
                onClick = {
                    val v = voices.firstOrNull()
                    if (v == null) {
                        benchResult = "⚠️ 请先创建至少一个克隆音色（测速用它的参考音频）"
                        return@AppOutlinedButton
                    }
                    scope.launch {
                        benchBusy = true
                        benchResult = "合成中…"
                        try {
                            val r = withContext(Dispatchers.IO) {
                                val t0 = System.currentTimeMillis()
                                val wav = ZipVoiceEngine.synthesizeWithClone(
                                    voiceId = v.voiceId,
                                    text = "这是一次实时测速，用来测量当前设备上的合成速度。",
                                    overrideSteps = steps,
                                    guidanceScale = guidance,
                                    tShift = tShift,
                                )
                                val t1 = System.currentTimeMillis()
                                Triple(wav, t1 - t0, CloneVoiceStore.pcmToWav(wav, 24000))
                            }
                            val (pcm, costMs, wavBytes) = r
                            val outSec = pcm.size / 2 / 24000f
                            val rtf = costMs / 1000f / outSec
                            // ★ 测速结果决定是否解锁「对话功能使用重引擎」：
                            //   RTF ≤ 1.0 说明合成不慢于实时，对话功能里的多段朗读才等得起。
                            //   注意：wasUnlocked 必须在 tryUnlock 之前读，否则永远是 true。
                            val wasUnlocked = com.mtts.app.util.AppPrefs.isDialogHeavyEngineUnlocked()
                            val unlocked = com.mtts.app.util.AppPrefs.tryUnlockDialogHeavyEngine(rtf)
                            val limit = com.mtts.app.util.AppPrefs.DIALOG_HEAVY_ENGINE_RTF_LIMIT
                            benchResult = "耗时 %d ms · 音频 %.1f s · RTF %.2f（steps=%d）%s"
                                .format(
                                    costMs, outSec, rtf, steps,
                                    when {
                                        unlocked && !wasUnlocked -> "\n✅ 已解锁：对话功能可使用克隆/sherpa"
                                        com.mtts.app.util.AppPrefs.isDialogHeavyEngineUnlocked() ->
                                            "\n✅ 对话功能已允许克隆/sherpa"
                                        else -> "\n⚠️ RTF 需 ≤ %.1f 才能解锁对话功能使用克隆/sherpa".format(limit)
                                    }
                                )
                            val f = File(ctx.cacheDir, "bench_${System.currentTimeMillis()}.wav")
                            f.writeBytes(wavBytes)
                            benchWav = f
                        } catch (t: Throwable) {
                            benchResult = "❌ ${t.message}"
                            MttsLog.e("CloneVoiceUI", "bench fail", t)
                        } finally {
                            benchBusy = false
                        }
                    }
                },
                enabled = !benchBusy && model != null
            )
            AppOutlinedButton(
                text = "♪ 听测速结果",
                onClick = {
                    val f = benchWav ?: return@AppOutlinedButton
                    try {
                        benchPlayer.reset()
                        benchPlayer.setDataSource(f.absolutePath)
                        benchPlayer.setOnPreparedListener { it.start() }
                        benchPlayer.prepareAsync()
                    } catch (t: Throwable) {
                        benchResult = "❌ 播放失败: ${t.message}"
                    }
                },
                enabled = benchWav != null && !benchBusy
            )
        }
        if (benchResult.isNotBlank()) {
            Text(benchResult, style = MaterialTheme.typography.bodySmall)
        }
        HorizontalDivider()
        // ---------- 精度开关 ----------
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("使用 int8 量化模型", style = MaterialTheme.typography.bodyMedium)
                Text(
                    if (useInt8) "更快，占用内存小（推荐）"
                    else "非量化更慢更占内存，音质理论上限更高",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary
                )
            }
            Switch(
                checked = useInt8,
                onCheckedChange = { on ->
                    useInt8 = on
                    AppPrefs.setZipVoiceInt8(on)
                    // 精度切换后必须释放，否则下次合成仍用旧模型
                    scope.launch(Dispatchers.IO) { ZipVoiceEngine.release() }
                }
            )
        }

        // ---------- 预热开关 ----------
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("启动时后台预热模型", style = MaterialTheme.typography.bodyMedium)
                Text(
                    if (warmup) "第一句即时响应，代价是启动多占约 180MB 内存"
                    else "省内存、启动更快，代价是第一句多等约 1.8 秒",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary
                )
            }
            Switch(
                checked = warmup,
                onCheckedChange = { on ->
                    warmup = on
                    AppPrefs.setZipVoiceWarmupEnabled(on)
                    status = if (on) "下次启动将后台预热（现在手动触发一次）" else "已关闭预热"
                    if (on) scope.launch(Dispatchers.IO) {
                        (com.mtts.app.engine.EngineRegistry.get("zipvoice") ?: return@launch)
                            .warmUpAsync()
                    }
                }
            )
        }

        HorizontalDivider()

        // ---------- 参考音频截断 ----------
        //
        // ★ 选中音频后立刻按这里截断，识别和试听用的都是截断后的这一段，
        //   保存时原样落盘 —— 听到的、识别到的、存下来的完全一致。
        // ★ 推理参数（steps/guidance/tShift）已移到每张音色卡片的
        //   「独立参数」面板，未单独设置的音色跟随全局默认。
        AppSectionTitle("参考音频截断")
        Text(
            "选完音频就按这里的长度截断，识别文本和试听都用截断后的片段；" +
                "调滑块会立刻重截并重新识别，可以边调边听。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.secondary
        )
        Text(
            "★ 只作用在「正在导入的这一条」上，已有音色不会被改动。" +
                "若截断处有残音、听起来发飘，说明正好切在字中间，往回调大即可。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.secondary
        )
        Text(
            if (refTrimMs == 0) "当前：不截断（使用参考音频全长，最慢）"
            else "当前：${"%.1f".format(refTrimMs / 1000f)} 秒",
            style = MaterialTheme.typography.bodyMedium
        )
        Slider(
            value = refTrimMs.toFloat(),
            onValueChange = { v ->
                // 100ms 步进：够细，也不会因为像素取整抖
                val snapped = (v / 100f).roundToInt() * 100
                refTrimMs = snapped
            },
            onValueChangeFinished = {
                // ★ 保存设置 + 立即用新长度重截「当前待导入的音频」并重新识别，
                //   这样拖完滑块就能直接试听，当场判断截断点合不合适。
                //   已有音色不受影响 —— 它们是成品，不会被回溯改动。
                AppPrefs.setZipVoiceRefTrimMs(refTrimMs)
                val full = fullPcm ?: return@Slider
                scope.launch {
                    busy = true
                    try {
                        val prepared = withContext(Dispatchers.IO) {
                            preparePreview(ctx, full, refTrimMs)
                        }
                        if (prepared != null) {
                            val (cutPcm, cutMs, wavFile) = prepared
                            previewWav = wavFile
                            trimmedMs = cutMs
                            val origSec = full.size / 2 / 24000f
                            status = "已重截为 %.1f 秒（原 %.1f 秒），识别中…"
                                .format(cutMs / 1000f, origSec)
                            val text = withContext(Dispatchers.IO) {
                                AsrEngine.transcribe(cutPcm, 24000)
                            }
                            if (!text.isNullOrBlank()) refText = text
                            status = "✅ 已重截为 %.1f 秒（原 %.1f 秒）\n识别：%s\n" +
                                "点「试听截断后」确认切点"
                                .format(cutMs / 1000f, origSec, text ?: "（无）")
                        }
                    } catch (t: Throwable) {
                        status = "❌ ${t.message}"
                    } finally {
                        busy = false
                    }
                }
            },
            valueRange = 0f..AppPrefs.ZV_REF_TRIM_MAX_MS.toFloat(),
            steps = 0
        )
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("0（不截断）", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary)
            Text("3s 推荐", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary)
            Text("10s", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary)
        }
        if (refTrimMs == AppPrefs.ZV_REF_TRIM_DEFAULT_MS) {
            Text(
                "✅ 当前为推荐值 3 秒，推理开销最小且音色刻画充分。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary
            )
        }

        HorizontalDivider()

        // ---------- 新建音色 ----------
        AppSectionTitle("新建克隆音色")

        AppOutlinedButton(
            text = if (pickedUri == null) "选择音频文件" else "重新选择",
            onClick = { picker.launch(arrayOf("audio/*")) },
            modifier = Modifier.fillMaxWidth(),
            enabled = !busy && model != null
        )

        AppOutlinedButton(
            text = "导入语音包",
            onClick = {
                importPicker.launch(arrayOf("*/*"))
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = !busy
        )
        Text(
            "识别本应用的语音包，以及 CloneTTS 导出的 zip",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.secondary
        )

        if (pickedName.isNotBlank()) {
            Text("已选: $pickedName", style = MaterialTheme.typography.bodySmall)
        }
        if (status.isNotBlank()) {
            Text(
                status,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }

        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("音色名称") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = refText,
            onValueChange = { refText = it },
            label = { Text("参考文本（必须与音频逐字对应）") },
            minLines = 2,
            modifier = Modifier.fillMaxWidth()
        )

        // 试听参考音频：播的是「截断后」的临时 wav，
        // 这样滑块一改、听到的就是改后的长度，能当场判断有没有切在字中间
        val refPlayer = remember { android.media.MediaPlayer() }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppOutlinedButton(
                text = if (trimmedMs > 0) {
                    "♪ 试听截断后（%.1f 秒）".format(trimmedMs / 1000f)
                } else "♪ 试听参考音频",
                onClick = {
                    val wav = previewWav ?: run {
                        status = "❌ 请先选择音频"
                        return@AppOutlinedButton
                    }
                    try {
                        refPlayer.reset()
                        refPlayer.setDataSource(wav.absolutePath)
                        refPlayer.setOnPreparedListener { it.start() }
                        refPlayer.prepareAsync()
                    } catch (t: Throwable) {
                        status = "❌ 播放失败: ${t.message}"
                    }
                },
                enabled = previewWav != null
            )
        }
        AppPrimaryButton(
            text = if (busy) "处理中…" else "保存为克隆音色",
            onClick = {
                if (pickedUri == null) {
                    status = "❌ 请先选择音频"
                    return@AppPrimaryButton
                }
                if (refText.isBlank()) {
                    status = "❌ 参考文本不能为空"
                    return@AppPrimaryButton
                }
                // ★ 保存的就是「刚才试听的那一段」：
                //   音频用截断后的 PCM，文本用识别/用户校对后与之对应的文本，
                //   进入 create 时 skipTrim=true，不会再被截第二次。
                scope.launch {
                    busy = true
                    status = "保存中…"
                    try {
                        val err = withContext(Dispatchers.IO) {
                            val pcm = preparePreview(ctx, fullPcm!!, refTrimMs)?.first
                                ?: return@withContext "截断失败"
                            // ★ 硬下限只用来排除「几乎是空音频」的情况（0.3 秒）。
                            //   之前的 1 秒限制是保守经验值，不是引擎要求 ——
                            //   用户已经听过的片段就该让他存，最多给个提示。
                            if (pcm.size / 2 / 24000f < 0.3f) {
                                return@withContext "参考音频太短（不足 0.3 秒）"
                            }
                            val cv = CloneVoiceStore.create(
                                name = name.ifBlank { "未命名" },
                                wavPcm16 = pcm,
                                sampleRate = 24000,
                                refText = refText.trim(),
                                skipTrim = true,
                            ) ?: return@withContext "写入失败"
                            null
                        }
                        if (err == null) {
                            voices = CloneVoiceStore.list()
                            val sec = trimmedMs / 1000f
                            status = "✅ 已保存（参考音频 %.1f 秒）".format(sec) +
                                if (sec < 1f) "\n⚠️ 参考音频偏短，音色可能不稳，建议 3~10 秒" else ""
                            pickedUri = null
                            pickedName = ""
                            refText = ""
                            fullPcm = null
                            previewWav = null
                            trimmedMs = 0L
                        } else {
                            status = "❌ $err"
                        }
                    } catch (t: Throwable) {
                        status = "❌ ${t.message}"
                        MttsLog.e("CloneVoiceUI", "save fail", t)
                    } finally {
                        busy = false
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = !busy && model != null
        )

        HorizontalDivider()

        // ---------- 已有音色 ----------
        AppSectionTitle("已有音色（${voices.size}）")

        if (voices.isEmpty()) {
            EmptyStateCard(
                message = "还没有克隆音色",
                hint = "选一段 5~15 秒的干净人声，自动识别文本后保存"
            )
        } else {
            voices.forEach { v ->
                CloneVoiceRow(
                    voice = v,
                    onExport = {
                        // SAF 回调是异步的，先记住要导出哪一个
                        pendingExport = v
                        // 文件名就用音色名，去掉文件系统不接受的字符
                        val safe = v.name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "voice" }
                        exportPicker.launch(safe + CloneVoicePortable.EXT)
                    },
                    onDelete = {
                        scope.launch {
                            withContext(Dispatchers.IO) { CloneVoiceStore.delete(v.voiceId) }
                            voices = CloneVoiceStore.list()
                            status = "已删除 ${v.name}"
                        }
                    },
                    onEdit = { editing = v }
                )
            }
        }

        Spacer(Modifier.height(24.dp))
    }
}

/** 编辑音色：名称 / 参考文本（steps 等推理参数在卡片「独立参数」面板里） */
@Composable
private fun EditVoiceDialog(
    voice: com.mtts.app.engine.CloneVoiceStore.CloneVoice,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    var eName by remember { mutableStateOf(voice.name) }
    var eText by remember { mutableStateOf(voice.refText) }
    var eBusy by remember { mutableStateOf(false) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("编辑音色") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = eName,
                    onValueChange = { eName = it },
                    label = { Text("名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = eText,
                    onValueChange = { eText = it },
                    label = { Text("参考文本（须与音频逐字对应）") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(
                enabled = !eBusy,
                onClick = {
                    eBusy = true
                    java.util.concurrent.Executors.newSingleThreadExecutor().execute {
                        val ok = com.mtts.app.engine.CloneVoiceStore.update(
                            voice.voiceId,
                            name = eName.trim(),
                            refText = eText,
                        )
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            eBusy = false
                            if (ok) onSaved()
                        }
                    }
                }
            ) { Text(if (eBusy) "保存中…" else "保存") }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

/** 单个克隆音色行 */
@Composable
private fun CloneVoiceRow(
    voice: com.mtts.app.engine.CloneVoiceStore.CloneVoice,
    onExport: () -> Unit,
    onDelete: () -> Unit,
    onEdit: () -> Unit = {},
) {
    // ★ 音色级独立参数面板（steps / guidance / tShift），点「调参」展开
    var paramsOpen by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(voice.name, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "%d 秒 · %d步 · %.1f · %.2f".format(
                            voice.durationMs / 1000, voice.steps,
                            voice.guidance, voice.tShift,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    Text(
                        voice.refText.take(28) + if (voice.refText.length > 28) "…" else "",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                IconButton(onClick = { paramsOpen = !paramsOpen }) {
                    Icon(Icons.Default.Tune, if (paramsOpen) "收起参数" else "独立参数")
                }
                IconButton(onClick = onEdit) {
                    Icon(Icons.Default.Edit, "编辑")
                }
                IconButton(onClick = onExport) {
                    Icon(Icons.Default.Share, "导出语音包")
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Default.Delete, "删除")
                }
            }
            // ★ 独立参数面板：每个音色自己的推理参数，即时保存到 meta.json
            if (paramsOpen) {
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                VoiceParamsPanel(voice)
            }
        }
    }
}

/** 音色级独立参数面板：steps / guidance / tShift，改动即时落盘（默认 4 / 1.8 / 0.5） */
@Composable
private fun VoiceParamsPanel(voice: com.mtts.app.engine.CloneVoiceStore.CloneVoice) {
    var steps by remember(voice.id) { mutableStateOf(voice.steps) }
    var guidance by remember(voice.id) { mutableStateOf(voice.guidance) }
    var tShift by remember(voice.id) { mutableStateOf(voice.tShift) }
    var saved by remember(voice.id) { mutableStateOf("") }
    // 即时写盘 + 反馈
    fun persist(nextSteps: Int, nextGs: Float, nextTs: Float) {
        val ok = com.mtts.app.engine.CloneVoiceStore.update(
            voice.voiceId,
            steps = nextSteps,
            guidance = nextGs,
            tShift = nextTs,
        )
        saved = if (ok) "✅ 已保存" else "❌ 保存失败"
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "该音色独立参数（默认 4 步 / 1.8 / 0.5）",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.secondary
        )
        StepperRow(
            label = "迭代步数 steps",
            hint = when {
                steps <= 2 -> "最快，RTF 约 0.42；可能有轻微底噪"
                steps == 3 -> "速度与音质折中"
                steps == 4 -> "音质明显变好，底噪基本消失（推荐）"
                else -> "更慢，收益很小"
            },
            value = steps,
            min = 1,
            max = 12,
            onChange = { steps = it; persist(it, guidance, tShift) }
        )
        StepperRow(
            label = "音色相似度 guidance",
            hint = when {
                guidance < 1.0f -> "偏小：音色容易飘，不太像本人"
                guidance <= 2.0f -> "1.0~2.0 是常用区间，越大越贴近参考音色"
                else -> "偏大：会很像，但韵律容易变平、发音发紧"
            },
            value = guidance,
            min = 0.5f,
            max = 3.0f,
            step = 0.1f,
            onChange = { guidance = it; persist(steps, it, tShift) }
        )
        StepperRow(
            label = "时间偏移 tShift",
            hint = when {
                tShift < 0.4f -> "偏小：声音更闷更稳"
                tShift <= 0.7f -> "0.5 附近最自然"
                else -> "偏大：高频细节多、更亮，过大易刺耳"
            },
            value = tShift,
            min = 0.1f,
            max = 1.2f,
            step = 0.05f,
            onChange = { tShift = it; persist(steps, guidance, it) }
        )
        AppTextButton(
            text = "重置为默认（4 / 1.8 / 0.5）",
            onClick = { steps = 4; guidance = 1.8f; tShift = 0.5f; persist(4, 1.8f, 0.5f) }
        )
        if (saved.isNotBlank()) {
            Text(saved, style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary)
        }
    }
}

// ============ 工具函数 ============

/**
 * 参数步进器（整数）。
 *
 * 用 -/+ 而不是滑块：这些参数需要的是"精确到某一步"，滑块在手机上很难点准。
 * 取值范围小的时候，步进器反而更快。
 */
@Composable
private fun StepperRow(
    label: String,
    hint: String,
    value: Int,
    min: Int,
    max: Int,
    onChange: (Int) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            IconButton(
                onClick = { if (value > min) onChange(value - 1) },
                enabled = value > min
            ) {
                Icon(Icons.Default.Remove, "减小")
            }
            Text(
                value.toString(),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(horizontal = 8.dp)
            )
            IconButton(
                onClick = { if (value < max) onChange(value + 1) },
                enabled = value < max
            ) {
                Icon(Icons.Default.Add, "增大")
            }
        }
        Text(
            hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.secondary
        )
    }
}

/** 参数步进器（小数）。显示保留两位，避免 0.30000001 这种丑数字 */
@Composable
private fun StepperRow(
    label: String,
    hint: String,
    value: Float,
    min: Float,
    max: Float,
    step: Float,
    onChange: (Float) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            IconButton(
                onClick = { if (value - step >= min - 1e-4f) onChange((value - step)) },
                enabled = value > min + 1e-4f
            ) {
                Icon(Icons.Default.Remove, "减小")
            }
            Text(
                "%.2f".format(value),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(horizontal = 8.dp)
            )
            IconButton(
                onClick = { if (value + step <= max + 1e-4f) onChange((value + step)) },
                enabled = value < max - 1e-4f
            ) {
                Icon(Icons.Default.Add, "增大")
            }
        }
        Text(
            hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.secondary
        )
    }
}

/** 取文件名（OpenDocument 的 DISPLAY_NAME） */
private fun queryName(ctx: android.content.Context, uri: Uri): String =
    try {
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (i >= 0) c.getString(i) else "未知"
            } else "未知"
        } ?: "未知"
    } catch (_: Throwable) {
        "未知"
    }

/**
 * 把任意音频解码成 24kHz 单声道 PCM16。
 *
 * 复用 [SoundEffectManager.decodeToPcm24k]：它内部是 MediaExtractor + MediaCodec，
 * 所以 mp3 / m4a / flac / ogg / wav 都能吃，且输出正好是 ZipVoice 要求的采样率。
 * 这样用户不必事先手工转格式——这是我们在真机上踩过 EACCES 与格式问题后定下的做法。
 */
internal fun decodeTo24k(ctx: android.content.Context, uri: Uri): ByteArray? {
    return try {
        val ext = queryName(ctx, uri).substringAfterLast('.', "bin")
        val tmp = File(ctx.cacheDir, "import_${System.currentTimeMillis()}.$ext")
        ctx.contentResolver.openInputStream(uri)?.use { ins ->
            tmp.outputStream().use { outs -> ins.copyTo(outs) }
        } ?: return null
        val shorts = SoundEffectManager.decodeToPcm24k(ctx, tmp.absolutePath)
        tmp.delete()
        if (shorts == null || shorts.isEmpty()) return null
        val bytes = ByteArray(shorts.size * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts)
        bytes
    } catch (t: Throwable) {
        MttsLog.e("CloneVoiceUI", "decode fail", t)
        null
    }
}

/**
 * 导入模型 zip（量化 int8 / 非量化 fp32 均可）：解压到 zipvoice/models/<zip名去扩展名>/。
 *
 * ★ 官方 fp32 包（sherpa-onnx-zipvoice-distill-fp32-zh-en-emilia.tar.bz2 → zip）
 *   里只有 encoder.onnx / decoder.onnx / test_wavs，tokens.txt、lexicon.txt、
 *   espeak-ng-data、声码器需要与已装 int8 共用。若解压后缺这些文件，
 *   自动从 models 下现有的完整模型目录补齐（复制一份），补不齐则回滚报错。
 *
 * 安全：拒绝 zip-slip（绝对路径 / .. 穿越的 entry）。
 * 重名策略：同名目录已存在时追加 -2、-3 后缀，不覆盖旧模型。
 *
 * @return 给 status 显示的中文结果
 */
/**
 * 语音包音色 → 克隆：选一个本地引擎（sherpa 等）音色，用标准文本合成一段 wav，
 * 直接以其创建克隆音色（refText = 标准文本，走 RefAudioTrimmer 对齐）。
 * 免去用户手动录音频：会说话的语音包音色一键变成可克隆音色。
 */
/** 音色显示名：优先友好名称（name），超长则截断；括号里附 id 便于核对 */
private fun dispName(v: com.mtts.app.engine.Voice): String {
    val nice = v.name.trim().ifBlank { v.shortName }
    val short = v.shortName.take(24) + if (v.shortName.length > 24) "…" else ""
    return if (nice == v.shortName) short else "$nice（$short）"
}

@Composable
private fun CloneFromVoicePack(vm: com.mtts.app.ui.MainViewModel, onCreated: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    // 标准文本默认值：约 5 秒朗读量，ZipVoice 参考音频 3~10s 最佳
    var stdText by remember {
        mutableStateOf("大家好，今天天气晴朗，微风拂面，希望这段声音能帮到你。")
    }
    // 有 synthesize 能力的已就绪引擎（排除 zipvoice 自身，避免套娃）
    val engines = remember {
        com.mtts.app.engine.EngineRegistry.all().filter {
            it.code != "zipvoice" && it.status == com.mtts.app.engine.EngineStatus.READY
        }
    }
    var expanded by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<com.mtts.app.engine.TtsEngine?>(null) }
    var voicesList by remember { mutableStateOf<List<com.mtts.app.engine.Voice>>(emptyList()) }
    var selVoice by remember { mutableStateOf<String?>(null) }
    var busy2 by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }

    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("语音包音色 → 克隆", style = MaterialTheme.typography.titleSmall)
            Text(
                "选一个离线语音包音色，App 会用标准文本合成参考音频并自动建档为克隆音色。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary
            )
            if (engines.isEmpty()) {
                Text("暂无就绪的离线语音引擎（请先安装 sherpa / bdetts 等语音包）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error)
                return@Column
            }
            // 可编辑的标准参考文本
            OutlinedTextField(
                value = stdText,
                onValueChange = { stdText = it },
                label = { Text("参考文本（与合成语音逐字对应）") },
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy2,
                minLines = 2
            )
            // 引擎 + 音色下拉
            AppOutlinedButton(
                text = if (selected == null) "选择语音包引擎" else "引擎：${selected!!.name}",
                onClick = { expanded = true },
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy2
            )
            if (expanded) {
                engines.forEach { eng ->
                    TextButton(onClick = {
                        selected = eng; expanded = false
                        selVoice = null
                        scope.launch {
                            voicesList = try { eng.listVoices() } catch (_: Throwable) { emptyList() }
                        }
                    }) { Text("${eng.name}（${eng.category.label}）") }
                }
            }
            if (selected != null && voicesList.isNotEmpty()) {
                AppOutlinedButton(
                    text = if (selVoice == null) "选择音色" else "音色：${
                        voicesList.firstOrNull { it.shortName == selVoice }?.let { dispName(it) } ?: selVoice
                    }",
                    onClick = { selVoice = null },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = false
                )
                // 音色列表（可点击选中）
                var vExpanded by remember { mutableStateOf(false) }
                AppOutlinedButton(
                    text = if (vExpanded) "收起音色列表" else "展开音色列表（${voicesList.size}）",
                    onClick = { vExpanded = !vExpanded },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !busy2
                )
                if (vExpanded) {
                    voicesList.take(50).forEach { v ->
                        TextButton(onClick = { selVoice = v.shortName; vExpanded = false }) {
                            Text(
                                (if (selVoice == v.shortName) "✓ " else "") + dispName(v),
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                AppPrimaryButton(
                    text = if (busy2) "合成参考音频中…" else "用标准文本生成克隆音色",
                    onClick = {
                        val eng = selected ?: return@AppPrimaryButton
                        val voice = selVoice ?: return@AppPrimaryButton
                        busy2 = true; msg = null
                        scope.launch {
                            try {
                                val text = stdText.trim()
                                if (text.isBlank()) {
                                    msg = "❌ 参考文本不能为空"
                                    busy2 = false
                                    return@launch
                                }
                                val pcm = withContext(Dispatchers.IO) {
                                    kotlinx.coroutines.runBlocking {
                                        eng.synthesize(text, voice)
                                    }
                                }
                                val created = withContext(Dispatchers.IO) {
                                    CloneVoiceStore.create(
                                        name = voice,
                                        wavPcm16 = pcm,
                                        sampleRate = 24000,
                                        refText = text,
                                        // ★ 合成即逐字对应，无需音素对齐截断；官方质量档 steps=4
                                        steps = 4,
                                        skipTrim = true,
                                    )
                                }
                                msg = if (created != null) "✅ 已从「$voice」创建克隆音色（参考文本已对齐）"
                                else "❌ 创建失败，详见日志"
                                if (created != null) onCreated()
                            } catch (t: Throwable) {
                                msg = "❌ 失败：${t.message}"
                            } finally { busy2 = false }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = selVoice != null && !busy2
                )
            }
            msg?.let {
                Text(it, style = MaterialTheme.typography.bodySmall,
                    color = if (it.startsWith("❌")) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.primary)
            }
        }
    }
}

/**
 * fp32 模型 HF 下载卡片（克隆页内嵌）。
 * 复用 SherpaModelDownload 的 HF 逐文件下载 + 补齐 + 挪位逻辑，只展示 zipvoice 家族条目。
 */
@Composable
private fun CloneVoiceFp32Download(vm: com.mtts.app.ui.MainViewModel, enabled: Boolean) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val items = remember {
        com.mtts.app.engine.SherpaModelDownload.models.filter { it.family == "zipvoice" }
    }
    if (items.isEmpty()) return
    var installed by remember {
        mutableStateOf(items.associate { it.id to com.mtts.app.engine.SherpaModelDownload.isInstalled(ctx, it) })
    }
    // ★ 进度/消息按条目 id 隔离，避免点一个按钮导致所有条目同时进入"下载中"
    var progressMap by remember { mutableStateOf<Map<String, Float>>(emptyMap()) }
    var msgMap by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items.forEach { item ->
            val isInt8 = item.id.contains("int8", true)
            val progress = progressMap[item.id]
            val msg = msgMap[item.id]
            if (progress != null) {
                androidx.compose.material3.LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    when {
                        progress >= 1f -> "正在解包安装…（请耐心等待，切勿退出）"
                        isInt8 -> "下载中…（整包约 178MB，支持断点续传）"
                        else -> "下载中…（整包约 526MB，支持断点续传）"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary)
            } else if (installed[item.id] == true) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                ) {
                    Text(if (isInt8) "✅ int8 基座模型已安装" else "✅ fp32 模型已安装（关闭「使用 int8 量化模型」即可启用）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    // 释放可能占用的引擎，再删除模型真实落盘目录。
                                    // ★ 必须用 targetDir：ZipVoice 装在 zipvoice/models/<id>，
                                    //   而 modelDir 指向 voice/sherpa/<id>（空目录），删错地方等于没卸。
                                    com.mtts.app.engine.SherpaModelDownload.uninstall(ctx, item)
                                }
                                installed = installed + (item.id to false)
                                msgMap = msgMap + (item.id to (if (isInt8) "🗑 已卸载 int8 模型" else "🗑 已卸载 fp32 模型"))
                                vm.refreshEngines()
                            } catch (e: Exception) {
                                msgMap = msgMap + (item.id to "❌ 卸载失败：${e.message}")
                            }
                        }
                    }) { Text("卸载", color = MaterialTheme.colorScheme.error) }
                }
                // ★ 已安装态也显示消息（下载成功提示 / 卸载结果），否则刚下载完成时提示一闪而过
                msg?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall,
                        color = if (it.startsWith("❌")) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.primary)
                }
            } else {
                AppPrimaryButton(
                    text = if (isInt8) "下载 int8 模型（基座，整包约 178MB）"
                           else "下载 fp32 非量化模型（整包约 526MB）",
                    onClick = {
                        progressMap = progressMap + (item.id to 0f)
                        msgMap = msgMap - item.id
                        scope.launch {
                            try {
                                val ok = withContext(Dispatchers.IO) {
                                    com.mtts.app.engine.SherpaModelDownload.install(ctx, item) { p ->
                                        progressMap = progressMap + (item.id to p)
                                    }
                                }
                                installed = installed + (item.id to true)
                                msgMap = msgMap + (item.id to ok)
                                vm.refreshEngines()
                            } catch (e: Exception) {
                                msgMap = msgMap + (item.id to "❌ 下载失败：${e.message}")
                            } finally {
                                progressMap = progressMap - item.id
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = enabled
                )
                msg?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall,
                        color = if (it.startsWith("❌")) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

private fun importZipVoiceModel(ctx: android.content.Context, uri: Uri): String {
    val root = ZipVoiceEngine.modelRoot() ?: return "❌ 存储根目录不可用"
    val zipName = queryName(ctx, uri).substringBeforeLast('.').ifBlank { "model" }
    // 重名不覆盖：-2、-3…追加
    var dirName = zipName
    var n = 2
    while (File(root, dirName).exists()) {
        dirName = "$zipName-$n"; n++
    }
    val dest = File(root, dirName)
    if (!dest.mkdirs()) return "❌ 无法创建目录 ${dest.absolutePath}"
    var gotOnnx = 0
    try {
        ctx.contentResolver.openInputStream(uri)?.use { ins ->
            java.util.zip.ZipInputStream(ins.buffered(1 shl 16)).use { zis ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val e = zis.nextEntry ?: break
                    val name = e.name
                    // ★ zip-slip 防护：绝对路径或含 .. 的 entry 一律跳过
                    if (name.startsWith('/') || name.contains("..")) {
                        MttsLog.w("CloneVoiceUI", "跳过危险 zip entry: $name")
                        zis.closeEntry(); continue
                    }
                    val out = File(dest, name)
                    if (e.isDirectory) { out.mkdirs(); zis.closeEntry(); continue }
                    out.parentFile?.mkdirs()
                    java.io.FileOutputStream(out).use { fos ->
                        var r: Int
                        while (zis.read(buf).also { r = it } > 0) fos.write(buf, 0, r)
                    }
                    if (out.name.endsWith(".onnx", true)) gotOnnx++
                    zis.closeEntry()
                }
            }
        } ?: return run { dest.deleteRecursively(); "❌ 无法读取所选文件" }
    } catch (t: Throwable) {
        dest.deleteRecursively()
        MttsLog.e("CloneVoiceUI", "zip model import fail", t)
        return "❌ 解压失败: ${t.message}"
    }
    if (gotOnnx == 0) {
        dest.deleteRecursively()
        return "❌ zip 里没有 onnx 文件（需要 encoder*.onnx / decoder*.onnx）"
    }
    // ★ 拉平嵌套目录：很多官方 zip（如 sherpa-onnx 发布包）根层带一层目录前缀，
    //   onnx 会落在 dest/<前缀>/ 下，而 isModelReady 只扫 dest 根层。
    //   若根层配不出 pair，就把子目录里的 encoder/decoder 移到 dest 根层。
    //   ★ int8 包同样支持：preferInt8=false 只是"优先非量化配对"，纯 int8 包仍能配出 pair。
    if (ZipVoiceEngine.findOnnxPair(dest, false) == null &&
        ZipVoiceEngine.findOnnxPair(dest, true) == null) {
        dest.walkTopDown()
            .filter { it.isFile && it.extension.equals("onnx", true) && it.parentFile != dest }
            .toList()
            .forEach { f -> java.nio.file.Files.move(
                f.toPath(), File(dest, f.name).toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
        MttsLog.i("CloneVoiceUI", "已把嵌套子目录的 onnx 拉平到根层")
    }
    // ★ 缺件补齐：官方 fp32 包不含 tokens/lexicon/声码器，从现有模型目录复制
    val missing = mutableListOf<String>()
    for (f in listOf("tokens.txt", "lexicon.txt")) {
        if (!File(dest, f).isFile) {
            ZipVoiceEngine.availableModels().firstOrNull()?.dir?.let { src ->
                val s = File(src, f)
                if (s.isFile) { s.copyTo(File(dest, f), overwrite = true); MttsLog.i("CloneVoiceUI", "补齐 $f ← ${src.name}") }
            }
        }
        if (!File(dest, f).isFile) missing.add(f)
    }
    // espeak-ng-data 目录（sherpa-onnx v2.0.0 起可省略，但补上更稳）
    if (!File(dest, "espeak-ng-data").isDirectory) {
        ZipVoiceEngine.availableModels().firstOrNull()?.dir?.let { src ->
            val s = File(src, "espeak-ng-data")
            if (s.isDirectory) s.copyRecursively(File(dest, "espeak-ng-data"), overwrite = true)
        }
    }
    // 声码器：zip 内没有就从现有模型目录共享一份（引擎也支持 models 根下的共享声码器）
    if (dest.listFiles { f -> f.isFile && f.name.contains("vocos", true) && f.extension.equals("onnx", true) }.isNullOrEmpty()) {
        val srcVoc = ZipVoiceEngine.availableModels().firstOrNull()?.vocoder
        if (srcVoc?.isFile == true) {
            srcVoc.copyTo(File(dest, srcVoc.name), overwrite = true)
            MttsLog.i("CloneVoiceUI", "补齐声码器 ${srcVoc.name}")
        }
    }
    val voc = dest.listFiles { f -> f.isFile && f.name.contains("vocos", true) && f.extension.equals("onnx", true) }
        ?.firstOrNull()
        ?: (root.listFiles { f -> f.isFile && f.name.contains("vocos", true) }?.firstOrNull())
    if (voc == null) missing.add("vocos*.onnx（声码器）")
    if (missing.isNotEmpty()) {
        dest.deleteRecursively()
        return "❌ 缺少必要文件，已回滚：${missing.joinToString()}"
    }
    // 校验最终可加载
    val ok = ZipVoiceEngine.isModelReady(dest, voc!!)
    if (!ok) {
        dest.deleteRecursively()
        return "❌ 解压后模型不完整（缺 encoder/decoder 配对，或 tokens.txt / lexicon.txt / vocos 声码器），已回滚"
    }
    val pair = ZipVoiceEngine.findOnnxPair(dest, false)
        val quantized = pair?.quantized != false
    return "✅ 已导入模型「$dirName」（${if (quantized) "int8 量化" else "fp32 非量化"}）到 ${dest.absolutePath}" +
        (if (quantized)
            "\n开「使用 int8 量化模型」即可启用（快速档）"
        else
            "\n关「使用 int8 量化模型」即可启用（内存约需 +400MB）")
}

/**
 * 按截断长度裁剪 PCM，并把结果写成可播放的临时 wav 文件。
 *
 * ★ 为什么必须落成文件：试听用的是 MediaPlayer，它只认 Uri/路径，
 *   不认内存里的 PCM。如果直接播原始 Uri，听到的永远是全长音频，
 *   滑块就成了摆设 —— 用户调了没反应，自然会以为「截断没生效」。
 *
 * @return (截断后 PCM, 实际时长ms, 临时 wav 文件)；失败返回 null
 */
private fun preparePreview(
    ctx: android.content.Context,
    pcm: ByteArray,
    limitMs: Int,
): Triple<ByteArray, Long, File>? {
    return try {
        // 0 = 不截断；或本来就没超
        val totalMs = pcm.size / 2 * 1000L / 24000
        val cut = if (limitMs <= 0 || totalMs <= limitMs) {
            pcm
        } else {
            val frames = (limitMs.toLong() * 24000 / 1000).toInt()
            val bytes = minOf(pcm.size, frames * 2)
            pcm.copyOfRange(0, bytes - (bytes % 2))
        }
        val usedMs = cut.size / 2 * 1000L / 24000

        val f = File(ctx.cacheDir, "ref_preview.wav")
        f.writeBytes(com.mtts.app.engine.CloneVoiceStore.pcmToWav(cut, 24000))
        MttsLog.i("CloneVoiceUI", "试听预览：${totalMs}ms → ${usedMs}ms")
        Triple(cut, usedMs, f)
    } catch (t: Throwable) {
        MttsLog.e("CloneVoiceUI", "prepare preview fail", t)
        null
    }
}
