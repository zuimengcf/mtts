package com.mtts.app.util

import android.content.Context
import android.content.SharedPreferences
import com.mtts.app.MttsApplication
import com.mtts.app.R

/**
 * 轻量 Settings 持久化封装（SharedPreferences）。
 *
 * 存储两类数据：
 *  1. 测试文本 —— 可编辑的设置项，供「内置测试」按钮填入。
 *  2. 每个音色的合成参数（语速 speed / 音量 volume / 音高 pitch），
 *     按音色 shortName 维度存储；未设置时回退到 config.yaml 的自带值。
 */
object AppPrefs {

    private const val PREFS = "mtts_settings"
    private const val KEY_TEST_TEXT = "test_text"

    private const val KEY_VOICE_SPEED = "voice_speed_"
    private const val KEY_VOICE_VOLUME = "voice_volume_"
    private const val KEY_VOICE_PITCH = "voice_pitch_"

    /** 测试文本默认值（读字符串资源，避免硬编码） */
    val DEFAULT_TEST_TEXT: String
        get() = MttsApplication.ctx()?.getString(R.string.test_text_default) ?: ""

    private fun prefs(): SharedPreferences? =
        MttsApplication.ctx()?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---------- 测试文本 ----------

    fun getTestText(): String =
        prefs()?.getString(KEY_TEST_TEXT, DEFAULT_TEST_TEXT) ?: DEFAULT_TEST_TEXT

    fun setTestText(text: String) {
        prefs()?.edit()?.putString(KEY_TEST_TEXT, text)?.apply()
    }

    // ---------- 每音色合成参数（null = 未自定义，回退 config） ----------

    fun getVoiceSpeed(voice: String): Float? = getVoiceParam(KEY_VOICE_SPEED, voice)
    fun getVoiceVolume(voice: String): Float? = getVoiceParam(KEY_VOICE_VOLUME, voice)
    fun getVoicePitch(voice: String): Float? = getVoiceParam(KEY_VOICE_PITCH, voice)

    fun setVoiceSpeed(voice: String, v: Float) = setVoiceParam(KEY_VOICE_SPEED, voice, v)
    fun setVoiceVolume(voice: String, v: Float) = setVoiceParam(KEY_VOICE_VOLUME, voice, v)
    fun setVoicePitch(voice: String, v: Float) = setVoiceParam(KEY_VOICE_PITCH, voice, v)

    private fun getVoiceParam(prefix: String, voice: String): Float? {
        val p = prefs() ?: return null
        if (!p.contains(prefix + voice)) return null
        return p.getFloat(prefix + voice, 0f)
    }

    private fun setVoiceParam(prefix: String, voice: String, v: Float) {
        prefs()?.edit()?.putFloat(prefix + voice, v)?.apply()
    }

    /** 清除某音色的全部自定义参数（回退到 config 默认） */
    fun clearVoiceParams(voice: String) {
        prefs()?.edit()
            ?.remove(KEY_VOICE_SPEED + voice)
            ?.remove(KEY_VOICE_VOLUME + voice)
            ?.remove(KEY_VOICE_PITCH + voice)
            ?.apply()
    }

    /** 清除单项音色参数（关闭单独设置开关用；不清除则旧的自定义值会一直残留） */
    fun clearVoiceSpeed(voice: String) = prefs()?.edit()?.remove(KEY_VOICE_SPEED + voice)?.apply()
    fun clearVoiceVolume(voice: String) = prefs()?.edit()?.remove(KEY_VOICE_VOLUME + voice)?.apply()
    fun clearVoicePitch(voice: String) = prefs()?.edit()?.remove(KEY_VOICE_PITCH + voice)?.apply()

    // ---------- 全局合成参数（无 per-voice 单独配置时的回退基准） ----------
    private const val KEY_GLOBAL_SPEED = "global_speed"
    private const val KEY_GLOBAL_VOLUME = "global_volume"
    private const val KEY_GLOBAL_PITCH = "global_pitch"

    /** 全局语速（null = 未设置，跟随 config 自带/默认） */
    fun getGlobalSpeed(): Float? = getGlobalParam(KEY_GLOBAL_SPEED)
    /** 全局音量（null = 未设置，跟随 config 自带/默认） */
    fun getGlobalVolume(): Float? = getGlobalParam(KEY_GLOBAL_VOLUME)
    /** 全局音调（null = 未设置，跟随 config 自带/默认） */
    fun getGlobalPitch(): Float? = getGlobalParam(KEY_GLOBAL_PITCH)

    fun setGlobalSpeed(v: Float) { prefs()?.edit()?.putFloat(KEY_GLOBAL_SPEED, v)?.apply() }
    fun setGlobalVolume(v: Float) { prefs()?.edit()?.putFloat(KEY_GLOBAL_VOLUME, v)?.apply() }
    fun setGlobalPitch(v: Float) { prefs()?.edit()?.putFloat(KEY_GLOBAL_PITCH, v)?.apply() }

    /** 清除全局参数（回到跟随 config 自带/默认） */
    fun clearGlobalParams() {
        prefs()?.edit()
            ?.remove(KEY_GLOBAL_SPEED)
            ?.remove(KEY_GLOBAL_VOLUME)
            ?.remove(KEY_GLOBAL_PITCH)
            ?.apply()
    }

    private fun getGlobalParam(key: String): Float? {
        val p = prefs() ?: return null
        if (!p.contains(key)) return null
        return p.getFloat(key, -1f).takeIf { it >= 0 }
    }

    // ---------- ZipVoice 克隆模型精度 ----------
    private const val KEY_ZV_USE_INT8 = "zv_use_int8"

    /**
     * ZipVoice 是否使用 int8 量化模型（默认 true）。
     *
     *   true  = int8：decoder 124MB，真机实测 RTF 0.42，steps=4 音质已达标
     *   false = 非量化：decoder 477MB，理论音质更好，但内存翻 4 倍、速度慢约 4 倍
     *
     * 切换后必须在下次合成前调用 ZipVoiceEngine.release()，否则仍用旧模型。
     */
    fun isZipVoiceInt8(): Boolean = getBoolean(KEY_ZV_USE_INT8, true)
    fun setZipVoiceInt8(on: Boolean) = putBoolean(KEY_ZV_USE_INT8, on)

    // ---------- ZipVoice 推理强度 ----------
    private const val KEY_ZV_STEPS = "zv_steps"
    private const val KEY_ZV_GUIDANCE = "zv_guidance"
    private const val KEY_ZV_TSHIFT = "zv_tshift"
    private const val KEY_ZV_WARMUP = "zv_warmup"

    /**
     * 是否在 App 启动时后台预热 ZipVoice 模型（默认 true）。
     *
     * 开：冷启动后多占约 180MB 内存、耗 2~3 秒 CPU，但第一次播报即时响应。
     * 关：省内存、启动更快，代价是第一句要多等约 1.8 秒加载模型。
     *
     * 低内存设备（最大堆 256MB 且没有 largeHeap）建议关掉。
     */
    fun isZipVoiceWarmupEnabled(): Boolean = getBoolean(KEY_ZV_WARMUP, true)
    fun setZipVoiceWarmupEnabled(on: Boolean) = putBoolean(KEY_ZV_WARMUP, on)

    /**
     * flow-matching 迭代步数（默认 4）。
     *
     * 这是音质与速度最直接的旋钮：
     *   2 → RTF 0.42，但有轻微底噪（真机实测静音帧 6.5~7.8%，真人 3.6%）
     *   4 → 底噪消失，音质"完美"，耗时约翻倍
     *   6~8 → 边际收益很小，不建议
     */
    fun getZipVoiceSteps(): Int = getInt(KEY_ZV_STEPS, 4).coerceIn(1, 16)
    fun setZipVoiceSteps(v: Int) = putInt(KEY_ZV_STEPS, v.coerceIn(1, 16))

    // ===== 参考音频截断 =====
    //
    // ZipVoice 是零样本克隆：参考音频要和参考文本一起被编码成条件，
    // 参考音频越长，编码耗时越长，每次合成都要付这份代价。
    //
    // 实测参考音频 3 秒已足够刻画音色与韵律；超过 3 秒的部分几乎不再
    // 提升相似度，但推理时间线性上涨。所以默认收 3 秒，并提供可调值。
    //
    // 为什么要有 0~3 可拖动：截断点和「这句话在哪里说完」不总是一致，
    // 固定 3 秒可能把某个字的尾音切掉（听感是音色发飘、有杂音）。
    // 让用户能往回拉到 1.5~2.5 秒，就能避开切在字中间的位置。

