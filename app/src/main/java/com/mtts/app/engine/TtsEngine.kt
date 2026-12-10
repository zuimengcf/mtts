package com.mtts.app.engine

import kotlinx.coroutines.flow.Flow

/** 引擎类别 */
enum class EngineCategory(val label: String) {
    ONLINE("在线引擎"),
    RULE("规则引擎"),
    OFFLINE("离线语音包")
}

/** 引擎状态 */
enum class EngineStatus(val label: String) {
    READY("已就绪"),
    NEEDS_COOKIE("需Cookie"),
    NEEDS_CONFIG("需配置"),
    STALE("不可用")
}

/** 统一语音数据结构 */
data class Voice(
    val shortName: String,
    val name: String = "",
    val locale: String = "",
    val gender: String = "",
    val param: String = "",
    val avatar: String = "",     // 头像文件名（voice/<engine>/avatar/<avatar>）
    val desc: String = "",       // 音色描述
    val sampleRate: Int = 0,
    val speed: Float = 1.0f,
    val volume: Float = 1.0f,
    val pitch: Float = 0.0f
)

/** 统一引擎接口 —— 复刻 Python BaseEngine 契约 */
interface TtsEngine {
    val code: String
    val name: String
    val category: EngineCategory
    val status: EngineStatus

    /** 拉取语音列表 */
    suspend fun listVoices(): List<Voice>

    /** 文本 → 音频字节 */
    suspend fun synthesize(
        text: String,
        voice: String,
        speed: Float = 1.0f,
        volume: Float = 1.0f,
        pitch: Float = 0.0f
    ): ByteArray

    /** 流式合成（可播放） */
    fun synthesizeStream(text: String, voice: String): Flow<AudioEvent>

    /**
     * 后台预热（可选实现）。
     *
     * 为什么需要：有些离线引擎首次合成要加载上百 MB 模型并做图优化，
     * 第一句会比后续慢 2~3 倍（ZipVoice 实测首句多花 1.8 秒）。
     * App 启动后在后台线程调一次，用户真正播报时就没有这笔开销了。
     *
     * 实现方必须在内部自己起线程或挂到 IO 调度器，**不能阻塞调用方**。
     * 默认空实现：在线引擎不需要预热。
     */
    fun warmUpAsync() {}
}

/** 流式音频事件 */
sealed class AudioEvent {
    data class Chunk(val data: ByteArray) : AudioEvent()
    object TurnEnd : AudioEvent()
    data class Error(val message: String) : AudioEvent()
}
