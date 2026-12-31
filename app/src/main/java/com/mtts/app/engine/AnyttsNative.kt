package com.mtts.app.engine

import com.mtts.app.util.MttsLog

/**
 * ★ anytts-zh 的 JNI 桥（对应 anytts-jni 编出的 libanytts_jni.so）。
 *
 * 上游 anytts-zh 是纯 C99 全局状态引擎（kt_init / kt_say），没有句柄：
 * 所以 Kotlin 侧统一用 [AnyttsNativeEngine] 里的单把锁串行调用。
 *
 * 权重（m_q4，3.82 MiB 静态 RAM）已编进 .so，无需下载模型。
 */
internal object AnyttsNative {
    private const val TAG = "AnyttsJni"

    @Volatile private var loaded = false
    @Volatile private var loadError: String? = null

    /** 幂等加载 libanytts_jni.so；返回是否可用。 */
    fun ensureLoaded(): Boolean {
        if (loaded) return true
        synchronized(this) {
            if (loaded) return true
            try {
                System.loadLibrary("anytts_jni")
                loaded = true
            } catch (t: Throwable) {
                loadError = t.message ?: t.javaClass.simpleName
                MttsLog.w(TAG, "loadLibrary(anytts_jni) failed: $loadError")
            }
        }
        return loaded
    }

    fun loadError(): String? = loadError

    /** 采样率（Hz），固定 24000。 */
    external fun nativeSampleRate(): Int

    /** 一次性解包权重表（~200ms），不调的话第一句会等这么久。 */
    external fun nativeInit()

    /** 合成一段文本 → PCM16 单声道 24kHz 小端字节数组。失败返回 null。 */
    external fun nativeSynthesize(text: String, speed: Float, seed: Int): ByteArray?

    /** 本线程最近一次失败的错误信息。 */
    external fun nativeLastError(): String?
}

/**
 * ★ 全局单例锁 + 初始化状态。
 *
 * 引擎是全局静态状态（kt_ram / g_dur_scale 等），必须串行；且 kt_set_speed 是全局变量，
 * 所以在锁内设置语速并合成，避免并发时串速。
 */
internal object AnyttsNativeEngine {
    private const val TAG = "AnyttsEng"

    /** 全局互斥：整个「设语速 + 合成」必须原子。 */
    val lock = Any()

    @Volatile private var inited = false

    /** 幂等初始化（kt_init）。返回是否可用。 */
    fun ensureInit(): Boolean {
        if (!AnyttsNative.ensureLoaded()) return false
        if (inited) return true
        synchronized(lock) {
            if (inited) return true
            val t0 = System.currentTimeMillis()
            AnyttsNative.nativeInit()
            inited = true
            MttsLog.d(TAG, "kt_init done in ${System.currentTimeMillis() - t0}ms")
        }
        return true
    }

    /** 在锁内合成；失败抛异常并带 native 错误信息。 */
    fun synth(text: String, speed: Float, seed: Int): ByteArray {
        if (!ensureInit()) {
            throw RuntimeException("anytts 原生库未就绪: ${AnyttsNative.loadError() ?: "unknown"}")
        }
        synchronized(lock) {
            val pcm = AnyttsNative.nativeSynthesize(text, speed, seed)
                ?: run {
                    val msg = runCatching { AnyttsNative.nativeLastError() }.getOrNull().orEmpty()
                    throw RuntimeException("anytts 合成失败: ${msg.ifBlank { "未知错误" }}")
                }
            if (pcm.isEmpty()) throw RuntimeException("anytts 合成未产出音频")
            return pcm
        }
    }
}
