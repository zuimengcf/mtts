package com.mtts.app.server

import com.mtts.app.engine.EngineRegistry
import com.mtts.app.engine.TtsEngine
import com.mtts.app.engine.Voice
import com.mtts.app.util.FileLog
import com.mtts.app.util.MttsLog
import kotlinx.coroutines.runBlocking
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * 本地 HTTP 调试网关 —— 在安卓 App 内启动，暴露 HTTP 接口调用本地引擎。
 *
 * 通过 http://<手机IP>:<port>/api/v1/... 可调用 app 内的在线/规则/离线(JNI)引擎。
 * 使用 ServerSocket + 极简 HTTP 解析（Android 无 com.sun.net.httpserver）。
 *
 * 接口：
 *   GET /health                            健康检查
 *   GET /api/v1/status                     引擎状态
 *   GET /api/v1/engines                    引擎列表
 *   GET /api/v1/voices?engine=<code>       语音列表
 *   GET /api/v1/synthesize?engine=<code>&text=..&voice=..  合成（返回音频字节）
 *   GET /api/v1/detect?text=..             角色识别：粘贴小说文本，返回说话人列表（人名+命中规则+性别+出现次数，按次数降序）
 *   GET /api/v1/synthesize_dialog?text=..  对话合成（模拟外部 TTS 请求）：整段小说文本走对话识别→分说话人/旁白逐段合成→拼接返回音频
 *   GET /api/v1/logs                       读取日志
 */
object LocalHttpServer {

    /** 认证令牌：从设置读取（AppPrefs），不再硬编码 */
    private val token: String get() = com.mtts.app.util.AppPrefs.httpToken()
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var running = false
    @Volatile private var acceptor: Thread? = null

    /** 实际生效端口 */
    @Volatile var actualPort: Int = 0
        private set

    /**
     * 启动 HTTP 服务（监听 0.0.0.0）。
     * 若首选端口被占用（如 PC 侧 debug_server 占用了 8000），自动回退到下一个可用端口。
     */
    fun start(port: Int = 8080) {
        if (running) return
        var ss: ServerSocket? = null
        var boundPort = 0
        // 最多尝试 20 个端口，保证总能绑上一个
        for (p in port until port + 20) {
            try {
                ss = ServerSocket(p)
                boundPort = p
                break
            } catch (_: Exception) {
                MttsLog.w("HttpServer", "port $p busy, try next")
            }
        }
        if (ss == null) {
            MttsLog.e("HttpServer", "start failed: no free port in [$port, ${port + 20})")
            running = false
            return
        }
        try {
            serverSocket = ss
            actualPort = boundPort
            running = true
            val t = Thread {
                while (running) {
                    try {
                        val client = ss.accept()
                        Thread { handle(client) }.start()
                    } catch (_: Exception) {
                        break
                    }
                }
            }
            t.name = "mtts-http-accept"
            t.isDaemon = true
            t.start()
            acceptor = t
            MttsLog.i("HttpServer", "listening on :$port")
        } catch (e: Exception) {
            MttsLog.e("HttpServer", "start failed", e)
            running = false
        }
    }

