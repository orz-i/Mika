package com.wangzan101.mika.core.cap.phone

import java.io.File

/**
 * 本机 App 脚本的一条**可选入口**：给输入框那排按钮用。
 *
 * [prompt] 是用户点一下就有的话，由包自己声明（`flow.prompt`）；没写就拼「App 名：标题」。
 * 这里的每个字都来自插件包，代码里没有哪个 App 的名字——换一版说法改 JSON 就行。
 */
data class AppScriptHint(
    /** 包自己起的名字，「起点读书」。 */
    val packTitle: String,
    /** 脚本适用的包名，`,` 分隔取第一个。 */
    val packageName: String,
    val flowId: String,
    /** 脚本标题，「连看激励视频领奖」。 */
    val title: String,
    /** 点一下填进输入框的那句话。 */
    val prompt: String,
) {
    /** 按钮上的一行字：App 名 + 做什么。 */
    val label: String get() = "$packTitle · $title"
}

/** 读本机的插件包，给输入框那排按钮一份清单（没有脚本时是空的）。 */
object AppScriptCatalog {

    fun hints(roots: List<File>): List<AppScriptHint> {
        val snapshot = FlowPacks.load(roots)
        return snapshot.flows.mapNotNull { flow ->
            val pkg = flow.packages.firstOrNull()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val pack = snapshot.packTitles[flow.packId]?.takeIf { it.isNotBlank() } ?: flow.packId
            val title = flow.title?.takeIf { it.isNotBlank() } ?: flow.id
            AppScriptHint(
                packTitle = pack,
                packageName = pkg,
                flowId = flow.id,
                title = title,
                prompt = flow.prompt?.takeIf { it.isNotBlank() } ?: "$pack：$title",
            )
        }
    }
}
