package com.mtts.app.util

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 文件日志（双通道，单写线程保序）。
 *
 * - 朗读日志 speech-yyyyMMdd.log：始终记录，只保留请求生命周期与 I/W/E，
 *   面向用户查看/分享，不混入引擎内部逐段调试细节。
 * - 完整日志 full-yyyyMMdd.log：仅在设置中开启后记录全部级别（含 V/D），
 *   面向测试与开发定位。关闭时不写，避免长期占用与隐私外泄。
 *
 * 两条通道由同一个队列、同一个写线程落盘，因此各自内部严格按产生顺序排列；
 * 旧实现三队列三线程分别 appendText，既重复写三份，又无法保证跨文件对照顺序。
 * 时间格式化改用线程安全的 DateTimeFormatter（旧 SimpleDateFormat 被多线程
 * 并发调用，本身就会产生错乱时间戳）。
 */
object FileLog {

    private data class Entry(
        val line: String,
        val toSpeech: Boolean,
        val toFull: Boolean,
        val epoch: Long,
        val flushLatch: CountDownLatch? = null
    )

    private const val MAX_FILE_BYTES = 8L * 1024 * 1024
    private const val RETENTION_DAYS = 7L
    private const val READ_TAIL_BYTES = 1024 * 1024

    private val queue = LinkedBlockingQueue<Entry>()
    private val writeLock = Any()

    @Volatile private var logDir: File? = null
    @Volatile private var workerStarted = false
    @Volatile private var epoch = 0L

    // 完整日志开关缓存：避免每行日志都查一次 SharedPreferences。
    @Volatile private var fullEnabledCache = false
    @Volatile private var fullCacheAtMs = 0L

    private val timeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    private val dateFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd")

    /** 初始化日志目录并启动写线程（应在 Application 首次使用时调用）。 */
    fun init(context: Context) {
        val dir = File(context.filesDir, "logs").apply { mkdirs() }
        synchronized(writeLock) {
            logDir = dir
            if (!workerStarted) {
                workerStarted = true
                thread(isDaemon = true, name = "mtts-filelog") { writeLoop() }
            }
        }
        fullEnabledCache = AppPrefs.isFullLogEnabled()
        fullCacheAtMs = System.currentTimeMillis()
        pruneOldLogs(dir)
        i("log-dir", dir.absolutePath)
    }

    private fun fullEnabled(): Boolean {
        val now = System.currentTimeMillis()
        if (now - fullCacheAtMs > 1_000L) {
            fullEnabledCache = AppPrefs.isFullLogEnabled()
            fullCacheAtMs = now
        }
        return fullEnabledCache
    }

    /**
     * 「完整日志」开关刚被用户改动时调用：立刻丢弃 1 秒缓存并重新读取，
     * 避免切换后 1 秒内产生的日志仍按旧值分流（丢行 / 多写行）。
     */
    fun invalidateFullLogCache() {
        fullCacheAtMs = 0L
        fullEnabledCache = AppPrefs.isFullLogEnabled()
    }

    private fun writeLoop() {
        val batch = ArrayList<Entry>(128)
        while (true) {
            try {
                batch.clear()
                batch.add(queue.take())
                queue.drainTo(batch, 127)

                val dir = logDir ?: continue
                val date = LocalDate.now().format(dateFmt)
                val speech = StringBuilder()
                val full = StringBuilder()
                val latches = ArrayList<CountDownLatch>()
                for (entry in batch) {
                    entry.flushLatch?.let { latches.add(it) }
                    if (entry.line.isEmpty() || entry.epoch != epoch) continue
                    if (entry.toSpeech) speech.append(entry.line).append('\n')
                    if (entry.toFull) full.append(entry.line).append('\n')
                }
                synchronized(writeLock) {
                    // clearAll 可能在组批期间发生；锁内再核对一次代际，
                    // 避免已清空的旧日志被迟到的批次写回来。
                    if (batch.any { it.epoch == epoch }) {
                        if (speech.isNotEmpty()) appendRotated(File(dir, "speech-$date.log"), speech.toString())
                        if (full.isNotEmpty()) appendRotated(File(dir, "full-$date.log"), full.toString())
                    }
                }
                latches.forEach { it.countDown() }
            } catch (_: InterruptedException) {
                break
            } catch (_: Throwable) {
                // 写失败不影响主流程；下一批继续尝试。
            }
        }
    }

    /** 单文件超过上限时滚动为 .1（只保留一份），防止日志无限增长。 */
    private fun appendRotated(file: File, text: String) {
        try {
            if (file.exists() && file.length() > MAX_FILE_BYTES) {
                val old = File(file.parentFile, file.name + ".1")
                if (old.exists()) old.delete()
                file.renameTo(old)
            }
            file.appendText(text)
        } catch (_: Throwable) {
        }
    }

    private fun pruneOldLogs(dir: File) {
        val cutoff = System.currentTimeMillis() - RETENTION_DAYS * 24 * 60 * 60 * 1000
        try {
            dir.listFiles { _, name -> name.endsWith(".log") || name.endsWith(".log.1") }
                ?.filter { it.lastModified() in 1 until cutoff }
                ?.forEach { it.delete() }
        } catch (_: Throwable) {
        }
    }

