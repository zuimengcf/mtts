package com.mtts.app.ui

import android.app.Activity
import android.content.Intent
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.mtts.app.engine.AsrEngine
import com.mtts.app.engine.CloneVoiceStore
import com.mtts.app.engine.ZipVoiceEngine
import com.mtts.app.util.AppPrefs
import com.mtts.app.util.MttsLog
import com.mtts.app.util.SoundEffectManager
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 克隆音色管理页（临时入口，后续并入主界面）。
 *
 * 提供四件事：
 *   1. 看模型是否就位（主模型 + ASR 模型）
 *   2. 从任意音频文件导入参考音频（wav/mp3/m4a/flac 均可，内部解码）
 *   3. 一键 ASR 自动转录参考文本，用户只需改错字
 *   4. 列出已有克隆音色
 *
 * 录音代码保留但不再暴露入口，也不申请 RECORD_AUDIO 权限。
 */
class CloneVoiceActivity : Activity() {
    private val TAG = "CloneVoiceUI"
    private val main = Handler(Looper.getMainLooper())

    private lateinit var logView: TextView
    private lateinit var nameInput: EditText
    private lateinit var textInput: EditText
    private lateinit var stepInput: EditText
    private lateinit var pickedWav: TextView

    private var selectedUri: Uri? = null
    private var player: MediaPlayer? = null
    private var recorder: MediaRecorder? = null
    private var recordingFile: File? = null

