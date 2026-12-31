package com.mtts.app.engine

import com.mtts.app.util.MttsLog
import java.io.File

/**
 * ★ zv-fix99：mili-tts 的 JNI 桥（对应 mili-jni 里的 libmili_jni.so）。
 *
 * 上游 chibi_tts_ffi 只导 C ABI，mili-jni 是它的 Java_com_mtts_app_engine_MiliNative_* 薄壳。
 * 这里所有方法是纯 native，不做业务逻辑；生命周期与缓存由 [MiliEngineNative] 管理。
 */
internal object MiliNative {
    private const val TAG = "MiliJni"

    @Volatile private var loaded = false
    @Volatile private var loadError: String? = null

    /** 幂等加载 libmili_jni.so；返回是否可用。 */
    fun ensureLoaded(): Boolean {
        if (loaded) return true
        synchronized(this) {
            if (loaded) return true
            try {
                System.loadLibrary("mili_jni")
                loaded = true
            } catch (t: Throwable) {
                loadError = t.message ?: t.javaClass.simpleName
                MttsLog.w(TAG, "loadLibrary(mili_jni) failed: $loadError")
            }
        }
        return loaded
    }

    fun loadError(): String? = loadError

    /**
     * 创建 zh-l1-1 引擎句柄。`yomiGgufPath` 为空串时不启用神经多音字（走纯规则前端）。
     * 返回 0 表示失败。
     */
    external fun nativeCreate(ttsGgufPath: String, yomiGgufPath: String): Long

    /**
     * 合成一段文本，返回 WAV（44 字节头 + PCM16 单声道）。失败返回 null。
     */
    external fun nativeSynthesize(
        handle: Long, text: String, voice: String,
        speed: Float, pitchShift: Float, seed: Int
    ): ByteArray?

    /** 支持的音色名（逗号分隔，如 "suqing,luchuan,linxi"）。 */
    external fun nativeVoices(handle: Long): String?

    /** 采样率（Hz），失败返回 0。 */
    external fun nativeSampleRate(handle: Long): Int

    /** 释放句柄。 */
    external fun nativeDestroy(handle: Long)

    /** 本线程最近一次失败的错误信息。 */
    external fun nativeLastError(): String?
}

/**
 * ★ zv-fix99：mili-tts 模型约定与引擎句柄缓存。
 *
 * 模型目录：`voice/mili` 下的 gguf（与其它引擎一致，走 VoicePackageManager.externalEngineDir）。
 * 一句合成只要 1 个 tts gguf + 可选 1 个 yomi gguf；句柄缓存按「两文件绝对路径」做 key，
 * 换音色/换模型自动销毁重建（模型只有 ~7MB，加载成本很低，但仍值得复用）。
 */
internal object MiliEngineNative {
    private const val TAG = "MiliEng"

    /** 三个内置声音的中文名/性别（mili-tts 官方 = suqing 女、linxi 女、luchuan 男） */
    val VOICE_META: Map<String, Pair<String, String>> = mapOf(
        "suqing" to ("苏晴" to "female"),
        "linxi" to ("林溪" to "female"),
        "luchuan" to ("陆川" to "male"),
    )

    @Volatile private var handle: Long = 0L
    @Volatile private var key: String = ""
    @Volatile private var sampleRate: Int = 24000

    /**
     * 为某个 tts gguf（+ 可选 yomi gguf）取引擎句柄。失败抛异常（带 native 错误信息）。
     */
    @Synchronized
    fun acquire(ttsGguf: File, yomiGguf: File?): Long {
        if (!MiliNative.ensureLoaded()) {
            throw RuntimeException("mili 原生库未就绪: ${MiliNative.loadError() ?: "unknown"}")
        }
        val k = "${ttsGguf.absolutePath}|${yomiGguf?.absolutePath ?: ""}"
        if (handle != 0L && key == k) return handle
        // 换模型：先释放旧句柄
        if (handle != 0L) {
            try { MiliNative.nativeDestroy(handle) } catch (_: Throwable) {}
            handle = 0L
            key = ""
        }
        val h = MiliNative.nativeCreate(ttsGguf.absolutePath, yomiGguf?.absolutePath ?: "")
        if (h == 0L) {
            val msg = runCatching { MiliNative.nativeLastError() }.getOrNull().orEmpty()
            throw RuntimeException("mili 引擎初始化失败: ${msg.ifBlank { "未知错误" }}")
        }
        handle = h
        key = k
        sampleRate = runCatching { MiliNative.nativeSampleRate(h) }.getOrDefault(24000).takeIf { it > 0 } ?: 24000
        MttsLog.d(TAG, "handle ready key=$k sampleRate=$sampleRate")
        return h
    }

    fun sampleRate(): Int = sampleRate

    /** 该句柄支持的音色名列表（空列表=读失败） */
    fun voicesOf(h: Long): List<String> =
        runCatching { MiliNative.nativeVoices(h).orEmpty() }
            .getOrDefault("")
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    @Synchronized
    fun release() {
        if (handle != 0L) {
            try { MiliNative.nativeDestroy(handle) } catch (_: Throwable) {}
            handle = 0L
            key = ""
            MttsLog.d(TAG, "handle released")
        }
    }
}