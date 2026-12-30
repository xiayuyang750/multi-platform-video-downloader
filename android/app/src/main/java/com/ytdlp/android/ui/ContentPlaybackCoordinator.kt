package com.ytdlp.android.ui

/**
 * 内容播放音频的统一退后台出口。
 *
 * 不同内容形态的音频来源不同：
 *  - 图集：通常只有 BGM 试听（ResultCard 里的 BGM 播放器）；
 *  - 视频：视频播放器自身的原生原声（可能同时包含 BGM，都在同一条音轨里）；
 *  - 实况图合集：BGM 试听 + 实况图自带短视频的内置声音（LiveMotion），两路可能同时播放。
 *
 * 所有会出声的播放器在进入组合时注册一个「停止输出」回调，离开时注销；
 * 由 MainScreen 的生命周期观察器在 ON_PAUSE / ON_STOP 统一调用 [pauseAll]，
 * 避免各页面分别监听导致漏停某一路音频。回调使用 try/catch 兜底，确保
 * 一个播放器异常不会打断其余播放器的停止流程。
 */
object ContentPlaybackCoordinator {
    private val stoppers = mutableListOf<() -> Unit>()

    /** 注册停止回调，返回注销函数；必须在 DisposableEffect 的 onDispose 中调用。 */
    fun register(stop: () -> Unit): () -> Unit {
        stoppers.add(stop)
        return { stoppers.remove(stop) }
    }

    /** 应用退出前台时调用：停止当前所有已注册播放器的音频输出。 */
    fun pauseAll() {
        stoppers.toList().forEach { stop ->
            runCatching { stop() }
        }
    }
}
