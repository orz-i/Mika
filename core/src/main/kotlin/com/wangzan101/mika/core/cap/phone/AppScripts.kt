package com.wangzan101.mika.core.cap.phone

import com.agent.use.flow.AppFlow

/**
 * 本机装着的**应用脚本目录**：给模型看的一张表，也是「这句话该不该开局就展开手机那组」的判据。
 *
 * 用户说的是要做的事（「完成起点读书今日的视频激励任务」），不是脚本 id。目录把两者对上号：
 * 一段系统提示词里的清单（App 名 + 包名 + flow id + 一句话 + 参数默认值），
 * 以及 [match]——任务文本里出现 App 名或 flow 的 triggers 时，这一趟一定用得上手机。
 *
 * 只有真的有包时才出现：没有包就一个字都不加，提示词表面和以前一样。
 */
internal object AppScripts {

    /** 目录里一条描述最多留多少字：够模型看出「这是不是我要的那件事」，又不至于吃掉预算。 */
    private const val MAX_DESC = 96

    /** 每条 flow 最多露几个参数。参数全列会把目录撑成文档，模型也用不上。 */
    private const val MAX_PARAMS = 3

    /** 默认值超过这个长度就不写了（词表类参数动不动几十字），只留参数名。 */
    private const val MAX_DEFAULT = 24

    private const val HEAD =
        "## App scripts\n\n" +
            "This phone already has scripts for these apps. When the request matches one, your **first** action is " +
            "`phone_run_flow` with that flow — not `phone_list_apps`, not `phone_launch_app`, not `phone_observe`: " +
            "the script starts the app, walks to the page and drives it. Params already default; pass one only when " +
            "the request narrows it (`rounds` = how many). Never ask the user which flow — this list is the answer."

    /** 系统提示词里的目录段；没有脚本时返回 null。 */
    fun catalog(snapshot: FlowPacks.Snapshot): String? {
        if (snapshot.flows.isEmpty()) return null
        val lines = snapshot.flows.map { entry(it, snapshot.packTitles[it.packId]) }
        return (listOf(HEAD, "") + lines).joinToString("\n")
    }

    /**
     * 这句话是不是在说某条脚本的事：先看 flow 自己的 triggers（最准），再看包名（App 名）。
     * 命中就返回那条 flow —— 调用方只用它判断「要不要开局展开手机」，挑哪条仍由模型看目录决定。
     */
    fun match(task: String, snapshot: FlowPacks.Snapshot): AppFlow? {
        val text = task.trim()
        if (text.isEmpty() || snapshot.flows.isEmpty()) return null
        snapshot.flows.firstOrNull { flow ->
            flow.triggers.any { it.length >= 2 && text.contains(it, ignoreCase = true) }
        }?.let { return it }
        return snapshot.flows.firstOrNull { flow ->
            val title = snapshot.packTitles[flow.packId]
            !title.isNullOrBlank() && title.length >= 2 && text.contains(title, ignoreCase = true)
        }
    }

    /**
     * 这一趟任务的**第一句话**（作为内部提示接在任务后面）。
     *
     * 目录段在系统提示词里，模型不一定照着做——真机上第一版就是这样：它先 list_apps、launch、点两下，
     * 第五步才想起 `phone_run_flow`。这句话把「命中了哪条脚本、第一步做什么、不要先做什么」直接写在
     * 任务后面，比提高目录的措辞强度可靠。
     */
    fun taskHint(snapshot: FlowPacks.Snapshot, flow: AppFlow): String {
        val pack = snapshot.packTitles[flow.packId]?.takeIf { it.isNotBlank() } ?: flow.packId
        val title = flow.title?.takeIf { it.isNotBlank() } ?: flow.id
        return "This task is what the on-phone script \"$title\" of $pack does (flow id \"${flow.id}\", pack ${flow.packId}). " +
            "Start with `phone_run_flow` and flow=\"${flow.id}\" — it launches the app, walks to the page and drives it. " +
            "Do not call phone_list_apps, phone_launch_app or phone_observe first. Pass params only if the user narrowed them " +
            "(e.g. rounds). If it returns a problem, read its log and continue from there."
    }

    private fun entry(flow: AppFlow, packTitle: String?): String = buildString {
        append("- ")
        append(packTitle?.takeIf { it.isNotBlank() } ?: flow.packId)
        flow.packages.firstOrNull()?.takeIf { it.isNotBlank() }?.let { append(" (").append(it).append(')') }
        append(" · ").append(flow.id)
        flow.title?.takeIf { it.isNotBlank() }?.let { append(" — ").append(it) }
        flow.description?.let(::firstSentence)?.let { append(": ").append(it) }
        params(flow)?.let { append(" · params: ").append(it) }
    }

    /** `taskText=激励任务, rounds=9, …`：参数名照实写，默认值只在短的时候带上。 */
    private fun params(flow: AppFlow): String? {
        if (flow.params.isEmpty()) return null
        val shown = flow.params.take(MAX_PARAMS).map { p ->
            val default = p.default?.trim()
            if (default.isNullOrEmpty() || default.length > MAX_DEFAULT) p.name else "${p.name}=$default"
        }
        val more = if (flow.params.size > MAX_PARAMS) ", …" else ""
        return shown.joinToString(", ") + more
    }

    /** 一句话说明：到第一个句号为止；还是太长就截断。 */
    private fun firstSentence(text: String): String {
        val end = listOf(text.indexOf('。'), text.indexOf(". ")).filter { it > 0 }.minOrNull()
        val head = if (end != null) text.substring(0, end) else text
        val clean = head.trim()
        return if (clean.length <= MAX_DESC) clean else clean.take(MAX_DESC) + "…"
    }
}
