package com.mtts.app.engine

import com.mtts.app.util.AppPrefs
import com.mtts.app.util.MttsLog

/**
 * 参考音频截断器 —— **只用于克隆建档**，不参与合成。
 *
 * ## 为什么要截
 *
 * ZipVoice 是零样本克隆：每次合成都把「参考音频 + 参考文本」一起编码成
 * 条件向量，**这份编码开销要按每次合成重付一遍**。所以参考音频长度
 * 直接乘进推理耗时。
 *
 * 3 秒参考音频已足够刻画音色、口音、语速；5~10 秒的额外部分对相似度
 * 几乎没有贡献，但编码时间线性上涨。
 *
 * ## 为什么在「建音色」时截，而不是「合成」时截
 *
 * 早期实现是在合成入口截断。那是错的：
 *   - 音色是**成品**，建档时就该定格成最终形态，合成时只负责读
 *   - 合成是高频路径，任何多余计算都会被放大成每句的固定开销
 *   - 同一份音频每次合成都重新算一遍截断，纯属浪费
 *
 * 现在的做法：建档时截一次，把截断结果直接写成 `ref.wav`。
 * 之后合成读到的就是 3 秒成品，零额外开销。
 *
 * 滑块设置只对**之后导入的音色**生效。已有音色是成品，不回溯改动 ——
 * 否则用户拖一下滑块，之前听过、用过、甚至已经排进剧情的音色就变样了。
 * 想改已有音色的长度，重新导入一次即可。
 *
 * ## 关键难点：refText 必须跟着截
 *
 * refText 是参考音频的逐字转写，ZipVoice 靠它把音素和声学特征对齐。
 * **只截音频不截文字**，就会让「文字说有 20 个字、音频只够 12 个字」，
 * 对齐错位 → 克隆出的声音发飘、带杂音、音色不稳。
 *
 * 这一点在 CloneVoiceStore 的注释里已经写明：
 * 「参考文本必须精确：文本错一个字，音素时长对齐就会错位」
 *
 * 所以必须同时裁剪 refText：
 *
 *   ① 首选 ASR：把截出来的那段音频送去转写，直接得到对应的文字。
 *      最准，且自动处理「切在字中间」的情况（少一个字也无所谓，对齐即可）。
 *   ② 兜底估算：没有 ASR 模型/转写失败时，按时长比例算字数。
 *      不精确，但比完全不截安全 —— 错位程度远小于截一半音频保留全文。
 *
 * ## 关于截断点切在字中间
 *
 * 固定 3 秒可能正好切在某个字的韵母中间，残音会让克隆音色带沙哑感。
 * 所以才需要让用户在 0~10 秒之间手动调整：
 * 把滑块拉到能覆盖完整字/完整句子的位置即可。
 */
object RefAudioTrimmer {

    private const val TAG = "RefTrim"

    /**
     * 截断结果。
     */
    data class Result(
        val pcm: ByteArray,
        val rate: Int,
        val refText: String,
        /** 实际使用的时长（毫秒） */
        val usedMs: Long,
        /** 原始时长（毫秒） */
        val origMs: Long,
        /** 是否真的截短了 */
        val trimmed: Boolean,
        /** refText 是怎么定出来的，便于诊断 */
        val textSource: String,
    )

    /**
     * 按当前设置（AppPrefs 里的 0~10000ms）截断一段参考音频，并同步对齐文本。
     *
     * 纯内存计算，不碰文件 —— 落盘由调用方（CloneVoiceStore）负责。
     *
     * @param pcm     PCM16 小端、单声道
     * @param rate    采样率
     * @param refText 与**完整**音频逐字对应的文本
     */
    fun trim(
        pcm: ByteArray,
        rate: Int,
        refText: String,
        limitMs: Int = AppPrefs.getZipVoiceRefTrimMs(),
        useAsr: Boolean = AppPrefs.isZipVoiceRefTrimAsr(),
    ): Result {
        val origMs = if (rate > 0) pcm.size / 2 * 1000L / rate else 0L

        // 0 = 不截断；或本来就没超
        if (limitMs <= 0 || rate <= 0 || origMs <= limitMs) {
            MttsLog.i(TAG, "参考音频无需截断 ${origMs}ms（上限 ${limitMs}ms）")
            return Result(pcm, rate, refText, origMs, origMs, trimmed = false, textSource = "未截断")
        }

        val frames = (limitMs.toLong() * rate / 1000).toInt()
        val cutBytes = minOf(pcm.size, frames * 2)
        // 按 2 字节对齐，避免切出半个采样
        val aligned = cutBytes - (cutBytes % 2)
        val sliced = pcm.copyOfRange(0, aligned)
        val usedMs = aligned / 2 * 1000L / rate

        // ★ 关键：refText 必须同步缩短，否则音素对齐错位、音色发飘
        val newText = resolveText(sliced, rate, refText, usedMs, origMs, useAsr)

        MttsLog.i(TAG, "参考音频截断 ${origMs}ms → ${usedMs}ms " +
            "文本「${refText.take(24)}」→「${newText.first.take(24)}」 来源=${newText.second}")

        return Result(sliced, rate, newText.first, usedMs, origMs, trimmed = true, textSource = newText.second)
    }

    /**
     * 确定截断后对应的参考文本。
     *
     * 返回 (文本, 来源说明)。
     */
    private fun resolveText(
        sliced: ByteArray,
        rate: Int,
        fullText: String,
        usedMs: Long,
        origMs: Long,
        useAsr: Boolean,
    ): Pair<String, String> {
        if (fullText.isBlank()) return fullText to "空文本"

        // ① 首选 ASR 转写截出来的片段 —— 最准
        if (useAsr && AsrEngine.isReady()) {
            try {
                val t = AsrEngine.transcribe(sliced, rate)
                if (!t.isNullOrBlank()) {
                    // 转写结果若比原文还长（ASR 常会多吐字），退回避让逻辑
                    if (t.length <= fullText.length + 4) {
                        return t to "ASR"
                    }
                    MttsLog.w(TAG, "ASR 结果异常偏长(${t.length} vs ${fullText.length})，改用估算")
                }
            } catch (e: Throwable) {
                MttsLog.w(TAG, "ASR 转写失败: ${e.message}")
            }
        }

        // ② 兜底：按时长比例估字数
        //    中文按字数、英文按词数都粗略成立，误差在可对齐范围内
        val ratio = usedMs.toDouble() / origMs.toDouble()
        val n = (fullText.length * ratio).toInt().coerceAtLeast(1)
        val est = fullText.substring(0, minOf(n, fullText.length))
        return est to "按比例 ${"%.0f".format(ratio * 100)}%"
    }

    /**
     * 预演：给定截断长度，估算会保留多少文本。
     * 供设置界面实时显示，让用户在拖动时就知道会切掉多少。
     */
    fun previewKeepRatio(origMs: Long, limitMs: Int): Float {
        if (origMs <= 0L || limitMs <= 0) return 1f
        return (limitMs.toFloat() / origMs.toFloat()).coerceIn(0f, 1f)
    }
}