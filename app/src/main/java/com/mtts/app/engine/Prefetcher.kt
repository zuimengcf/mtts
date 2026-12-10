package com.mtts.app.engine

import com.mtts.app.util.MttsLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import java.util.ArrayDeque

/**
 * 统一合成结果。
 *
 * 所有播放路径（试听 / 播放 / 对话）都产出这个结构，
 * 播放层只认 pcm + rate，不再各自维护一套。
 */
data class SynthResult(
    /** 已归一化音量、已追加段尾静音的可播放 PCM */
    val pcm: ByteArray,
    /** 该引擎/音色的真实采样率 */
    val rate: Int,
    /** 剥离标记后的纯文本（供音效触发等判断） */
    val cleanText: String,
    /** 合成耗时（毫秒），用于自适应窗口 */
    val costMs: Long = 0L,
    /** 音频时长（毫秒），用于自适应窗口 */
    val audioMs: Long = 0L,
    /** false = 该行被跳过（禁言/引擎缺失/空音频），不是致命错误 */
    val ok: Boolean = true,
    /** true = 良性跳过（如本行只有标点、没有可念内容），不算引擎失败、不参与熔断计数 */
    val benign: Boolean = false,
) {
    companion object {
        fun skip(rate: Int = 24000, text: String = ""): SynthResult =
            SynthResult(ByteArray(0), rate, text, ok = false)

        /** 良性跳过：本行没有可发音内容（纯标点），不是引擎故障 */
        fun skipBenign(rate: Int = 24000, text: String = ""): SynthResult =
            SynthResult(ByteArray(0), rate, text, ok = false, benign = true)
    }
}

/**
 * 自适应预读执行器。
 *
 * ## 解决什么问题
 *
 * 所有朗读路径原本都是纯串行：合成完 → 播完 → 才合成下一句。
 * 合成期间的空白会直接暴露给用户，而且长度随合成耗时浮动，节奏乱掉。
 *
 * 预读能掩盖这段空白，但**窗口深度必须自适应**，因为合成/播放的速度比是变化的：
 *
 *   - 克隆引擎 steps=2 时 RTF≈0.6，合成比播放快 → 预读 1 句就够
 *   - 克隆引擎 steps=4 时 RTF≈1.5，合成比播放慢一倍 → 预读 1 句不够
 *     播放完了下一句还没合成好，空白照旧暴露
 *   - 微软等在线引擎耗时 50ms，播放 500ms → 1 句绰绰有余
 *
 * 所以窗口不能写死。这里用**实测比值**驱动：
 *
 *   ratio = 合成耗时 / 音频时长
 *   需要的窗口 ≈ ceil(ratio) + 1
 *
 * 播放第 i 句的时间 = 音频时长；在这段时间里能合成完几块？
 * 只有窗口深度 ≥ 1 + ratio，才能保证轮到它时已经就绪。
 *
 * 首句之前没有实测数据，用 [depthForSteps] 按克隆步数给初始估计
 * —— 步数是 RTF 的主导因素（步数翻倍，耗时基本翻倍）。
 *
 * ## 与步数的关系
 *
 * 步数通过实测 ratio 自动反映进来，不需要额外干预：
 * 步数调高 → 合成变慢 → ratio 变大 → 窗口自动加深。
 * [depthForSteps] 只负责「第一句还没有实测值」时的冷启动估计。
 */
class Prefetcher(
    private val scope: CoroutineScope,
    /** 窗口上限：防止极端情况下一次预读太多，吃光内存 */
    private val maxDepth: Int = 4,
) {

    private val tasks = ArrayDeque<Deferred<SynthResult>>()

    /** 实测比值的滑动平均，避免单次抖动把窗口拉爆 */
    private var ratioAvg = 0f
    private var samples = 0

    /** 当前窗口深度 */
    var depth: Int = 1
        private set

    /**
     * 设置冷启动窗口。
     *
     * 只在还没有任何实测样本时生效 —— 一旦跑起来，[observe] 给出的
     * 实测值比任何静态估计都准，不该再被覆盖。
     */
    fun setInitialDepth(d: Int) {
        if (samples == 0) depth = d.coerceIn(1, maxDepth)
    }

    /** 已提交但未消费的任务数 */
    val pending: Int get() = tasks.size

    /**
     * 按实测结果更新窗口深度。
     *
     * 只在「合成比播放慢」时才加深 —— 合成已经够快就没必要多占 CPU，
     * 尤其克隆会吃满 6 线程，过度预读会把播放线程拖卡。
     */
    fun observe(result: SynthResult) {
        if (!result.ok || result.audioMs <= 0L) return
        val r = result.costMs.toFloat() / result.audioMs.toFloat()
        // 指数滑动平均，新样本权重 0.4
        ratioAvg = if (samples == 0) r else ratioAvg * 0.6f + r * 0.4f
        samples++

        // 需要的深度 = 1（当前播放）+ ceil(ratio)（播放期间要备好的后续块）
        val need = (1 + Math.ceil(ratioAvg.toDouble()).toInt()).coerceAtMost(maxDepth)
        if (need != depth) {
            MttsLog.d(TAG, "预读窗口 $depth → $need  " +
                "ratio=${"%.2f".format(ratioAvg)} 样本=$samples")
            depth = need
        }
    }

    /** 清空所有未消费的任务（停止播放时调用） */
    fun clear() {
        tasks.forEach { it.cancel() }
        tasks.clear()
    }

    /**
     * 投递一个合成任务到队尾。
     *
     * 用 LAZY 启动 + 显式 start()：保证提交顺序与启动顺序严格一致，
     * 不会被调度器重排成后发先至。
     */
    fun submit(block: suspend () -> SynthResult) {
        val d = scope.async(start = CoroutineStart.LAZY) { block() }
        tasks.addLast(d)
        d.start()
    }

    /** 取队首结果（若尚未完成则等待） */
    suspend fun next(): SynthResult {
        val d = tasks.pollFirst() ?: return SynthResult.skip()
        return try {
            d.await()
        } catch (t: Throwable) {
            MttsLog.w(TAG, "预读任务失败: ${t.message}")
            SynthResult.skip()
        }
    }

    companion object {
        private const val TAG = "Prefetch"

        /**
         * 冷启动窗口：按克隆步数估计。
         *
         * ZipVoice 的合成耗时与 steps 近似线性（flow-matching 迭代次数），
         * 实测 steps=4 时 RTF 常在 1.2~2.7，steps=2 时约 0.5~0.9。
         * 所以：
         *   steps ≤ 2 → 1（比播放快，1 句足够）
         *   steps 3~4 → 2（略慢于播放，需要提前 2 句）
         *   steps ≥ 5 → 3（明显慢，提前 3 句）
         *
         * 这只是一个起点，跑起来后 [observe] 会用实测值覆盖它。
         */
        fun depthForSteps(steps: Int): Int = when {
            steps <= 2 -> 1
            steps <= 4 -> 2
            else -> 3
        }
    }
}