package com.wangzan101.mika.core.uistate

/**
 * 要在屏上找的一张图：插件包里的 PNG 加匹配参数。
 *
 * [image] 是原始文件字节，由端口解码。放在这里而不是让端口自己读文件：模板来自插件包，
 * 路径与大小由加载器校验；端口只负责「把这张图和当前画面比一比」。
 */
class ScreenTemplate(
    val id: String,
    val image: ByteArray,
    /** 零均值归一化互相关的下限，0.2–0.999。 */
    val threshold: Double = DEFAULT_THRESHOLD,
    /**
     * 采集这张模板时截图的宽度（像素）。当前屏宽和它不一样时按比例缩放，
     * 同一份模板在 1080p、1440p、折叠屏上都能用。为 null 时按 [DEFAULT_REF_WIDTH] 算。
     */
    val refWidth: Int? = null,
    /** 显式倍数，覆盖 [refWidth] 推出的那组；空表示按屏宽比上下浮动 12%。 */
    val scales: List<Double> = emptyList(),
) {
    companion object {
        const val DEFAULT_THRESHOLD = 0.86

        /** 没写 `refWidth` 的模板按这个屏宽理解（最常见的 1080p 手机）。 */
        const val DEFAULT_REF_WIDTH = 1080

        /**
         * 按当前画面宽度推出要试的倍数。
         *
         * [workingWidth] 是端口缩过之后的工作图宽度，不是物理屏宽：模板和画面在同一张工作图上比，
         * 倍数必须按同一口径算。
         */
        fun scalesFor(workingWidth: Int, refWidth: Int?, explicit: List<Double>): List<Double> {
            if (explicit.isNotEmpty()) return explicit
            val base = workingWidth.toDouble() / (refWidth ?: DEFAULT_REF_WIDTH).coerceAtLeast(1)
            return SCALE_SPREAD.map { base * it }
        }

        /** ±12% 够覆盖常见的屏宽差异与状态栏高度变化；再多只会拖慢匹配。 */
        private val SCALE_SPREAD = listOf(0.88, 0.94, 1.0, 1.06, 1.12)
    }

    override fun toString(): String = "ScreenTemplate($id, ${image.size}B)"
}

/** 一张命中：0–999 归一化坐标，与 tap 同一坐标系。 */
data class TemplateBox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val score: Double,
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

/** 端口做一次模板匹配的结果。 */
sealed interface TemplateResult {
    /** 至少一条，按分数从高到低。 */
    data class Found(val matches: List<TemplateBox>) : TemplateResult

    /** [reason] 是稳定的小写短语，给工具回执与脚本 trace 用。 */
    data class Miss(val reason: String, val message: String) : TemplateResult {
        companion object {
            val Unavailable = Miss("template_unavailable", "This screen cannot match image templates.")
            val NoApp = Miss("no_app_open", "No app is open on this screen, so there is nothing to match.")
            val Protected = Miss("protected_content", "This screen is protected and cannot be captured.")
            val NoFrame = Miss("screenshot_unavailable", "The screen could not be captured right now.")
            val Changed = Miss("screen_changed", "The screen changed while matching. Wait for it to settle and try again.")
            val NotFound = Miss("not_found", "No place on the screen is similar enough to this template.")
        }
    }
}