    /** 停止服务 */
    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        MttsLog.i("HttpServer", "stopped")
    }

    val isRunning: Boolean get() = running

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 15000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
            // 读取请求行
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            var target = parts[1]
            // 走 HTTP 代理时请求行会是绝对 URI（GET http://host:port/path），这里剥掉协议与主机
            if (target.startsWith("http://", true) || target.startsWith("https://", true)) {
                val schemeEnd = target.indexOf("://") + 3
                val slash = target.indexOf('/', schemeEnd)
                target = if (slash >= 0) target.substring(slash) else "/"
            }

            // 解析 path 和 query
            val qIdx = target.indexOf('?')
            var path = if (qIdx >= 0) target.substring(0, qIdx) else target
            val query = if (qIdx >= 0) target.substring(qIdx + 1) else ""
            val params = parseQuery(query)
            // 容忍末尾多余斜杠：/api/v1/voices/ 与 /api/v1/voices 等价
            if (path.length > 1 && path.endsWith("/")) path = path.trimEnd('/')

            // 读请求头：header 名不区分大小写（HTTP/2 与多数客户端会小写化），
            // 同时接受 X-Auth-Token 和 Authorization: Bearer <token> 两种写法。
            var tokenOk = false
            var bearer = ""
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val sep = line.indexOf(':')
                if (sep <= 0) continue
                val hName = line.substring(0, sep).trim().lowercase()
                val hVal = line.substring(sep + 1).trim()
                when (hName) {
                    "x-auth-token" -> if (hVal == token) tokenOk = true
                    "authorization" -> bearer = hVal
                }
            }
            if (!tokenOk) {
                val b = bearer.removePrefix("Bearer ").removePrefix("bearer ").trim()
                if (b.isNotEmpty() && b == token) tokenOk = true
            }

            // CORS 预检：不校验令牌，直接放行，否则浏览器端一律被拦
            if (method == "OPTIONS") { sendNoContent(socket); return }

            if (method != "GET") { sendJson(socket, 405, mapOf("error" to "仅支持 GET")); return }
            if (path != "/health" && !tokenOk) {
                sendJson(socket, 401, mapOf(
                    "error" to "未授权：缺少或错误的令牌",
                    "hint" to "请求头填 X-Auth-Token: <令牌>，或 Authorization: Bearer <令牌>；令牌见 App 设置 → HTTP 网关"
                ))
                return
            }

            when {
                path == "/health" ->
                    sendJson(socket, 200, mapOf(
                        "ok" to true,
                        "port" to actualPort,
                        "version" to 1,
                        "auth" to "X-Auth-Token",
                        "engines" to EngineRegistry.all().map { it.code }
                    ))

                path == "/api/v1/status" ->
                    sendJson(socket, 200, apiStatus())

                path == "/api/v1/engines" ->
                    sendJson(socket, 200, apiEngines())

                path == "/api/v1/voices" -> {
                    val engine = (params["engine"] ?: params["code"] ?: "").trim()
                    // 不传 engine 就汇总全部引擎，避免外部客户端猜不到 code 时“拿不到音色”
                    if (engine.isEmpty()) sendJson(socket, 200, apiAllVoices())
                    else sendJson(socket, 200, apiVoices(engine))
                }

                path == "/api/v1/synthesize" -> {
                    val engine = params["engine"] ?: ""
                    val text = params["text"] ?: ""
                    if (engine.isBlank() || text.isBlank()) {
                        sendJson(socket, 400, mapOf("error" to "缺少 engine/text 参数")); return
                    }
                    // ★ 请求入口日志（I 级，朗读日志/完整日志均可见）：含全文，不截断
                    MttsLog.i("HttpServer", "HTTP synthesize [$engine] voice=${params["voice"].orEmpty().ifBlank { "auto" }} " +
                        "speed=${params["speed"] ?: "1.0"} volume=${params["volume"] ?: "1.0"} pitch=${params["pitch"] ?: "0.0"} text=${MttsLog.full(text)}")
                    synthesize(socket, engine, text, params["voice"].orEmpty(),
                        params["speed"]?.toFloatOrNull() ?: 1.0f,
                        params["volume"]?.toFloatOrNull() ?: 1.0f,
                        params["pitch"]?.toFloatOrNull() ?: 0.0f)
                }

                path == "/api/v1/detect" -> {
                    val text = params["text"] ?: ""
                    if (text.isBlank()) { sendJson(socket, 400, mapOf("error" to "缺少 text 参数")); return }
                    val roles = com.mtts.app.util.DialogFeature.autoDetectCharacters(text)
                    sendJson(socket, 200, mapOf(
                        "ok" to true,
                        "count" to roles.size,
                        "roles" to roles.map {
                            mapOf("name" to it.name, "rule" to it.rule, "gender" to it.gender, "count" to it.count)
                        }
                    ))
                }

                path == "/api/v1/synthesize_dialog" -> {
                    val text = params["text"] ?: ""
                    if (text.isBlank()) { sendJson(socket, 400, mapOf("error" to "缺少 text 参数")); return }
                    synthesizeDialog(socket, text,
                        params["speed"]?.toFloatOrNull() ?: 1.0f,
                        params["volume"]?.toFloatOrNull() ?: 1.0f,
                        params["pitch"]?.toFloatOrNull() ?: 0.0f)
                }

                path == "/api/v1/logs" -> apiLogs(socket, params)

                else ->
                    sendJson(socket, 404, mapOf("error" to "未知路径 $path"))
            }
        } catch (e: Exception) {
            try { sendJson(socket, 500, mapOf("error" to "服务异常: ${e.message}")) } catch (_: Exception) {}
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun synthesize(
        socket: Socket, engine: String, text: String, voice: String,
        speed: Float, volume: Float, pitch: Float
    ) {
        val eng = EngineRegistry.get(engine)
        if (eng == null) { sendJson(socket, 404, mapOf("error" to "引擎 $engine 不存在")); return }
        try {
            val audio = runBlocking {
                val voices = eng.listVoices()
                // voice 参数容错：优先 shortName（clone::cv_xxx），其次按显示名、
                // 再其次按 shortName 的 “::” 尾段匹配，避免用户填展示名时 500。
                val v = when {
                    voice.isBlank() -> voices.firstOrNull()?.shortName.orEmpty()
                    voices.any { it.shortName == voice } -> voice
                    else -> voices.firstOrNull { it.name == voice }?.shortName
                        ?: voices.firstOrNull { it.shortName.substringAfter("::", "") == voice }?.shortName
                        ?: voice
                }
                // ★ 剥离停顿/音量/音调标记，避免标记被引擎当普通文字朗读（与 TtsService 一致）
                val clean = com.mtts.app.util.TextPreprocessor.stripAllMarkers(text)
                val pcm = eng.synthesize(clean, v, speed, volume, pitch)
                val sourceRate = sourceSampleRate(eng, voices, v)
                com.mtts.app.util.PcmResampler.resample16BitMono(pcm, sourceRate, OUTPUT_SAMPLE_RATE)
            }
            if (audio.isEmpty()) { sendJson(socket, 500, mapOf("error" to "合成结果为空")); return }
            val wav = pcmToWav(audio, OUTPUT_SAMPLE_RATE)
            val header = ("HTTP/1.1 200 OK\r\n" +
                "Content-Type: audio/wav\r\n" +
                "Content-Length: ${wav.size}\r\n" +
                "Cache-Control: no-store\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Headers: X-Auth-Token, Authorization, Content-Type\r\n" +
                "Access-Control-Allow-Methods: GET, OPTIONS\r\n" +
                "Connection: close\r\n\r\n").toByteArray(StandardCharsets.UTF_8)
            val out: OutputStream = socket.getOutputStream()
            out.write(header)
            out.write(wav)
            out.flush()
        } catch (e: Exception) {
            MttsLog.e("HttpServer", "synthesize failed [$engine]", e)
            sendJson(socket, 500, mapOf("error" to "合成失败: ${e.message}"))
        }
    }
    /**
     * 对话合成（模拟外部 TTS 请求）：
     * 整段小说文本 → DialogFeature.process 识别说话人/旁白分段 → 逐段合成 → 拼接为完整音频返回。
     * 与 TtsService 的对话朗读链路一致。
     */
    private fun synthesizeDialog(
        socket: Socket, text: String,
        speed: Float, volume: Float, pitch: Float
    ) {
        try {
            val segs = com.mtts.app.util.DialogFeature.process(text, { ec ->
                runBlocking { EngineRegistry.get(ec)?.listVoices() ?: emptyList() }
            }, defaultEngine(), defaultVoice())
            // DialogFeature 未启用时，外层请求参数只在下面合成调用处应用一次。
            // 回退段必须保持中性，否则 speed/volume/pitch 会被重复乘/加。
            val segments = segs ?: listOf(com.mtts.app.util.DialogSeg(text, true, "", defaultEngine(), defaultVoice()))
            val out = ByteArrayOutputStream()
            val segMeta = ArrayList<Map<String, Any>>()
            for (seg in segments) {
                if (seg.text.isBlank()) continue
                val eng = EngineRegistry.get(seg.engineCode) ?: continue
                val clean = com.mtts.app.util.TextPreprocessor.stripAllMarkers(seg.text)
                if (clean.isBlank()) continue
                val voices = runBlocking { eng.listVoices() }
                val segVoice = seg.voice.ifBlank { voices.firstOrNull()?.shortName.orEmpty() }
                val audio = runBlocking {
                    val pcm = eng.synthesize(clean, segVoice,
                        (speed * seg.speed).coerceIn(0.25f, 4f),
                        (volume * seg.volume).coerceIn(0f, 2f),
                        (pitch + seg.pitch).coerceIn(-1f, 1f))
                    val sourceRate = sourceSampleRate(eng, voices, segVoice)
                    com.mtts.app.util.PcmResampler.resample16BitMono(pcm, sourceRate, OUTPUT_SAMPLE_RATE)
                }
                if (audio.isNotEmpty()) {
                    out.write(audio)
                    segMeta.add(mapOf(
                        "speaker" to (seg.speaker.ifBlank { if (seg.isSpeech) "对白" else "旁白" }),
                        "engine" to eng.code, "voice" to segVoice,
                        "text" to MttsLog.full(clean), "bytes" to audio.size))
                }
            }
            if (out.size() == 0) { sendJson(socket, 500, mapOf("error" to "合成结果为空")); return }
            val body = pcmToWav(out.toByteArray(), OUTPUT_SAMPLE_RATE)
            val header = ("HTTP/1.1 200 OK\r\n" +
                "Content-Type: audio/wav\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "X-Dialog-Segments: ${segMeta.size}\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n").toByteArray(StandardCharsets.UTF_8)
            val o = socket.getOutputStream()
            o.write(header)
            o.write(body)
            o.flush()
        } catch (e: Exception) {
            MttsLog.e("HttpServer", "synthesizeDialog failed", e)
            sendJson(socket, 500, mapOf("error" to "对话合成失败: ${e.message}"))
        }
    }
    private const val OUTPUT_SAMPLE_RATE = 24000

    /**
     * 引擎 PCM 的真实输入采样率约定，与 TtsService.engineSampleRate 对齐。
     * 微软和 sherpa 的合成层已经统一输出 24 kHz，不能被音色配置中的原始
     * sampleRate 覆盖；搜狗固定输出 16 kHz。其它引擎优先匹配当前音色，
     * 避免同一引擎内的 16 kHz / 24 kHz 音色互相混淆。
     */
    private fun sourceSampleRate(engine: TtsEngine?, voices: List<Voice>, voice: String): Int {
        if (engine == null) return OUTPUT_SAMPLE_RATE
        val selectedRate = voices.firstOrNull { it.shortName == voice }?.sampleRate?.takeIf { it > 0 }
        return when (engine.code.lowercase()) {
            "sougou" -> 16000
            "microsoft", "sherpa" -> OUTPUT_SAMPLE_RATE
            "mili" -> OUTPUT_SAMPLE_RATE   // ★ zv-fix99：mili 固定 24kHz
            "anytts" -> OUTPUT_SAMPLE_RATE // ★ anytts 固定 24kHz
            "bdetts" -> selectedRate ?: 16000
            else -> selectedRate ?: voices.firstOrNull()?.sampleRate?.takeIf { it > 0 } ?: OUTPUT_SAMPLE_RATE
        }
    }

    /** 将 16-bit little-endian mono PCM 包装为标准 PCM WAV。 */
    private fun pcmToWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        // 16-bit PCM 必须按完整 sample 对齐；同时钳制无效采样率，避免生成非法 WAV。
        val dataSize = pcm.size and -2
        val safeRate = sampleRate.takeIf { it > 0 } ?: OUTPUT_SAMPLE_RATE
        val wav = ByteArrayOutputStream(44 + dataSize)
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(StandardCharsets.US_ASCII))
        header.putInt(36 + dataSize)
        header.put("WAVE".toByteArray(StandardCharsets.US_ASCII))
        header.put("fmt ".toByteArray(StandardCharsets.US_ASCII))
        header.putInt(16)
        header.putShort(1.toShort())
        header.putShort(1.toShort())
        header.putInt(safeRate)
        header.putInt(safeRate * 2)
        header.putShort(2.toShort())
        header.putShort(16.toShort())
        header.put("data".toByteArray(StandardCharsets.US_ASCII))
        header.putInt(dataSize)
        wav.write(header.array())
        if (dataSize > 0) wav.write(pcm, 0, dataSize)
        return wav.toByteArray()
    }

    /** 当前默认引擎（与 TtsService 一致：上次选择的引擎或 microsoft 兜底） */
    private fun defaultEngine(): String =
        com.mtts.app.util.AppPrefs.getSelectedEngine()?.takeIf {
            EngineRegistry.get(it) != null
        } ?: "microsoft"

    /** 当前默认音色（该引擎上次选择的发言人，空则由引擎自动挑） */
    private fun defaultVoice(): String =
        com.mtts.app.util.AppPrefs.getSelectedVoice(defaultEngine()).orEmpty()

    private fun apiLogs(socket: Socket, params: Map<String, String>) {
        val ctx = com.mtts.app.MttsApplication.ctx()
        if (ctx == null) { sendJson(socket, 500, mapOf("error" to "app context 未就绪")); return }
        try {
            val source = params["tab"] ?: "file"
            val n = params["n"]?.toIntOrNull() ?: 2000
            val level = params["level"] ?: "all"   // all / error / warn / info / debug
            val raw: String = when (source) {
                "speech" -> FileLog.readTodaySpeech(ctx)
                "full" -> FileLog.readTodayFull(ctx)
                "logcat" -> FileLog.captureLogcat(ctx)
                "logcat-raw" -> {
                    val p = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "time"))
                    p.inputStream.bufferedReader().use { it.readText() }
                }
                else -> FileLog.readToday(ctx)
            }
            // 按级别过滤
            var text = raw
            if (level != "all" && source != "logcat") {
                val re = when (level) {
                    "error" -> "\n.*\\[E\\].*"
                    "warn" -> "\n.*\\[[EW]\\].*"
                    "info" -> "\n.*\\[[EWI]\\].*"
                    "debug" -> "\n.*\\[[EWID]\\].*"
                    else -> ""
                }
                if (re.isNotEmpty()) text = raw.replace(Regex(dropFirstNewline(re)), "\n")
            }
            // 取尾部 n 行
            val lines = text.split("\n")
            val tail = if (text.contains("mtts/")) lines else lines
            val body = if (tail.size > n) tail.takeLast(n).joinToString("\n") else text
            sendJson(socket, 200, mapOf(
                "ok" to true,
                "source" to source,
                "level" to level,
                "lines" to (if (source == "logcat") lines.size else tail.size),
                "bytes" to text.length,
                "log" to body
            ))
        } catch (e: Exception) {
            sendJson(socket, 500, mapOf("error" to "日志读取失败: ${e.message}"))
        }
    }
    private fun dropFirstNewline(s: String) = s.removePrefix("\n")

    private fun apiStatus(): Map<String, Any> =
        mapOf("engines" to EngineRegistry.all().map {
            mapOf("code" to it.code, "name" to it.name, "status" to it.status.label)
        })

    private fun apiEngines(): Map<String, Any> =
        mapOf("engines" to EngineRegistry.all().map {
            mapOf("code" to it.code, "name" to it.name, "status" to it.status.label,
                  "category" to it.category.name)
        })

    private fun voiceItems(eng: TtsEngine): List<Map<String, Any>> =
        runBlocking { runCatching { eng.listVoices() }.getOrDefault(emptyList()) }.map {
            mapOf("shortName" to it.shortName, "name" to it.name, "locale" to it.locale)
        }

    private fun apiVoices(engine: String): Map<String, Any> {
        // 引擎 code 不区分大小写，ZipVoice / zipvoice 都能命中
        val code = engine.trim().lowercase()
        val eng = EngineRegistry.get(code)
        if (eng == null) return mapOf(
            "error" to "引擎 $engine 不存在",
            "available" to EngineRegistry.all().map { it.code }
        )
        val voices = voiceItems(eng)
        val out = LinkedHashMap<String, Any>()
        out["engine"] = code
        out["kind"] = eng.category.name
        out["count"] = voices.size
        out["voices"] = voices
        if (voices.isEmpty()) {
            out["hint"] = when (code) {
                "sherpa" -> "voice/$code 下没有含 .onnx 的模型目录，先到 设置 → Sherpa 模型下载 装一个"
                "mili" -> "voice/$code 下没有 mili-tts-zh-*.gguf，先到 设置 → mili 模型下载 装一个"
                else -> "引擎 $code 当前没有可用音色"
            }
        }
        return out
    }

    /** 不传 engine 时的汇总视图：一次拿到所有引擎的音色，客户端不用先猜 code */
    private fun apiAllVoices(): Map<String, Any> {
        val per = LinkedHashMap<String, Any>()
        var total = 0
        for (eng in EngineRegistry.all()) {
            val items = voiceItems(eng)
            total += items.size
            per[eng.code] = mapOf(
                "name" to eng.name,
                "count" to items.size,
                "voices" to items
            )
        }
        return mapOf("total" to total, "engines" to per)
    }

    private fun parseQuery(query: String): Map<String, String> {
        val map = HashMap<String, String>()
        if (query.isBlank()) return map
        query.split("&").forEach {
            val kv = it.split("=", limit = 2)
            if (kv.size == 2) map[kv[0]] = URLDecoder.decode(kv[1], "UTF-8")
        }
        return map
    }

    /** CORS 预检响应：无 body，只回跨域许可头 */
    private fun sendNoContent(socket: Socket) {
        val header = ("HTTP/1.1 204 No Content\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Methods: GET, OPTIONS\r\n" +
            "Access-Control-Allow-Headers: X-Auth-Token, Authorization, Content-Type\r\n" +
            "Access-Control-Max-Age: 600\r\n" +
            "Content-Length: 0\r\n" +
            "Connection: close\r\n\r\n").toByteArray(StandardCharsets.UTF_8)
        val out: OutputStream = socket.getOutputStream()
        out.write(header)
        out.flush()
    }

    private fun sendJson(socket: Socket, code: Int, obj: Any) {
        val body = com.google.gson.Gson().toJson(obj).toByteArray(StandardCharsets.UTF_8)
        val reason = when (code) {
            200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"
            404 -> "Not Found"; 405 -> "Method Not Allowed"; 500 -> "Internal Server Error"
            else -> "OK"
        }
        val header = ("HTTP/1.1 $code $reason\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Headers: X-Auth-Token, Authorization, Content-Type\r\n" +
            "Access-Control-Allow-Methods: GET, OPTIONS\r\n" +
            "Connection: close\r\n\r\n").toByteArray(StandardCharsets.UTF_8)
        val out: OutputStream = socket.getOutputStream()
        out.write(header)
        out.write(body)
        out.flush()
    }
}