    fun v(sub: String, msg: String) { enqueue("V", sub, msg) }
    fun d(sub: String, msg: String) { enqueue("D", sub, msg) }
    fun i(sub: String, msg: String) { enqueue("I", sub, msg) }
    fun w(sub: String, msg: String) { enqueue("W", sub, msg) }
    fun e(sub: String, msg: String) { enqueue("E", sub, msg) }

    /** 公共写入口（供 MttsLog 等镜像到文件）。 */
    fun log(level: String, sub: String, msg: String) {
        enqueue(level.uppercase(), sub.removePrefix("mtts/"), msg)
    }

    private fun enqueue(level: String, sub: String, msg: String) {
        val line = "${LocalDateTime.now().format(timeFmt)} [$level] mtts/$sub: $msg"
        val speech = isSpeechLog(level, sub, msg)
        val full = fullEnabled()
        if (!speech && !full) return
        queue.offer(Entry(line, speech, full, epoch))
    }

    /**
     * 朗读日志过滤：保留能还原「读了什么、用什么音色、结果如何」的行。
     * I/W/E 全保留；D 只保留请求生命周期（分段/对话/BGM/启停），
     * 引擎内部合成细节只进完整日志。
     */
    private fun isSpeechLog(level: String, sub: String, msg: String): Boolean {
        if (level == "I" || level == "W" || level == "E") return true
        if (level != "D") return false
        return when (sub) {
            "Tts" -> msg.startsWith("REQ #") || msg.startsWith("STOP") ||
                msg.startsWith("bgm player") || msg == "onCreate" || msg == "onDestroy"
            "Dialog" -> msg.startsWith("line[")
            "Vm" -> msg.startsWith("bgm player")
            else -> false
        }
    }

    /** 等待此前已入队的日志落盘（分享/导出前调用）。 */
    fun flush(timeoutMs: Long = 2_000L) {
        if (!workerStarted) return
        val latch = CountDownLatch(1)
        queue.offer(Entry("", false, false, epoch, latch))
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun todayFile(context: Context, prefix: String): File {
        val dir = File(context.filesDir, "logs")
        return File(dir, "$prefix-${LocalDate.now().format(dateFmt)}.log")
    }

    /** 今天的朗读/完整日志文件（分享导出用，含完整内容而非界面尾部）。 */
    fun todayLogFile(context: Context, fullMode: Boolean): File =
        todayFile(context, if (fullMode) "full" else "speech")

    /** 只读文件尾部，避免日志变大后界面每 2 秒全量 readText 卡顿/OOM。 */
    private fun readTail(file: File, maxBytes: Int = READ_TAIL_BYTES): String {
        if (!file.exists() || file.length() == 0L) return ""
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val len = raf.length()
                val start = maxOf(0L, len - maxBytes)
                raf.seek(start)
                val buf = ByteArray((len - start).toInt())
                raf.readFully(buf)
                var text = String(buf, Charsets.UTF_8)
                if (start > 0) {
                    // 丢弃可能被截断的首行。
                    val nl = text.indexOf('\n')
                    if (nl >= 0) text = text.substring(nl + 1)
                }
                text
            }
        } catch (_: Throwable) {
            ""
        }
    }

    /** 读取今天的朗读日志尾部（界面展示）。 */
    fun readTodaySpeech(context: Context): String = readTail(todayFile(context, "speech"))

    /** 读取今天的完整日志尾部（界面展示，需先开启完整日志开关才有新内容）。 */
    fun readTodayFull(context: Context): String = readTail(todayFile(context, "full"))

    /**
     * 兼容旧 HTTP /logs 入口：完整日志开启且已有内容时返回完整日志，
     * 否则返回朗读日志。不再单独维护第三份 mtts-yyyyMMdd.log 副本。
     */
    fun readToday(context: Context): String {
        if (AppPrefs.isFullLogEnabled()) {
            val full = readTail(todayFile(context, "full"))
            if (full.isNotBlank()) return full
        }
        return readTodaySpeech(context)
    }

    /** 列出所有日志文件。 */
    fun listFiles(context: Context): List<File> {
        val dir = File(context.filesDir, "logs")
        return dir.listFiles { _, name -> name.endsWith(".log") }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
    }

    /** 清空全部日志文件，并作废队列中尚未落盘的旧批次。 */
    fun clearAll(context: Context) {
        synchronized(writeLock) {
            epoch++
            queue.clear()
            val dir = File(context.filesDir, "logs")
            dir.listFiles { _, name -> name.endsWith(".log") || name.endsWith(".log.1") }
                ?.forEach { it.delete() }
        }
    }

    /**
     * 抓取 logcat 中 mtts / 搜狗原生相关日志。只返回文本，不再回写日志文件，
     * 避免抓取结果污染朗读/完整两条通道的对照关系。
     */
    fun captureLogcat(context: Context, filter: String = "mtts|JNI|com_log|sogou|sgtts|ClientProxy|module"): String {
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "time"))
            val all = proc.inputStream.bufferedReader().use { it.readText() }
            all.lines().filter {
                it.contains("mtts", true) || it.contains("sogou", true) ||
                    it.contains("sgtts", true) || it.contains("com_log", true) ||
                    it.contains("JNI", true) || it.contains("ClientProxy", true) ||
                    it.contains("module", true)
            }.joinToString("\n").takeLast(20000)
        } catch (t: Throwable) {
            "logcat capture failed: ${t.message}"
        }
    }
}
