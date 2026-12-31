package com.mtts.app.util

/**
 * 说话人识别净化封装 —— 纯规则实现（已移除 jieba-analysis 依赖）。
 *
 * 从候选片段提取"像人名"的部分：
 *  - "莉可忽然说" → 剥离动词/修饰词 → 人名 "莉可"
 *  - "苍宫月说道：「…」" → 剥离动词 → 人名 "苍宫月"
 *  - "没有回头道" → 命中动作短语黑名单 → 丢弃
 *
 * 人名判定：长度 2~4、不在黑名单（代词/动作/虚词）。
 * 已注册角色名优先：命中已注册角色 → 直接用。
 *
 * ★ 性能：原先依赖 jieba 做末级分词净化（词典 ~2MB + 首载 5~15s CPU），
 *   实测该预热与 ZipVoice 合成抢核导致 RTF 飙到 6.92。移除后 cut() 恒空，
 *   净化降级为纯规则（动词/修饰词/动作短语剥离 + 黑名单），主力识别
 *   仍走 NER + 统计 n-gram，识别率几乎不受影响。
 */
object JiebaNameExtractor {

    /** 说话动词（从长到短，用于从候选片段尾部剥离） */
    private val SPEAK_VERBS = listOf(
        "说道", "问道", "答道", "喊道", "叹道", "叫道", "笑道", "应道", "嘀咕道", "喃喃道",
        "回答说", "轻声说", "低声说", "大声说", "笑着问", "开口问",
        "说", "问", "答", "道", "喊", "回", "叹", "叫", "嚷", "应", "开口", "轻语", "低语", "喃喃"
    )

    /** 修饰词（人名与动词之间）——仅作句法位置剥离辅助，主力识别走统计 n-gram（discoverNamesByStats） */
    private val MODIFIERS = listOf(
        "忽然", "突然", "慢慢", "缓缓", "轻轻", "微微", "淡淡", "悄悄", "默默", "冷冷", "静静",
        "终于", "依旧", "仍然", "忽而", "似乎", "好像", "稍稍", "略微", "笑了笑", "冷笑", "苦笑",
        "微笑", "大笑", "于是", "然后", "接着", "随后", "迟疑", "犹豫", "顿了顿", "想了想",
        "转头", "回头", "转过身", "抬起头", "低下头", "皱起眉", "沉声", "低声", "轻声", "厉声",
        "也", "又", "便", "就", "才", "还", "并", "却", "更", "再", "刚", "正"
    )

    /** 动作短语黑名单（紧贴引号的非人名片段） */
    private val ACTION_PHRASES = setOf(
        "没有回头", "没有回答", "没有吭声", "没有接话", "没有理睬", "没有看他", "没有看她",
        "回过头", "转过头", "抬起头", "低下头", "摇摇头", "点点头", "摆了摆手", "挥了挥手",
        "叹了口气", "叹口气", "顿了顿", "沉默片刻", "沉吟片刻", "犹豫片刻", "想了想",
        "清了清嗓子", "咽了口唾沫", "揉了揉眼睛", "擦了擦汗", "耸了耸肩", "摊了摊手",
        "皱了皱眉", "眯了眯眼", "弯了弯唇", "勾了勾唇", "扯了扯嘴角"
    )

    /** 代词/称谓黑名单 */
    private val PRONOUNS = setOf(
        "她", "他", "你", "我", "它", "您", "咱",
        "我们", "你们", "她们", "他们", "它们", "咱们", "人家", "别人",
        "大家", "众人", "有人", "某人", "自己", "彼此"
    )

    /** 常见虚词/停用词 */
    private val STOP_WORDS = setOf(
        "一个", "一些", "这时", "那时", "此刻", "这里", "那里", "身边", "面前", "身后", "旁边",
        "因为", "所以", "但是", "可是", "然而", "虽然", "如果", "那么", "于是", "然后", "接着",
        "突然", "忽然", "慢慢", "缓缓", "轻轻", "微微", "悄悄", "终于", "还是", "已经", "正在",
        "没有", "不是", "就是", "真是", "还是", "又是", "也是", "也能", "都要", "都会", "可以"
    )

