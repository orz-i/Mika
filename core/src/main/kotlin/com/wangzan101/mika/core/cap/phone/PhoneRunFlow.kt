package com.wangzan101.mika.core.cap.phone

import com.agent.use.flow.FlowFrame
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
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.LocalIconRegion
import com.wangzan101.mika.core.uistate.ScreenTemplate
import com.wangzan101.mika.core.uistate.TemplateResult
import com.wangzan101.mika.core.uistate.screen
import com.wangzan101.mika.core.uistate.screenAttempt
import com.wangzan101.mika.core.uistate.session
import java.io.DataInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
        currentCoroutineContext().ensureActive()
        val result = try {
            run(a, ctx)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // 脚本是外部数据，解释器里任何一处初始化失败都不该把整个 App 带走。
            failure(t.message ?: t::class.simpleName.orEmpty())
        }
        currentCoroutineContext().ensureActive()
        result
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

        val host = Host(sub, ctx, snapshot.templates)
        val wanted = a.str("flow", max = 80)?.trim()
        val flow = if (wanted.isNullOrEmpty()) {
            val app = host.foreground()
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
            // 脚本每轮调一次 reward op，宿主自己累计。抓包没开时给 -1，不是 0——
            // 0 是「读了、服务端确实一条没发」，-1 是「压根没读到」，调用方据此决定信不信。
            // 这个字段以前只在大于 0 时才出现，结果真机上一趟跑完看不到它，分不清是哪种。
            put("verifiedRewards", if (host.rewardUnknown) -1 else host.verifiedRewards)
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
     * 「点哪里」由插件包里的 JSON 决定，这里只负责「怎么点」：能拿到 ref 就按 ref 点
     * （WebView 会把 ACTION_CLICK 派发给 JS，位置精确到元素），拿不到才按 OCR 的千分比落指。
     */
    private class Host(
        private val sub: SubActions,
        private val ctx: ToolContext,
        private val templates: Map<String, PackTemplate>,
    ) : FlowHost {

        private var n = 0

        override fun newFrame(): FlowFrame = Frame()

        override suspend fun find(selector: FlowSelector): List<FlowHit> = newFrame().find(selector)

        /** 引擎串行使用一帧。只保留无 ref 的原始 OCR 行，空结果也只读一次。 */
        private inner class Frame : FlowFrame {
            private var cachedLines: List<FlowHit>? = null

            private suspend fun lines() = cachedLines ?: readLines().also { cachedLines = it }

            override suspend fun find(selector: FlowSelector): List<FlowHit> {
                val keys = selector.texts
                if (keys.isEmpty()) {
                    // OCR 行没有 id/role。只接受无障碍查询的结果，包括有名字的控件。
                    if (selector.id.isNullOrBlank() && selector.role.isNullOrBlank()) return emptyList()
                    return queryTree(selector)
                }
                val tree = if (selector.source == FlowSelector.Source.TEXT) null else a11yHits(selector, keys)
                if (tree == null) return textLineHits(lines(), keys, lengthGate = !selector.anchor)
                // H5 整串相等时即使没有盒子也优先用 ref，只有包含命中才让位给 OCR 整行相等。
                if (tree.exact) return tree.hits
                val refreshRef = cachedLines == null && tree.hits.any { it.ref != null }
                val exact = exactTextHits(lines(), keys)
                if (exact.isNotEmpty()) return exact

                // 首次 phone_observe 也会登记新快照。重新查树取配套的 ref 和 snapshotId，
                // 目标已经消失就本次未命中。已有行表时没有新读屏，可直接用刚查到的树。
                return if (refreshRef) a11yHits(selector, keys)?.hits.orEmpty() else tree.hits
            }
        }

        // 清单取自本次选脚本的快照。只保留最近一张小图，连续轮询仍逐次匹配实时画面。
        private var lastTemplate: Pair<PackTemplate, ByteArray>? = null

        private suspend fun templateBytes(spec: PackTemplate): ByteArray? {
            lastTemplate?.let { if (it.first === spec) return it.second }
            val bytes = attempt {
                // 清单加载到首次使用之间文件可能已被替换。只认 FlowPacks 校验过的规范路径和大小范围。
                val file = spec.file
                if (file.canonicalFile != file || !file.isFile) return@attempt null
                val size = file.length()
                if (size !in 1L..(512L * 1024)) return@attempt null
                DataInputStream(file.inputStream()).use { input ->
                    val image = ByteArray(size.toInt())
                    input.readFully(image)
                    image.takeIf { input.read() == -1 }
                }
            } ?: return null
            lastTemplate = spec to bytes
            return bytes
        }

        /**
         * 按插件包里的图片模板找控件。
         *
         * 模板文件和 flows 同属一个包：脚本来自 `builtin.qidian`，就只找 `builtin.qidian` 里声明的模板，
         * 不会被同名模板串包。找不到、端口不支持、屏受保护都返回空列表——Flow 按「这一步没命中」
         * 继续处理（`wait` 会继续轮询，`tap` 会按 retries 重试或报 not_found）。
         */
        override suspend fun findTemplate(packId: String, selector: FlowSelector): List<FlowHit> {
            val id = selector.template?.trim()?.takeIf(String::isNotEmpty) ?: return emptyList()
            val spec = templates["$packId/$id"] ?: run {
                notes += "template:$packId/$id missing"
                return emptyList()
            }
            val bytes = templateBytes(spec) ?: return emptyList()
            val region = when (selector.region?.lowercase()) {
                "top" -> LocalIconRegion.Top
                "bottom" -> LocalIconRegion.Bottom
                else -> LocalIconRegion.Whole
            }
            val template = ScreenTemplate(
                id = id,
                image = bytes,
                threshold = selector.threshold ?: spec.threshold,
                refWidth = spec.refWidth,
                scales = spec.scales,
            )
            val result = attempt { ctx.phone.screen.matchTemplate(template, region) } ?: return emptyList()
            if (result is TemplateResult.Miss) {
                // `not_found` 是等页面出现的常态，记下来只会把 trace 灌满；其余原因（受保护、截不到）值得留一行。
                if (result.reason != TemplateResult.Miss.NotFound.reason) {
                    notes += "template:$id:${result.reason}"
                }
                return emptyList()
            }
            return (result as TemplateResult.Found).matches.map { box ->
                FlowHit(name = id, center = box.centerX to box.centerY, fromImage = true, score = box.score)
            }
        }

        override suspend fun tap(hit: FlowHit): Boolean {
            // 有 ref 就按 ref 点：H5 的按钮由 WebView 把 ACTION_CLICK 派发到 JS，
            // 位置精确到元素，不受 OCR 行粒度影响。福利中心那一排「去完成」全是
            // 无坐标但有 ref 的节点，旧版正是这么点通的。
            val ref = hit.ref
            if (ref != null) {
                val args = buildJsonObject {
                    put("ref", ref)
                    hit.snapshotId?.let { put("snapshotId", it) }
                }
                if (call("phone_tap", args.toString()) != null) return true
            }
            // 没有 ref（或 ref 点不动）才按坐标兜底，但只有 OCR 行和模板命中能这么兜：
            // 无障碍节点算出来的 center 可能是错的（实测「去完成」给 655,68 = 标题栏），
            // 照着点等于点空白，而且看起来「点了没反应」，比失败更难查。
            if (!hit.fromText && !hit.fromImage) return false
            val (x, y) = hit.center
            if (x in 1..1_000 && y in 1..1_000) return tapAt(x, y)
            return false
        }

        override suspend fun tapAt(x: Int, y: Int): Boolean {
            val point = JsonArray(listOf(JsonPrimitive(x), JsonPrimitive(y)))
            val args = buildJsonObject {
                put("paths", JsonArray(listOf(JsonArray(listOf(point, point)))))
                put("durationMs", 80)
            }
            return call("phone_gesture", args.toString()) != null
        }

        /**
         * 划一次。
         *
         * 和 [tapAt] 走同一个通道，只是路径有两个点、时长更长：`phone_gesture` 里
         * 「一点 + 短时长」是点击、「两点 + 长时长」是滑动，系统靠时长和位移自己判定，
         * 不需要另一套接口。
         *
         * 为什么脚本需要它：列表类页面（福利中心一屏只放三个阶梯）怎么滚、滚多少，
         * 写坐标会随分辨率变，写死毫秒会随手感变；而「滚一下再看」可以很稳地表达成
         * `swipe` + 下一圈重新读屏。
         */
        override suspend fun swipe(fromX: Int, fromY: Int, toX: Int, toY: Int, durationMs: Int): Boolean {
            val a = JsonArray(listOf(JsonPrimitive(fromX), JsonPrimitive(fromY)))
            val b = JsonArray(listOf(JsonPrimitive(toX), JsonPrimitive(toY)))
            val args = buildJsonObject {
                put("paths", JsonArray(listOf(JsonArray(listOf(a, b)))))
                put("durationMs", durationMs.coerceIn(30, 3_000))
            }
            return call("phone_gesture", args.toString()) != null
        }

        override suspend fun back(): Boolean = call("phone_back", "{}") != null

        override suspend fun foreground(): String? {
            val content = call("phone_diagnose", "{}") ?: return null
            return (content["currentApp"] as? JsonPrimitive)?.contentOrNull
        }

        /**
         * 把脚本要的那个 App 拉回任务屏。
         *
         * 用 `screen.openApp` 而不是拼 `am start`：这样走的是同一条「在 Agent 的屏上打开」
         * 的路径，热启动保留原页面，也不会把 App 抢到物理屏上去——脚本跑在虚拟屏上，
         * 开错屏等于什么都没开。
         *
         * 只在 `returnto` 用返回键回不来时才被调到（实测是 CTA 把应用商店的下载页
         * 拉成独立任务，从那儿按返回直接落到桌面）。返回 false 就让脚本照旧判
         * `stuck_outside`，不掩盖真的回不去。
         */
        override suspend fun launch(packageName: String, cold: Boolean): Boolean {
            // 和 phone_launch_app 走同一个端口，不经过带 target 限制的那层：
            // 这里只是把已经打开过的 App 拉到前台，不改变这次任务的目标 App。
            // `cold` 由脚本显式要求时才杀进程重起——第一步要的是「从上首页开始」，
            // 热启动会回到上次停留的页面，底栏可能根本不在那一屏。
            val opened = attempt { ctx.phone.screen.openApp(packageName, cold = cold) } ?: return false
            if (opened !is ActionResult.Ok) {
                notes += "launch:$packageName:${opened::class.simpleName}"
                return false
            }
            return true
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
         * 判定用的是**文字层**而不是无障碍树：`phone_observe` 的 `visibleText[].center`
         * 直接就是千分比，不用折算。`phone_query` 的 `bounds` 现在也是千分比（`space: "norm"`），
         * 但这里仍然走文字层——它多了「同一行内再拆分」的能力，圈选框上的一行字能分成两侧。不要
         * 再按屏幕尺寸折一次：折错就会把所有点击打到屏幕左上角（v27 之前关不掉广告就是这个原因）。
         *
         * 两次判定分两次读屏，不共用一份快照：第二次读是为了拿「现在」的坐标，
         * 停十几秒之后屏上早就不是原来那一帧了。
         */
        override suspend fun dialog(seconds: Int, dismiss: List<String>): Boolean {
            val shut = dismiss.ifEmpty { DISMISS_TEXTS }
            if (dialogTarget(shut) == null) return false
            delay(seconds.coerceIn(0, 120) * 1_000L)
            // 框自己消失也算过关。重新确认两侧仍在同一屏，避免点到下一页的「取消」。
            val (x, y) = dialogTarget(shut) ?: return true
            return tapAt(x.coerceIn(0, 999), y.coerceIn(0, 999))
        }

        private suspend fun dialogTarget(dismiss: List<String>): Pair<Int, Int>? {
            val lines = readLines()
            val target = dismiss.firstNotNullOfOrNull { key ->
                lines.firstOrNull { it.name.contains(key, ignoreCase = true) }
            } ?: return null
            // 「不允许」本身也包含「允许」，同一条 OCR 行不能独自证明两侧都在。
            val hasAccept = lines.any { line ->
                line !== target && ACCEPT_TEXTS.any { line.name.contains(it, ignoreCase = true) }
            }
            return if (hasAccept) target.center else null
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
            val result = attempt { ctx.screen.systemCommand(command) } ?: return 0
            if (result.exitCode != 0) return 0
            // 遮罩自己带倒计时。等它撤掉再往下走，否则后面的点击全落在它身上。
            delay(seconds * 1_000L + 800)
            return seconds
        }

        /** 抓包开着时读最近一次 `finishWatch` 的奖励条数，并累计到这一趟的总数。 */
        override suspend fun reward(): Int {
            val net = ctx.network ?: return unknownReward()
            val status = attempt { net.captureStatus() } ?: return unknownReward()
            if (!status.capturing) return unknownReward()
            val body = attempt { net.getResponseBody(null, FINISH_WATCH, asString = true) } ?: return 0
            val text = body.body ?: return 0
            if (RewardTaskPlan.succeeded(text) == false) return 0
            val n = RewardTaskPlan.rewardCount(text).coerceAtLeast(0)
            verifiedRewards += n
            return n
        }

        /** 抓包通道没开：这一趟的奖励条数无从核对，记成「不知道」而不是「零」。 */
        private fun unknownReward(): Int {
            rewardUnknown = true
            return -1
        }

        /** 这一趟累计核对到的奖励条数。 */
        var verifiedRewards = 0
            private set

        /** 至少有一次 reward 读不到（抓包没开）。工具输出里把总数记成 -1。 */
        var rewardUnknown = false
            private set

        private data class TreeHits(val hits: List<FlowHit>, val exact: Boolean)

        private suspend fun queryTree(selector: FlowSelector, text: String? = null): List<FlowHit> {
            val args = buildJsonObject {
                text?.let { put("text", it) }
                selector.role?.let { put("role", it) }
                selector.id?.let { put("resourceId", it) }
                put("limit", 100)
            }
            val label = text ?: selector.label
            val content = call("phone_query", args.toString()) ?: run {
                notes += "qfail:$label"
                return emptyList()
            }
            val hits = parseMatches(content, label)
            if (hits.isEmpty()) {
                // 只记录有候选却全部被剔除的情况，正常的轮询未命中不记日志。
                val total = (content["total"] as? JsonPrimitive)?.intOrNull ?: 0
                if (total > 0) notes += "drop:$label(total=$total)"
            }
            return hits
        }

        /**
         * 按文字找元素。
         *
         * `phone_query` 的匹配是 **contains**，不是等于——查「我」会把整页含「我」的节点
         * 全撒回来：小说简介、评论「我年轻时…」、推荐语都在里面，`pick:maxY` 再取最靠下
         * 的那个，点下去就跳进书评/详情页，一层层跑偏（实测从书架连点七次，全是这些）。
         * 所以这里拿到候选后先只留**整串相等**的：底栏 tab「我」、九宫格「福利中心」
         * 都是严格的独立文本，一条就够；一条都不等时才退回包含（「恭喜获得 +10积分」
         * 这类带后缀的按钮只能靠包含）。
         *
         * `limit` 取端口上限 100，单字候选动辄几十条，底栏那个最靠下的很容易被截掉。
         */
        private suspend fun a11yHits(selector: FlowSelector, keys: List<String>): TreeHits? {
            for (text in keys) {
                val hits = queryTree(selector, text)
                if (hits.isEmpty()) continue
                val w = text.trim()
                val exact = hits.filter { it.name.trim().equals(w, ignoreCase = true) }
                if (exact.isNotEmpty()) return TreeHits(exact, exact = true)
                // 一两个字的选择器（底栏「我」）不接受包含兜底：这种词出现在长句里太常见，
                // 拿它当命中只会点到书评和简介上。宁可这一圈判「没找到」，让上层换个 case。
                if (w.length < 3) continue
                // 三四个字的按钮词同样会被整句吃掉：`知道了` 命中过广告素材里的
                // 「听一分钟就知道了」，`giftTexts` 就把它当成「开心收下」，连点五圈。
                // 兜底的前提是「这个名字就是这个控件，只是带了后缀」：后缀不该比词本身还长。
                // `开心收下 +10`（8 字，词 4 字）要留，`听一分钟就知道了`（8 字，词只有 3 字）要剔。
                val bounded = hits.filter { it.name.trim().length <= w.length * 2 + 1 }
                if (bounded.isNotEmpty()) return TreeHits(bounded, exact = false)
            }
            return null
        }

        private suspend fun readLines(): List<FlowHit> {
            val content = call("phone_observe", TEXT_ONLY) ?: return emptyList()
            val words = content["visibleText"] as? JsonArray ?: return emptyList()
            return words.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val name = (obj["text"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val center = obj["center"] as? JsonArray ?: return@mapNotNull null
                val x = (center.getOrNull(0) as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
                val y = (center.getOrNull(1) as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
                FlowHit(name = name, center = x to y, fromText = true)
            }
        }

        /**
         * 把 `phone_query` 的 matches 转成命中，顺手剔掉「盒子是坏的」那些。
         *
         * 为什么不能全信：H5 页面**刚挂上去**的那几帧，无障碍树已经能读到文字，但节点坐标还没
         * 布局完——实测起点福利中心首进时「去完成」的 `bounds` 是 `[…,…, …,998]`（贴屏幕底边），
         * 328 个节点里一大半是 `[0,0,0,0]`。这种命中会让两件事同时出错：
         * ① `wait` 立刻成立，脚本以为页面好了，直接往下走；
         * ② `tap` 按 ref 点一个还没进可视区的元素，`phone_tap` 回 ok、屏一动不动。
         * 于是「每轮白跑」看起来像点击失灵，实际是**读屏读到了半成品**。
         *
         * 判据分两种，因为这两种「不可信」性质不同：
         * - **有盒子**：树认为这个节点有真实布局。那就要求它落在屏内、且高度够（≥8‰）——
         *   贴底（中心 y ≥ 995，落在手势条上）或高度为 0 的都是布局没完成的占位盒，丢掉，交给上层重试。
         * - **没有盒子**（`[0,0,0,0]`）：WebView 的常态。这类节点只能按 ref 点，ref 存在就留；
         *   没有 ref 一律丢（点了也不知道点哪）。
         * 全被剔掉时返回空 → `find` 回落 OCR，OCR 也没有就是「没找到」，让 wait/retries 自己重来。
         */
        private fun parseMatches(content: JsonObject, query: String): List<FlowHit> {
            val snapshotId = (content["snapshotId"] as? JsonPrimitive)?.contentOrNull
            // `bounds` 是**千分比**（0..999），不是像素——读屏对原生节点和 H5 节点都做了归一化。
            // 落指要的也是千分比，所以直接拿中点用就行。这里曾经按屏幕尺寸再折一次，等于折了两遍：
            // 1272x2772 的屏上横坐标只剩真实位置的 0.785 倍、纵坐标 0.459 倍，广告右上角的 ✕
            // 因此被点到画面中间的空白处，`phone_gesture` 回 ok、屏幕一动不动。
            // `space` 是快照自己带过来的声明；没有它（旧快照/别处造的 JSON）仍按像素折，保持兼容。
            val space = (content["space"] as? JsonPrimitive)?.contentOrNull
            val pixelBounds = space != "norm"
            val screen = content["screen"] as? JsonObject
            val sw = (screen?.get("width") as? JsonPrimitive)?.intOrNull ?: 0
            val sh = (screen?.get("height") as? JsonPrimitive)?.intOrNull ?: 0
            val matches = content["matches"] as? JsonArray ?: return emptyList()
            val out = mutableListOf<FlowHit>()
            var dropped = 0
            matches.forEach { element ->
                val obj = element as? JsonObject ?: return@forEach
                val ref = ((obj["actionRef"] ?: obj["ref"]) as? JsonPrimitive)
                    ?.takeIf { it.isString }?.content
                val name = ((obj["name"] ?: obj["text"]) as? JsonPrimitive)?.contentOrNull.orEmpty()
                val bounds = (obj["bounds"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
                    ?: emptyList()
                if (ref == null && bounds.size < 4) return@forEach
                val hasBox = bounds.size >= 4 && bounds[2] > bounds[0] && bounds[3] > bounds[1]
                if (!hasBox) {
                    // 无盒：只有 ref 能救它。
                    if (ref == null) return@forEach
                    out += FlowHit(
                        name = name,
                        ref = ref,
                        snapshotId = snapshotId,
                        bounds = bounds,
                        center = -1 to -1,
                    )
                    return@forEach
                }
                val cx = (bounds[0] + bounds[2]) / 2
                val cy = (bounds[1] + bounds[3]) / 2
                val center = if (pixelBounds && sw > 0 && sh > 0) (cx * 1_000 / sw) to (cy * 1_000 / sh) else cx to cy
                val tall = bounds[3] - bounds[1] >= 8
                // 屏底 1.5% 是手势条，正常控件不会长在那儿；命中中心掉进这里说明节点被
                // 钳到了屏边（元素其实在屏外/还没布局），点下去等于点手势条。
                val inside = center.first in 1..999 && center.second in 1..995
                if (!tall || !inside) {
                    dropped++
                    return@forEach
                }
                out += FlowHit(
                    name = name,
                    ref = ref,
                    snapshotId = if (ref != null) snapshotId else null,
                    bounds = bounds,
                    center = center,
                )
            }
            if (dropped > 0) notes += "a11y:$dropped misplaced($query)"
            return out
        }

        /** 普通端口失败可降级。即使端口取消后仍给出回执，也要在下一次读屏或动作前退出。 */
        private suspend inline fun <T> attempt(block: () -> T): T? {
            val context = currentCoroutineContext()
            context.ensureActive()
            val result = screenAttempt(block)
            context.ensureActive()
            return result
        }

        private suspend fun call(tool: String, args: String): JsonObject? {
            val result = attempt {
                sub.run(Part.ToolCall("${ctx.callId}.flow${n++}", tool, args))
            } ?: return null
            val content = result.content
            if (content["ok"] != JsonPrimitive(true)) return null
            return content
        }
    }
}

/**
 * 跳转确认框上「取消」那一侧的词。
 *
 * 顺序是从最安全到最将就：`取消` 什么也不做，`仅此一次`/`以后再说` 只是把授权推迟。
 * [ACCEPT_TEXTS] 只用来判断框在不在，落指只按取消侧的词表挑选。
 */
private val DISMISS_TEXTS = listOf("取消", "不允许", "拒绝", "禁止", "暂不允许", "暂不", "仅此一次", "以后再说")

/** 确认框上「放行」那一侧的词。只用来看「框在不在」，不点。 */
private val ACCEPT_TEXTS = listOf("打开", "确定", "允许", "继续")

/** 激励广告结账的那条接口，路径片段匹配。 */
private const val FINISH_WATCH = "video/adv/finishWatch"

/**
 * 脚本读屏一律带上 OCR（`phone_observe` 的 `text`）。
 *
 * 起点福利中心是 H5：按钮在无障碍树里只有名字、`bounds` 全是 `[0,0,0,0]`，
 * 一个都点不了（2026-12-11 实测：8 个「去完成」全零盒子，`phone_query` 的 `total` 是 8）。
 * 而 `observe` 默认「树看着够用就不读字」，这一页有 65 个有盒子的文字节点，永远判够用，
 * 于是文字层一直是空的——脚本查「去完成」查了个寂寞。
 */
private const val TEXT_ONLY = "{\"text\":true}"

private fun exactTextHits(lines: List<FlowHit>, keys: List<String>): List<FlowHit> =
    lines.filter { line -> keys.any { line.name.trim().equals(it.trim(), ignoreCase = true) } }

/**
 * 屏上文字（OCR 整行）怎么对上选择器的词表。
 *
 * OCR 给的是整行：「激励任务 去完成」合成一行，「完成3个广告任务得奖励」11 个字一整条。
 * 所以整串相等很少成立，规则是：
 * 1. **整行恰好等于某个词** → 只留这些（「去完成」精确命中时不该再带回别的行）；
 * 2. 一两个字的词不做包含兜底（「我」会命中整段书评，「福利」命中「领福利」）；
 * 3. 包含兜底要求**整行长度 ≤ 词长×2+1**——超出这条就是「一句话」，不是按钮：
 *    「听一分钟就知道了」（8 字）不该被 3 字的「知道了」抓走；
 *    查锚点时跳过长度闸，允许在长标题里用「广告任务」定位。
 *
 * 抽出来是为了能被单测钉住：它是纯函数，跑真机的条件（整行多长、词多长）在测试里能复现。
 */
internal fun textLineHits(
    lines: List<FlowHit>,
    keys: List<String>,
    /** false = 这次是查锚点/区块标题，跳过长度闸（标题比词长得多是常态，不是误命中）。 */
    lengthGate: Boolean = true,
): List<FlowHit> {
    if (keys.isEmpty()) return lines
    val exact = exactTextHits(lines, keys)
    if (exact.isNotEmpty()) return exact
    if (keys.all { it.trim().length < 3 }) return emptyList()
    return lines.filter { line ->
        keys.any { k ->
            val w = k.trim()
            line.name.contains(w, ignoreCase = true) &&
                (!lengthGate || line.name.trim().length <= w.length * 2 + 1)
        }
    }
}
