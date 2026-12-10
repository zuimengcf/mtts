package com.mtts.app.engine

/**
 * 智能分块器：把整段文本切成若干块，交给克隆引擎逐块合成。
 *
 * ## 为什么需要它
 *
 * 原生层的切句由 `min_words_in_sentence` / `max_words_in_sentence` 两个
 * **固定阈值**控制，流程是：
 *
 *   ① SplitByAllPunctuation —— 按所有标点切
 *   ② MergeShortSentencesByWords(min) —— 累计到 min 就吐一块
 *   ③ SplitLongSentenceByWords(max) —— 硬切，完全不看标点
 *
 * 阈值是全局常量、文本是变量，于是必然出错：
 *
 *   - min 偏小 → 凑几个片段就吐块，块太小、断点太多
 *   - min 偏大 → 短句攒过头，一块塞四五句，首音要等很久
 *   - max 触发 → **硬切在句子中间**，把「显示分析|进度」劈成两半
 *
 * 而且 min 数的是 **token 数**（`buffer.size()`），不是字数：
 * 中文一字 1 token，英文一词常 3~5 token，同一个数值在混排文本里
 * 含义完全不同，无法用一个常数覆盖。
 *
 * ## 做法
 *
 * **两级处理：先细切，再合并。**
 *
 *   ① 细切：遇到**任意标点**就断一刀（句号、逗号、顿号、分号、冒号、
 *      问号、感叹号、省略号……），所以每个断点都天然落在标点上。
 *
 *   ② 保护对白：**引号（“”「」『』‘’""）内部的标点不切**。
 *      对白是一个语义整体，在引号中间断开会让语气断裂、换气突兀。
 *      引号对本身也完整保留在同一块里。
 *
 *   ③ 合并：把细切出来的小片段贪心打包到目标长度。
 *      首块目标偏小 → 先出声；后续块偏大 → 连贯。
 *
 * 这样做的关键好处：**块边界永远落在标点上**（细切保证），
 * 同时**块大小又能撑到目标长度**（合并保证）—— 两个目标不再冲突。
 * 原来靠一个固定阈值同时管两件事，必然顾此失彼。
 */
object SentencePacker {

    /**
     * 细切用的标点：命中即在**其后**断一刀。
     *
     * 只要不在引号内部，这些都是合理的语气停顿点。
     *
     * ★ 冒号（`：`/`:`）**不列在这里**：它总是引出后面的内容，
     *   「他说：」「她轻声道：」这类引导语单独成块只有几个字，
     *   和紧随的对白被切开会让句子前言不搭后语。冒号本身不是停顿，
     *   是「即将说话」的信号，必须和后文连着读。
     */
    private val SPLIT_CHARS = charArrayOf(
        // 句末
        '。', '！', '？', '…', '!', '?',
        // 句中停顿（顿号、分号与逗号同级，都是合理的呼吸点）
        '，', '、', '；', ',', ';',
        // 英文句点，是否真的断由 isSentenceDot 再判断
        '.'
    )

    /** 开引号 */
    private val QUOTE_OPEN = charArrayOf('“', '「', '『', '‘')

    /** 闭引号 */
    private val QUOTE_CLOSE = charArrayOf('”', '」', '』', '’')

    /** 首块目标字数 */
    private const val FIRST_TARGET = 30

    /**
     * 首块最小字数。
     *
     * 首块如果太短（实测 9 字只出 0.83s 音频），播完时下一块连第一段音频
     * 都还没合成出来，中间必然静音 —— 这就是「换句卡一下」。
     * 18 字正常语速约 1.5~2s 音频，正好覆盖下一块的启动耗时。
     */
    private const val FIRST_MIN = 18

    /** 后续块目标字数：大一点，保住语流连贯 */
    private const val TARGET = 46

    /**
     * 短文本整段一块的上限。
     *
     * ★ 这是性能关键。native 的 Generate 内部本来就按句切分并逐句回调，
     *   已经能边生成边输出，Kotlin 侧再切一刀毫无收益，反而三重受害：
     *     1. 每次 synthesizeWithClone 都要重算参考音频的 mel 特征（固定开销）；
     *     2. 块边界之前必须等上一块彻底算完，制造静音缺口；
     *     3. 多一次模型前向的冷启动。
     *   实测同样 38 字，单独一次 3939ms，被切成两块后合计反而更久。
     */
    private const val SINGLE_MAX = 80

    /** 单块硬上限：正常文本不会触到，只有无标点长串才走兜底 */
    private const val HARD_MAX = 110