    private const val KEY_ZV_REF_TRIM_MS = "zv_ref_trim_ms"

    /** 手动上限：容许拉到 10 秒（超过 3 秒的部分提升很小，但由用户决定） */
    const val ZV_REF_TRIM_MAX_MS = 10_000

    /** 默认截断长度：3 秒。0 = 不截断（用全长）。 */
    const val ZV_REF_TRIM_DEFAULT_MS = 3_000

    /**
     * 参考音频截断长度（毫秒）。
     *
     * 范围 0~10000：
     *   - 0        = 不截断，用参考音频全长（最慢，仅在音色异常时排查用）
     *   - 3000     = 默认值，音色刻画已足够，推理最快
     *   - 3000~10s = 手动放宽。当 3 秒正好切在某个字中间、听起来音色发飘时，
     *                往上拉到能覆盖完整句子的位置即可
     */
    fun getZipVoiceRefTrimMs(): Int =
        getInt(KEY_ZV_REF_TRIM_MS, ZV_REF_TRIM_DEFAULT_MS).coerceIn(0, ZV_REF_TRIM_MAX_MS)

    fun setZipVoiceRefTrimMs(v: Int) =
        putInt(KEY_ZV_REF_TRIM_MS, v.coerceIn(0, ZV_REF_TRIM_MAX_MS))

    /** 截断是否启用参考文本自动对齐（关掉则按比例估字数） */
    private const val KEY_ZV_REF_TRIM_ASR = "zv_ref_trim_asr"
    fun isZipVoiceRefTrimAsr(): Boolean = getBoolean(KEY_ZV_REF_TRIM_ASR, true)
    fun setZipVoiceRefTrimAsr(on: Boolean) = putBoolean(KEY_ZV_REF_TRIM_ASR, on)

    /**
     * 音色相似度引导强度（CFG）。默认 1.5。
     *
     * 值越大越"贴参考音色"，但过大会让韵律变平、发音发紧；
     * 值太小则音色飘、不像本人。sherpa-onnx 要求必须 > 0。
     */
    fun getZipVoiceGuidance(): Float = getFloat(KEY_ZV_GUIDANCE, 1.5f).coerceIn(0.1f, 4f)
    fun setZipVoiceGuidance(v: Float) = putFloat(KEY_ZV_GUIDANCE, v.coerceIn(0.1f, 4f))

    /**
     * flow-matching 时间偏移。默认 0.5，必须 >= 0。
     *
     * 偏大 → 高频细节更多、更"亮"，但容易刺耳；
     * 偏小 → 更闷更稳。取值区间 0.2~1.0 有意义。
     */
    fun getZipVoiceTShift(): Float = getFloat(KEY_ZV_TSHIFT, 0.5f).coerceIn(0f, 2f)
    fun setZipVoiceTShift(v: Float) = putFloat(KEY_ZV_TSHIFT, v.coerceIn(0f, 2f))

    /** 恢复推理参数出厂值 */
    fun clearZipVoiceTuning() {
        prefs()?.edit()
            ?.remove(KEY_ZV_STEPS)
            ?.remove(KEY_ZV_GUIDANCE)
            ?.remove(KEY_ZV_TSHIFT)
            ?.apply()
    }

    // ---------- 系统 TTS 参数（是否使用外部 App 传入的语速/音调） ----------

    private const val KEY_EXTERNAL_PARAMS = "use_external_params"

    /**
     * 系统 TTS 场景下的参数来源开关（默认 false，忽略系统传入参数）。
     *   true  = 使用系统 TTS 传入的 speechRate / pitch（阅读器、微信等 App 自己设的语速/音调生效）
     *   false = 忽略系统传入的参数，强制使用本 App 配置的全局/per-voice 参数
     *           （默认值。避免 OPPO 等厂商把"系统中间"的 rate=292 传给引擎，
     *            被 /100 误判成 2.92x，导致阅读器等外部 App 调用 mtts 整体偏快）
     */
    fun isExternalParamsEnabled(): Boolean = getBoolean(KEY_EXTERNAL_PARAMS, false)

    fun setExternalParamsEnabled(on: Boolean) { putBoolean(KEY_EXTERNAL_PARAMS, on) }

    // ---------- 通用字符串 / 布尔存取（供文本预处理层等使用） ----------

    fun getString(key: String, def: String = ""): String? =
        prefs()?.getString(key, def)

    fun putString(key: String, value: String) {
        prefs()?.edit()?.putString(key, value)?.apply()
    }

    fun getBoolean(key: String, def: Boolean = false): Boolean =
        prefs()?.getBoolean(key, def) ?: def

    fun putBoolean(key: String, value: Boolean) {
        prefs()?.edit()?.putBoolean(key, value)?.apply()
    }

    fun getInt(key: String, def: Int = 0): Int =
        prefs()?.getInt(key, def) ?: def
    fun putInt(key: String, value: Int) {
        prefs()?.edit()?.putInt(key, value)?.apply()
    }
    fun getFloat(key: String, def: Float = 0f): Float =
        prefs()?.getFloat(key, def) ?: def
    fun putFloat(key: String, value: Float) {
        prefs()?.edit()?.putFloat(key, value)?.apply()
    }

    // ---------- 每个引擎页选中的发言人（切引擎/重启后恢复） ----------

    private const val KEY_SELECTED_VOICE = "selected_voice_"

    /** 某引擎上次选择的发言人（未保存返回 null） */
    fun getSelectedVoice(engine: String): String? =
        getString(KEY_SELECTED_VOICE + engine, "")?.takeIf { it.isNotBlank() }

    /** 保存某引擎当前选择的发言人 */
    fun setSelectedVoice(engine: String, voice: String) =
        putString(KEY_SELECTED_VOICE + engine, voice)

    // ---------- 每引擎音色显示顺序（长按拖动排序持久化） ----------

    private const val KEY_VOICE_ORDER_PREFIX = "voice_order_"

    /** 保存某引擎音色显示顺序（shortName 列表，换行分隔）；空=使用默认引擎顺序 */
    fun saveVoiceOrder(engine: String, voices: List<String>) {
        val sb = StringBuilder()
        for (v in voices) sb.append(v).append('\n')
        putString(KEY_VOICE_ORDER_PREFIX + engine, sb.toString())
    }

    /** 读取某引擎音色显示顺序（shortName 列表）；未自定义返回 null */
    fun loadVoiceOrder(engine: String): List<String>? {
        val raw = getString(KEY_VOICE_ORDER_PREFIX + engine, "") ?: ""
        if (raw.isBlank()) return null
        val out = ArrayList<String>()
        for (line in raw.lines()) {
            val t = line.trim()
            if (t.isNotEmpty()) out.add(t)
        }
        return out.ifEmpty { null }
    }

    // ---------- 当前选中引擎（重启后恢复，尊重用户选择） ----------

    private const val KEY_SELECTED_ENGINE = "selected_engine"

    /** 上次选择的引擎 code（未保存返回 null） */
    fun getSelectedEngine(): String? =
        getString(KEY_SELECTED_ENGINE, "")?.takeIf { it.isNotBlank() }

    /** 保存当前选择的引擎 */
    fun setSelectedEngine(code: String) =
        putString(KEY_SELECTED_ENGINE, code)

    // ---------- 系统默认音色（系统 TTS 调度无 voiceName 时使用的音色） ----------
    private const val KEY_SYSTEM_DEFAULT_VOICE = "system_default_voice"
    /** 用户显式指定的系统默认音色（完整名 "engineCode:shortName"）；空 = 自动（旧行为） */
    fun getSystemDefaultVoice(): String =
        getString(KEY_SYSTEM_DEFAULT_VOICE, "")?.trim().orEmpty()
    /** 保存系统默认音色；传空串恢复自动 */
    fun setSystemDefaultVoice(v: String) =
        putString(KEY_SYSTEM_DEFAULT_VOICE, v.trim())
    // ---------- 群聊对话持久化（角色 + 脚本） ----------