    private val pickWav = 1001

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 80, 24, 24)
        }

        root.addView(TextView(this).apply {
            text = "克隆音色管理"
            textSize = 19f
        })

        // ---- 模型状态 ----
        val modelStatus = TextView(this).apply { textSize = 12f }
        root.addView(modelStatus)

        // ---- 新建音色区 ----
        root.addView(TextView(this).apply { text = "— 新建克隆音色 —"; textSize = 13f })

        nameInput = addField(root, "音色名称", "我的音色")
        textInput = addField(root, "参考文本（导入音频后自动识别）", "")
        stepInput = addField(root, "合成步数 steps（2快 4好）", "4")

        // ---- 模型精度切换 ----
        val switchInt8 = android.widget.Switch(this).apply {
            text = "使用 int8 量化模型（关闭则用非量化，更慢更吃内存）"
            textSize = 12f
            isChecked = AppPrefs.isZipVoiceInt8()
            setOnCheckedChangeListener { _, on ->
                AppPrefs.setZipVoiceInt8(on)
                // 精度变了必须释放旧模型，否则下次合成还是旧的那套
                Thread { ZipVoiceEngine.release() }.start()
                log("模型精度切换为: ${if (on) "int8 量化" else "非量化（fp32）"}")
            }
        }
        root.addView(switchInt8)

        pickedWav = TextView(this).apply {
            text = "未选择音频"
            textSize = 12f
        }
        root.addView(pickedWav)

        val rowPick = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnPick = Button(this).apply { text = "选音频文件" }
        val btnAsr = Button(this).apply { text = "自动识别文本" }
        rowPick.addView(btnPick, LinearLayout.LayoutParams(0, -2, 1f))
        rowPick.addView(btnAsr, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(rowPick)

        val btnSave = Button(this).apply { text = "保存为克隆音色" }
        root.addView(btnSave)

        root.addView(TextView(this).apply { text = "— 已有音色 —"; textSize = 13f })

        val btnRefresh = Button(this).apply { text = "刷新列表" }
        val btnClear = Button(this).apply { text = "清空日志" }
        val rowTool = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        rowTool.addView(btnRefresh, LinearLayout.LayoutParams(0, -2, 1f))
        rowTool.addView(btnClear, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(rowTool)

        logView = TextView(this).apply {
            textSize = 12f
            setTextIsSelectable(true)
            text = ""
        }
        val scroll = ScrollView(this)
        scroll.addView(logView, ViewGroup.LayoutParams(-1, -2))
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        setContentView(root)

        // 模型状态
        val model = ZipVoiceEngine.defaultModel()
        val asr = AsrEngine.defaultModel()
        modelStatus.text = buildString {
            if (model == null) {
                append("⚠️ 主模型未就位\n请放到 ${ZipVoiceEngine.modelRoot()?.absolutePath}")
            } else {
                append("✅ 模型: ${model.dir.name}\n声码器: ${model.vocoder.name}")
            }
            append("\n")
            if (asr == null) {
                append("⚠️ ASR 未就位（无法自动识别文本）\n请放到 ${AsrEngine.asrRoot()?.absolutePath}/<模型目录>/")
            } else {
                append("✅ ASR: ${asr.model.name}${if (asr.quantized) " (int8)" else " (fp32)"}")
            }
        }

        btnPick.setOnClickListener { pickWavFile() }
        btnAsr.setOnClickListener { autoTranscribe() }
        btnSave.setOnClickListener { saveVoice() }
        btnRefresh.setOnClickListener { listVoices() }
        btnClear.setOnClickListener { logView.text = "" }

        listVoices()
    }

    private fun addField(parent: LinearLayout, label: String, def: String): EditText {
        parent.addView(TextView(this).apply { text = label; textSize = 12f })
        return EditText(this).apply {
            setText(def)
            textSize = 12f
            maxLines = 4
        }.also { parent.addView(it) }
    }

    private fun log(msg: String) {
        MttsLog.i(TAG, msg)
        main.post { logView.append(msg + "\n") }
    }

    // ============ 选文件 ============

    private fun pickWavFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, pickWav)
    }

    @Deprecated("Activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == pickWav && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            selectedUri = uri
            val name = queryName(uri)
            pickedWav.text = "已选: $name"
            log("已选择音频: $name")
            // 选中即自动转录，省一次点击
            autoTranscribe()
        }
    }

    /**
     * 把选中的音频解码成「24kHz 单声道 PCM16」。
     *
     * 走 SoundEffectManager.decodeToPcm24k：它用 MediaExtractor + MediaCodec，
     * mp3 / m4a / flac / wav / ogg 都能解，输出正好是 ZipVoice 要的 24kHz。
     * 这样用户不需要事先手工转格式。
     */
    private fun decodeSelected(): ByteArray? {
        val uri = selectedUri ?: return null
        return try {
            // MediaExtractor 需要真实文件路径 —— 先落到 cache 里
            val ext = queryName(uri).substringAfterLast('.', "bin")
            val tmp = File(cacheDir, "import_${System.currentTimeMillis()}.$ext")
            contentResolver.openInputStream(uri)?.use { ins ->
                tmp.outputStream().use { outs -> ins.copyTo(outs) }
            } ?: return null
            val shorts = SoundEffectManager.decodeToPcm24k(this, tmp.absolutePath)
            tmp.delete()
            if (shorts == null || shorts.isEmpty()) return null
            val bytes = ByteArray(shorts.size * 2)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts)
            bytes
        } catch (t: Throwable) {
            log("❌ 解码失败: ${t.message}")
            MttsLog.e(TAG, "decode fail", t)
            null
        }
    }

    // ============ ASR 自动转录 ============

    /**
     * 用 ASR 自动把参考音频转成文本，填进输入框。
     * 用户只需核对个别错字，不用整段手打。
     */
    private fun autoTranscribe() {
        if (selectedUri == null) {
            log("❌ 请先选择音频")
            return
        }
        if (!AsrEngine.isReady()) {
            log("❌ ASR 模型未就位")
            log("   请放到 ${AsrEngine.asrRoot()?.absolutePath}/<模型目录>/")
            return
        }
        Thread {
            try {
                log("解码音频…")
                val pcm24k = decodeSelected()
                if (pcm24k == null) {
                    log("❌ 解码失败（格式不支持？）")
                    return@Thread
                }
                val seconds = pcm24k.size / 2 / 24000f
                log("音频 %.1f 秒，开始识别…".format(seconds))
                if (seconds > 30f) log("   提示：参考音频建议 5~15 秒，过长会引入无关内容")

                val t0 = System.currentTimeMillis()
                val text = AsrEngine.transcribe(pcm24k, 24000)
                val cost = System.currentTimeMillis() - t0

                if (text.isNullOrBlank()) {
                    log("⚠️ 未识别出文本（可能是纯音乐或音量过小）")
                    return@Thread
                }
                log("✅ 识别完成 ${cost}ms")
                log("   $text")
                log("   ↑ 已填入输入框，请核对错字后保存")
                main.post { textInput.setText(text) }
            } catch (t: Throwable) {
                log("❌ 转录异常: ${t.message}")
                MttsLog.e(TAG, "asr fail", t)
            }
        }.start()
    }

    private fun queryName(uri: Uri): String {
        return try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (i >= 0) c.getString(i) else "未知"
                } else "未知"
            } ?: "未知"
        } catch (t: Throwable) {
            "未知"
        }
    }

    // ============ 录音 ============

    private fun toggleRecord() {
        if (recorder != null) {
            stopRecord()
            return
        }
        try {
            val dir = filesDir
            val f = File(dir, "rec_${System.currentTimeMillis()}.m4a")
            val r = if (Build.VERSION.SDK_INT >= 31)
                MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(44100)
            r.setAudioChannels(1)
            r.setAudioEncodingBitRate(128000)
            r.setOutputFile(f.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            recordingFile = f
            log("● 录音中…（再点一次停止）")
            log("  建议念 5~10 秒，环境安静，语速自然")
        } catch (t: Throwable) {
            log("❌ 录音启动失败: ${t.message}")
            MttsLog.e(TAG, "record start fail", t)
        }
    }

    private fun stopRecord() {
        val r = recorder
        recorder = null
        try { r?.stop() } catch (_: Throwable) {}
        try { r?.release() } catch (_: Throwable) {}
        val f = recordingFile
        log("■ 录音结束: ${f?.name}")
        // m4a 无法直接给 ZipVoice 用，提示用户另存为 WAV
        log("   注意：录音为 m4a，暂时请用「选 WAV 文件」导入 24kHz WAV")
    }

    // ============ 保存 ============

    private fun saveVoice() {
        val uri = selectedUri
        if (uri == null) {
            log("❌ 请先选择音频")
            return
        }
        val name = nameInput.text.toString().trim().ifBlank { "未命名" }
        val refText = textInput.text.toString().trim()
        if (refText.isBlank()) {
            log("❌ 参考文本不能为空（必须与音频逐字对应）")
            return
        }
        val steps = stepInput.text.toString().trim().toIntOrNull() ?: 4

        Thread {
            try {
                log("解码音频…")
                val pcm = decodeSelected()
                if (pcm == null) {
                    log("❌ 解码失败（格式不支持？）")
                    return@Thread
                }
                val seconds = pcm.size / 2 / 24000f
                log("音频: 24000Hz  %.2f秒".format(seconds))
                if (seconds < 2f) {
                    log("❌ 音频太短（至少 2 秒，建议 5~15 秒）")
                    return@Thread
                }

                val cv = CloneVoiceStore.create(
                    name = name,
                    wavPcm16 = pcm,
                    sampleRate = 24000,
                    refText = refText,
                    steps = steps,
                )
                if (cv != null) {
                    log("✅ 已保存: ${cv.name} (${cv.id})")
                    log("   参考 ${cv.durationMs / 1000}秒, steps=${cv.steps}")
                    main.post { selectedUri = null; pickedWav.text = "未选择音频" }
                    listVoices()
                } else {
                    log("❌ 保存失败")
                }
            } catch (t: Throwable) {
                log("❌ 保存异常: ${t.message}")
                MttsLog.e(TAG, "save fail", t)
            }
        }.start()
    }

    // ============ 列表 ============

    private fun listVoices() {
        val list = CloneVoiceStore.list()
        if (list.isEmpty()) {
            log("（还没有克隆音色）")
            return
        }
        log("共 ${list.size} 个克隆音色:")
        for (v in list) {
            log("  • ${v.name}  [${v.id}]  ${v.durationMs / 1000}s  steps=${v.steps}")
            log("    ${v.refText.take(30)}${if (v.refText.length > 30) "…" else ""}")
        }
    }

    override fun onDestroy() {
        try { recorder?.release() } catch (_: Throwable) {}
        recorder = null
        try { player?.release() } catch (_: Throwable) {}
        player = null
        super.onDestroy()
    }
}