    /**
     * 把文本切成若干块。
     *
     * @return 非空块列表；文本为空时返回空列表
     */
    fun pack(
        text: String,
        firstTarget: Int = FIRST_TARGET,
        firstMin: Int = FIRST_MIN,
        target: Int = TARGET,
        hardMax: Int = HARD_MAX,
        singleMax: Int = SINGLE_MAX,
    ): List<String> {
        if (text.isBlank()) return emptyList()

        // ★★ 短文本整段一块，不做任何切分。
        //    native 的 Generate 内部已经按句切分并逐句回调（能边算边吐），
        //    Kotlin 侧再切只会让每块都重新付一次参考音频 mel 的固定开销，
        //    还要在块边界等上一块彻底算完 —— 实测这就是「换句卡顿」的来源。
        //    47 字的一段话切成 2 块，比整段一次合成更慢、还多一个静音缺口。
        if (text.length <= singleMax) {
            val one = text.trim()
            return if (one.isEmpty()) emptyList() else listOf(one)
        }

        // ① 细切（引号内不切）
        val units = ArrayList<String>()
        for (u in splitAtPunctuation(text)) {
            // 极长的无标点长串才走兜底，正常文本永远到不了这里
            if (u.trim().length > hardMax) units.addAll(forceSplit(u, hardMax))
            else units.add(u)
        }
        if (units.isEmpty()) return emptyList()

        // ② 贪心合并到目标长度
        val chunks = ArrayList<String>()
        val cur = StringBuilder()
        for (u in units) {
            if (cur.isEmpty()) {
                cur.append(u)
                continue
            }
            val limit = if (chunks.isEmpty()) firstTarget else target
            if (cur.length + u.trim().length <= limit) {
                cur.append(u)
            } else {
                // ★ 首块太短就先不出块，继续把后面的片段并进来。
                //   9 字的块只出 0.83s 音频，播完下一块还没合成好，必然断。
                val isFirst = chunks.isEmpty()
                if (isFirst && cur.length < firstMin) {
                    cur.append(u)
                } else {
                    chunks.add(cur.toString().trim())
                    cur.setLength(0)
                    cur.append(u)
                }
            }
        }
        if (cur.isNotBlank()) chunks.add(cur.toString().trim())

        return chunks.filter { it.isNotBlank() }
    }

    /**
     * 按标点细切成片段；**引号内部的标点不切**，引号对完整保留。
     *
     * 英文句点单独判断：只有后面不是字母数字时才算断点，
     * 避免把 `m.t.t.s`、`3.14`、`v1.2.0` 拆碎。
     */
    fun splitAtPunctuation(text: String): List<String> {
        val inQuote = quoteMask(text)
        val units = ArrayList<String>()
        val sb = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            sb.append(c)

            val quoted = inQuote.getOrElse(i) { false }
            var split = !quoted && c in SPLIT_CHARS
            if (split && c == '.') split = isSentenceDot(text, i)

            if (split) {
                // 把紧跟的重复标点一并吞掉，别让「。。」「！？」被拆成两块
                while (i + 1 < text.length &&
                    !inQuote.getOrElse(i + 1) { false } &&
                    text[i + 1] in SPLIT_CHARS && text[i + 1] != '.'
                ) {
                    i++
                    sb.append(text[i])
                }
                units.add(sb.toString())
                sb.setLength(0)
            }
            i++
        }
        if (sb.isNotBlank()) units.add(sb.toString())
        return units.filter { it.isNotBlank() }
    }

    /**
     * 英文句点是否算句末：后面不是字母数字才算。
     * 于是 `3.14`、`v1.2.0`、`m.t.t.s` 不会被拆开，而 `end. Next` 会断开。
     */
    private fun isSentenceDot(text: String, i: Int): Boolean {
        val next = if (i + 1 < text.length) text[i + 1] else ' '
        return !next.isLetterOrDigit()
    }

    /**
     * 计算每个字符是否处于引号内部（含引号本身）。
     *
     * 支持中文四组引号与 ASCII 双引号；ASCII 引号按出现顺序成对。
     * 未闭合视为延伸到文末 —— 宁可把后面整段当对白，也不要在对白中途乱切。
     */
    private fun quoteMask(text: String): BooleanArray {
        val mask = BooleanArray(text.length)
        var depth = 0
        var openIdx = -1
        var asciiOpen = -1

        for (i in text.indices) {
            val c = text[i]
            when {
                c in QUOTE_OPEN -> {
                    if (depth == 0) openIdx = i
                    depth++
                }
                c in QUOTE_CLOSE -> {
                    if (depth > 0) {
                        depth--
                        if (depth == 0 && openIdx >= 0) {
                            for (k in openIdx..i) mask[k] = true
                            openIdx = -1
                        }
                    }
                }
                c == '"' -> {
                    if (asciiOpen < 0) {
                        asciiOpen = i
                    } else {
                        for (k in asciiOpen..i) mask[k] = true
                        asciiOpen = -1
                    }
                }
            }
        }
        // 未闭合：延伸到文末（引号本身也算内部）
        if (openIdx >= 0) for (k in openIdx until text.length) mask[k] = true
        if (asciiOpen >= 0) for (k in asciiOpen until text.length) mask[k] = true
        return mask
    }

    /**
     * 兜底拆分：只在单块超过 [max] 时调用。
     *
     * 优先在**任意标点**处切（哪怕在引号内 —— 总比按字数硬切强），
     * 若整段连标点都没有，才按字数切。
     */
    private fun forceSplit(s: String, max: Int): List<String> {
        val pieces = ArrayList<String>()
        val sb = StringBuilder()
        for (c in s) {
            sb.append(c)
            if (c in SPLIT_CHARS && sb.length >= max / 2) {
                pieces.add(sb.toString())
                sb.setLength(0)
            }
        }
        if (sb.isNotBlank()) pieces.add(sb.toString())

        // 仍超长 → 按字数切（真正的最后手段）
        val out = ArrayList<String>()
        for (p in pieces) {
            var rest = p
            while (rest.length > max) {
                out.add(rest.substring(0, max))
                rest = rest.substring(max)
            }
            if (rest.isNotBlank()) out.add(rest)
        }
        return out.filter { it.isNotBlank() }
    }
}