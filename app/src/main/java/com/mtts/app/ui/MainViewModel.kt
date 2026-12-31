package com.mtts.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import com.mtts.app.MttsApplication
import com.mtts.app.R
import com.mtts.app.engine.AudioEvent
import com.mtts.app.engine.EngineCategory
import com.mtts.app.engine.EngineRegistry
import com.mtts.app.engine.TtsEngine
import com.mtts.app.engine.Voice
import com.mtts.app.util.AppPrefs
import com.mtts.app.engine.Prefetcher
import com.mtts.app.engine.SynthResult
import com.mtts.app.util.MttsLog
import com.mtts.app.util.PcmResampler
import com.mtts.app.util.TextPreprocessor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** UI 状态 */
data class EngineUiState(
    val currentEngine: TtsEngine? = null,
    val voices: List<Voice> = emptyList(),
    val loading: Boolean = false,
    val synthesizing: Boolean = false,
    val text: String = "",
    val selectedVoice: String = "",
    val audioBytes: ByteArray? = null,
    val audioReady: Boolean = false,
    val playing: Boolean = false,
    val error: String? = null,
    val bottomTab: BottomTab = BottomTab.TTS,
    val settingsDetail: SettingsItem? = null,
    val preprocessPage: PreprocessSubPage? = null,   // 文本预处理内部二级页（null=预处理主页）
    val dialogFeaturePage: DialogFeaturePage? = null  // 对话功能内部二级页（null=对话功能主页）
)

/** 底部导航 Tab */
enum class BottomTab(val label: String) {
    TTS("TTS"),
    DIALOG("对话"),
    SETTINGS("设置")
}

/** 设置列表项（顺序 = 展示顺序：模型/引擎类靠前，工具类居中，关于垫底） */
enum class SettingsItem(val label: String, val desc: String) {
    ENGINES("引擎设置", "管理已注册的 TTS 引擎"),
    VOICE_PACKS("语音包", "离线语音包资源管理"),
    CLONE_VOICE("克隆音色", "导入音频，零样本克隆任意音色"),
    SYSTEM_VOICE("系统默认音色", "外部 App 经系统 TTS 朗读时（未指定音色）使用的音色"),
    MODEL_DOWNLOAD("Sherpa 模型下载", "下载 Matcha / Kokoro / MeloTTS 扩展模型"),
    MILI_DOWNLOAD("mili 模型下载", "下载 mili 离线神经语音模型（3 声音 + 多音字前端）"),
    DIALOG_FEATURE("对话功能", "旁白 / 角色 / 声音分组 / 情感"),
    PREPROCESS("文本预处理", "文字替换 / 多音字"),
    TEST_TEXT("测试文本", "修改内置测试的默认文本"),
    HTTP_SERVER("HTTP 网关", "端口号 / 开关，供外部调用本地引擎"),
    SOUND_FX("音效", "背景音乐 BGM / 短音效触发"),
    LOGS("日志", "查看运行日志"),
    SETTINGS_IO("全局设置导入导出", "除语音包外的全部设置一键导入 / 导出"),
    ABOUT("关于", "版本 / 项目信息")
}

/** 预处理子页（设置 → 文本预处理 → 二级页面） */
enum class PreprocessSubPage(val label: String) {
    REPLACE("文字替换"),
    POLYPHONIC("多音字"),
    EMOJI("表情符号"),
    SMART("智能识别")
}

/** 设置页数据 */
data class SettingsState(
    val engines: List<TtsEngine> = emptyList(),
    val voicePackageInfo: String = "",
    val loading: Boolean = false,
    val error: String? = null
)

/** 对话角色 —— 绑定引擎 + 音色，可任意多个（群聊群员：可禁言/踢出） */
data class DialogRole(
    val label: String = "角色1",
    val engineCode: String = "microsoft",
    val voice: String = "",
    val avatar: String = "",
    val muted: Boolean = false   // 禁言：该群员的台词不发声（合成时跳过）
) {
    /** 显示用：引擎名 + 音色 */
    fun display(registry: () -> List<TtsEngine>): String {
        val engine = registry().firstOrNull { it.code == engineCode }
        return (engine?.name ?: engineCode) + " / " + voice.ifBlank { "未选" }
    }
}

/** 对话状态 —— 多角色列表 + 脚本（持久化到 AppPrefs） */
data class DialogState(
    val roles: List<DialogRole> = emptyList(),
    val script: String = "",
    val playing: Boolean = false,
    val progressLine: Int = -1,   // 当前播放到的行号（0 起），-1 表示未播放
    val error: String? = null
)

class MainViewModel : ViewModel() {

    private val _uiState = MutableStateFlow(EngineUiState())
    val uiState: StateFlow<EngineUiState> = _uiState.asStateFlow()

    private val _settings = MutableStateFlow(SettingsState(engines = EngineRegistry.all()))
    val settings: StateFlow<SettingsState> = _settings.asStateFlow()

    /** 对话状态（多引擎 A/B 轮流发言）—— 启动时从 AppPrefs 恢复，修改时自动落盘 */
    private val _dialog = MutableStateFlow(loadDialogState())
    val dialog: StateFlow<DialogState> = _dialog.asStateFlow()

    /** 从 AppPrefs 恢复对话状态（持久化：角色列表 + 脚本） */
    private fun loadDialogState(): DialogState {
        val savedRoles = AppPrefs.loadDialogRolesList()
        val savedScript = AppPrefs.loadDialogScript()
        val roles = if (savedRoles.isEmpty()) {
            listOf(
                DialogRole("角色1", "microsoft", ""),
                DialogRole("角色2", "bdetts", "")
            )
        } else savedRoles
        val script = if (savedScript.isBlank() && savedRoles.isEmpty()) {
            "角色1: 你好\n角色2: 吃了吗\n角色1: 没有\n角色2: 快吃啊"
        } else savedScript
        return DialogState(roles = roles, script = script)
    }

    /** 保存当前对话状态到 AppPrefs */
    private fun persistDialog() {
        AppPrefs.saveDialogRoles(_dialog.value.roles)
        AppPrefs.saveDialogScript(_dialog.value.script)
    }
    /** Settings import revision used to recreate Compose remembers backed by prefs. */
    private val _settingsRevision = MutableStateFlow(0)
    val settingsRevision: StateFlow<Int> = _settingsRevision.asStateFlow()

    /** 引擎列表版本号（语音包导入/删除后递增，驱动侧边栏/设置页重组） */
    private val _enginesVersion = MutableStateFlow(0)
    val enginesVersion: StateFlow<Int> = _enginesVersion.asStateFlow()

    /** 语音列表请求序号；仅最后一次请求可以提交结果，避免旧请求污染新状态。 */
    private var voiceLoadGeneration = 0L

    /** 当前播放用的 AudioTrack（微软引擎输出 24kHz 16bit 单声道 PCM） */
    @Volatile private var track: AudioTrack? = null

    /** 播放停止请求标志（stopDialog 置 true 打断逐行播放循环） */
    @Volatile private var stopRequested = false

    // ★ 自建 AudioTrack 绕过了框架播放器，必须自己申请音频焦点：
    //   否则外部 App / 系统提示音持有焦点时，本 App 的“播放”会被压音甚至静音
    //   （TtsService 侧已有同样逻辑，这里此前缺失）。
    private var audioFocusRequest: android.media.AudioFocusRequest? = null
    @Volatile private var audioFocusHeld = false