    private const val KEY_DIALOG_ROLES = "dialog_roles"      // 每行：标签|引擎|音色|头像|禁言
    private const val KEY_DIALOG_SCRIPT = "dialog_script"    // 纯文本脚本（角色：台词 每行）

    /** 保存群聊角色列表（序列化：标签|引擎|音色|头像|muted） */
    fun saveDialogRoles(roles: List<com.mtts.app.ui.DialogRole>) {
        val sb = StringBuilder()
        for (r in roles) {
            sb.append(r.label).append('|')
                .append(r.engineCode).append('|')
                .append(r.voice).append('|')
                .append(r.avatar).append('|')
                .append(r.muted)
                .append('\n')
        }
        putString(KEY_DIALOG_ROLES, sb.toString())
    }

    /** 读取群聊角色列表 */
    fun loadDialogRolesList(): List<com.mtts.app.ui.DialogRole> {
        val raw = getString(KEY_DIALOG_ROLES, "") ?: ""
        if (raw.isBlank()) return emptyList()
        val out = ArrayList<com.mtts.app.ui.DialogRole>()
        for (line in raw.lines()) {
            val t = line.trim()
            if (t.isEmpty()) continue
            val p = t.split('|')
            if (p.size >= 2) {
                out.add(com.mtts.app.ui.DialogRole(
                    label = p[0].trim().ifBlank { "角色${out.size + 1}" },
                    engineCode = p[1].trim().ifBlank { "microsoft" },
                    voice = p.getOrNull(2)?.trim() ?: "",
                    avatar = p.getOrNull(3)?.trim() ?: "",
                    muted = p.getOrNull(4)?.trim()?.toBooleanStrictOrNull() ?: false
                ))
            }
        }
        return out
    }

    fun saveDialogScript(script: String) = putString(KEY_DIALOG_SCRIPT, script)
    fun loadDialogScript(): String = getString(KEY_DIALOG_SCRIPT, "") ?: ""

    // ---------- 对话行间隔（毫秒） ----------

    private const val KEY_DIALOG_INTERVAL_MS = "dialog_interval_ms"

    /** 对话播放时每句之间的默认间隔（毫秒），默认 0 */
    fun getDialogIntervalMs(): Int = getInt(KEY_DIALOG_INTERVAL_MS, 0)

    /** 设置对话默认间隔（毫秒，0=无间隔） */
    fun setDialogIntervalMs(v: Int) = putInt(KEY_DIALOG_INTERVAL_MS, v)

    // ---------- 单句自定义间隔（毫秒，按台词原文行精确匹配） ----------

    private const val KEY_LINE_INTERVAL_PREFIX = "line_interval_"

    /** 某行台词的单独间隔（0=跟随默认间隔） */
    fun getLineIntervalMs(rawLine: String): Int = getInt(KEY_LINE_INTERVAL_PREFIX + rawLine.trim(), 0)

    /** 设置某行台词的单独间隔（毫秒，0=跟随默认） */
    fun setLineIntervalMs(rawLine: String, ms: Int) {
        val key = KEY_LINE_INTERVAL_PREFIX + rawLine.trim()
        if (ms <= 0) prefs()?.edit()?.remove(key)?.apply()
        else putInt(key, ms)
    }

    // ---------- 对话功能（独立大设置） ----------

    private const val KEY_DIALOG_FEATURE_ENABLED = "dialog_feature_enabled"
    private const val KEY_VOICE_GROUPS = "dialog_voice_groups"        // 声音分组：group|性别 每行
    private const val KEY_CHARACTERS = "dialog_characters"            // 角色：名|分组名|引擎|音色|manual 每行
    private const val KEY_ABSTRACT_ROLES = "dialog_abstract_roles"    // 抽象角色：名|次数|性别 每行（朗读积累中）
    private const val KEY_NARRATORS = "dialog_narrators"              // 旁白：引擎|音色 每行（多选）
    private const val KEY_MUTED_VOICES = "dialog_muted_voices"        // 被屏蔽音色：引擎|音色 每行（多选）
    private const val KEY_EMOTIONS = "dialog_emotions"                // 情感：名|正则|引擎|音色|语速|音量|音调 每行

    fun isDialogFeatureEnabled(): Boolean = getBoolean(KEY_DIALOG_FEATURE_ENABLED, false)
    fun setDialogFeatureEnabled(on: Boolean) = putBoolean(KEY_DIALOG_FEATURE_ENABLED, on)

    // ---------- 抽象角色（朗读积累，满10次自动注册为正式角色） ----------

    /** 抽象角色：每行 "名|次数|性别"；空=清空 */
    fun saveAbstractRoles(roles: List<com.mtts.app.util.AbstractRole>) {
        val sb = StringBuilder()
        for (r in roles) sb.append(r.name).append('|').append(r.count).append('|').append(r.gender).append('\n')
        putString(KEY_ABSTRACT_ROLES, sb.toString())
    }
    fun loadAbstractRoles(): List<com.mtts.app.util.AbstractRole> {
        val out = ArrayList<com.mtts.app.util.AbstractRole>()
        for (line in (getString(KEY_ABSTRACT_ROLES, "") ?: "").lines()) {
            val t = line.trim()
            if (t.isEmpty()) continue
            val p = t.split('|')
            if (p[0].isNotBlank()) out.add(com.mtts.app.util.AbstractRole(
                name = p[0].trim(),
                count = p.getOrNull(1)?.trim()?.toIntOrNull() ?: 0,
                gender = p.getOrNull(2)?.trim()?.ifBlank { "女" } ?: "女"))
        }
        return out
    }

    /** 删除抽象角色（及其累计计数），保证该说话人不会因残留计数再次自动注册 */
    fun removeAbstractRole(name: String) {
        if (name.isBlank()) return
        val roles = loadAbstractRoles().filterNot { it.name == name }
        saveAbstractRoles(roles)
    }

    /**
     * 朗读时对某说话人计数 +1；满 10 次自动注册为正式角色（按性别分组自动分配声音）。
     * 返回本次是否发生了"新注册"。
     */
    fun bumpAbstractRole(name: String, gender: String): Boolean {
        if (name.isBlank()) return false
        // 已注册过 → 不计
        if (loadCharacters().any { it.name == name }) return false
        var roles = loadAbstractRoles().toMutableList()
        val idx = roles.indexOfFirst { it.name == name }
        if (idx >= 0) {
            roles[idx] = roles[idx].copy(count = roles[idx].count + 1, gender = if (roles[idx].gender.isBlank()) gender else roles[idx].gender)
        } else {
            roles.add(com.mtts.app.util.AbstractRole(name = name, count = 1, gender = gender))
        }
        val cur = roles.firstOrNull { it.name == name } ?: return false
        if (cur.count >= HIGH_FREQ_THRESHOLD) {
            // ★ 满 5 次 → 注册为正式角色（自动分配：按分组装载，未指定固定音色）
            val chars = loadCharacters().toMutableList()
            if (chars.none { it.name == name }) {
                // ★ zv-fix94：自动注册时顺手按名字特征猜一个年龄段（猜不到留空）
                val ageGuess = com.mtts.app.util.DialogFeature.guessAgeGroupByName(name)
                // ★ zv-fix96：分组统一 —— 角色只挂【声音分组】。
                //   优先按「性别+年龄段」挑一个已有声音分组，挑不到才退化为直接用性别当分组名。
                val grp = com.mtts.app.util.DialogFeature
                    .pickVoiceGroupFor(cur.gender, ageGuess)?.name ?: cur.gender
                chars.add(com.mtts.app.util.DialogCharacter(
                    name = name, group = grp, manual = false,
                    ageGroup = ageGuess))
                saveCharacters(chars)
            }
            roles.removeAll { it.name == name }
            saveAbstractRoles(roles)
            return true
        }
        saveAbstractRoles(roles)
        return false
    }

