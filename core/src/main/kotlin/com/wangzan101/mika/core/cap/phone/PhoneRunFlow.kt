package com.wangzan101.mika.core.cap.phone

import com.agent.use.flow.AppFlow
import com.agent.use.flow.FlowGuard
import com.agent.use.flow.FlowHit
import com.agent.use.flow.FlowHost
import com.agent.use.flow.FlowRunner
import com.agent.use.flow.FlowSelector
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.reward.RewardTaskPlan
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.SubActions
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.objectArg
import com.wangzan101.mika.core.tool.str
import com.wangzan101.mika.core.uistate.screen
import com.wangzan101.mika.core.uistate.session
import java.util.Base64
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * 跑插件包里的应用脚本。
 *
 * 脚本来自 `plugin.json` 的 `flows`（见 [FlowPacks]），由 [FlowRunner] 解释；
 * 这个工具只做三件事：挑脚本、把参数填进去、把每一步落到和手点一样的手机工具上。
 *
 * 为什么值得多一层：起点这套「入口 → 等广告 → 点 CTA → 按名字关掉 → 领奖」换个 App
 * 就变一次文案，写死在 Kotlin 里意味着每次都要发版。放进插件包后，现场改一个 JSON
 * 就能试，脚本坏了也只坏一个 App。
 *
 * 落指仍然经 `SubActions`：取消、屏幕守卫、动作记录和单步操作完全一致，脚本本身不碰界面。
 */
internal object PhoneRunFlow : PhoneTool {
    override val verb = Verb.Collect
    override val risk = Risk.Write
    override val composite = true
    override val label = "跑应用脚本"
    override val yieldsToSteer = true

    override val def = ToolDef(
        "phone_run_flow",
        Prompts.tool("phone_run_flow"),
        mapOf(
            "flow" to str("Flow id from the app's plugin package. Empty: the only flow matching the current app."),
            "params" to objectArg("Flow parameters as a JSON object, e.g. {\"rounds\":2}. Keys the script declares."),
        ),
    )

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution = ctx.session.textOnly {
        try {
            run(a, ctx)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            // 脚本是外部数据，解释器里任何一处初始化失败都不该把整个 App 带走。
            failure(t.message ?: t::class.simpleName.orEmpty())
        }
    }

    private suspend fun run(a: Args, ctx: ToolContext): ToolExecution {
        val sub = ctx.sub ?: return failure("actions_unavailable")
        val snapshot = FlowPacks.load(ctx.phone.screen.flowPackRoots)
        if (snapshot.flows.isEmpty()) {
            return ToolExecution(buildJsonObject {
                put("ok", false)
                put("error", "no_flows")
                put("packs", snapshot.packs)
                put("parseErrors", JsonArray(snapshot.errors.map(::JsonPrimitive)))
            })
        }

        val host = Host(sub, ctx)
        val app = host.foreground()
        val wanted = a.str("flow", max = 80)?.trim()
        val flow = if (wanted.isNullOrEmpty()) {
            val matching = snapshot.flows.filter { it.matchesPackage(app) }
            when {
                matching.size == 1 -> matching.single()
                matching.isEmpty() -> return ToolExecution(buildJsonObject {
                    put("ok", false)
                    put("error", "no_flow_for_app")
                    put("app", app)
                    put("flows", JsonArray(snapshot.flows.map { JsonPrimitive(it.id) }))
                })
                else -> return ToolExecution(buildJsonObject {
                    put("ok", false)
                    put("error", "flow_ambiguous")
                    put("app", app)
                    put("flows", JsonArray(matching.map { JsonPrimitive(it.id) }))
                })
            }
        } else {
            snapshot.flows.firstOrNull { it.id.equals(wanted, ignoreCase = true) }
                ?: return ToolExecution(buildJsonObject {
                    put("ok", false)
                    put("error", "flow_not_found")
                    put("flow", wanted)
                    put("flows", JsonArray(snapshot.flows.map { JsonPrimitive(it.id) }))
                })
        }

        val params = parseParams(a.obj("params"))
        val result = FlowRunner(host).run(flow, params)
        return ToolExecution(buildJsonObject {
            put("ok", result.ok)
            put("flow", flow.id)
            put("pack", flow.packId)
            put("stopped", result.stopped)
            put("steps", result.steps)
            // 脚本每轮调一次 reward op，宿主自己累计。抓包没开时这个字段不出现，
            // 免得把「没读到」当成「一条没发」。
            if (host.verifiedRewards > 0) put("verifiedRewards", host.verifiedRewards)
            if (host.notes.isNotEmpty()) put("log", JsonArray(host.notes.map(::JsonPrimitive)))
            put("trace", buildJsonArray {
                result.trace.forEach { t ->
                    add(buildJsonObject {
                        put("round", t.round)
                        put("op", t.op)
                        put("on", t.on)
                        put("ok", t.ok)
                    })
                }
            })
        })
    }