    private fun requestAudioFocusForPlayback() {
        if (audioFocusHeld) return
        val ctx = MttsApplication.ctx() ?: return
        try {
            val am = ctx.getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
            val req = audioFocusRequest ?: android.media.AudioFocusRequest.Builder(
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            ).setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            ).setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS ||
                    change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    audioFocusHeld = false
                }
            }.build().also { audioFocusRequest = it }
            val result = am.requestAudioFocus(req)
            audioFocusHeld = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            MttsLog.d("Vm", "audio focus result=$result")
        } catch (t: Throwable) {
            MttsLog.w("Vm", "audio focus request failed: ${t.message}")
        }
    }

    private fun abandonAudioFocusForPlayback() {
        if (!audioFocusHeld) return
        audioFocusHeld = false
        val ctx = MttsApplication.ctx() ?: return
        try {
            val am = ctx.getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
            audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
        } catch (_: Throwable) {
        }
    }

    // ---------------- 音效误触发抑制 ----------------
    // 反屏蔽词清单已持久化到 AppPrefs（设置页可增删改、首启播种默认值），此处不再硬编码
    // 单字关键词命中后真正触发的概率（低概率抑制误触发）
    private val SFX_SINGLE_CHAR_PROB = 0.35f
    // 多字关键词命中后真正触发的概率（也加随机概率，避免长文里「脚步」出现5次响5次）
    private val SFX_MULTI_CHAR_PROB = 0.65f
    // 同一音效的重复抑制窗口（毫秒）：短时间不重复响
    private val SFX_REPEAT_WINDOW_MS = 4000L
    // 同一关键词的重复抑制窗口（毫秒）：防止一个词在文中反复出现时连响
    private val SFX_KW_REPEAT_WINDOW_MS = 6000L
    /**
     * ★ 同类音效冷却窗口（毫秒），取自设置页（默认 120 秒，0 = 关闭）。
     *
     * 一页里连续出现「推开门」「门被踹开」「锁上门」时，按文件逐个触发会让门声
     * 反复响起。归到「类」上锁，一次阅读里同类声音响一次即可。
     */
    private val SFX_CATEGORY_LOCK_MS_INSTANCE: Long
        get() = com.mtts.app.util.AppPrefs.getSfxCategoryLockSec() * 1000L
    // 记录各音效名最近一次触发的时间戳（elapsedRealtime）
    private val lastSfxPlayAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    // 记录各音效「类别」最近一次触发的时间戳（elapsedRealtime，120 秒锁）
    private val lastSfxCategoryAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    // 记录各关键词最近一次触发的时间戳（elapsedRealtime）
    private val lastKwTriggerAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    // ★ 音效配置内存缓存：避免每次 effectiveSfxAt/effectiveSfxNames/isInBlockedWord 都读 SharedPreferences
    @Volatile private var sfxBlockedWordsCache: List<String>? = null
    @Volatile private var sfxMapCache: Map<String, String>? = null
    @Volatile private var sfxKeywordsCache: List<Pair<String, String>>? = null
    private val sfxCacheLock = Any()
    // ★ 共享 Random 实例，避免每次调用 effectiveSfx* 都 new 一个
    private val sharedRandom = java.util.Random()

    /** 获取反屏蔽词（内存缓存，首次或缓存失效时读 SP） */
    private fun cachedBlockedWords(): List<String> {
        sfxBlockedWordsCache?.let { return it }
        synchronized(sfxCacheLock) {
            sfxBlockedWordsCache?.let { return it }
            val v = com.mtts.app.util.AppPrefs.loadSfxBlockedWords()
            sfxBlockedWordsCache = v
            return v
        }
    }
    /** 获取音效注册表（内存缓存） */
    private fun cachedSfxMap(): Map<String, String> {
        sfxMapCache?.let { return it }
        synchronized(sfxCacheLock) {
            sfxMapCache?.let { return it }
            val v = com.mtts.app.util.AppPrefs.loadSfxMap().toMap()
            sfxMapCache = v
            return v
        }
    }
    /** 获取关键词列表（内存缓存） */
    private fun cachedSfxKeywords(): List<Pair<String, String>> {
        sfxKeywordsCache?.let { return it }
        synchronized(sfxCacheLock) {
            sfxKeywordsCache?.let { return it }
            val v = com.mtts.app.util.AppPrefs.loadSfxKeywords()
            sfxKeywordsCache = v
            return v
        }
    }
    /** 使音效配置缓存失效（设置页修改后调用） */
    fun invalidateSfxCache() {
        synchronized(sfxCacheLock) {
            sfxBlockedWordsCache = null
            sfxMapCache = null
            sfxKeywordsCache = null
        }
    }

    /** 从应用上下文读取字符串资源（ViewModel 层） */
    private fun str(id: Int): String =
        MttsApplication.ctx()?.getString(id) ?: ""

    private fun str(id: Int, vararg args: Any): String =
        MttsApplication.ctx()?.getString(id, *args) ?: ""

    /** 切换底部 Tab */
    fun selectTab(tab: BottomTab) {
        val wasInSettingsDetail = _uiState.value.settingsDetail != null
        _uiState.value = _uiState.value.copy(
            bottomTab = tab,
            settingsDetail = null   // 切 tab 时回到设置列表首页
        )
        // ★ 从设置详情页（含克隆音色页）直接切走 Tab 时也要重扫音色，
        //   否则不走「返回键」路径就不会刷新列表。
        if (wasInSettingsDetail) {
            _uiState.value.currentEngine?.let { loadVoices(it) }
        }
    }

    /** 进入设置子项 */
    fun openSettingsItem(item: SettingsItem) {
        _uiState.value = _uiState.value.copy(
            bottomTab = BottomTab.SETTINGS,
            settingsDetail = item,
            preprocessPage = null,
            dialogFeaturePage = null
        )
    }

    /** 进入对话功能二级页（旁白 / 角色 / 声音分组 / 情感） */
    fun openDialogFeaturePage(page: DialogFeaturePage) {
        _uiState.value = _uiState.value.copy(
            settingsDetail = SettingsItem.DIALOG_FEATURE,
            dialogFeaturePage = page
        )
    }

    /** 返回对话功能主页 */
    fun backToDialogFeatureHome() {
        _uiState.value = _uiState.value.copy(dialogFeaturePage = null)
    }

    /** 进入预处理二级页（文字替换 / 多音字 / 对话识别） */
    fun openPreprocessPage(page: PreprocessSubPage) {
        _uiState.value = _uiState.value.copy(
            settingsDetail = SettingsItem.PREPROCESS,
            preprocessPage = page
        )
    }

    /** 返回预处理主页 */
    fun backToPreprocessHome() {
        _uiState.value = _uiState.value.copy(preprocessPage = null)
    }

    /** 返回设置列表首页 */
    fun backToSettingsList() {
        _uiState.value = _uiState.value.copy(settingsDetail = null, preprocessPage = null)
        // ★ 从设置详情页返回时重扫当前引擎音色：克隆页保存/删除音色、
        //   语音包导入导出等操作只改磁盘，主界面 voices 停留在进入设置前
        //   的快照，不重扫就会「克隆完回来列表不刷新」。
        _uiState.value.currentEngine?.let { loadVoices(it) }
    }

    /** 按类别分组的引擎列表（供侧边栏） */
    val groupedEngines: Map<EngineCategory, List<TtsEngine>>
        get() = EngineRegistry.grouped()

    /** 全部引擎的当前快照；需要实时更新的 UI 应订阅注册表的 registeredEngines。 */
    val allEngines: List<TtsEngine>
        get() = EngineRegistry.all()

    /**
     * 刷新引擎注册（语音包导入/删除后调用）：
     * 重新扫描已导入的引擎目录动态注册，并递增版本号驱动 UI 重组。
     */
    fun refreshEngines() {
        EngineRegistry.refreshImported()

        // Re-scan imported packages. Keep the rest of the UI state intact, but
        // reload voices for the current engine so changed package contents appear.
        val before = _uiState.value
        val currentCode = before.currentEngine?.code
        val refreshed = currentCode?.let { EngineRegistry.get(it) }
        val next = refreshed ?: EngineRegistry.all().firstOrNull()
        if (next != null) {
            AppPrefs.setSelectedEngine(next.code)
            _uiState.value = before.copy(
                currentEngine = next,
                voices = emptyList(),
                loading = true,
                selectedVoice = if (next.code == currentCode) before.selectedVoice else "",
                error = null
            )
            loadVoices(next)
        } else {
            // Keep navigation/text even if the registry is temporarily empty.
            // Invalidate an in-flight request before clearing the engine. Otherwise
            // a late result can repopulate voices while the UI has no engine.
            voiceLoadGeneration++
            _uiState.value = before.copy(
                currentEngine = null,
                voices = emptyList(),
                loading = false,
                selectedVoice = ""
            )
        }
        _settings.value = _settings.value.copy(engines = EngineRegistry.all())
        _enginesVersion.value++
        MttsLog.d("Vm", "refreshEngines", mapOf("engines" to EngineRegistry.availableCodes()))
    }

    init {
        // ★ 重启后恢复上次选择的引擎（尊重用户选择；未保存过才回退第一个）
        val savedEngine = AppPrefs.getSelectedEngine()
        selectEngine(EngineRegistry.get(savedEngine ?: "")?.code
            ?: EngineRegistry.all().firstOrNull()?.code ?: "")
    }

    fun selectEngine(code: String) {
        val engine = EngineRegistry.get(code) ?: return
        MttsLog.d("Vm", "selectEngine", mapOf("code" to code))
        // ★ 持久化当前引擎（重启/退出后恢复）
        AppPrefs.setSelectedEngine(code)
        _uiState.value = EngineUiState(currentEngine = engine)
        loadVoices(engine)
    }

    private fun loadVoices(engine: TtsEngine) {
        val generation = ++voiceLoadGeneration
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(loading = true)
            try {
                val vs = withContext(Dispatchers.IO) { engine.listVoices() }
                // ★ 恢复该引擎上次选择的发言人（重启/切引擎后保留，per-engine 维度）
                val saved = AppPrefs.getSelectedVoice(engine.code)
                if (generation != voiceLoadGeneration) return@launch
                _uiState.value = _uiState.value.copy(
                    voices = vs,
                    loading = false,
                    selectedVoice = vs.firstOrNull { it.shortName == saved }?.shortName
                        ?: vs.firstOrNull { it.shortName == _uiState.value.selectedVoice }?.shortName
                        ?: vs.firstOrNull()?.shortName ?: "",
                    error = null
                )
            } catch (e: Exception) {
                if (generation != voiceLoadGeneration) return@launch
                MttsLog.e("Vm", "listVoices failed", e)
                _uiState.value = _uiState.value.copy(
                    loading = false,
                    error = e.message ?: str(R.string.err_load_failed)   // 占位
                )
            }
        }
    }

    fun onTextChange(newText: String) {
        _uiState.value = _uiState.value.copy(text = newText)
    }

    /** 内置测试语句：填入已保存的测试文本（可在设置中修改），方便一键验证流式播放 */
    fun loadTestText() {
        val testText = AppPrefs.getTestText()
        _uiState.value = _uiState.value.copy(text = testText, error = null)
        playAudio()
    }

    /** 某音色是否被屏蔽（彻底关闭：不可选中/合成/试听） */
    private fun isVoiceMuted(engine: TtsEngine?, voice: String): Boolean {
        val ec = engine?.code ?: return false
        return AppPrefs.isVoiceMuted(ec, voice)
    }

    fun selectVoice(voice: String) {
        val engine = _uiState.value.currentEngine
        // 被屏蔽音色不可选中（彻底关闭）
        if (isVoiceMuted(engine, voice)) return
        _uiState.value = _uiState.value.copy(selectedVoice = voice)
        // ★ 持久化当前引擎选中的发言人（切引擎/重启后恢复）
        engine?.code?.let { AppPrefs.setSelectedVoice(it, voice) }
    }

    /**
     * 彻底删除一个音色（仅对离线语音包引擎有效；内置/在线引擎音色不可删，仅清除屏蔽态）。
     * 操作：
     *  ① 从被屏蔽列表移除该音色
     *  ② 清除该音色的自定义参数与显示顺序残留
     *  ③ 删除语音包模型目录（语音包引擎：voice/<engine>/<shortName> 或 sherpa 模型目录）
     *  ④ 刷新引擎音色列表（listVoices 重扫后该音色消失）
     */
    fun deleteVoice(engine: TtsEngine?, voice: String) {
        val ec = engine?.code ?: return
        MttsLog.d("Vm", "deleteVoice", mapOf("engine" to ec, "voice" to voice))
        // ★ 路径安全校验：voice 来自语音包 config.yaml（外部可控），
        //   禁止路径分隔符/`.`/`..`，防止路径穿越删除 voice 根目录之外的文件。
        if (voice.isBlank() || voice == "." || voice == ".." ||
            voice.contains('/') || voice.contains('\\')
        ) {
            MttsLog.w("Vm", "deleteVoice rejected unsafe voice: $voice")
            return
        }
        // ① 从被屏蔽列表移除
        val pairs = AppPrefs.loadMutedVoices().filterNot { it.first == ec && it.second == voice }
        AppPrefs.saveMutedVoices(pairs)
        // ② 清除自定义参数 + 显示顺序残留
        AppPrefs.clearVoiceParams(voice)
        AppPrefs.saveVoiceOrder(ec, AppPrefs.loadVoiceOrder(ec)?.filterNot { it == voice } ?: emptyList())
        // ③ 删除语音包模型目录（尽量删除；失败不阻塞流程）
        runCatching {
            val root = com.mtts.app.engine.VoicePackageManager.engineDir(ec) ?: return@runCatching
            val target = java.io.File(root, voice).normalize()
            // 双保险：确认目标仍在引擎目录内（normalize 后再次校验，防 `/`/`..` 变体穿越）
            if (!target.absolutePath.startsWith(root.absolutePath + java.io.File.separator)) {
                MttsLog.w("Vm", "deleteVoice rejected escape path: $target")
                return@runCatching
            }
            if (target.isDirectory) target.deleteRecursively()
        }
        // ④ 刷新音色列表
        refreshEngines()
    }

    fun synthesize() {
        val state = _uiState.value
        val engine = state.currentEngine ?: return
        val text = state.text
        if (text.isBlank()) {
            _uiState.value = state.copy(error = str(R.string.err_need_input))
            return
        }
        val voice = state.selectedVoice
        // 被屏蔽音色不可合成（彻底关闭）
        if (isVoiceMuted(engine, voice)) {
            MttsLog.d("Vm", "synthesize blocked: muted voice=$voice")
            _uiState.value = state.copy(error = str(R.string.err_need_input))
            return
        }

        MttsLog.d("Vm", "synthesize", mapOf(
            "engine" to engine.code, "voice" to voice, "text" to MttsLog.full(text)))

        viewModelScope.launch {
            _uiState.value = state.copy(synthesizing = true, error = null, audioReady = false)
            try {
                val (spd, vol, pit) = effectiveVoiceParams(engine, voice)
                // ★ 标记处理（停顿/音量/音调）：与 TtsService 一致，
                //   剥离 ⟨pause:ms⟩/⟨vol:x⟩/⟨pit:x⟩ 后再合成，避免标记被引擎当普通文本朗读
                val pauses = TextPreprocessor.extractPauses(text)
                val volMark = TextPreprocessor.extractVol(text)
                val pitMark = TextPreprocessor.extractPitchAdjust(text)
                val clean = TextPreprocessor.stripAllMarkers(text)
                val effVol = (vol * volMark).coerceIn(0f, 2f)
                val effPit = (pit + pitMark).coerceIn(-1f, 1f)
                // ★ zv-fix98n：BGM/音效跟随 TTS 音量
                com.mtts.app.util.SoundEffectManager.ttsVolume = effVol
                // ★ ZipVoice：不再「先合成完再播」，直接边合成边出声。
                //   首音延迟从「整段时长」降到「第一小段时长」，长文本差别最大。
                if (engine.code == "zipvoice") {
                    MttsLog.d("Vm", "synthesize stream engine=zipvoice")
                    stopRequested = false
                    _uiState.value = _uiState.value.copy(playing = true)
                    startBgmLoop()
                    withContext(Dispatchers.IO) {
                        playStream(
                            engine = engine,
                            voice = voice,
                            text = clean,
                            srcRateHz = voiceSampleRate(voice, engine.code),
                            gain = effVol,
                            pauses = pauses,
                            onFirstChunk = {
                                _uiState.value = _uiState.value.copy(synthesizing = false)
                            },
                        )
                    }
                    stopBgmLoop()
                    _uiState.value = _uiState.value.copy(
                        synthesizing = false, playing = false, audioReady = false
                    )
                    return@launch
                }
                var audio = withContext(Dispatchers.IO) {
                    synthesizeWithTimeout(engine, voice, spd, 1.0f, effPit, clean)
                }
                // ★ 峰值归一化音量均衡
                audio = PcmResampler.balanceVolume16BitMono(audio, effVol)
                // 追加停顿静音（按引擎真实采样率生成，与 PCM 同采样率）
                val silenceMs = pauses.sum()
                if (silenceMs > 0 && audio.isNotEmpty()) {
                    val rate = voiceSampleRate(voice, engine.code)
                    val silence = ByteArray(rate * 2 * silenceMs / 1000)
                    audio = audio + silence
                }
                MttsLog.d("Vm", "synthesize ok", mapOf("bytes" to audio.size))
                _uiState.value = _uiState.value.copy(
                    synthesizing = false,
                    audioBytes = audio,
                    audioReady = audio.isNotEmpty(),
                    error = null
                )
            } catch (e: Exception) {
                MttsLog.e("Vm", "synthesize failed", e)
                _uiState.value = _uiState.value.copy(
                    synthesizing = false,
                    error = e.message ?: str(R.string.err_synth_failed),
                    audioReady = false
                )
            }
        }
    }

    // ---------------- 合成卡死保护 ----------------
    // ★ engine.synthesize 是无超时阻塞调用（微软 get() / 搜狗百度网络请求 / sherpa 模型），
    //   一旦内部挂起 → 播放协程永远卡住 → stop 失效、BGM 照常播（用户报告的「朗读卡死」）。
    //   用独立线程 + Future.get(timeout) 做超时兜底：超时后 abandon 该线程，主流程继续报错。
    //
    // ★★ 并发语义：**串行排队，不拒绝**
    //
    //   原实现用一个布尔标志，发现「前一次合成仍在进行」就直接抛异常。
    //   串行播放时永远撞不上，所以看起来没问题；一旦引入预读（并行合成），
    //   第 2 句请求立刻撞上第 1 句 → "前一次合成仍在挂起，已拦截" → 整段被跳过。
    //   实测日志：两个人声角色（克隆）全部被跳过。
    //
    //   语义应该是「同一时刻只允许一个 native 合成在跑」（引擎内部状态非线程安全），
    //   后到的请求**排队等**，而不是被丢弃。
    //   用 ReentrantLock 实现：排队者阻塞等待，不会误报失败。
    private val synthMutex = java.util.concurrent.locks.ReentrantLock()

    /** 带超时保护的合成（60s 兜底）。并发调用会排队，不丢弃。 */
    private fun synthesizeWithTimeout(
        engine: TtsEngine, voice: String, spd: Float, vol: Float, pit: Float, text: String
    ): ByteArray {
        // 排队等前一个合成结束。超时兜底只统计「真正开始合成」之后的时间，
        // 否则排队久了会被误判为合成超时。
        synthMutex.lock()
        try {
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread(r, "mtts-synth-watchdog").apply { isDaemon = true }
            }
            val future = executor.submit(java.util.concurrent.Callable {
                kotlinx.coroutines.runBlocking {
                    engine.synthesize(text, voice, spd, vol, pit)
                }
            })
            return try {
                future.get(60, java.util.concurrent.TimeUnit.SECONDS)
            } catch (te: java.util.concurrent.TimeoutException) {
                future.cancel(true)
                throw RuntimeException(str(R.string.err_synth_failed) + " (合成超时 60s，引擎可能已挂起)")
            } finally {
                executor.shutdownNow()
            }
        } finally {
            synthMutex.unlock()
        }
    }

    /**
     * 播放 —— 先一次性合成完整 PCM，再按块写入 MODE_STREAM AudioTrack 实时播放。
     *
     * 说明：微软 SDK 的 Synthesizing 事件 getAudioData() 返回累积缓冲（非增量块），
     * 逐块提交会导致重复/卡顿、只播出一段。正确做法（与 MultiTTS 一致）是
     * SpeakSsmlAsync().get().getAudioData() 一次性取完整 PCM，再在传输层分块流式写入。
     * 已用 Linux 脚本 verify_stream.py 验证：分块拼接 == 原始数据，无丢失/重复/乱序。
     */
    fun playAudio() {
        if (_uiState.value.playing) { stopPlayback(); return }
        val state = _uiState.value
        val engine = state.currentEngine
        val text = state.text
        if (text.isBlank()) { _uiState.value = state.copy(error = str(R.string.err_need_input)); return }
        if (engine == null) { _uiState.value = state.copy(error = str(R.string.err_no_engine)); return }
        val voice = state.selectedVoice
        // 被屏蔽音色不可播放（彻底关闭）
        if (isVoiceMuted(engine, voice)) {
            MttsLog.d("Vm", "playAudio blocked: muted voice=$voice")
            _uiState.value = state.copy(error = str(R.string.err_need_input))
            return
        }

        // 每次新播放会话清除上次 stopPlayback 留下的标志。
        stopRequested = false
        viewModelScope.launch {
            _uiState.value = state.copy(playing = true, synthesizing = true, error = null, audioReady = false)
            try {
                val streamedVoiced = withContext(Dispatchers.IO) {
                    startBgmLoop()
                    val (spd, vol, pit) = effectiveVoiceParams(engine, voice)
                    val clean = TextPreprocessor.stripAllMarkers(text)
                    val effVol = vol.coerceIn(0f, 2f)
                    val effPit = pit.coerceIn(-1f, 1f)
                    // ★ zv-fix98n：BGM/音效跟随 TTS 音量
                    com.mtts.app.util.SoundEffectManager.ttsVolume = effVol

                    // ★ 对话功能：分段 → 逐段合成（各角色音色）→ 拼接 PCM（对齐 TtsService 链路）
                    val dialogSegs = com.mtts.app.util.DialogFeature.process(text, { ec ->
                        val eng = EngineRegistry.get(ec)
                        if (eng != null) com.mtts.app.util.TtsVoicesCache.get(eng) else emptyList()
                    }, engine.code, voice)

                    var pcm: ByteArray
                    if (dialogSegs != null && dialogSegs.size > 1) {
                        // 对话分段模式：逐段合成 + 拼接
                        MttsLog.d("Vm", "playAudio dialog segments=${dialogSegs.size}")
                        val parts = ArrayList<ByteArray>()
                        for ((idx, seg) in dialogSegs.withIndex()) {
                            if (stopRequested) break
                            if (seg.text.isBlank()) continue
                            val segClean = TextPreprocessor.stripAllMarkers(seg.text)
                            if (segClean.isBlank()) continue
                            val segEngine = EngineRegistry.get(seg.engineCode.ifBlank { engine.code }) ?: engine
                            val segVoice = seg.voice.ifBlank { voice }
                            val segSpd = (spd * seg.speed).coerceIn(0.25f, 4f)
                            val segPit = (effPit + seg.pitch).coerceIn(-1f, 1f)
                            // ★ 对话响度一致化：各段归一化基准统一用主音色 effVol（已含用户全局/主音色设置），
                            //   每段仅叠加「该段音色用户显式 per-voice 音量」（未设置=1），
                            //   不再回退 config 出厂音量——各引擎出厂响度差异极大（微软 2.0/百度 1.2），
                            //   混播会把「出厂差异」放大成「对白比旁白/朗读小」。
                            val segUserVol = AppPrefs.getVoiceVolume(segVoice) ?: 1f
                            MttsLog.d("Vm", "playAudio seg[${idx + 1}/${dialogSegs.size}] ${if (seg.isSpeech) "对白" else "旁白"} speaker=${seg.speaker} eng=${segEngine.code}:$segVoice text=${MttsLog.full(segClean)}")
                            val segPcm = try {
                                synthesizeWithTimeout(segEngine, segVoice, segSpd, 1.0f, segPit, segClean)
                            } catch (e: Exception) {
                                MttsLog.w("Vm", "playAudio seg[${idx + 1}] synth failed: ${e.message}")
                                ByteArray(0)
                            }
                            if (segPcm.isNotEmpty()) {
                                val segVol = (effVol * segUserVol * seg.volume).coerceIn(0f, 2f)
                                // ★ 多引擎对话归一化补偿：maxGain 放宽到 8.0（+18dB），
                                //   低基准声级引擎（搜狗/百度 16kHz 输出峰值低）也能拉齐到 18000 目标峰值，
                                //   避免对话中该角色声音明显小于满幅的微软段落（对话声音变小主因）。
                                parts.add(PcmResampler.balanceVolume16BitMono(segPcm, segVol, maxGain = 8.0f))
                            }
                        }
                        pcm = parts.fold(ByteArray(0)) { acc, b -> acc + b }
                    } else {
                        // 无对话分段（功能未开/单段）→ 原有逻辑
                        val pauses = TextPreprocessor.extractPauses(text)
                        val volMark = TextPreprocessor.extractVol(text)
                        val pitMark = TextPreprocessor.extractPitchAdjust(text)
                        val effVol2 = (vol * volMark).coerceIn(0f, 2f)
                        val effPit2 = (pit + pitMark).coerceIn(-1f, 1f)
                        // ★ zv-fix98n：BGM/音效跟随 TTS 音量
                        com.mtts.app.util.SoundEffectManager.ttsVolume = effVol2
                        // ★ ZipVoice 走流式：native 边生成边回调，首块合成完即出声，
                        //   不必等整段（长文本差别最大）。停顿标记按块顺序追加。
                        if (engine.code == "zipvoice") {
                            MttsLog.d("Vm", "playAudio stream mode engine=zipvoice")
                            playStream(
                                engine = engine,
                                voice = voice,
                                text = clean,
                                srcRateHz = voiceSampleRate(voice, engine.code),
                                gain = effVol2,
                                pauses = pauses,
                                onFirstChunk = {
                                    _uiState.value = _uiState.value.copy(synthesizing = false)
                                },
                            )
                            stopBgmLoop()
                            _uiState.value = _uiState.value.copy(playing = false, synthesizing = false)
                            return@withContext true
                        }
                        pcm = synthesizeWithTimeout(engine, voice, spd, 1.0f, effPit2, clean)
                        if (pcm.isEmpty()) throw RuntimeException(str(R.string.err_no_audio))
                        pcm = PcmResampler.balanceVolume16BitMono(pcm, effVol2)
                        val silenceMs = pauses.sum()
                        if (silenceMs > 0) {
                            val rate = voiceSampleRate(voice, engine.code)
                            val silence = ByteArray(rate * 2 * silenceMs / 1000)
                            pcm = pcm + silence
                        }
                    }
                    if (pcm.isEmpty()) throw RuntimeException(str(R.string.err_no_audio))
                    MttsLog.d("Vm", "synthesize for play bytes=${pcm.size}")
                    MttsLog.i("Vm", "appPlay kind=播放 engine=${engine.code} voice=$voice bytes=${pcm.size} text=\"" + MttsLog.full(text).replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
                    playPcm(pcm, voiceSampleRate(voice, engine.code), effectiveSfxAt(text))
                    false
                }
                if (!streamedVoiced) {
                    stopBgmLoop()
                    _uiState.value = _uiState.value.copy(playing = false, synthesizing = false)
                }
            } catch (e: Exception) {
                if (stopRequested) {
                    // ★ 用户主动停止导致的 write 中断不算错误——静默处理
                    stopBgmLoop()
                    _uiState.value = _uiState.value.copy(playing = false, synthesizing = false)
                } else {
                    MttsLog.e("Vm", "play failed", e)
                    stopPlayback()
                    stopBgmLoop()
                    _uiState.value = _uiState.value.copy(
                        playing = false, synthesizing = false,
                        error = e.message ?: str(R.string.err_play_failed)
                    )
                }
            }
        }
    }

    /** 停止并释放当前播放 */
    fun stopPlayback() {
        stopRequested = true
        stopBgmLoop()   // 停止朗读时同步停 BGM，避免语音停了背景音乐还在循环
        val oldTrack = track
        // ★ 同步立即静音，release 异步（与 stopDialog 一致，消除阻塞 write 竞争窗口）
        try { oldTrack?.pause() } catch (_: Throwable) {}
        try { oldTrack?.flush() } catch (_: Throwable) {}
        track = null
        abandonAudioFocusForPlayback()
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                try { oldTrack?.release() } catch (_: Throwable) {}
            }
            _uiState.value = _uiState.value.copy(playing = false)
        }
    }

    /**
     * Re-read all VM-owned state after a successful settings import. Navigation
     * and the current TTS draft live in uiState and are intentionally preserved;
     * only imported selections/data are replaced. Request playback to stop first;
     * the existing worker observes stopRequested rather than being cancelled here.
     */
    fun reloadAfterSettingsImport() {
        stopRequested = true
        stopBgmLoop()
        val oldTrack = track
        track = null
        viewModelScope.launch(Dispatchers.IO) {
            try { oldTrack?.pause() } catch (_: Throwable) {}
            try { oldTrack?.flush() } catch (_: Throwable) {}
            try { oldTrack?.release() } catch (_: Throwable) {}
        }
        _dialog.value = loadDialogState().copy(playing = false, progressLine = -1)
        val current = _uiState.value
        val savedCode = AppPrefs.getSelectedEngine()
        val engine = EngineRegistry.get(savedCode ?: "")
            ?: current.currentEngine
            ?: EngineRegistry.all().firstOrNull()
        if (engine != null) {
            // Do not call selectEngine(): it resets draft text and navigation.
            _uiState.value = current.copy(
                currentEngine = engine,
                voices = emptyList(),
                selectedVoice = "",
                loading = true,
                synthesizing = false,
                playing = false,
                audioBytes = null,
                audioReady = false,
                error = null
            )
            loadVoices(engine)
        }
        _settings.value = _settings.value.copy(engines = EngineRegistry.all())
        _enginesVersion.value++
        _settingsRevision.value++
    }


    /**
     * 计算指定音色的生效合成参数（speed/volume/pitch）。
     * 优先级（★ 全局配置回退链）：per-voice 单独配置 → 全局配置 → config.yaml 音色自带值 → 默认。
     * 使用已加载的当前引擎音色列表取 config 默认（避免 suspend 调用）。
     */
    fun effectiveVoiceParams(
        engine: TtsEngine, voice: String,
        voices: List<Voice> = _uiState.value.voices
    ): Triple<Float, Float, Float> {
        // ★ 默认参数从「指定引擎的音色列表」取（对话播放时传入目标引擎自己的 voices，
        //   避免从当前 TTS 页列表找不到该音色 → 默认参数全部错乱）
        val cfg = voices.firstOrNull { it.shortName == voice }
        val cfgSpeed = cfg?.speed ?: 1.0f
        val cfgVolume = cfg?.volume ?: 1.0f
        val cfgPitch = cfg?.pitch ?: 0.0f
        // 第一优先级：per-voice 单独配置
        val customSpeed = AppPrefs.getVoiceSpeed(voice)
        val customVolume = AppPrefs.getVoiceVolume(voice)
        val customPitch = AppPrefs.getVoicePitch(voice)
        // 第二优先级：全局配置（无单独配置时回退）
        val globalSpeed = AppPrefs.getGlobalSpeed()
        val globalVolume = AppPrefs.getGlobalVolume()
        val globalPitch = AppPrefs.getGlobalPitch()
        return Triple(
            customSpeed ?: globalSpeed ?: cfgSpeed,
            customVolume ?: globalVolume ?: cfgVolume,
            customPitch ?: globalPitch ?: cfgPitch
        )
    }

    /**
     * 音色的 config.yaml 自带默认合成参数（不含全局/单独配置覆盖）。
     * 用于参数对话框展示「未自定义时的基准值」（pitch UI 基准 = 25），
     * 避免被全局参数污染导致默认值显示异常（如 pitch 显示 83 而非 25）。
     * 合成实际生效仍走 effectiveVoiceParams（per-voice → 全局 → config）回退链。
     */
    fun configVoiceParams(voice: String): Triple<Float, Float, Float> {
        val cfg = _uiState.value.voices.firstOrNull { it.shortName == voice }
        return Triple(cfg?.speed ?: 1.0f, cfg?.volume ?: 1.0f, cfg?.pitch ?: 0.0f)
    }

    /** 清除某音色的单独配置（回退到全局配置） */
    fun clearVoiceParams(voice: String) {
        AppPrefs.clearVoiceParams(voice)
    }

    /** 试听指定音色：用当前文本框里的测试文本 + 该音色合成播放（不改动当前选中音色）。
     *  文本框为空时直接使用内置测试文本（不报错）。 */
    fun previewVoice(engine: TtsEngine, voice: String) {
        if (_uiState.value.playing) { stopPlayback(); return }
        // 被屏蔽音色不可试听（彻底关闭）
        if (isVoiceMuted(engine, voice)) {
            MttsLog.d("Vm", "previewVoice blocked: muted voice=$voice")
            _uiState.value = _uiState.value.copy(error = str(R.string.err_need_input))
            return
        }
        // ★ 文本框为空 → 兜底用内置测试文本
        val text = _uiState.value.text.ifBlank { AppPrefs.getTestText() }
        if (text.isBlank()) { _uiState.value = _uiState.value.copy(error = str(R.string.err_need_input)); return }

        stopRequested = false
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(playing = true, synthesizing = true, error = null, audioReady = false)
            try {
                withContext(Dispatchers.IO) {
                    val (spd, vol, pit) = effectiveVoiceParams(engine, voice)
                    // ★ 标记处理（停顿/音量/音调）：与 TtsService 一致，
                    //   剥离 ⟨pause:ms⟩/⟨vol:x⟩/⟨pit:x⟩ 后再合成，避免标记被引擎当普通文本朗读
                    val pauses = TextPreprocessor.extractPauses(text)
                    val volMark = TextPreprocessor.extractVol(text)
                    val pitMark = TextPreprocessor.extractPitchAdjust(text)
                    val clean = TextPreprocessor.stripAllMarkers(text)
                    val effVol = (vol * volMark).coerceIn(0f, 2f)
                    val effPit = (pit + pitMark).coerceIn(-1f, 1f)
                    // ★ ZipVoice 试听：边合成边出声，不必等整段
                    if (engine.code == "zipvoice") {
                        MttsLog.d("Vm", "previewVoice stream engine=zipvoice")
                        startBgmLoop()
                        playStream(
                            engine = engine,
                            voice = voice,
                            text = clean,
                            srcRateHz = voiceSampleRate(voice, engine.code),
                            gain = effVol,
                            pauses = pauses,
                            onFirstChunk = {
                                _uiState.value = _uiState.value.copy(synthesizing = false)
                            },
                        )
                        stopBgmLoop()
                        _uiState.value = _uiState.value.copy(playing = false, synthesizing = false)
                        return@withContext
                    }
                    // ★ 音量均衡：引擎传 volume=1.0 拿基准声，再按 effVol 峰值归一化
                    var pcm = synthesizeWithTimeout(engine, voice, spd, 1.0f, effPit, clean)
                    if (pcm.isEmpty()) throw RuntimeException(str(R.string.err_no_audio))
                    // 峰值归一化音量均衡
                    pcm = PcmResampler.balanceVolume16BitMono(pcm, effVol)
                    // 追加停顿静音（按引擎真实采样率生成，与 PCM 同采样率）
                    val silenceMs = pauses.sum()
                    if (silenceMs > 0) {
                        val rate = voiceSampleRate(voice, engine.code)
                        val silence = ByteArray(rate * 2 * silenceMs / 1000)
                        pcm = pcm + silence
                    }
                    // ★ 用音色真实采样率播放（搜狗/百度 16kHz、微软 24kHz）
                    MttsLog.i("Vm", "appPlay kind=试听 engine=${engine.code} voice=$voice bytes=${pcm.size} text=\"" + MttsLog.full(text).replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
                    startBgmLoop()
                    playPcm(pcm, voiceSampleRate(voice, engine.code), effectiveSfxAt(text))
                }
                stopBgmLoop()
                _uiState.value = _uiState.value.copy(playing = false, synthesizing = false)
            } catch (e: Exception) {
                if (stopRequested) {
                    // ★ 用户主动停止导致的 write 中断不算错误——静默处理
                    stopBgmLoop()
                    _uiState.value = _uiState.value.copy(playing = false, synthesizing = false)
                } else {
                    MttsLog.e("Vm", "preview failed", e)
                    stopPlayback()
                    stopBgmLoop()
                    _uiState.value = _uiState.value.copy(
                        playing = false, synthesizing = false,
                        error = e.message ?: str(R.string.err_preview_failed)
                    )
                }
            }
        }
    }

    /**
     * 音效混音辅助（应用内播放路径统一入口）：
     * BGM 循环混入 + ⟨sfx:名⟩ 音效混入（在重采样后的 24kHz PCM 上执行）。
     * 配置关闭/文件未配置时原样返回。
     */
    private fun applySoundFx(pcm24k: ByteArray, sfxItems: List<com.mtts.app.util.TextPreprocessor.SfxAt>): ByteArray {
        // ★ zv-fix87：统一走 AudioMix（与系统 TTS 链路同一实现、同一 BGM 全局位置）。
        //   AudioMix.apply = 同步配置 → 混 sfx → 混 BGM（循环位置跨句连续）。
        com.mtts.app.util.SoundEffectManager.sfxMap = cachedSfxMap()
        return com.mtts.app.util.AudioMix.apply(pcm24k, sfxItems)
    }

    // ---------------- BGM（已并入语音管道）----------------
    // ★ 独立 MediaPlayer BGM 已删除：App 内播放与系统 TTS 统一走
    //   「BGM PCM 混入语音数据 → 同一条 AudioTrack 输出」（见 applySoundFx / AudioMix）。
    //   只保留一份配置（音效设置页的 BGM 开关/文件/音量），一份解码缓存。

    /** 开 BGM 混音门 + 后台预热解码（AudioMix 统一实现） */
    private fun startBgmLoop() {
        com.mtts.app.util.AudioMix.allowBgmForApp()
        MttsApplication.ctx()?.let { com.mtts.app.util.AudioMix.warmupAsync(it) }
    }

    /** 关 BGM 混音门（停止朗读时同步停 BGM，避免语音停了背景音乐还在循环） */
    private fun stopBgmLoop() {
        com.mtts.app.util.AudioMix.muteBgmForApp()
    }

    /** ★ 音量滑块改动即时生效：混入增益每次现读 AppPrefs，无需额外处理。 */
    fun updateBgmVolume(v: Float) {}

    /**
     * 计算一段文本实际生效的音效名列表：
     * 显式 ⟨sfx:名⟩ 标记 + 关键词自动注入（命中关键词的音效名）。
     */
    fun effectiveSfxNames(text: String): List<String> {
        if (!AppPrefs.isSfxEnabled()) return emptyList()
        // 同步注册表（用内存缓存，避免每次都读 SP）
        val sfxMap = cachedSfxMap()
        com.mtts.app.util.SoundEffectManager.sfxMap = sfxMap
        val names = TextPreprocessor.extractSfx(text).toMutableList()
        val raw = TextPreprocessor.stripAllMarkers(text)
        val pool = HashMap<String, MutableList<String>>()
        for ((kw, name) in cachedSfxKeywords()) {
            if (kw.isNotBlank() && sfxMap.containsKey(name)) {
                pool.getOrPut(kw) { mutableListOf() }.add(name)
            }
        }
        names.addAll(matchSfxKeywordsByAt(raw, pool, sharedRandom).map { it.name })
        return names
    }

    /**
     * 计算一段文本「带位置」的音效列表：
     * 显式 ⟨sfx:名⟩（带位置）+ 关键词自动注入（关键词在文中的位置）。
     */
    fun effectiveSfxAt(text: String): List<com.mtts.app.util.TextPreprocessor.SfxAt> {
        if (!AppPrefs.isSfxEnabled()) return emptyList()
        val sfxMap = cachedSfxMap()
        com.mtts.app.util.SoundEffectManager.sfxMap = sfxMap
        val out = TextPreprocessor.extractSfxAt(text).toMutableList()
        val raw = TextPreprocessor.stripAllMarkers(text)
        val pool = HashMap<String, MutableList<String>>()
        for ((kw, name) in cachedSfxKeywords()) {
            if (kw.isNotBlank() && sfxMap.containsKey(name)) {
                pool.getOrPut(kw) { mutableListOf() }.add(name)
            }
        }
        // ★ 关键词自动注入：最长优先 + 字符位置占用，避免单字在多字词里反复误触发
        out.addAll(matchSfxKeywordsByAt(raw, pool, sharedRandom))
        return out.sortedBy { it.at }
    }

    /**
     * 关键词→音效匹配辅助：对一段纯净文本做「最长优先」匹配，并记录已占用的字符区间；
     * 已被更长关键词占用过的区间，较短关键词（尤其单字）不再重复触发。
     *
     * 例如关键词含「下雨」「雨」：正文「下起雨来」中「下雨」未成词，只有孤立的「雨」命中；
     * 正文「下雨了」则「下雨」命中并占用 [0,2)，其内的单字「雨」不再单独触发。
     * 防止单字如「雨」「雷」在「雨水」「雷雨」等词里反复误响。
     */
    private fun matchSfxKeywordsByAt(
        raw: String,
        pool: Map<String, MutableList<String>>,
        rnd: java.util.Random
    ): List<com.mtts.app.util.TextPreprocessor.SfxAt> {
        val out = ArrayList<com.mtts.app.util.TextPreprocessor.SfxAt>()
        if (raw.isEmpty() || pool.isEmpty()) return out
        val len = raw.length
        // 已占用的字符位：position -> 是否占用（0..len，含末尾哨兵，方便区间长度计算）
        val occupied = BooleanArray(len + 1)
        val now = android.os.SystemClock.elapsedRealtime()
        // 关键词按长度降序，保证最长优先
        val kws = pool.keys.sortedByDescending { it.length }
        for (kw in kws) {
            val cands = pool[kw] ?: continue
            if (kw.isEmpty()) continue
            val isSingle = kw.length == 1
            // ★ 概率判定：所有关键词都走随机概率（单字更严格 0.35，多字 0.65）
            val triggerProb = if (isSingle) SFX_SINGLE_CHAR_PROB else SFX_MULTI_CHAR_PROB
            var idx = raw.indexOf(kw)
            while (idx >= 0) {
                // 若这个区间尚未被任何更长关键词占用，才触发；否则跳过
                var free = true
                for (p in idx until idx + kw.length) if (occupied[p]) { free = false; break }
                if (free) {
                    val next = raw.indexOf(kw, idx + 1)
                    // ★ 反屏蔽词：单字若落在无关合成词内部（雨伞/木马/雷神/马尾…）不触发
                    //   清单存于 AppPrefs，用户可在设置页增删改，实时读取生效
                    if (isSingle && isInBlockedWord(raw, idx)) { idx = next; continue }
                    // ★ 关键词冷静期：同一关键词在窗口内不重复触发
                    if (now - (lastKwTriggerAt[kw] ?: 0L) < SFX_KW_REPEAT_WINDOW_MS) { idx = next; continue }
                    // ★ 随机概率：所有关键词都按概率触发（不是每次命中都响）
                    if (rnd.nextFloat() > triggerProb) { idx = next; continue }
                    val name = cands[rnd.nextInt(cands.size)]
                    // ★ 音效冷静期 / 同类锁（窗口在设置页可调，0 = 关闭）
                    val cat = TextPreprocessor.sfxCategoryOf(name)
                    val lockMs = SFX_CATEGORY_LOCK_MS_INSTANCE
                    if (lockMs > 0) {
                        if (now - (lastSfxPlayAt[name] ?: 0L) < lockMs) { idx = next; continue }
                        if (now - (lastSfxCategoryAt[cat] ?: 0L) < lockMs) { idx = next; continue }
                    }
                    // 通过所有检查→真正触发
                    lastKwTriggerAt[kw] = now
                    lastSfxPlayAt[name] = now
                    lastSfxCategoryAt[cat] = now
                    for (p in idx until idx + kw.length) occupied[p] = true
                    out.add(com.mtts.app.util.TextPreprocessor.SfxAt(name, idx.toFloat() / len))
                }
                idx = raw.indexOf(kw, idx + kw.length)
            }
        }
        return out
    }

    /** 判断单字关键词所在的字符位（charIdx）是否处于某个「反屏蔽词」内部。
     *  反屏蔽词清单存于 AppPrefs（用户可增删改），每次匹配实时读取，改动立即生效。 */
    private fun isInBlockedWord(raw: String, charIdx: Int): Boolean {
        for (w in cachedBlockedWords()) {
            if (charIdx >= w.length - 1) {
                var i = raw.indexOf(w)
                while (i >= 0) {
                    if (charIdx >= i && charIdx < i + w.length) return true
                    i = raw.indexOf(w, i + w.length)
                }
            }
        }
        return false
    }

    /** PCM16 小端 ByteArray → ShortArray */
    private fun bytesToShorts(b: ByteArray): ShortArray {
        val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val s = ShortArray(b.size / 2)
        bb.asShortBuffer().get(s)
        return s
    }

    /** ShortArray → PCM16 小端 ByteArray */
    private fun shortsToBytes(s: ShortArray): ByteArray {
        val bb = java.nio.ByteBuffer.allocate(s.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bb.asShortBuffer().put(s)
        return bb.array()
    }
    /**
     * 流式播放：边合成边出声。
     *
     * 合成由引擎的 synthesizeStream() 驱动，native 每生成完一小段就回调一次，
     * 这里立刻转成 PCM16 写进 AudioTrack——首音延迟从「整段合成完」降到
     * 「第一小段合成完」。
     *
     * 与 playPcm 的差异：
     *  - 不预先拼接整段 PCM，写入顺序由合成顺序决定
     *  - 音量用固定增益（无法像整段那样先算峰值再归一化）
     *  - 停顿标记在对应段落末尾追加静音
     *
     * @param onFirstChunk 第一段真正出声时回调（用于把 synthesizing 置为 false）
     */
    private suspend fun playStream(
        engine: TtsEngine,
        voice: String,
        text: String,
        srcRateHz: Int,
        gain: Float,
        pauses: List<Int>,
        onFirstChunk: () -> Unit,
    ) {
        // ★ zv-fix98n：BGM/音效跟随 TTS 音量（流式链路的当轮有效音量 = gain）
        com.mtts.app.util.SoundEffectManager.ttsVolume = gain.coerceIn(0f, 2f)
        val playRate = 24000
        val minBuf = AudioTrack.getMinBufferSize(
            playRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val blockW = 32 * 1024
        // ★★ 流式播放缓冲必须够大，否则「合成比播放慢」会立刻暴露成静音。
        //
        //   实测 RTF 在 0.75~6.92 之间剧烈波动（后台 jieba 预热、系统调度都会抢核），
        //   只要某一刻 RTF > 1，播放头就会追上写指针、断粮。
        //   缓冲只有 minBuf（约 100~200ms）时，任何抖动都是可听的卡顿。
        //
        //   这里给到约 2 秒音频（24000Hz × 2B × 2s ≈ 96KB）：
        //   首段音频到达后先垫住，后续段落只要平均 RTF ≤ 1.5 就能连续播放不断。
        //   代价是「点下播放」到「真正出声」多等约 0.3~0.5s（首块到达即开始写，
        //   缓冲未满不阻塞），远小于反复断音的影响。
        val streamBuf = maxOf(minBuf * 4, playRate * 2 * 2)
        val at = AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
            AudioFormat.Builder()
                .setSampleRate(playRate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
            streamBuf,
            AudioTrack.MODE_STREAM,
            AudioManager.AUDIO_SESSION_ID_GENERATE
        )
        if (at.state != AudioTrack.STATE_INITIALIZED) {
            try { at.release() } catch (_: Throwable) {}
            throw RuntimeException(str(R.string.err_play_failed) + " (AudioTrack init failed)")
        }
        track = at
        var first = true
        var pauseIdx = 0
        val t0 = System.currentTimeMillis()
        var writtenTotal = 0L
        try {
            at.play()
            engine.synthesizeStream(text, voice).collect { ev ->
                if (stopRequested) return@collect
                when (ev) {
                    is AudioEvent.Chunk -> {
                        var pcm = if (srcRateHz == playRate || srcRateHz <= 0) ev.data
                                  else PcmResampler.resample16BitMono(ev.data, srcRateHz, playRate)
                        if (gain != 1f) pcm = PcmResampler.gain16BitMono(pcm, gain)
                        // 该段之后若带停顿标记，追加静音
                        if (pauseIdx < pauses.size && pauses[pauseIdx] > 0) {
                            val sil = ByteArray(playRate * 2 * pauses[pauseIdx] / 1000)
                            pcm = pcm + sil
                        }
                        pauseIdx++
                        // ★ zv-fix87：流式链路也统一接入 AudioMix（BGM 混入门 + 全局位置连续）
                        pcm = try { com.mtts.app.util.AudioMix.mixBgmForApp(pcm) } catch (_: Throwable) { pcm }
                        if (first) {
                            first = false
                            MttsLog.i("Vm", "stream 首块 ${System.currentTimeMillis() - t0}ms " +
                                "bytes=${pcm.size}")
                            onFirstChunk()
                        }
                        var off = 0
                        while (off < pcm.size && !stopRequested && track != null) {
                            val len = minOf(blockW, pcm.size - off)
                            val w = at.write(pcm, off, len)
                            if (w <= 0) break
                            off += w
                            writtenTotal += w
                        }
                    }
                    is AudioEvent.Error -> MttsLog.w("Vm", "stream error: ${ev.message}")
                    else -> {}
                }
            }
            MttsLog.i("Vm", "stream 写完 ${System.currentTimeMillis() - t0}ms bytes=$writtenTotal")
            // 等播放头把剩余数据放完
            if (!stopRequested) {
                val totalSamples = writtenTotal / 2
                val deadline = System.currentTimeMillis() + 3000
                while (System.currentTimeMillis() < deadline && track != null && !stopRequested) {
                    val head = try { at.playbackHeadPosition.toLong() } catch (_: Throwable) { -1L }
                    if (head >= totalSamples) break
                    delay(30)
                }
            }
        } finally {
            try { at.pause() } catch (_: Throwable) {}
            try { at.flush() } catch (_: Throwable) {}
            try { at.stop() } catch (_: Throwable) {}
            try { at.release() } catch (_: Throwable) {}
            if (track === at) track = null
        }
    }

    /**
     * 将 PCM（16bit / 单声道，srcRateHz 为源采样率）播放。
     *
     * ★ 统一 24kHz 输出：本设备直接建 16kHz AudioTrack 会无声（playbackHeadPosition 冻结、
     *    write 无效），而 24kHz 一直正常。故 16k 数据一律重采样到 24k 再播放，
     *   与 playDialog/系统 TTS 一致——既有声音又不因采样率不匹配而变调/杂音。
     */
    private fun playPcm(pcm: ByteArray, srcRateHz: Int = 24000, sfxNames: List<com.mtts.app.util.TextPreprocessor.SfxAt> = emptyList()) {
        val playRate = 24000   // 统一输出采样率
        val raw0 = if (srcRateHz == playRate || srcRateHz <= 0) pcm
                   else PcmResampler.resample16BitMono(pcm, srcRateHz, playRate)
        // ★ 音效混音（BGM + sfx 标记），在统一 24kHz PCM 上执行
        val raw = applySoundFx(raw0, sfxNames)
        if (raw.isEmpty()) return
        val minBuf = AudioTrack.getMinBufferSize(playRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)

        // ================= 短音频：pad 到超过内部缓冲，强制走阻塞写入 =================
        // 日志实证（本设备华为 AudioTrack）：
        //   数据 > 内部实际缓冲（~minBuf，传入 bufferSize 仅建议值）→ write 阻塞 → 播放线程被喂 → 有声
        //   数据 < 内部实际缓冲 → 一次吞入 → 播放线程不启动 → 无声（writeMs≈1ms、head 冻结）
        //   MODE_STATIC 在本设备初始化失败（已实测回落），故用「尾部补静音」方案：
        //   pad 后大小 > minBuf → write(pad) 必定阻塞 → 播放线程启动出声（静音=0，无杂音）。
        val blockW = 32 * 1024
        val data = if (raw.size < minBuf) {
            // 补静音到 minBuf + 一个 write 块（保证首次 write 就阻塞），尾部全是 0 = 无声
            val pad = minBuf + blockW
            java.util.Arrays.copyOf(raw, maxOf(raw.size, pad))
        } else raw
        if (data.isEmpty()) return

        // ★ 强制最小缓冲作为请求值（设备内部仍可能抬升到 minBuf，但我们要的是 write 阻塞）
        var bufferSize = 4096
        val streamTrack = try {
            AudioTrack(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
                AudioFormat.Builder()
                    .setSampleRate(playRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
                bufferSize,
                AudioTrack.MODE_STREAM,
                AudioManager.AUDIO_SESSION_ID_GENERATE
            ).also {
                if (it.state != AudioTrack.STATE_INITIALIZED) {
                    try { it.release() } catch (_: Throwable) {}
                }
            }
        } catch (t: Throwable) { null }
        val finalTrack = streamTrack?.takeIf { it.state == AudioTrack.STATE_INITIALIZED } ?: run {
            bufferSize = minBuf
            AudioTrack(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
                AudioFormat.Builder()
                    .setSampleRate(playRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
                bufferSize,
                AudioTrack.MODE_STREAM,
                AudioManager.AUDIO_SESSION_ID_GENERATE
            )
        }
        track = finalTrack
        if (finalTrack.state != AudioTrack.STATE_INITIALIZED) {
            throw RuntimeException(str(R.string.err_play_failed) + " (AudioTrack init failed $playRate)")
        }
        MttsLog.d("Vm", "audioTrack minBuf=$minBuf buffer=$bufferSize raw=${raw.size} pad=${data.size}")
        requestAudioFocusForPlayback()
        finalTrack.play()
        MttsLog.d("Vm", "play start", mapOf("rate" to playRate, "srcRate" to srcRateHz, "bytes" to raw.size))

        // 分块阻塞写入（data >= minBuf+block → 首次 write 即阻塞，播放线程必然启动）
        var offset = 0
        val writeStart = System.currentTimeMillis()
        while (offset < data.size && track != null && !stopRequested) {
            val len = minOf(blockW, data.size - offset)
            val written = finalTrack.write(data, offset, len)
            if (written <= 0) {
                // ★ 停止导致的 write 失败不算异常——静默退出，不抛 RuntimeException
                if (stopRequested || track == null) break
                throw RuntimeException(str(R.string.err_play_failed) + " (write=$written)")
            }
            offset += written
        }
        val writeMs = System.currentTimeMillis() - writeStart
        MttsLog.d("Vm", "play written bytes=$offset writeMs=$writeMs")

        // 等原始音频播完（pad 静音随音频一起播，等待按「原始时长」算，head 推进则提前退出）
        val totalSamples = raw.size / 2L
        val totalMs = raw.size * 1000L / (playRate * 2L)
        val remainMs = maxOf(0L, totalMs - writeMs) + 250
        val drainDeadline = System.currentTimeMillis() + remainMs
        while (System.currentTimeMillis() < drainDeadline && track != null && !stopRequested) {
            val head = try { finalTrack.playbackHeadPosition.toLong() } catch (_: Throwable) { -1L }
            if (head >= totalSamples) break
            try { Thread.sleep(30) } catch (_: Throwable) {}
        }
        // 被停止时立即静音（不等异步 release），避免残留一两秒尾音
        if (stopRequested || track == null) {
            try { finalTrack.pause() } catch (_: Throwable) {}
            try { finalTrack.flush() } catch (_: Throwable) {}
        }
        MttsLog.d("Vm", "drain done totalSamples=$totalSamples remainMs=$remainMs")
        try { finalTrack.stop() } catch (_: Throwable) {}
        try { finalTrack.flush() } catch (_: Throwable) {}
        try { finalTrack.release() } catch (_: Throwable) {}
        track = null
        abandonAudioFocusForPlayback()
    }

    /** 播放任意文本（预处理测试用）：用当前引擎 + 当前音色合成播放，不改动 uiState.text */
    fun playText(text: String) {
        val t = text.trim()
        if (t.isBlank()) return
        if (_uiState.value.playing) { stopPlayback(); return }
        val state = _uiState.value
        val engine = state.currentEngine ?: return
        val voice = state.selectedVoice

        stopRequested = false
        viewModelScope.launch {
            _uiState.value = state.copy(playing = true, synthesizing = true, error = null, audioReady = false)
            try {
                withContext(Dispatchers.IO) {
                    val (spd, vol, pit) = effectiveVoiceParams(engine, voice)
                    // ★ 标记处理（停顿/音量/音调）：剥离标记后再合成，
                    //   与 TtsService 一致，避免 ⟨pause:ms⟩ 等标记被引擎当普通文本朗读出来
                    val pauses = TextPreprocessor.extractPauses(t)
                    // 音量/音调标记（智能识别注入 ⟨vol:x⟩/⟨pit:x⟩）—— 试听链路也要应用，与 TtsService 一致
                    val volMark = TextPreprocessor.extractVol(t)
                    val pitMark = TextPreprocessor.extractPitchAdjust(t)
                    val clean = TextPreprocessor.stripAllMarkers(t)
                    val effVol = (vol * volMark).coerceIn(0f, 2f)
                    val effPit = (pit + pitMark).coerceIn(-1f, 1f)
                    val pcm = synthesizeWithTimeout(engine, voice, spd, 1.0f, effPit, clean)
                    if (pcm.isEmpty()) throw RuntimeException(str(R.string.err_no_audio))
                    // ★ 峰值归一化音量均衡
                    val balanced = PcmResampler.balanceVolume16BitMono(pcm, effVol)
                    val rate = voiceSampleRate(voice, engine.code)
                    // ★ 停顿必须落在标记所在的位置，不能全部堆到句尾。
                    //
                    //   旧实现只取 pauses.sum() 拼在末尾，导致：
                    //   预览里明明写着 ⟨pause:150⟩，实际试听却是整句连读、
                    //   最后多出一段静音 —— 听起来就是「没有停顿」。
                    //
                    //   现在按标记把原文切成多段，逐段合成，段间插入对应静音。
                    //   只有一段时（无标记）行为与旧实现完全一致。
                    //
                    // ★ 合成调度与对话模式统一走 Prefetcher：段与段之间也预读，
                    //   避免「合成一段 → 等 → 再合成下一段」的串行空档。
                    val segments = TextPreprocessor.splitByPauses(t)
                        .map { (segText, ms) -> TextPreprocessor.stripAllMarkers(segText) to ms }
                        .filter { it.first.isNotBlank() || it.second > 0 }

                    val full: ByteArray = if (segments.size <= 1 && segments.none { it.second > 0 }) {
                        balanced
                    } else {
                        // 每段合成一个 SynthResult（音量已归一化、段尾静音已附加），
                        // 由 Prefetcher 按窗口深度并行准备，这里按顺序拼接。
                        val segScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
                        val pf = Prefetcher(segScope)
                        if (engine.code == "zipvoice") {
                            pf.setInitialDepth(Prefetcher.depthForSteps(AppPrefs.getZipVoiceSteps()))
                        }
                        try {
                            val total = segments.size
                            var enq = 0
                            while (enq < total && pf.pending < pf.depth) {
                                val (segText, afterMs) = segments[enq++]
                                pf.submit {
                                    val st = System.currentTimeMillis()
                                    val sp = if (segText.isBlank()) ByteArray(0)
                                             else synthesizeWithTimeout(engine, voice, spd, 1.0f, effPit, segText)
                                    val cost = System.currentTimeMillis() - st
                                    if (sp.isEmpty()) {
                                        // 纯静音段也要产出一个结果，保证顺序对齐
                                        val sil = if (afterMs > 0) ByteArray(rate * 2 * afterMs / 1000) else ByteArray(0)
                                        return@submit SynthResult(sil, rate, "", cost, 0L, true)
                                    }
                                    var out = PcmResampler.balanceVolume16BitMono(sp, effVol)
                                    if (afterMs > 0) out = out + ByteArray(rate * 2 * afterMs / 1000)
                                    val audioMs = sp.size / 2 * 1000L / rate
                                    SynthResult(out, rate, segText, cost, audioMs, true)
                                }
                            }
                            val buf = java.io.ByteArrayOutputStream()
                            for (k in 0 until total) {
                                val r = pf.next()
                                if (enq < total && !stopRequested) {
                                    val (segText, afterMs) = segments[enq++]
                                    pf.submit {
                                        val st = System.currentTimeMillis()
                                        val sp = if (segText.isBlank()) ByteArray(0)
                                                 else synthesizeWithTimeout(engine, voice, spd, 1.0f, effPit, segText)
                                        val cost = System.currentTimeMillis() - st
                                        if (sp.isEmpty()) {
                                            val sil = if (afterMs > 0) ByteArray(rate * 2 * afterMs / 1000) else ByteArray(0)
                                            return@submit SynthResult(sil, rate, "", cost, 0L, true)
                                        }
                                        var out = PcmResampler.balanceVolume16BitMono(sp, effVol)
                                        if (afterMs > 0) out = out + ByteArray(rate * 2 * afterMs / 1000)
                                        val audioMs = sp.size / 2 * 1000L / rate
                                        SynthResult(out, rate, segText, cost, audioMs, true)
                                    }
                                }
                                pf.observe(r)
                                if (r.pcm.isNotEmpty()) buf.write(r.pcm)
                                if (stopRequested) break
                            }
                            buf.toByteArray()
                        } finally {
                            pf.clear()
                            segScope.cancel()
                        }
                    }
                    // ★ 用音色真实采样率播放（搜狗/百度 16kHz、微软 24kHz）
                    MttsLog.i("Vm", "appPlay kind=播放文本 engine=${engine.code} voice=$voice bytes=${full.size} text=\"" + MttsLog.full(t).replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
                    startBgmLoop()
                    playPcm(full, rate, effectiveSfxAt(t))
                }
                stopBgmLoop()
                _uiState.value = _uiState.value.copy(playing = false, synthesizing = false)
            } catch (e: Exception) {
                MttsLog.e("Vm", "playText failed", e)
                stopPlayback()
                stopBgmLoop()
                _uiState.value = _uiState.value.copy(
                    playing = false, synthesizing = false,
                    error = e.message ?: str(R.string.err_play_failed)
                )
            }
        }
    }

    /** 更新某个音色的自定义参数（null 表示该项关闭单独设置，清除持久化值回退 config 默认） */
    fun updateVoiceParams(
        voice: String,
        speed: Float?, volume: Float?, pitch: Float?
    ) {
        if (speed != null) AppPrefs.setVoiceSpeed(voice, speed)
        else AppPrefs.clearVoiceSpeed(voice)
        if (volume != null) AppPrefs.setVoiceVolume(voice, volume)
        else AppPrefs.clearVoiceVolume(voice)
        if (pitch != null) AppPrefs.setVoicePitch(voice, pitch)
        else AppPrefs.clearVoicePitch(voice)
    }

    /** 清除某音色的自定义参数，回退到 config 默认 */
    fun resetVoiceParams(voice: String) {
        AppPrefs.clearVoiceParams(voice)
    }

    // ==================== 多引擎对话（多角色） ====================

    /** 更新对话脚本（多行，格式 "角色标签: 台词"，如 "角色1: 你好"） */
    fun onDialogScriptChange(newScript: String) {
        _dialog.value = _dialog.value.copy(script = newScript, error = null)
        persistDialog()
    }

    /** 更新指定索引角色的引擎 + 音色 + 头像 + 禁言 */
    fun updateRole(index: Int, engineCode: String?, voice: String?, avatar: String?, muted: Boolean? = null) {
        val roles = _dialog.value.roles.toMutableList()
        if (index !in roles.indices) return
        val cur = roles[index]
        roles[index] = cur.copy(
            engineCode = engineCode ?: cur.engineCode,
            voice = voice ?: cur.voice,
            avatar = avatar ?: cur.avatar,
            muted = muted ?: cur.muted
        )
        _dialog.value = _dialog.value.copy(roles = roles, error = null)
        persistDialog()
    }

    /** 切换禁言状态 */
    fun toggleMuteRole(index: Int) {
        val roles = _dialog.value.roles.toMutableList()
        if (index !in roles.indices) return
        roles[index] = roles[index].copy(muted = !roles[index].muted)
        _dialog.value = _dialog.value.copy(roles = roles, error = null)
        persistDialog()
    }

    /** 修改角色标签（群员昵称），同时同步脚本中的旧标签 */
    fun updateRoleLabel(index: Int, newLabel: String) {
        val roles = _dialog.value.roles.toMutableList()
        if (index !in roles.indices) return
        val oldLabel = roles[index].label
        roles[index] = roles[index].copy(label = newLabel)
        // 同步脚本中的角色标签
        val newScript = _dialog.value.script.lines().joinToString("\n") { line ->
            val idx = line.indexOfFirst { it == '：' || it == ':' }
            if (idx > 0 && line.substring(0, idx).trim() == oldLabel) {
                "$newLabel${line[idx]}${line.substring(idx + 1)}"
            } else line
        }
        _dialog.value = _dialog.value.copy(roles = roles, script = newScript, error = null)
        persistDialog()
    }

    /** 替换脚本中某一行（原行文本精确匹配）为新的 "角色：台词" */
    fun replaceDialogLine(oldRaw: String, newLine: String) {
        val newScript = _dialog.value.script.lines().joinToString("\n") { line ->
            if (line.trim() == oldRaw) newLine else line
        }
        _dialog.value = _dialog.value.copy(script = newScript, error = null)
        persistDialog()
    }

    /** 从脚本中删除某一行（原行文本精确匹配） */
    fun removeDialogLine(oldRaw: String) {
        val newScript = _dialog.value.script.lines()
            .filter { it.trim() != oldRaw }
            .joinToString("\n")
        _dialog.value = _dialog.value.copy(script = newScript, error = null)
        persistDialog()
    }

    /** 新增一个角色 */
    fun addRole() {
        val roles = _dialog.value.roles.toMutableList()
        val label = "角色${roles.size + 1}"
        val defaultEngine = EngineRegistry.all().getOrNull(roles.size % EngineRegistry.all().size)?.code ?: "microsoft"
        roles.add(DialogRole(label, defaultEngine, ""))
        _dialog.value = _dialog.value.copy(roles = roles, error = null)
        persistDialog()
    }

    /** 删除指定角色（至少保留一个） */
    fun removeRole(index: Int) {
        val roles = _dialog.value.roles.toMutableList()
        if (roles.size <= 1) return
        if (index in roles.indices) {
            roles.removeAt(index)
            _dialog.value = _dialog.value.copy(roles = roles, error = null)
            persistDialog()
        }
    }

    /**
     * 播放对话 —— 逐行解析 "角色标签: 台词"，按标签精确匹配角色配置，
     * 用对应引擎合成 PCM，统一重采样到 24kHz 后拼接为连续 PCM。
     */
    fun playDialog() {
        if (_dialog.value.playing) { stopDialog(); return }
        val state = _dialog.value
        val lines = state.script.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) {
            _dialog.value = state.copy(error = str(R.string.dialog_need_input))
            return
        }
        val roles = state.roles
        if (roles.isEmpty()) {
            _dialog.value = state.copy(error = str(R.string.dialog_need_roles))
            return
        }

        // 角色标签 → 角色映射（支持 "角色1"/"角色2" 等任意标签）
        val roleMap = roles.associateBy { it.label.trim() }

        // 解析每行为 (角色标签, 台词)；分隔符支持英文 ":" 与中文 "："（如 角色3：床前明月光）
        data class Line(val roleLabel: String, val text: String)
        val parsed = ArrayList<Line>()
        for (line in lines) {
            val idx = line.indexOfAny(charArrayOf(':', '：'))
            if (idx <= 0 || idx >= line.length - 1) {
                _dialog.value = state.copy(error = str(R.string.dialog_bad_format, line))
                return
            }
            val role = line.substring(0, idx).trim()
            val text = line.substring(idx + 1).trim()
            if (!roleMap.containsKey(role)) {
                _dialog.value = state.copy(error = str(R.string.dialog_role_missing, role, roleMap.keys.joinToString(", ")))
                return
            }
            parsed.add(Line(role, text))
        }

        MttsLog.d("Dialog", "play start", mapOf("lines" to parsed.size, "roles" to roles.size))
        _dialog.value = state.copy(playing = true, error = null, progressLine = -1)
        // ★ 新播放会话开始：清掉上一次 stop 残留的标志（此处 playing=false，无并发 worker 竞争）
        stopRequested = false

        // ★ 对话句间隔：本句单独间隔 > 角色默认间隔 > 全局默认（毫秒）
        val defaultIntervalMs = AppPrefs.getDialogIntervalMs().coerceIn(0, 10000)

        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                try {
                    // ★ 启动常驻 BGM 循环（与语音轨道并行，句间等待也连续）
                    startBgmLoop()
                    // 逐行合成并立即播放，进度行与实际发声严格同步。
                    // ★ stopRequested 不在此重置：若用户在进入循环前就按了 stop，此处重置会吞掉请求
                    // ★ 防回环静默熔断：连续多行合成失败（引擎故障/断网）时不无限跳过，有界退出
                    var consecutiveLineFailures = 0

                    // ★★ 预读流水线：当前句播放的同时，后台把下一句合成好。
                    //
                    //   原实现是纯串行——合成完 → 播完 → 等停顿 → 才合成下一句。
                    //   实测日志（14:35:58~14:36:07）：
                    //     「吃了吗」 合成 1541ms，播完 14:36:00.742
                    //     「快吃啊」 14:36:01.521 才开始合成，又等 1280ms
                    //     「床前明月光」 播完才对，合成 4470ms
                    //   于是每两句之间必然露出一段空白，长度还随合成耗时浮动，
                    //   节奏完全乱掉。克隆引擎单句就要 1.3~4.5 秒，问题最严重。
                    //
                    //   现在用「单槽位预读」：
                    //     - 播第 i 句之前，先并行启动第 i+1 句的合成
                    //     - 第 i 句播完 + 句间隔结束，第 i+1 句早就合成好了
                    //     - 句间只剩设定的停顿，不再是「停顿 + 合成耗时」
                    //
                    //   为什么只预读 1 句：克隆合成吃满 CPU（6 线程），
                    //   同时跑多个会把播放线程拖到卡顿；单槽位足够覆盖单句播放时长。

/** 合成第 [idx] 行；失败/跳过返回 ok=false */
                    suspend fun synthLine(idx: Int): SynthResult {
                        val line = parsed[idx]
                        val role = roleMap[line.roleLabel] ?: return SynthResult.skip()
                        if (role.muted) return SynthResult.skip()
                        val engine = EngineRegistry.get(role.engineCode)
                        if (engine == null) {
                            MttsLog.w("Dialog", "line[$idx] 引擎缺失 ${role.engineCode}，跳过")
                            return SynthResult.skip()
                        }
                        val voice = role.voice.ifBlank {
                            engine.listVoices().firstOrNull()?.shortName ?: ""
                        }
                        if (voice.isBlank()) {
                            MttsLog.w("Dialog", "line[$idx] 无可用音色，跳过")
                            return SynthResult.skip()
                        }
                        MttsLog.d("Dialog", "line[$idx] synth", mapOf(
                            "role" to role.label, "engine" to engine.code,
                            "voice" to voice, "text" to MttsLog.full(line.text)))
                        val engineVoices = engine.listVoices()
                        val (spd, _, pit) = effectiveVoiceParams(engine, voice, engineVoices)
                        val playRate = voiceSampleRate(voice, engine.code, engineVoices)
                        val userVol = AppPrefs.getVoiceVolume(voice)
                            ?: AppPrefs.getGlobalVolume()
                            ?: 1f
                        val pauses = TextPreprocessor.extractPauses(line.text)
                        val volMark = TextPreprocessor.extractVol(line.text)
                        val pitMark = TextPreprocessor.extractPitchAdjust(line.text)
                        val cleanText = TextPreprocessor.stripAllMarkers(line.text)
                        val effVol = (userVol * volMark).coerceIn(0f, 2f)
                        val effPit = (pit + pitMark).coerceIn(-1f, 1f)
                        // ★ zv-fix98n：BGM/音效跟随 TTS 音量
                        com.mtts.app.util.SoundEffectManager.ttsVolume = effVol

                        val t0 = System.currentTimeMillis()
                        var pcm = try {
                            synthesizeWithTimeout(engine, voice, spd, 1.0f, effPit, cleanText)
                        } catch (e: Exception) {
                            MttsLog.w("Dialog", "line[$idx] 合成异常: ${e.message}")
                            ByteArray(0)
                        }
                        if (pcm.isEmpty()) {
                            if (cleanText.none { it.isLetterOrDigit() }) {
                                // ★ 本行只有标点（如「……」），没有可念内容——
                                //   引擎返回空是正常行为，不是故障，不计入熔断
                                MttsLog.i("Dialog", "line[$idx] 纯标点行，静默跳过: 「${cleanText.take(8)}」")
                                return SynthResult.skipBenign(playRate, cleanText)
                            }
                            MttsLog.w("Dialog", "line[$idx] 空 PCM，跳过继续")
                            return SynthResult.skip(playRate, cleanText)
                        }
                        val costMs = System.currentTimeMillis() - t0
                        val audioMs = pcm.size / 2 * 1000L / playRate
                        MttsLog.d("Dialog", "line[$idx] 预读完成 耗时=${costMs}ms 音频=${audioMs}ms " +
                            "ratio=${"%.2f".format(costMs.toFloat() / audioMs.coerceAtLeast(1))}")

                        pcm = PcmResampler.balanceVolume16BitMono(pcm, effVol, maxGain = 8.0f)
                        val silenceMs = pauses.sum()
                        if (silenceMs > 0) {
                            val silence = ByteArray(playRate * 2 * silenceMs / 1000)
                            pcm = pcm + silence
                        }
                        return SynthResult(pcm, playRate, cleanText, costMs, audioMs, true)
                    }

                    /** 播放列表里是否有克隆角色（决定冷启动窗口按哪套步数估） */
                    fun anyCloneRole(): Boolean =
                        parsed.any { roleMap[it.roleLabel]?.engineCode == "zipvoice" }

                    val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
                    // ★ 自适应预读：窗口深度由实测 ratio 决定（见 Prefetcher）。
                    //   冷启动时按克隆重步数估一个起点 —— 步数越多单句合成越慢，
                    //   需要的提前量越大。之后全靠实测值自我修正。
                    val prefetcher = Prefetcher(scope)
                    prefetcher.setInitialDepth(
                        Prefetcher.depthForSteps(
                            if (anyCloneRole()) AppPrefs.getZipVoiceSteps() else 1
                        )
                    )
                    try {
                        // 灌满初始窗口（首句也必须经过 prefetcher，保证顺序一致）
                        var nextToEnqueue = 0
                        while (nextToEnqueue < parsed.size && prefetcher.pending < prefetcher.depth) {
                            val idx = nextToEnqueue++
                            prefetcher.submit { synthLine(idx) }
                        }

                        for (i in parsed.indices) {
                            // 循环开头即检查 stop，避免停后仍合成/播出下一句
                            if (stopRequested) break

                            val ready = prefetcher.next()
                            // 每消费一块就补一块，维持窗口深度
                            if (nextToEnqueue < parsed.size && !stopRequested) {
                                val idx = nextToEnqueue++
                                prefetcher.submit { synthLine(idx) }
                            }
                            // 实测结果驱动窗口调整（合成慢 → 自动加深）
                            prefetcher.observe(ready)

                            if (!ready.ok) {
                                if (ready.benign) {
                                    // ★ 纯标点等良性跳过：不算失败、不清零熔断计数，
                                    //   只是安静地过掉这一行（保持已有的连续失败状态）
                                    _dialog.value = _dialog.value.copy(progressLine = i)
                                    continue
                                }
                                consecutiveLineFailures++
                                if (consecutiveLineFailures >= 5) {
                                    throw RuntimeException("连续多行失败，停止播放")
                                }
                                _dialog.value = _dialog.value.copy(progressLine = i)
                                continue
                            }
                            consecutiveLineFailures = 0

                            if (stopRequested) break
                            _dialog.value = _dialog.value.copy(progressLine = i)
                            // 阻塞播放该行直到播完（stopDialog 置 stopRequested=true 打断等待）
                            playPcm(ready.pcm, ready.rate, effectiveSfxAt(ready.cleanText))

                            // ★ 句间隔：窗口够深时下一句早已合成完毕，
                            //   这里等的就纯粹是用户设定的停顿，不再叠加合成耗时。
                            val lineInterval = AppPrefs.getLineIntervalMs(parsed[i].text).coerceIn(0, 10000)
                            val intervalMs = if (lineInterval > 0) lineInterval else defaultIntervalMs
                            if (intervalMs > 0 && i < parsed.size - 1) {
                                val until = System.currentTimeMillis() + intervalMs
                                while (System.currentTimeMillis() < until && !stopRequested) {
                                    try { Thread.sleep(20) } catch (_: Throwable) {}
                                }
                            }
                        }
                    } finally {
                        // 停掉所有还没跑完的预读任务，避免退出后继续吃 CPU
                        scope.cancel()
                    }
                } catch (e: Exception) {
                    if (stopRequested) {
                        // ★ 用户主动停止导致的 write 中断不算错误——静默处理
                        try { track?.pause() } catch (_: Throwable) {}
                        try { track?.flush() } catch (_: Throwable) {}
                        try { track?.release() } catch (_: Throwable) {}
                        track = null
                        _dialog.value = _dialog.value.copy(playing = false)
                    } else {
                        MttsLog.e("Dialog", "play failed", e)
                        try { track?.pause() } catch (_: Throwable) {}
                        try { track?.flush() } catch (_: Throwable) {}
                        try { track?.release() } catch (_: Throwable) {}
                        track = null
                        _dialog.value = _dialog.value.copy(
                            playing = false, error = e.message ?: str(R.string.dialog_play_failed))
                    }
                }
            }
            stopRequested = false
            stopBgmLoop()
            _dialog.value = _dialog.value.copy(playing = false, progressLine = -1)
        }
    }

    /** 停止对话播放 */
    fun stopDialog() {
        stopRequested = true
        stopBgmLoop()
        // ★ 同步立即静音当前 track（pause+flush），release 留异步——
        //   否则异步窗口内 playPcm 的阻塞 write 还能继续喂入 1~2 秒尾音
        val t = track
        try { t?.pause() } catch (_: Throwable) {}
        try { t?.flush() } catch (_: Throwable) {}
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                try { t?.release() } catch (_: Throwable) {}
            }
            track = null
            _dialog.value = _dialog.value.copy(playing = false)
        }
    }

    /** 各引擎的合成采样率（微软 24kHz / 搜狗 16kHz / 百度 16kHz；未知引擎默认 24kHz） */
    private fun engineSampleRate(code: String): Int = when (code) {
        "sougou", "bdetts" -> 16000
        else -> 24000
    }

    /**
     * 音色真实采样率（主播放/试听用）：
     * 优先取 config.yaml 音色自带 sampleRate（搜狗/百度多为 16000，微软 24000），
     * 缺省回退引擎采样率。必须用真实采样率建 AudioTrack，
     * 否则 16k 数据按 24k 播放会变调 + 产生杂音。
     */
    private fun voiceSampleRate(voice: String, fallbackCode: String, voices: List<Voice> = _uiState.value.voices): Int {
        // ★ 采样率从「指定引擎音色列表」取（对话播放传入目标引擎 voices；否则找不到音色回退错误采样率）
        val v = voices.firstOrNull { it.shortName == voice }
        return v?.sampleRate?.takeIf { it > 0 } ?: engineSampleRate(fallbackCode)
    }

    override fun onCleared() {
        try { track?.pause() } catch (_: Throwable) {}
        try { track?.release() } catch (_: Throwable) {}
        track = null
        stopBgmLoop()
        super.onCleared()
    }
}