    /**
     * 声音分组：每行 "分组名|性别|音色列表|年龄段"，音色列表形如 "eng1:v1,eng2:v2"（逗号分隔多选，可空）。
     * 兼容旧格式 "分组名|性别" / "分组名|性别|引擎|音色"（无第4字段 → 年龄段空）。
     */
    fun saveVoiceGroups(groups: List<com.mtts.app.util.DialogVoiceGroup>) {
        val sb = StringBuilder()
        for (g in groups) {
            sb.append(g.name).append('|').append(g.gender).append('|')
            val parts = g.voices.joinToString(",") { (e, v) -> "$e:$v" }
            sb.append(parts).append('|').append(g.ageGroup).append('\n')
        }
        putString(KEY_VOICE_GROUPS, sb.toString())
    }
    fun loadVoiceGroups(): List<com.mtts.app.util.DialogVoiceGroup> {
        val out = ArrayList<com.mtts.app.util.DialogVoiceGroup>()
        for (line in (getString(KEY_VOICE_GROUPS, "") ?: "").lines()) {
            val t = line.trim()
            if (t.isEmpty()) continue
            val p = t.split('|')
            if (p[0].isNotBlank()) {
                val voices = ArrayList<Pair<String, String>>()
                val raw = p.getOrNull(2)?.trim().orEmpty()
                // ★ zv-fix94：旧格式第3/4字段是 "引擎|音色"（第4字段是音色，不是年龄段）。
                //   判定：第3字段不含 ':' 且不为空 → 旧格式（此时第4字段被音色占用，年龄段留空）。
                var age = p.getOrNull(3)?.trim().orEmpty()
                if (raw.isNotEmpty() && !raw.contains(":")) {
                    // 旧格式第3/4字段：单个 引擎|音色
                    val e = raw
                    val v = p.getOrNull(3)?.trim().orEmpty()
                    if (e.isNotBlank() && v.isNotBlank()) voices.add(e to v)
                    age = ""
                } else if (raw.isNotEmpty()) {
                    // 新格式：eng1:v1,eng2:v2
                    for (pair in raw.split(",")) {
                        val idx = pair.indexOf(':')
                        if (idx > 0) {
                            val e = pair.substring(0, idx).trim()
                            val v = pair.substring(idx + 1).trim()
                            if (e.isNotBlank() && v.isNotBlank()) voices.add(e to v)
                        }
                    }
                }
                out.add(com.mtts.app.util.DialogVoiceGroup(
                    name = p[0].trim(),
                    gender = p.getOrNull(1)?.trim()?.ifBlank { "女" } ?: "女",
                    voices = voices,
                    ageGroup = age))
            }
        }
        return out
    }

    /**
     * 角色：每行 "名|分组|引擎|音色|manual|(旧人物分组，已废弃)|年龄段|上次使用|使用次数"；空=清空。
     *
     * ★ zv-fix96：分组统一 ——「角色分组」与「声音分组」合并成同一套概念：
     * 角色的 `group` 就是它所属的【声音分组】名，不再另设人物分组。
     * 第 6 列（旧 `category`）只保留占位以兼容旧数据，写盘时恒为空。
     */
    fun saveCharacters(chars: List<com.mtts.app.util.DialogCharacter>) {
        val sb = StringBuilder()
        for (c in chars) sb.append(c.name).append('|').append(c.group).append('|')
            .append(c.engineCode).append('|').append(c.voice).append('|').append(c.manual).append('|')
            .append("").append('|').append(c.ageGroup).append('|')
            .append(c.lastUsedAt).append('|').append(c.useCount).append('\n')
        putString(KEY_CHARACTERS, sb.toString())
    }
    fun loadCharacters(): List<com.mtts.app.util.DialogCharacter> {
        val out = ArrayList<com.mtts.app.util.DialogCharacter>()
        for (line in (getString(KEY_CHARACTERS, "") ?: "").lines()) {
            val t = line.trim()
            if (t.isEmpty()) continue
            val p = t.split('|')
            if (p[0].isNotBlank()) {
                val grpRaw = p.getOrNull(1)?.trim().orEmpty()
                val oldCat = p.getOrNull(5)?.trim().orEmpty()
                // ★ zv-fix96 迁移：旧「人物分组」并入声音分组（group 为空时用旧值补位）
                val group = grpRaw.ifBlank { oldCat }
                out.add(com.mtts.app.util.DialogCharacter(
                    name = p[0].trim(), group = group,
                    engineCode = p.getOrNull(2)?.trim().orEmpty(), voice = p.getOrNull(3)?.trim().orEmpty(),
                    manual = p.getOrNull(4)?.trim()?.toBooleanStrictOrNull() ?: false,
                    ageGroup = p.getOrNull(6)?.trim().orEmpty(),
                    lastUsedAt = p.getOrNull(7)?.trim()?.toLongOrNull() ?: 0L,
                    useCount = p.getOrNull(8)?.trim()?.toIntOrNull() ?: 0))
            }
        }
        return out
    }

    // ---------- ★ zv-fix94：人物过期（按「多久没在朗读中出现」判定） ----------

    private const val KEY_CHAR_EXPIRE_DAYS = "dialog_char_expire_days"   // 0=不判定过期
    private const val KEY_CHAR_AUTO_EXPIRE = "dialog_char_auto_expire"   // 朗读时把过期角色自动收进「过期」区

    /** 过期阈值（天）。0 或负数 = 不启用过期判定（默认 30 天）。 */
    fun getCharExpireDays(): Int = getInt(KEY_CHAR_EXPIRE_DAYS, 30).coerceAtLeast(0)
    fun setCharExpireDays(days: Int) = putInt(KEY_CHAR_EXPIRE_DAYS, days.coerceAtLeast(0))

    /** 朗读时是否自动把过期角色标记为过期（默认开） */
    fun isCharAutoExpireEnabled(): Boolean = getBoolean(KEY_CHAR_AUTO_EXPIRE, true)
    fun setCharAutoExpireEnabled(on: Boolean) = putBoolean(KEY_CHAR_AUTO_EXPIRE, on)

    /** 某角色是否过期（days<=0 视为不启用过期 → 永不过期；从未用过 → 从创建时间起算不可知，按 0 处理视为未过期） */
    fun isCharacterExpired(c: com.mtts.app.util.DialogCharacter, now: Long = System.currentTimeMillis()): Boolean {
        val days = getCharExpireDays()
        if (days <= 0) return false
        if (c.lastUsedAt <= 0L) return false       // 从未朗读过 → 不判过期（避免刚批量导入就被清）
        return now - c.lastUsedAt > days.toLong() * 24L * 3600_000L
    }

    /** 距上次使用的天数（从未用过返回 -1） */
    fun daysSinceUsed(c: com.mtts.app.util.DialogCharacter, now: Long = System.currentTimeMillis()): Int {
        if (c.lastUsedAt <= 0L) return -1
        return ((now - c.lastUsedAt) / (24L * 3600_000L)).toInt()
    }

    // ---- 朗读命中的节流写入（避免每段都 popen 一次 prefs 写盘） ----
    private val charTouchLastWrite = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * 朗读命中某角色 → 记录「最近使用时间 + 使用次数」（节流 60s 写盘一次）。
     * 同时把旧 data class 的过期判定所需字段刷新。
     */
    fun touchCharacter(name: String) {
        if (name.isBlank()) return
        val now = System.currentTimeMillis()
        val last = charTouchLastWrite[name] ?: 0L
        if (now - last < 60_000L) return
        charTouchLastWrite[name] = now
        try {
            val list = loadCharacters().toMutableList()
            val idx = list.indexOfFirst { it.name == name }
            if (idx < 0) return
            list[idx] = list[idx].copy(lastUsedAt = now, useCount = list[idx].useCount + 1)
            saveCharacters(list)
        } catch (_: Throwable) {}
    }

    /** 手动刷新某角色「最近使用」（= 取消过期标记） */
    fun refreshCharacter(name: String) {
        if (name.isBlank()) return
        try {
            val list = loadCharacters().toMutableList()
            val idx = list.indexOfFirst { it.name == name }
            if (idx < 0) return
            list[idx] = list[idx].copy(lastUsedAt = System.currentTimeMillis())
            saveCharacters(list)
        } catch (_: Throwable) {}
    }

    /** 批量删除过期角色（同时清掉抽象计数，避免朗读时残留计数把角色复活） */
    fun purgeExpiredCharacters(): Int {
        val all = loadCharacters()
        val now = System.currentTimeMillis()
        val keep = all.filterNot { isCharacterExpired(it, now) }
        val removed = all.size - keep.size
        if (removed > 0) {
            saveCharacters(keep)
            for (c in all) if (keep.none { it.name == c.name }) removeAbstractRole(c.name)
        }
        return removed
    }