    /**
     * 分词（jieba 已移除）。恒空列表：extractName 的第 5 步
     * "切出多词且尾词是动词/修饰/动作 → 再剥" 不再生效，
     * 该场景（"莉可忽然"→"莉可"）由前置的动词/修饰词剥离步骤兜住。
     */
    fun cut(text: String): List<String> = emptyList()

    /**
     * 从候选片段提取人名：
     *  - 先剥离尾部说话动词（说道/说/道…）
     *  - 再剥离尾部修饰词（忽然/慢慢…）
     *  - 若整体是黑名单词/短语 → 返回 ""
     *  - 最终长度 2~4 才认作人名
     */
    fun extractName(raw: String, knownNames: Set<String> = emptySet()): String {
        var s = raw.trim()
        if (s.isEmpty()) return ""

        // 已注册角色名优先
        val hit = knownNames.firstOrNull { s.startsWith(it) }
        if (hit != null) return hit

        // 0) 剥离尾部标点：旁白段常形如 "林晚说：" / "周掌柜应道："（splitSegments 已剥离引号），
        //    结尾标点会挡住后续说话动词剥离，必须先去掉。
        s = s.trimEnd('：', ':', '，', ',', '。', '.', '！', '!', '？', '?', ' ', '　', '·', '…',
            '\u201c', '\u201d', '\u2018', '\u2019', '「', '」', '『', '』')
        if (s.isEmpty()) return ""

        // 0.5) 若中间出现说话动词，截取动词前部分作为人名候选
        //      "林晚说：澈澈点点头" → "林晚"（动词后是旁白/其它人，不可能是当前说话人）。
        //      只取动词离开头较近的（≤8 字，人名+修饰词），避免长旁白误切。
        var cutIdx = -1
        for (v in SPEAK_VERBS) {
            val i = s.indexOf(v)
            if (i in 1..8 && (cutIdx < 0 || i < cutIdx)) cutIdx = i
        }
        if (cutIdx > 0) {
            s = s.substring(0, cutIdx).trim()
            if (s.isEmpty()) return ""
        }

        // 1) 剥离尾部说话动词（兜底：动词恰在末尾的情况）
        for (v in SPEAK_VERBS) {
            if (s.length > v.length && s.endsWith(v)) {
                s = s.substring(0, s.length - v.length)
                break
            }
        }
        // 2) 剥离尾部修饰词（循环）
        var changed = true
        while (changed && s.isNotEmpty()) {
            changed = false
            for (m in MODIFIERS) {
                if (s.length > m.length && s.endsWith(m)) {
                    s = s.substring(0, s.length - m.length)
                    changed = true
                    break
                }
            }
        }
        // 3) 剥离尾部动作短语
        for (a in ACTION_PHRASES) {
            if (s == a || s.endsWith(a)) {
                s = s.substring(0, s.length - a.length)
                break
            }
        }
        val clean = s.trim()
        if (clean.length < 2) return ""

        // 4) 整体黑名单判定
        if (clean in PRONOUNS || clean in ACTION_PHRASES || clean in STOP_WORDS) return ""

        // 5) （原 jieba 分词再剥：已移除。前置的动词/修饰词/动作短语剥离已覆盖）
        val words = cut(clean)
        if (words.size >= 2) {
            val last = words.last()
            if (last in MODIFIERS || last in SPEAK_VERBS || last in ACTION_PHRASES || last in PRONOUNS) {
                val reduced = clean.removeSuffix(last).trim()
                if (reduced.length >= 2) return reduced
            }
        }
        // 6) 长度校验
        return if (clean.length in 2..4) clean else ""
    }
}