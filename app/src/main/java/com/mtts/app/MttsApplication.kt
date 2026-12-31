package com.mtts.app

import android.app.Application
import com.mtts.app.engine.CloneVoiceStore
import com.mtts.app.engine.EngineRegistry
import com.mtts.app.engine.VoicePackageManager
import com.mtts.app.server.LocalHttpServer
import com.mtts.app.util.AppPrefs
import com.mtts.app.util.CrashLogger
import com.mtts.app.util.FileLog
import com.mtts.app.util.MttsLog

class MttsApplication : Application() {

    companion object {
        @Volatile
        private var instance: MttsApplication? = null
        /** 返回 App 上下文（供日志/资源读取） */
        @JvmStatic
        fun ctx(): MttsApplication? = instance
        /** 返回 App 的 native 库目录（供搜狗等 SDK 定位 .so 路径） */
        @JvmStatic
        fun nativeLibDir(): String =
            instance?.applicationInfo?.nativeLibraryDir ?: "/data/app/com.mtts.app/lib/arm64"
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // 初始化日志系统（logcat + 文件 + 崩溃捕获）
        FileLog.init(this)
        CrashLogger.install(this)
        // 让全部 MttsLog 同步镜像到文件（供 HTTP /logs 读取）
        MttsLog.attachFileSink { level, sub, msg -> FileLog.log(level, sub, msg) }
        MttsLog.d("App", "mtts application start")

        // 初始化语音包资源管理器
        VoicePackageManager.init(this)
        // ★ 注入 context：ZipVoiceEngine 合并内置英文词条时要读 assets/zipvoice/en_lexicon.txt
        com.mtts.app.engine.ZipVoiceEngine.appCtx = applicationContext
        // 将 assets 内置语音包解压到 Android/data 私有目录（后台线程，避免阻塞主线程导致 ANR）
        Thread {
            VoicePackageManager.unpackAssets(this)
            // 内置示例音效（雨/雷/脚步/狗叫/敲门）：解压到私有目录并注册，只补缺
            try { AppPrefs.ensureBuiltinSfxImported() } catch (t: Throwable) {
                MttsLog.w("App", "builtin sfx import failed: ${t.message}")
            }
            // ★ zv-fix98k：反向屏蔽词增量迁移（新增条目补进老用户清单）
            try { AppPrefs.migrateSfxBlockedWordsAdditions() } catch (t: Throwable) {
                MttsLog.w("App", "blocked words migrate failed: ${t.message}")
            }
            MttsLog.d("App", "voice assets unpacked")
        }.apply {
            name = "voice-unpack"
            isDaemon = true
        }.start()

        // ★ zv-fix89：BGM 转码缓存预热。磁盘缓存命中 → 毫秒级（mmap + 页预热）；
        //   未命中 → 一次性全量解码 + 转码落盘（之后永久复用）。放 App 启动后台线程，
        //   第一个 TTS 请求到来时 BGM 源已就绪，首句即可混入背景音。
        if (com.mtts.app.util.AppPrefs.isBgmEnabled()) {
            Thread {
                try {
                    val p = com.mtts.app.util.AppPrefs.getBgmPath()
                    if (p.isNotBlank()) {
                        com.mtts.app.util.SoundEffectManager.warmupBgm(this, p)
                    }
                } catch (t: Throwable) {
                    MttsLog.w("App", "bgm preload failed: ${t.message}")
                }
            }.apply { name = "bgm-preload"; isDaemon = true }.start()
        }

        // 预注册引擎
        EngineRegistry.init()
        MttsLog.d("App", "engines registered: ${EngineRegistry.availableCodes()}")

        // 离线大模型预热：ZipVoice 三个 onnx 合计约 180MB，加载 + 图优化要 1.8 秒。
        // 不在启动时做的话，用户第一句播报会明显卡顿。放到后台线程，不阻塞冷启动。
        // 用户可以关掉（低内存设备 / 嫌启动慢），关掉后首句会慢约 1.8 秒。
        if (com.mtts.app.util.AppPrefs.isZipVoiceWarmupEnabled()) {
            Thread {
                try {
                    EngineRegistry.all()
                        .firstOrNull { it.code == "zipvoice" }
                        ?.warmUpAsync()
                } catch (t: Throwable) {
                    MttsLog.w("App", "zipvoice warmup trigger failed: ${t.message}")
                }
            }.apply { name = "engine-warmup"; isDaemon = true }.start()
        } else {
            MttsLog.d("App", "zipvoice warmup disabled by user")
        }

        // 首次启动播种官方示例克隆音色（assets/clone_seed，约 1MB），
        // 后台做不阻塞冷启动；失败静默忽略，不影响正常使用。
        Thread {
            try { CloneVoiceStore.seedBuiltinVoices(this) }
            catch (t: Throwable) { MttsLog.w("App", "seed voices failed: ${t.message}") }
        }.apply { name = "clone-seed"; isDaemon = true }.start()
        // 后台预热 jieba 分词器（对话功能角色识别用）：词典 ~2MB，首次加载慢。
        // 必须在非主线程做，否则用户点「自动识别角色」时首次加载会卡死主线程导致 ANR。
        //
        // ★★ 必须用后台优先级的独立线程，且延后启动。
        //   实测这个预热要抢 8~18 秒 CPU，而 ZipVoice 合成正好吃满 6 个线程，
        //   两者撞在一起时 RTF 会从 0.75 飙到 6.92（差近 10 倍），
        //   听感就是「播放时合成跟不上、断断续续」。
        //   给它 THREAD_PRIORITY_BACKGROUND（-10）并推迟到首次播放大概率已开始的时刻之后，
        //   让它只在真正空闲的核上空转，绝不和 TTS 抢。
        Thread {
            try {
                // 延后 25 秒：避开冷启动后的首次试听/朗读窗口
                Thread.sleep(25_000)
                android.os.Process.setThreadPriority(
                    android.os.Process.THREAD_PRIORITY_BACKGROUND
                )
                val t0 = System.currentTimeMillis()
                com.mtts.app.util.JiebaNameExtractor.warmUp()
                MttsLog.d("App", "jieba warmed up in ${System.currentTimeMillis() - t0}ms")
            } catch (t: Throwable) {
                MttsLog.w("App", "jieba warmup skipped: ${t.message}")
            }
        }.apply {
            name = "jieba-warmup"
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }.start()

        // ★ NER 人名识别模型：不预热（省 12.6MB 常驻内存），只绑定 context，
        //   首次朗读/「自动识别角色」时由 NerOnnx.persons() 懒加载，空闲 2 分钟自动释放。
        //   失败不致命——说话人识别自动回退到 统计发现 + 称谓锚定（纯规则方案）。
        try {
            com.mtts.app.util.NerOnnx.attach(this)
            MttsLog.d("App", "ner attached (lazy, no preload)")
        } catch (t: Throwable) {
            MttsLog.w("App", "ner attach failed: ${t.message}")
        }

        // 后台预热 sherpa-onnx 引擎（若已导入模型）：52MB onnx 首次加载 + session 初始化耗时
        // 5~15s，必须提前到启动时，否则用户第一次点合成会卡很久。
        // 受设置开关控制（sherpa_warmup_enabled，默认开；关掉则首次合成时才加载）。
        Thread {
            try {
                if (!com.mtts.app.util.AppPrefs.isSherpaWarmupEnabled()) {
                    MttsLog.d("App", "sherpa warmup disabled by settings, skip")
                    return@Thread
                }
                val eng = EngineRegistry.get("sherpa") as? com.mtts.app.engine.SherpaOnnxEngine
                if (eng != null) {
                    val t0 = System.currentTimeMillis()
                    eng.warmUp()
                    MttsLog.d("App", "sherpa warmed up in ${System.currentTimeMillis() - t0}ms")
                } else {
                    MttsLog.d("App", "sherpa engine not registered, skip warmup")
                }
            } catch (t: Throwable) {
                MttsLog.w("App", "sherpa warmup failed: ${t.message}")
            }
        }.apply {
            name = "sherpa-warmup"
            isDaemon = true
        }.start()

        // ★ zv-fix99：后台预热 mili-tts（GGUF ~7MB，第一次要读盘+建 tokenizer；加载很快但仍提前）
        Thread {
            try {
                val eng = EngineRegistry.get("mili")
                if (eng != null && eng.status == com.mtts.app.engine.EngineStatus.READY) {
                    val t0 = System.currentTimeMillis()
                    eng.warmUpAsync()
                    MttsLog.d("App", "mili warmup triggered (${System.currentTimeMillis() - t0}ms)")
                } else {
                    MttsLog.d("App", "mili engine not ready, skip warmup")
                }
            } catch (t: Throwable) {
                MttsLog.w("App", "mili warmup failed: ${t.message}")
            }
        }.apply {
            name = "mili-warmup"
            isDaemon = true
        }.start()

        // 启动本地 HTTP 调试网关（调用本地引擎）
        // 端口由设置里的 http_port 控制（默认 8080）；若被占用会自动回退。注意 PC 侧 debug_server 占用 8000，切勿与它冲突。
        // 受设置里的 HTTP 开关控制：关闭则不启动网关。
        if (com.mtts.app.util.AppPrefs.isHttpEnabled()) {
            LocalHttpServer.start(com.mtts.app.util.AppPrefs.httpPort())
        } else {
            LocalHttpServer.stop()
        }
        MttsLog.i("App", "local http server port=${LocalHttpServer.actualPort}")
        // 启动保活前台服务（常驻进程 + 网关自愈），保证后台可用性。
        // 受退出开关控制：用户在设置里点「退出」后置 keepAlive=false，则不再常驻。
        if (com.mtts.app.util.AppPrefs.isKeepAliveEnabled()) {
            com.mtts.app.service.KeepAliveService.start(this)
        }
    }

    // ★ 内存压力时清理音效/BGM 解码缓存（避免后台缓存 PCM 占内存）
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_BACKGROUND) {
            com.mtts.app.util.SoundEffectManager.clearCache()
            MttsLog.d("App", "onTrimMemory level=$level → sfx/bgm cache cleared")
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        com.mtts.app.util.SoundEffectManager.clearCache()
        MttsLog.d("App", "onLowMemory → sfx/bgm cache cleared")
    }
}