    /**
     * ★ zv-fix96：所有角色所属分组名（= 声音分组名，去重排序）。
     * 以前这里读的是已废弃的 `category`（人物分组），现统一到 `group`。
     */
    fun characterCategories(): List<String> =
        loadCharacters().map { it.group.trim() }.filter { it.isNotEmpty() }.distinct().sorted()

    /** 旁白：每行 "引擎|音色"（多选）；空=清空 */
    fun saveNarrators(narrators: List<com.mtts.app.util.DialogNarrator>) {
        val sb = StringBuilder()
        for (n in narrators) sb.append(n.engineCode).append('|').append(n.voice).append('\n')
        putString(KEY_NARRATORS, sb.toString())
    }
    fun loadNarrators(): List<com.mtts.app.util.DialogNarrator> {
        val out = ArrayList<com.mtts.app.util.DialogNarrator>()
        for (line in (getString(KEY_NARRATORS, "") ?: "").lines()) {
            val t = line.trim()
            if (t.isEmpty()) continue
            val p = t.split('|')
            if (p.size >= 2 && p[1].isNotBlank()) out.add(com.mtts.app.util.DialogNarrator(
                engineCode = p[0].trim(), voice = p[1].trim()))
        }
        return out
    }

    /** 被屏蔽音色：每行 "引擎|音色"（多选）；空=清空 */
    fun saveMutedVoices(pairs: List<Pair<String, String>>) {
        val sb = StringBuilder()
        for ((ec, vc) in pairs) sb.append(ec).append('|').append(vc).append('\n')
        putString(KEY_MUTED_VOICES, sb.toString())
    }
    fun loadMutedVoices(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        for (line in (getString(KEY_MUTED_VOICES, "") ?: "").lines()) {
            val t = line.trim()
            if (t.isEmpty()) continue
            val p = t.split('|')
            if (p.size >= 2 && p[1].isNotBlank()) out.add(p[0].trim() to p[1].trim())
        }
        return out
    }
    /** 某音色是否被屏蔽 */
    fun isVoiceMuted(engineCode: String, voice: String): Boolean =
        loadMutedVoices().any { it.first == engineCode && it.second == voice }

    /** 情感：每行 "名称|正则|引擎|音色|语速|音量|音调"；空=清空 */
    fun saveEmotions(emotions: List<com.mtts.app.util.DialogEmotion>) {
        val sb = StringBuilder()
        for (e in emotions) sb.append(e.name).append('|').append(e.regex).append('|')
            .append(e.engineCode).append('|').append(e.voice).append('|')
            .append(e.speed).append('|').append(e.volume).append('|').append(e.pitch).append('\n')
        putString(KEY_EMOTIONS, sb.toString())
    }
    fun loadEmotions(): List<com.mtts.app.util.DialogEmotion> {
        val out = ArrayList<com.mtts.app.util.DialogEmotion>()
        for (line in (getString(KEY_EMOTIONS, "") ?: "").lines()) {
            val t = line.trim()
            if (t.isEmpty()) continue
            val p = t.split('|')
            if (p.size >= 2 && p[0].isNotBlank()) out.add(com.mtts.app.util.DialogEmotion(
                name = p[0].trim(), regex = p.getOrNull(1)?.trim().orEmpty(),
                engineCode = p.getOrNull(2)?.trim().orEmpty(), voice = p.getOrNull(3)?.trim().orEmpty(),
                speed = p.getOrNull(4)?.trim()?.toFloatOrNull() ?: 1f,
                volume = p.getOrNull(5)?.trim()?.toFloatOrNull() ?: 1f,
                pitch = p.getOrNull(6)?.trim()?.toFloatOrNull() ?: 0f))
        }
        return out
    }

    // ---------- 旧对话识别（即将移除，兼容读取） ----------

    /** 兼容：旧对话识别开关（新对话功能未启用时也可被 TtsService 使用） */
    fun isLegacyDialogEnabled(): Boolean = getBoolean("preprocess_enable_dialog", false)

    /** 兼容：旧旁白角色读取（新功能未配置时回退） */
    fun getLegacyNarrator(): Pair<String, String>? {
        val raw = getString("preprocess_narration_role", "") ?: ""
        if (raw.isBlank()) return null
        val p = raw.trim().split('|')
        return if (p.size >= 2) p[0].trim() to p[1].trim() else null
    }

    // ---------- 百度引擎授权密钥（用户在引擎页填写，持久化保存） ----------

    private const val KEY_BD_APPKEY_PREFIX = "bd_appkey_"
    private const val KEY_BD_APPSECRET_PREFIX = "bd_appsecret_"

    /** 读取某 modelCode 的 appKey（未设置返回空串） */
    fun getBdAppKey(modelCode: String): String =
        getString(KEY_BD_APPKEY_PREFIX + modelCode, "") ?: ""

    /** 读取某 modelCode 的 appSecret（未设置返回空串） */
    fun getBdAppSecret(modelCode: String): String =
        getString(KEY_BD_APPSECRET_PREFIX + modelCode, "") ?: ""

    /** 保存某 modelCode 的 appKey */
    fun setBdAppKey(modelCode: String, value: String) =
        putString(KEY_BD_APPKEY_PREFIX + modelCode, value.trim())

    /** 保存某 modelCode 的 appSecret */
    fun setBdAppSecret(modelCode: String, value: String) =
        putString(KEY_BD_APPSECRET_PREFIX + modelCode, value.trim())

    // ---------- 微软嵌入式授权 license（用户在引擎页填写，持久化保存） ----------

    private const val KEY_MS_LICENSE = "ms_embedded_license"

    /** 读取微软嵌入式 license（未设置返回空串） */
    fun getMsLicense(): String =
        getString(KEY_MS_LICENSE, "") ?: ""

    /** 保存微软嵌入式 license */
    fun setMsLicense(value: String) =
        putString(KEY_MS_LICENSE, value.trim())

    // ---------- 保活 / 退出开关 ----------

    private const val KEY_KEEP_ALIVE = "keep_alive_enabled"

    /** 是否启用常驻保活服务（true=常驻通知；false=已退出/停用；默认关） */
    fun isKeepAliveEnabled(): Boolean = getBoolean(KEY_KEEP_ALIVE, false)

    fun setKeepAliveEnabled(on: Boolean) = putBoolean(KEY_KEEP_ALIVE, on)

    // ---------- sherpa 引擎启动预热开关 ----------

    private const val KEY_SHERPA_WARMUP = "sherpa_warmup_enabled"

    /** 是否在启动时预热 sherpa 模型（true=后台预加载所有模型，首次合成不卡；false=首次合成时才加载；默认关） */
    fun isSherpaWarmupEnabled(): Boolean = getBoolean(KEY_SHERPA_WARMUP, false)

    fun setSherpaWarmupEnabled(on: Boolean) = putBoolean(KEY_SHERPA_WARMUP, on)

    // ---------- 本地 HTTP 网关 ----------

    private const val KEY_HTTP_ENABLED = "http_gateway_enabled"
    private const val KEY_HTTP_PORT = "http_gateway_port"
    private const val DEFAULT_HTTP_PORT = 8080
    private const val KEY_HTTP_TOKEN = "http_gateway_token"
    private const val LEGACY_HTTP_TOKEN = "mttsdev123"
    /** 令牌统一前缀，便于在日志/抓包里一眼认出是本应用的网关令牌 */
    private const val HTTP_TOKEN_PREFIX = "mtts-"

    /** HTTP 网关默认关闭；保留用户已显式保存的开关设置。 */
    fun isHttpEnabled(): Boolean = getBoolean(KEY_HTTP_ENABLED, false)
    fun setHttpEnabled(on: Boolean) = putBoolean(KEY_HTTP_ENABLED, on)

    /** HTTP 端口（默认 8080；若被占用 LocalHttpServer 会自动回退到其后端口） */
    fun httpPort(): Int = getInt(KEY_HTTP_PORT, DEFAULT_HTTP_PORT).coerceIn(1024, 65535)
    fun setHttpPort(port: Int) = putInt(KEY_HTTP_PORT, port.coerceIn(1024, 65535))