    /** 参数值一律按标量读：脚本里只做占位符替换，不需要嵌套结构。 */
    private fun parseParams(obj: JsonObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        return obj.mapNotNull { (k, v) ->
            (v as? JsonPrimitive)?.contentOrNull?.let { k to it }
        }.toMap()
    }

    private fun failure(error: String) = ToolExecution(buildJsonObject {
        put("ok", false)
        put("error", error)
    })

    /**
     * 把脚本的动作落到手机工具上。
     *
     * 读屏走 `phone_query`（无障碍，带 ref）和 `phone_observe`（OCR 行，只有坐标）两条。
     * 「点哪里」由插件包里的 JSON 决定，这里只负责「怎么点」——落指一律走路径手势，
     * 因为 H5 的按钮不认无障碍点击，`phone_tap` 只换来一个按下的涟漪，JS 的 click 不触发。
     */
    private class Host(
        private val sub: SubActions,
        private val ctx: ToolContext,
    ) : FlowHost {

        private var n = 0

        override suspend fun find(selector: FlowSelector): List<FlowHit> =
            if (selector.source == FlowSelector.Source.TEXT) textHits(selector) else a11yHits(selector)

        override suspend fun tap(hit: FlowHit): Boolean {
            // 先按坐标落指：福利中心这种整页 H5 的按钮，无障碍的点击动作只换来一个按下的
            // 涟漪，JS 的 click 不触发（真机上点「去完成」毫无反应，广告永远不出来）。
            // 两种树给的都是千分比——无障碍是从 bounds 折算的，OCR 本来就是——所以和手指同路。
            val (x, y) = hit.center
            if (x in 1..999 && y in 1..999) return tapAt(x, y)
            // 连坐标都没有的命中（理论上不会出现）：退回按编号点
            val ref = hit.ref ?: return false
            val args = buildJsonObject {
                put("ref", ref)
                hit.snapshotId?.let { put("snapshotId", it) }
            }
            return call("phone_tap", args.toString()) != null
        }

        override suspend fun tapAt(x: Int, y: Int): Boolean {
            val point = JsonArray(listOf(JsonPrimitive(x), JsonPrimitive(y)))
            val args = buildJsonObject {
                put("paths", JsonArray(listOf(JsonArray(listOf(point, point)))))
                put("durationMs", 80)
            }
            return call("phone_gesture", args.toString()) != null
        }

        override suspend fun back(): Boolean = call("phone_back", "{}") != null

        override suspend fun foreground(): String? {
            val content = call("phone_diagnose", "{}") ?: return null
            return (content["currentApp"] as? JsonPrimitive)?.contentOrNull
        }

        /** 脚本里的 `log` 只进回执，不打断界面。 */
        val notes = mutableListOf<String>()

        override suspend fun log(text: String) {
            if (text.isNotBlank()) notes += text
        }

        /**
         * 脚本声明的跳转拦截：交给 aau-hook 的会话文件，结束删掉。
         *
         * 「不需要一直生效」是这一层存在的理由：规则只在脚本跑的这几分钟里存在，跑完文件就没了，
         * 系统回到平时的行为。没 root、或用户没开「允许 Mika 执行 root 命令」时返回 false，
         * 脚本照跑——最坏是 CTA 又把微信拉起来，遮罩还在。
         */
        override suspend fun guards(rules: List<FlowGuard>): Boolean =
            if (rules.isEmpty()) PhoneGuards.clear(ctx.rootPort) else PhoneGuards.install(ctx.rootPort, rules)

        /**
         * 认跳转确认框，在框上停 [seconds] 秒，再按取消。
         *
         * 判定用的是**文字层**而不是无障碍树：`phone_query` 给的 `bounds` 是像素，
         * 而落指要的是千分比，两边单位不一样；`phone_observe` 的 `visibleText[].center`
         * 本来就是千分比，直接能用，不用再折算一次（折算错就会把所有点击打到屏幕左上角）。
         *
         * 两次判定分两次读屏，不共用一份快照：第二次读是为了拿「现在」的坐标，
         * 停十几秒之后屏上早就不是原来那一帧了。
         */
        override suspend fun dialog(seconds: Int, dismiss: List<String>): Boolean {
            val shut = dismiss.ifEmpty { splitTexts(DISMISS_TEXTS) }
            // 先确认「打开/允许」在——只有一个「取消」不算框，正经 App 里到处都是取消
            if (firstWord(splitTexts(ACCEPT_TEXTS)) == null) return false
            if (firstWord(shut) == null) return false
            delay(seconds.coerceIn(0, 120) * 1_000L)
            // 框可能自己超时消失了：不在了也算过关，广告那边早记上了这次跳转
            val again = firstWord(shut) ?: return true
            return tapAt(again.second, again.third)
        }

        /**
         * 在任务那块虚拟屏上盖一层带倒计时的「正在打开…」，等它自己走完再返回。
         *
         * 走 `am start --display`，不是 `phone_system_command` 的常规通道：那条路认得出
         * 「启动 App」，第一次提醒、第二次直接拦下，跑一轮里只成功得了一次。
         */
        override suspend fun hold(seconds: Int): Int {
            val command = "am start --display \$MIKA_DISPLAY_ID " +
                "-n com.wangzan101.mika/.cap.phone.hold.HoldOverlayActivity --ei seconds $seconds"
            val result = runCatching { ctx.screen.systemCommand(command) }.getOrNull() ?: return 0
            if (result.exitCode != 0) return 0
            // 遮罩自己带倒计时。等它撤掉再往下走，否则后面的点击全落在它身上。
            delay(seconds * 1_000L + 800)
            return seconds
        }

        /** 抓包开着时读最近一次 `finishWatch` 的奖励条数，并累计到这一趟的总数。 */
        override suspend fun reward(): Int {
            val net = ctx.network ?: return -1
            val status = runCatching { net.captureStatus() }.getOrNull() ?: return -1
            if (!status.capturing) return -1
            val body = runCatching {
                net.getResponseBody(null, FINISH_WATCH, asString = true)
            }.getOrNull() ?: return -1
            val text = body.body ?: return -1
            if (RewardTaskPlan.succeeded(text) == false) return 0
            val n = RewardTaskPlan.rewardCount(text).coerceAtLeast(0)
            verifiedRewards += n
            return n
        }

        /** 这一趟累计核对到的奖励条数。抓包没开时一直是 0。 */
        var verifiedRewards = 0
            private set

        /** 屏上读得出来的字，按文本层给（千分比坐标）。 */
        private suspend fun words(): List<ScreenWord> {
            val content = call("phone_observe", "{}") ?: return emptyList()
            val list = content["visibleText"] as? JsonArray ?: return emptyList()
            return list.mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                val name = (obj["text"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val c = (obj["center"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.intOrNull } ?: return@mapNotNull null
                if (c.size < 2) return@mapNotNull null
                ScreenWord(name, c[0].coerceIn(0, 999), c[1].coerceIn(0, 999))
            }
        }

        /** 按候选词顺序挑第一个出现在屏上的，返回 (原词, x, y)。 */
        private suspend fun firstWord(keys: List<String>): Triple<String, Int, Int>? {
            if (keys.isEmpty()) return null
            val found = words()
            for (k in keys) {
                found.firstOrNull { it.text.contains(k, ignoreCase = true) }
                    ?.let { return Triple(it.text, it.x, it.y) }
            }
            return null
        }

        private suspend fun a11yHits(selector: FlowSelector): List<FlowHit> {
            val texts = selector.texts.ifEmpty { listOf("") }
            for (text in texts) {
                val args = buildJsonObject {
                    if (text.isNotEmpty()) put("text", text)
                    selector.role?.let { put("role", it) }
                    selector.id?.let { put("resourceId", it) }
                    put("limit", 30)
                }
                val content = call("phone_query", args.toString()) ?: continue
                val hits = parseMatches(content)
                if (hits.isNotEmpty()) return hits
            }
            return emptyList()
        }

        private suspend fun textHits(selector: FlowSelector): List<FlowHit> {
            val content = call("phone_observe", "{}") ?: return emptyList()
            val words = content["visibleText"] as? JsonArray ?: return emptyList()
            val lines = words.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val name = (obj["text"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val center = obj["center"] as? JsonArray ?: return@mapNotNull null
                val x = (center.getOrNull(0) as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
                val y = (center.getOrNull(1) as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
                FlowHit(name = name, center = x to y)
            }
            val keys = selector.texts
            if (keys.isEmpty()) return lines
            return lines.filter { line -> keys.any { line.name.contains(it, ignoreCase = true) } }
        }

        private fun parseMatches(content: JsonObject): List<FlowHit> {
            val snapshotId = (content["snapshotId"] as? JsonPrimitive)?.contentOrNull
            val matches = content["matches"] as? JsonArray ?: return emptyList()
            return matches.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val ref = ((obj["actionRef"] ?: obj["ref"]) as? JsonPrimitive)
                    ?.takeIf { it.isString }?.content
                val name = ((obj["name"] ?: obj["text"]) as? JsonPrimitive)?.contentOrNull.orEmpty()
                val bounds = (obj["bounds"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
                    ?: emptyList()
                if (ref == null && bounds.size < 4) return@mapNotNull null
                val center = if (bounds.size >= 4) {
                    ((bounds[0] + bounds[2]) / 2) to ((bounds[1] + bounds[3]) / 2)
                } else 0 to 0
                FlowHit(
                    name = name,
                    ref = ref,
                    snapshotId = if (ref != null) snapshotId else null,
                    bounds = bounds,
                    center = center,
                )
            }
        }

        private suspend fun call(tool: String, args: String): JsonObject? {
            val result = runCatching {
                sub.run(Part.ToolCall("${ctx.callId}.flow${n++}", tool, args))
            }.getOrNull() ?: return null
            val content = result.content
            if (content["ok"] != JsonPrimitive(true)) return null
            return content
        }
    }
}

/** 屏上的一句话和它的千分比中心。 */
private data class ScreenWord(val text: String, val x: Int, val y: Int)

/**
 * 跳转确认框上「取消」那一侧的词。
 *
 * 顺序是从最安全到最将就：`取消` 什么也不做，`仅此一次`/`以后再说` 只是把授权推迟。
 * 全部不含「打开」「允许」——这两个在 [ACCEPT_TEXTS] 里，用来判断框在不在，永远不点。
 */
private const val DISMISS_TEXTS = "取消,不允许,拒绝,禁止,暂不允许,暂不,仅此一次,以后再说"

/** 确认框上「放行」那一侧的词。只用来看「框在不在」，不点。 */
private const val ACCEPT_TEXTS = "打开,确定,允许,继续"

/** 激励广告结账的那条接口，路径片段匹配。 */
private const val FINISH_WATCH = "video/adv/finishWatch"

/** 逗号分隔的词表拆开。 */
private fun splitTexts(raw: String): List<String> =
    raw.split(',', '，').map(String::trim).filter(String::isNotEmpty)
