package com.wangzan101.mika.core.root

/**
 * 以 root 跑命令的端口:已 root 的手机上、用户打开了「允许 Mika 执行 root 命令」时由 App 给出,
 * 否则不给(工具也就不登记)。
 *
 * 这个接口放在 core 根下、不在 `cap/root` 里,是给「不是 root 能力、但需要跑一条 root 命令」的
 * 场景用的:手机侧的跳转守卫要把规则写进 system_server 才生效,而它属于手机能力,不该反过来
 * 依赖 root 能力。能力之间的依赖方向只有能力 → core。
 */
interface RootPort {
    /** 以 root 跑 [command],最多 [timeoutMs]。会阻塞,实现自己换到 IO 线程。 */
    suspend fun run(command: String, timeoutMs: Long): RootRun
}

/** 一条 root 命令的结局。 */
sealed interface RootRun {
    /**
     * 跑了。[stdout]、[stderr] 各最多留 1 MB,多的丢掉并计入 [droppedBytes];[timedOut]:到时限被结束。
     */
    data class Done(
        val exitCode: Int, val timedOut: Boolean, val stdout: String, val stderr: String, val droppedBytes: Long, val durationMs: Long,
    ) : RootRun

    /** su 拒绝了(用户在 root 管理器里收回了授权)。 */
    data object Denied : RootRun

    /** su 没回话。 */
    data object NoAnswer : RootRun

    /** 手机上找不到 su 了。 */
    data object Unavailable : RootRun
}