    /**
     * 首次使用或遇到旧默认令牌时，生成并保存安装实例独有的随机令牌。
     *
     * 历史数据迁移：早期版本生成的是不带前缀的 64 位 hex，读到时就地补上 [HTTP_TOKEN_PREFIX]
     * 并写回，这样老用户只需在调用处加个前缀，不必重新抄一遍新令牌。
     */
    @Synchronized
    fun httpToken(): String {
        val p = checkNotNull(prefs()) { "HTTP token storage is unavailable" }
        val saved = p.getString(KEY_HTTP_TOKEN, "").orEmpty().trim()
        if (saved.isNotEmpty() && saved != LEGACY_HTTP_TOKEN) {
            if (saved.startsWith(HTTP_TOKEN_PREFIX)) return saved
            val migrated = normalizeHttpToken(saved)
            check(p.edit().putString(KEY_HTTP_TOKEN, migrated).commit()) {
                "Failed to persist HTTP token"
            }
            return migrated
        }
        val generated = newHttpToken()
        check(p.edit().putString(KEY_HTTP_TOKEN, generated).commit()) {
            "Failed to persist HTTP token"
        }
        return generated
    }

    /** 清空令牌或重新填写旧默认值时，改为生成新的随机令牌；自定义令牌一律补上 [HTTP_TOKEN_PREFIX]。 */
    @Synchronized
    fun setHttpToken(token: String) {
        val p = checkNotNull(prefs()) { "HTTP token storage is unavailable" }
        val value = normalizeHttpToken(token)
        check(p.edit().putString(KEY_HTTP_TOKEN, value).commit()) {
            "Failed to persist HTTP token"
        }
    }

