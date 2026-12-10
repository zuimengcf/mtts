package com.mtts.app.ui

import android.app.Activity
import android.content.ContentValues
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.mtts.app.engine.ZipVoiceEngine
import com.mtts.app.util.MttsLog
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * ZipVoice 零样本克隆 · 真机验证页（临时调试入口）
 *
 * 目的：在真机上测得真实 RTF，判断方案是否可行。
 * 不做音色管理、不做 UI 美化 —— 只回答一个问题：这台机器能不能实时合成。
 *
 * 模型默认从 /sdcard/Download/tts-test/ 读取，可手动改路径。
 */
class ZipVoiceTestActivity : Activity() {
    private val TAG = "ZVTest"
    private val main = Handler(Looper.getMainLooper())

    private lateinit var logView: TextView
    private lateinit var dirInput: EditText
    private lateinit var vocoderInput: EditText
    private lateinit var audioInput: EditText
    private lateinit var textInput: EditText
    private lateinit var refTextInput: EditText
    private lateinit var stepInput: EditText
    private var savedUri: Uri? = null
    private var player: MediaPlayer? = null

    /**
     * App 私有外部目录：/sdcard/Android/data/com.mtts.app/files/zipvoice
     * 这里读取不需要任何运行时权限（分区存储下唯一免申请的共享位置）。
     */
    private val baseDir = "/sdcard/Android/data/com.mtts.app/files/zipvoice"
    private val defaultDir = "$baseDir/sherpa-onnx-zipvoice-distill-int8-zh-en-emilia"
    private val defaultVocoder = "$baseDir/vocos_24khz.onnx"
    private val defaultAudio = "$baseDir/sherpa-onnx-zipvoice-distill-int8-zh-en-emilia/test_wavs/leijun-1.wav"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 80, 24, 24)
        }

        root.addView(TextView(this).apply {
            text = "ZipVoice 克隆 · 真机验证"
            textSize = 19f
        })

        dirInput = addField(root, "模型目录", defaultDir)
        vocoderInput = addField(root, "声码器 vocos", defaultVocoder)
        audioInput = addField(root, "参考音频", defaultAudio)
        refTextInput = addField(root, "参考文本", "那还是三十六年前，一九八七年，我呢考上了武汉大学的计算机系")
        stepInput = addField(root, "步数 steps", "2")
        textInput = addField(root, "合成文本", "今天天气不错，我们一起出去走走吧。这句话用来测试长文本合成的实时率表现。")

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val btnList = Button(this).apply { text = "列出音色" }
        val btnRun = Button(this).apply { text = "开始合成" }
        btnRow.addView(btnList, LinearLayout.LayoutParams(0, -2, 1f))
        btnRow.addView(btnRun, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(btnRow)

        val btnClear = Button(this).apply { text = "清空日志" }
        root.addView(btnClear)

        val btnPlay = Button(this).apply { text = "▶ 播放刚才的合成结果" }
        root.addView(btnPlay)
        btnPlay.setOnClickListener { playSaved() }

        logView = TextView(this).apply {
            textSize = 12f
            setTextIsSelectable(true)
            text = "就绪。模型目录下应有 encoder/decoder/tokens/lexicon/espeak-ng-data；\n声码器在同级目录的 ../../../vocos_24khz.onnx\n\n"
        }
        val scroll = ScrollView(this)
        scroll.addView(logView, ViewGroup.LayoutParams(-1, -2))
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        setContentView(root)

        btnList.setOnClickListener { runList() }
        btnRun.setOnClickListener { runSynth() }
        btnClear.setOnClickListener { logView.text = "" }
    }

    private fun addField(parent: LinearLayout, label: String, def: String): EditText {
        parent.addView(TextView(this).apply { text = label; textSize = 12f })
        return EditText(this).apply {
            setText(def)
            textSize = 12f
            maxLines = 3
        }.also { parent.addView(it) }
    }

    private fun log(msg: String) {
        MttsLog.i(TAG, msg)
        main.post { logView.append(msg + "\n") }
    }

    /** 列出引擎信息：采样率 / 说话人数 / 语言，验证 so 加载是否正常 */
    private fun runList() {
        Thread {
            try {
                val dir = File(dirInput.text.toString().trim())
                val voc = File(vocoderInput.text.toString().trim())
                log("--- 环境检查 ---")
                log("模型目录存在: ${dir.isDirectory}  ${dir.absolutePath}")
                log("声码器存在: ${voc.isFile}  ${voc.absolutePath}")
                log("模型就绪: ${ZipVoiceEngine.isModelReady(dir, voc)}")

                val t0 = System.currentTimeMillis()
                val tts = ZipVoiceEngine.ensureLoaded(dir, voc, 4)
                if (tts == null) {
                    log("❌ 加载失败，看 logcat tag=ZipVoice")
                    return@Thread
                }
                log("✅ 加载成功 ${System.currentTimeMillis() - t0}ms")
                log("  sampleRate = ${tts.sampleRate()}")
                log("  numSpeakers = ${tts.numSpeakers()}")
                log("  lang = ${tts.lang()}")
                log("CPU 核心数 = ${Runtime.getRuntime().availableProcessors()}")
                log("最大内存 = ${Runtime.getRuntime().maxMemory() / 1048576}MB")
            } catch (t: Throwable) {
                log("❌ 异常: ${t.message}")
                MttsLog.e(TAG, "list fail", t)
            }
        }.start()
    }

    /** 真实合成：测 RTF。首次会慢，连跑 3 次取后两次 */
    private fun runSynth() {
        Thread {
            try {
                val dir = File(dirInput.text.toString().trim())
                val voc = File(vocoderInput.text.toString().trim())
                val wav = File(audioInput.text.toString().trim())
                val text = textInput.text.toString().trim()
                val refText = refTextInput.text.toString().trim()
                val steps = stepInput.text.toString().trim().toIntOrNull() ?: 2

                if (!wav.isFile) { log("❌ 参考音频不存在: $wav"); return@Thread }

                val (samples, rate) = readWav(wav)
                log("--- 参考音频 ---")
                log("$wav")
                log("采样率=$rate  时长=%.2fs  采样点=${samples.size}".format(
                    samples.size.toFloat() / rate))
                if (rate != 24000) log("⚠️ 非 24kHz，ZipVoice 期望 24000")

                log("--- 合成 ---")
                log("文本(${text.length}字): $text")
                log("steps=$steps")
                log("首次含预热，稍候…")

                var lastCost = 0L
                var lastDur = 0L
                for (i in 1..3) {
                    val t0 = System.currentTimeMillis()
                    val pcm = ZipVoiceEngine.synthesize(
                        dir = dir, vocoder = voc,
                        text = text, refSamples = samples,
                        refSampleRate = rate, refText = refText,
                        numSteps = steps, speed = 1.0f, numThreads = 4,
                    )
                    val cost = System.currentTimeMillis() - t0
                    if (pcm == null) { log("❌ 第 $i 次合成失败"); return@Thread }
                    val durMs = pcm.size * 1000L / 2 / 24000
                    val rtf = cost.toFloat() / durMs
                    val mark = if (i == 1) "  ← 含预热" else ""
                    log("第 $i 次: ${cost}ms  音频=${durMs}ms  RTF=%.2f$mark".format(rtf))
                    lastCost = cost
                    lastDur = durMs
                    if (i == 1) Thread.sleep(200)
                }

                val finalRtf = lastCost.toFloat() / lastDur
                log("")
                log("════ 结论 ════")
                log("RTF(预热后) = %.2f".format(finalRtf))
                log(if (finalRtf < 1.0) "✅ 可实时，能用于系统 TTS" else "⚠️ 慢于实时 ${"%.1f".format(finalRtf)} 倍")
                log("每秒语音需 %.2f 秒合成".format(finalRtf))

                // ---- 存到公共音乐库（MediaStore），任何播放器/文件管理器都能看到 ----
                val pcm = ZipVoiceEngine.synthesize(
                    dir = dir, vocoder = voc,
                    text = text, refSamples = samples,
                    refSampleRate = rate, refText = refText,
                    numSteps = steps, speed = 1.0f, numThreads = 4,
                )
                if (pcm != null) {
                    val name = "zv_s${steps}_${System.currentTimeMillis() % 100000}.wav"
                    val wavBytes = pcmToWav(pcm, 24000)
                    savedUri = saveToMusic(wavBytes, name)
                    if (savedUri != null) {
                        log("")
                        log("🔊 已存入音乐库: Music/zv/$name")
                        log("   （音乐 App / 文件管理器 → Music/zv 即可播放）")
                        log("   文件 ${wavBytes.size / 1024}KB")
                    } else {
                        log("❌ 媒体库写入失败")
                    }
                } else {
                    log("❌ 保存失败")
                }
            } catch (t: Throwable) {
                log("❌ 异常: ${t.message}")
                MttsLog.e(TAG, "synth fail", t)
            }
        }.start()
    }

    /** PCM16 → 完整 WAV 字节（含 44 字节头） */
    private fun pcmToWav(pcm: ByteArray, rate: Int): ByteArray {
        val ch = 1
        val bits = 16
        val h = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray(Charsets.US_ASCII))
        h.putInt(36 + pcm.size)
        h.put("WAVE".toByteArray(Charsets.US_ASCII))
        h.put("fmt ".toByteArray(Charsets.US_ASCII))
        h.putInt(16)
        h.putShort(1)
        h.putShort(ch.toShort())
        h.putInt(rate)
        h.putInt(rate * ch * bits / 8)
        h.putShort((ch * bits / 8).toShort())
        h.putShort(bits.toShort())
        h.put("data".toByteArray(Charsets.US_ASCII))
        h.putInt(pcm.size)
        h.put(pcm)
        return h.array()
    }

    /**
     * 写入公共音乐库 Music/zv/ —— 这是分区存储下唯一能被其他 App 和文件管理器看到的方式。
     * 不需要任何运行时权限（自己的 MediaStore 条目）。
     */
    private fun saveToMusic(bytes: ByteArray, name: String): Uri? {
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, name)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                put(MediaStore.Audio.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MUSIC + "/zv")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val resolver = contentResolver
            val uri = resolver.insert(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values
            ) ?: return null
            resolver.openOutputStream(uri)?.use { it.write(bytes) }
            values.clear()
            values.put(MediaStore.Audio.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (t: Throwable) {
            MttsLog.e(TAG, "写入媒体库失败: ${t.message}", t)
            null
        }
    }

    /** 直接在本页播放刚合成的结果 */
    private fun playSaved() {
        val uri = savedUri
        if (uri == null) {
            log("还没有合成结果，先点「开始合成」")
            return
        }
        try {
            player?.release()
            player = MediaPlayer().apply {
                setDataSource(this@ZipVoiceTestActivity, uri)
                setOnPreparedListener { it.start(); log("▶ 正在播放…") }
                setOnCompletionListener { log("■ 播放完毕") }
                setOnErrorListener { _, w, e ->
                    log("❌ 播放错误 what=$w code=$e"); true
                }
                prepareAsync()
            }
        } catch (t: Throwable) {
            log("❌ 播放失败: ${t.message}")
        }
    }

    override fun onDestroy() {
        try { player?.release() } catch (_: Throwable) {}
        player = null
        super.onDestroy()
    }

    /** 读 WAV → float 采样。仅支持 16bit PCM */
    private fun readWav(f: File): Pair<FloatArray, Int> {
        val b = f.readBytes()
        val buf = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var rate = 24000
        var dataOff = -1
        var dataLen = 0
        while (pos + 8 <= b.size) {
            val id = String(b, pos, 4, Charsets.US_ASCII)
            val sz = buf.getInt(pos + 4)
            if (id == "fmt ") {
                rate = buf.getInt(pos + 12)
            } else if (id == "data") {
                dataOff = pos + 8
                dataLen = sz.coerceAtMost(b.size - dataOff)
                break
            }
            pos += 8 + sz + (sz and 1)
        }
        if (dataOff < 0) throw IllegalStateException("WAV 无 data 块")
        val n = dataLen / 2
        val out = FloatArray(n)
        for (i in 0 until n) {
            val s = buf.getShort(dataOff + i * 2).toInt()
            out[i] = s / 32768f
        }
        return out to rate
    }
}