    /** 空值或旧固定值 → 重新生成；缺前缀 → 补前缀；已带前缀 → 原样保留。 */
    private fun normalizeHttpToken(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == LEGACY_HTTP_TOKEN) return newHttpToken()
        return if (trimmed.startsWith(HTTP_TOKEN_PREFIX)) trimmed else HTTP_TOKEN_PREFIX + trimmed
    }

    private fun newHttpToken(): String {
        val bytes = ByteArray(32)
        java.security.SecureRandom().nextBytes(bytes)
        return HTTP_TOKEN_PREFIX + bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** 任意 HTTP 开关或端口被改后是否需要重启 HTTP 服务 */
    fun httpNeedsRestart(): Boolean = isHttpEnabled()

    /**
     * 同步落盘保活开关（用于退出场景：必须在杀进程前确保 false 已写入磁盘，
     * 否则异步 apply 未落盘、进程被杀后下次启动又读到默认 true，KeepAlive 会被重新拉起）。
     */
    fun setKeepAliveEnabledSync(on: Boolean) {
        prefs()?.edit()?.putBoolean(KEY_KEEP_ALIVE, on)?.commit()
    }

    // ---------- 音效功能（BGM + 短音效） ----------

    private const val KEY_BGM_ENABLED = "sfx_bgm_enabled"
    private const val KEY_BGM_PATH = "sfx_bgm_path"
    private const val KEY_BGM_VOLUME = "sfx_bgm_volume"
    private const val KEY_SFX_ENABLED = "sfx_sfx_enabled"
    private const val KEY_SFX_VOLUME = "sfx_sfx_volume"
    private const val KEY_SFX_MAP = "sfx_map"          // 每行：标记名|文件路径
    private const val KEY_SFX_KEYWORDS = "sfx_keywords" // 每行：关键词|标记名
    private const val KEY_SFX_BLOCKED_WORDS = "sfx_blocked_words" // 反屏蔽词：每行一个词
    private const val KEY_SFX_CATEGORY_LOCK_SEC = "sfx_category_lock_sec" // 同类音效冷却（秒）
    private const val KEY_DIALOG_HEAVY_ENGINE_UNLOCKED = "dialog_heavy_engine_unlocked" // 对话功能使用重引擎的测速解锁
    private const val KEY_LOG_FULL = "log_full_enabled" // 完整日志（含全部 D 级调试细节），默认关

    /** 完整日志开关：开启后文件日志记录全部 D 级调试细节；关闭时只保留朗读日志所需条目 */
    fun isFullLogEnabled(): Boolean = getBoolean(KEY_LOG_FULL, false)
    fun setFullLogEnabled(on: Boolean) = putBoolean(KEY_LOG_FULL, on)

    fun isBgmEnabled(): Boolean = getBoolean(KEY_BGM_ENABLED, false)
    fun setBgmEnabled(on: Boolean) = putBoolean(KEY_BGM_ENABLED, on)

    fun getBgmPath(): String = getString(KEY_BGM_PATH, "") ?: ""
    fun setBgmPath(path: String) = putString(KEY_BGM_PATH, path.trim())

    fun getBgmVolume(): Float = prefs()?.getFloat(KEY_BGM_VOLUME, 0.3f) ?: 0.3f
    fun setBgmVolume(v: Float) { prefs()?.edit()?.putFloat(KEY_BGM_VOLUME, v)?.apply() }

    fun isSfxEnabled(): Boolean = getBoolean(KEY_SFX_ENABLED, true)
    fun setSfxEnabled(on: Boolean) = putBoolean(KEY_SFX_ENABLED, on)

    fun getSfxVolume(): Float = prefs()?.getFloat(KEY_SFX_VOLUME, 0.8f) ?: 0.8f
    fun setSfxVolume(v: Float) { prefs()?.edit()?.putFloat(KEY_SFX_VOLUME, v)?.apply() }

    /**
     * 同类音效冷却窗口（秒）。
     *
     * 同一类音效（门/雨/雷/脚步…）在该窗口内只响一次，避免一页里
     * 「推开门」「门被踹开」「锁上门」连着响三次。
     *
     * ★ 默认 120 秒，可在设置页调整。0 = 关闭同类锁（每类可连续触发）。
     */
    fun getSfxCategoryLockSec(): Int {
        val v = prefs()?.getInt(KEY_SFX_CATEGORY_LOCK_SEC, 120) ?: 120
        return v.coerceIn(0, 3600)
    }
    fun setSfxCategoryLockSec(sec: Int) {
        prefs()?.edit()?.putInt(KEY_SFX_CATEGORY_LOCK_SEC, sec.coerceIn(0, 3600))?.apply()
    }

    // ---------- 对话功能：重引擎拦截 ----------

    /**
     * 判为「重引擎」的引擎代码。
     *
     * 对话功能会给每个角色分配不同音色，一句正文可能拆成十几段、每段一次合成。
     * 克隆（zipvoice）与 sherpa 单次合成耗时高（克隆 RTF 通常 >1，sherpa 更大），
     * 一段长文要等几十秒，体验极差 —— 所以默认拦掉，要求先测速确认设备扛得住。
     */
    val DIALOG_HEAVY_ENGINES = setOf("zipvoice", "sherpa")

    fun isHeavyEngine(code: String): Boolean = code in DIALOG_HEAVY_ENGINES

    /**
     * 对话功能是否已解锁「重引擎」。
     *
     * 解锁方式：在克隆页跑一次实时测速，RTF 达标后自动置 true。
     * 未解锁时，[DIALOG_HEAVY_ENGINES] 里的引擎会被对话功能强制回退到普通引擎。
     */
    fun isDialogHeavyEngineUnlocked(): Boolean =
        getBoolean(KEY_DIALOG_HEAVY_ENGINE_UNLOCKED, false)

    fun setDialogHeavyEngineUnlocked(on: Boolean) =
        putBoolean(KEY_DIALOG_HEAVY_ENGINE_UNLOCKED, on)

    /** 解锁所需的 RTF 上限：实测耗时 / 音频时长 不超过它才算「够快」 */
    const val DIALOG_HEAVY_ENGINE_RTF_LIMIT = 1.0f

    /**
     * 用一次测速结果判定并解锁。
     *
     * @param rtf 实测 RTF（合成耗时秒 / 音频秒数），<=0 视为无效
     * @return true 表示本次判定通过并已解锁
     */
    fun tryUnlockDialogHeavyEngine(rtf: Float): Boolean {
        if (rtf <= 0f || rtf.isNaN() || rtf.isInfinite()) return false
        if (rtf > DIALOG_HEAVY_ENGINE_RTF_LIMIT) return false
        setDialogHeavyEngineUnlocked(true)
        return true
    }

    /** 音效注册表：每行 "标记名|文件路径" */
    fun saveSfxMap(entries: List<Pair<String, String>>) {
        val sb = StringBuilder()
        for ((name, path) in entries) sb.append(name).append('|').append(path).append('\n')
        putString(KEY_SFX_MAP, sb.toString())
    }
    fun loadSfxMap(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        for (line in (getString(KEY_SFX_MAP, "") ?: "").lines()) {
            val t = line.trim()
            if (t.isEmpty()) continue
            val p = t.split('|')
            if (p.size >= 2 && p[0].isNotBlank() && p[1].isNotBlank()) out.add(p[0].trim() to p[1].trim())
        }
        return out
    }

    /** 关键词触发：每行 "关键词|标记名" */
    fun saveSfxKeywords(entries: List<Pair<String, String>>) {
        val sb = StringBuilder()
        for ((kw, name) in entries) sb.append(kw).append('|').append(name).append('\n')
        putString(KEY_SFX_KEYWORDS, sb.toString())
    }
    fun loadSfxKeywords(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        for (line in (getString(KEY_SFX_KEYWORDS, "") ?: "").lines()) {
            val t = line.trim()
            if (t.isEmpty()) continue
            val p = t.split('|')
            if (p.size >= 2 && p[0].isNotBlank() && p[1].isNotBlank()) out.add(p[0].trim() to p[1].trim())
        }
        return out
    }

    // ---------- 反屏蔽词（音效规避词） ----------

    /**
     * 内置反屏蔽词默认清单。
     * 单字关键词（如「雨」「雷」「马」「剑」「猫」…）会误命中这些无关合成词里的单字，
     * 故把常见复合词列入规避词：正文出现这些词时不触发其中的单字音效。
     * 用户可在设置页增删改；首启播种默认值，此后以用户配置为准。
     */
    private val BUILTIN_SFX_BLOCKED_WORDS = listOf(
        // 雨 (rain)
        "雨伞", "雨衣", "雨靴", "雨披", "雨棚", "雨幕", "雨势", "雨量",
        // 雷 (thunder)
        "雷神", "雷人", "雷同", "雷达", "地雷", "鱼雷", "手雷", "雷管", "布雷", "排雷", "扫雷",
        // 马 (horse)
        "木马", "马尾", "马路", "码头", "马车", "马达", "马上", "马力", "马甲",
        "斑马", "河马", "海马", "铁马", "兵马", "牛马", "骑马",
        // 锁 (lock)
        "封存", "封锁", "贴锁", // 锁多为事件词，保留少量
        // 刀 (knife) —— 只拦常见非刀义
        "刀锋", "刀具", "刀疤", "刀片", "手术刀",
        // 剑 (sword) —— 剑通常确指武器，少拦
        "剑镖", "剑齿虎",
        // 猫 (cat)
        "猫腻", "猫眼", "熊猫", "猫头鹰",
        // 狗 (dog)
        "热狗", "狗皮", "走狗", "狗腿", "狗窝",
        // 牛 (cattle)
        "牛气", "牛皮", "牛人", "牛市", "吹牛", "牢牛", "水牛", "蜗牛", "奶牛",
        // 狼 (wolf)
        "狼烟", "狼藉", "狼狈", "色狼", "灰太狼", "中山狼",
        // 龙 (dragon) ★ zv-fix98k：补人名/服饰/塑料义（龙威/龙袍/尼龙…），避免名字带「龙」就放龙吼
        "龙卷风", "恐龙", "龙头", "龙舟", "龙脉", "水龙", "火龙", "过山龙",
        "龙威", "龙袍", "龙椅", "龙颜", "龙王", "青龙", "黑龙", "金龙", "白龙", "成龙", "尼龙",
        // 马 (horse) ★ zv-fix98k：补成语义（青梅竹马里的「马」不是马）
        "青梅竹马", "竹马", "龙马精神", "马到成功", "走马上任", "千军万马", "马不停蹄", "马首是瞻",
        // 鸟 (bird)
        "鸟瞰", "鸟笼", "海鸟", "候鸟", "鸟巢", "菜鸟",
        // 水 (water)
        "水平", "水泥", "水货", "水果", "水军", "水表", "水库", "水灾", "水井", "水沟",
        // 电力/光
        "电光", "雷电交加"
    )

    /** 反屏蔽词存储：每行一个词（去重、去空） */
    fun saveSfxBlockedWords(words: List<String>) {
        val unique = LinkedHashSet<String>()
        for (w in words) { val t = w.trim(); if (t.isNotEmpty()) unique.add(t) }
        val sb = StringBuilder()
        for (w in unique) sb.append(w).append('\n')
        putString(KEY_SFX_BLOCKED_WORDS, sb.toString())
    }

    /** 读取反屏蔽词；首启（未存过）时播种内置默认清单 */
    fun loadSfxBlockedWords(): List<String> {
        val raw = getString(KEY_SFX_BLOCKED_WORDS, "")
        if (raw.isNullOrBlank()) {
            // 首启播种：把默认清单落盘，之后用户可编辑
            saveSfxBlockedWords(BUILTIN_SFX_BLOCKED_WORDS)
            return BUILTIN_SFX_BLOCKED_WORDS.toList()
        }
        val out = ArrayList<String>()
        for (line in raw.lines()) {
            val t = line.trim()
            if (t.isNotEmpty()) out.add(t)
        }
        return out
    }

    /**
     * ★ zv-fix98k：增量迁移 —— 把新增的内置规避词补进用户已存清单。
     *   BUILTIN_SFX_BLOCKED_WORDS 只在首启播种一次，老用户拿不到后加的条目
     *   （青梅竹马 / 龙威 等），故用版本号做一次性补写：只增不删，不动用户自己的词。
     */
    private const val KEY_SFX_BLOCKED_MIGRATED = "sfx_blocked_words_migrated_v1"
    fun migrateSfxBlockedWordsAdditions() {
        if (getBoolean(KEY_SFX_BLOCKED_MIGRATED, false)) return
        val cur = loadSfxBlockedWords().toMutableList()
        var added = false
        for (w in BUILTIN_SFX_BLOCKED_WORDS) {
            if (w.isNotBlank() && !cur.contains(w)) { cur.add(w); added = true }
        }
        if (added) saveSfxBlockedWords(cur)
        putBoolean(KEY_SFX_BLOCKED_MIGRATED, true)
    }

    /** 追加一个反屏蔽词（去重后返回新列表） */
    fun addSfxBlockedWord(word: String): List<String> {
        val t = word.trim()
        if (t.isEmpty()) return loadSfxBlockedWords()
        val list = loadSfxBlockedWords().toMutableList()
        if (list.contains(t)) return list
        list.add(t)
        saveSfxBlockedWords(list)
        return list
    }

    // ---------- 内置示例音效（assets/soundfx，Mixkit，可免费商用） ----------

    private const val KEY_SFX_BUILTIN_IMPORTED = "sfx_builtin_imported_v2"

    /** 内置音效在私有目录的存放子目录名 */
    const val BUILTIN_SFX_DIR = "soundfx"

    /**
     * 内置音效 → 自然语言触发关键词。
     * 泛词（如「脚步」「雨」「开门」「魔法」）会被多个音效共享，
     * 注册时形成多候选随机池：命中后每次随机选一个，不锁死同一个声音。
     * 未列出的条目回退为同名关键词。
     */
    val BUILTIN_SFX_KEYWORDS: Map<String, List<String>> = mapOf(
        "rain" to listOf("雨", "下雨", "雨声", "雨滴", "大雨", "小雨"),
        "thunder" to listOf("雷", "雷声", "打雷", "雷鸣", "惊雷"),
        "footstep" to listOf("脚步", "脚步声", "走路", "行走"),
        "dog" to listOf("狗叫", "狗吠", "犬吠", "汪汪"),
        "knock" to listOf("敲门", "叩门", "敲门声"),
        "中世纪门锁" to listOf("开锁", "上锁", "门锁", "锁"),
        "中型狗低吼" to listOf("低吼", "狗吼", "呜咽"),
        "中型狗吠" to listOf("狗吠", "狗叫", "汪汪"),
        "仙女传送" to listOf("传送", "瞬移", "魔法"),
        "仙女闪亮" to listOf("闪亮", "星光", "闪烁", "魔法"),
        "仙女闪光" to listOf("星光", "星尘", "闪光", "魔法"),
        "倒水入杯" to listOf("倒水", "倒茶", "倒水声"),
        "光法术" to listOf("圣光", "法术", "魔法", "光芒"),
        "公鸡打鸣" to listOf("公鸡", "鸡叫", "鸡鸣"),
        "冻土脚步" to listOf("脚步", "硬地脚步", "踩地"),
        "剑刃挥动" to listOf("挥剑", "舞剑", "剑"),
        "剑斩嗖" to listOf("斩击", "剑", "挥砍"),
        "匕首挥砍" to listOf("匕首", "小刀", "刀"),
        "卡通猫喵" to listOf("猫叫", "喵", "卡通"),
        "卡通虫快跑" to listOf("虫子跑", "虫子"),
        "吱呀关门" to listOf("关门", "吱呀", "关门声"),
        "吱呀门开" to listOf("开门", "门开", "吱呀", "推门"),
        "吱呀门开关" to listOf("开门", "关门", "吱呀"),
        "喝水" to listOf("喝水", "饮水", "咕咚"),
        "嘎吱脚步循环" to listOf("脚步", "嘎吱"),
        "大猫呼噜" to listOf("呼噜", "猫咪", "猫"),
        "女巫嗖" to listOf("女巫", "巫师", "魔法"),
        "巨人脚步" to listOf("脚步", "巨人", "巨大"),
        "快乐小狗吠" to listOf("小狗", "幼犬", "狗叫", "汪汪"),
        "快剑挥砍" to listOf("挥砍", "剑", "斩"),
        "快速剑击" to listOf("剑击", "格挡", "剑"),
        "怒狗低吼" to listOf("狗", "低吼", "凶狗"),
        "怪物脚步" to listOf("脚步", "怪物", "怪兽"),
        "恐怖木门开" to listOf("开门", "木门", "恐怖"),
        "愤怒猫喵" to listOf("猫叫", "喵", "哈气"),
        "敲门厚木门" to listOf("敲门", "叩门"),
        "木地板吱呀" to listOf("地板", "吱呀", "木地板"),
        "机器人脚步" to listOf("脚步", "机器人", "机械"),
        "林中小鸟" to listOf("鸟叫", "鸟鸣", "小鸟"),
        "柜门关" to listOf("关门", "柜门"),
        "森林奔跑" to listOf("奔跑", "跑", "树林"),
        "森林跑动" to listOf("跑动", "奔跑", "草丛"),
        "水泡" to listOf("冒泡", "咕噜", "水声"),
        "水花" to listOf("水花", "溅水", "泼水", "水声"),
        "泥泞脚步" to listOf("脚步", "泥泞", "踩泥"),
        "深水泡" to listOf("冒泡", "咕嘟", "水声"),
        "烦狗吠" to listOf("狗叫", "狗吠", "烦"),
        "热带鸟叫" to listOf("鸟叫", "热带鸟", "鹦鹉"),
        "牛叫" to listOf("牛叫", "哞", "牛"),
        "狗吠两声" to listOf("狗叫", "狗吠", "汪汪"),
        "狮子咆哮" to listOf("狮子", "狮吼", "咆哮"),
        "狼嚎" to listOf("狼", "狼嚎", "狼叫"),
        "猫咪喵叫" to listOf("猫叫", "喵", "猫咪"),
        "监狱铁门" to listOf("铁门", "牢门", "开门", "关门"),
        "石巨人行走" to listOf("脚步", "巨人", "石巨人"),
        "硬币叮当" to listOf("叮当", "金币", "钱币"),
        "硬币声" to listOf("硬币", "钱币", "金币"),
        "硬币处理" to listOf("硬币", "数钱", "钱币"),
        "老教堂门开" to listOf("开门", "教堂", "老门"),
        "草地脚步" to listOf("脚步", "草地", "踩草"),
        "草地行走" to listOf("脚步", "草地", "散步"),
        "蟋蟀鸣叫" to listOf("蟋蟀", "虫鸣", "蛐蛐"),
        "行军脚步" to listOf("脚步", "行军", "踏步"),
        "跳入水中" to listOf("跳水", "落水", "水声"),
        "重型推拉门" to listOf("推拉门", "拉门"),
        "重草地脚步" to listOf("脚步", "草地", "沉重"),
        "野兽咆哮" to listOf("野兽", "兽吼", "咆哮"),
        "金属剑击" to listOf("剑击", "金属", "兵刃"),
        "金属挥砍" to listOf("挥砍", "刀", "金属"),
        "金币奖励" to listOf("金币", "奖励", "钱币"),
        "金币胜利" to listOf("金币", "胜利", "钱币"),
        "隧道脚步循环" to listOf("脚步", "隧道", "回声"),
        "雁群" to listOf("大雁", "雁叫", "鸟叫"),
        "雪地脚步" to listOf("脚步", "雪地", "踩雪"),
        "饿猫喵" to listOf("猫叫", "喵", "饿"),
        "马嘶" to listOf("马叫", "马嘶", "马"),
        "马嘶鸣" to listOf("马叫", "马嘶", "长嘶"),
        "高跟鞋脚步" to listOf("脚步", "高跟鞋"),
        "魔法咒语" to listOf("咒语", "施法", "魔法"),
        "魔法哨声" to listOf("哨声", "魔法"),
        "魔法棒闪光" to listOf("魔法棒", "闪光", "魔法"),
        "魔法通知铃" to listOf("铃声", "通知", "提示音"),
        "魔法闪光" to listOf("闪光", "魔法"),
        "魔法闪光嗖" to listOf("闪现", "魔法", "闪光"),
        "龙咆哮" to listOf("龙", "龙吼", "咆哮")
    )

    /**
     * 首次启动把 assets/soundfx 内置音效解压到私有目录并注册进音效表 + 关键词表。
     * 动态枚举 assets：目录里放多少就注册多少；文件名（去扩展名）即标记名。
     * 只补缺：用户已注册同名标记则跳过，绝不覆盖用户配置。
     */
    fun ensureBuiltinSfxImported() {
        val ctx = MttsApplication.ctx() ?: return
        if (getBoolean(KEY_SFX_BUILTIN_IMPORTED, false)) return
        val names = try { ctx.assets.list(BUILTIN_SFX_DIR)?.toList() ?: emptyList() } catch (_: Throwable) { emptyList() }
        if (names.isEmpty()) return
        val dir = java.io.File(ctx.getExternalFilesDir(null), BUILTIN_SFX_DIR)
        dir.mkdirs()
        val map = loadSfxMap().toMutableList()
        val kws = loadSfxKeywords().toMutableList()
        var changed = false
        var copyFailed = false
        for (asset in names) {
            val name = asset.substringBeforeLast('.').trim()
            if (name.isBlank()) continue
            val dest = java.io.File(dir, asset)
            if (!dest.exists() || dest.length() == 0L) {
                var temp: java.io.File? = null
                try {
                    val tempFile = java.io.File.createTempFile("mtts_${dest.name}_", ".part", dir)
                    temp = tempFile
                    ctx.assets.open("$BUILTIN_SFX_DIR/$asset").use { input ->
                        tempFile.outputStream().use { output -> input.copyTo(output) }
                    }
                    if (dest.exists() && !dest.delete()) throw java.io.IOException("cannot replace ${dest.name}")
                    if (!tempFile.renameTo(dest)) throw java.io.IOException("cannot install ${dest.name}")
                    temp = null
                } catch (t: Throwable) {
                    try { temp?.delete() } catch (_: Throwable) {}
                    copyFailed = true
                    continue
                }
            }
            if (dest.exists() && dest.length() > 0L && map.none { it.first == name }) {
                map.add(name to dest.absolutePath)
                // 开箱即用关键词：映射表优先（泛词共享→随机池），否则同名
                val kwsFor = BUILTIN_SFX_KEYWORDS[name] ?: listOf(name)
                for (kw in kwsFor) {
                    if (kw.isNotBlank()) kws.add(kw to name)
                }
                changed = true
            }
        }
        if (changed) {
            saveSfxMap(map)
            saveSfxKeywords(kws)
            SoundEffectManager.clearCache()
        }
        if (!copyFailed) putBoolean(KEY_SFX_BUILTIN_IMPORTED, true)
    }
}
