package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.tool.ActionPass
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.tool.SubActions
import com.wangzan101.mika.core.tool.ToolExecution
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * 「连看看广告任务」的走法。
 *
 * 子动作用假的：`phone_query` 按屏上有没有对应文字回答，`phone_tap` 记下点了什么，
 * `phone_diagnose` 报告前台 App，`phone_back` 记一下。时间用的是测试调度器，`delay` 不真等，
 * 所以整条链路（含 15 秒正片、15 秒浏览）几毫秒就跑完。
 */
class PhoneWatchRewardVideosTest {

    private companion object {
        /** 广告跳出去之前待着的那个 App：这里拿起点读书当例子。 */
        const val HOST = "com.qidian.QDReader"
    }

    private fun match(label: String, clickableRef: String?, bounds: List<Int>? = listOf(10, 20, 110, 60)) =
        buildJsonObject {
            clickableRef?.let { put("actionRef", it); put("ref", it) }
            put("name", label)
            bounds?.let { put("bounds", JsonArray(it.map(::JsonPrimitive))) }
        }

    private fun reply(matches: List<JsonObject>) = ToolExecution(buildJsonObject {
        put("ok", true)
        put("snapshotId", "p1")
        put("total", matches.size)
        put("matches", JsonArray(matches))
    })

    /** 从参数里取查的文字。 */
    private fun text(argsJson: String): String =
        Json.parseToJsonElement(argsJson).jsonObject["text"]!!.jsonPrimitive.content

    @Test
    fun watchesTheAdThenClosesIt() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val taps = mutableListOf<String>()
        // 0 = 福利页（任务入口在）；1 = 广告盖上来（入口看不见了）；2 = 关掉之后回到福利页
        var phase = 0
        var app = HOST
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> when (text(call.argsJson)) {
                    "惊喜礼包" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("惊喜礼包", null)))
                    else -> reply(emptyList())
                }
                "phone_tap", "phone_gesture" -> {
                    taps += call.argsJson
                    // 点任务格用的是位置（网页里的文字没有可点编号）
                    if (call.argsJson.contains("[60,40]")) phase = 1
                    // 点 CTA 之后人到了别的 App
                    if (call.argsJson.contains("[500,731]")) app = "com.tencent.mm"
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                // 任务格在 WebView 里没有可点编号，只有 OCR 的一行字
                "phone_observe" -> ToolExecution(buildJsonObject {
                    put("ok", true)
                    put("visibleText", JsonArray(listOf(buildJsonObject {
                        put("text", "惊喜礼包")
                        put("center", JsonArray(listOf(JsonPrimitive(60), JsonPrimitive(40))))
                    })))
                })
                "phone_diagnose" -> ToolExecution(buildJsonObject { put("ok", true); put("currentApp", app) })
                "phone_back" -> {
                    app = HOST
                    phase = 2
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        val r = dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos", """{"taskText":"惊喜礼包","rounds":1}"""),
            ActionPass(),
            sub = fake,
        )

        assertEquals("round_limit", r.content["stopped"]!!.jsonPrimitive.content)
        assertEquals(1, r.content["watched"]!!.jsonPrimitive.int)
        // 任务格、CTA：一下按位置，一下按 CTA 位置；回来之后网页上的入口已经在了，不用再点 ✕
        assertEquals(2, r.content["taps"]!!.jsonPrimitive.int)
        assertTrue(taps[0].contains("\"paths\""))
        assertTrue(taps[1].contains("[500,731]"))
        assertEquals(HOST, app)
    }

    /**
     * 素材播完自己结算（左上角从「观看 N 秒后即可获得奖励」变成「恭喜获得奖励」）时，CTA 一下都不该点：
     * 点下去就是把微信或应用商店叫起来，屏幕被顶走、广告退到后台，还得靠遮罩和拦截兜。
     * 2026-12-01 真机上两支广告（众安、腾讯视频）都是不点也照样发奖。
     */
    @Test
    fun closesTheAdWithoutTappingTheCtaWhenTheRewardIsAlreadyIn() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val taps = mutableListOf<String>()
        var phase = 0
        val app = HOST
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> when (text(call.argsJson)) {
                    "惊喜礼包" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("惊喜礼包", null)))
                    else -> reply(emptyList())
                }
                "phone_tap", "phone_gesture" -> {
                    taps += call.argsJson
                    // 点任务格 → 广告盖上来；其余的点都是关广告，关完网页又在了
                    if (call.argsJson.contains("[60,40]")) phase = 1 else phase = 2
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                "phone_observe" -> ToolExecution(buildJsonObject {
                    put("ok", true)
                    put("visibleText", JsonArray(listOf(buildJsonObject {
                        put("text", if (phase == 1) "恭喜获得奖励" else "惊喜礼包")
                        put("center", JsonArray(listOf(JsonPrimitive(60), JsonPrimitive(40))))
                    })))
                })
                "phone_diagnose" -> ToolExecution(buildJsonObject { put("ok", true); put("currentApp", app) })
                "phone_back" -> {
                    phase = 2
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        val r = dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos", """{"taskText":"惊喜礼包","rounds":1}"""),
            ActionPass(),
            sub = fake,
        )

        assertEquals(1, r.content["watched"]!!.jsonPrimitive.int)
        // CTA 的兜底坐标一次都没试过——这是这条用例真正要守住的东西
        assertTrue(taps.none { it.contains("[500,731]") })
        val rounds = r.content["rounds"]!!.jsonArray
        assertTrue(rounds.any { it.jsonObject["do"]?.jsonPrimitive?.content == "reward" })
        assertTrue(rounds.none { it.jsonObject["do"]?.jsonPrimitive?.content == "cta" })
    }

    @Test
    fun cancelsTheJumpPromptInsteadOfOpeningTheOtherApp() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val taps = mutableListOf<String>()
        var phase = 0
        // 确认框本身也被当成「前台换了 App」：广告那边已经记上跳转了
        var app = HOST
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> when (text(call.argsJson)) {
                    "惊喜礼包" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("惊喜礼包", "@e1")))
                    // 「即将打开微信」那种确认框：取消和打开同时在
                    "取消" -> reply(listOf(match("取消", "@cancel")))
                    "打开" -> reply(listOf(match("打开", "@open")))
                    else -> reply(emptyList())
                }
                "phone_tap", "phone_gesture" -> {
                    taps += call.argsJson
                    if (call.argsJson.contains("@e1")) phase = 1
                    if (call.argsJson.contains("[500,731]")) app = "com.hihonor.intentresolver"
                    if (call.argsJson.contains("@cancel")) { app = HOST; phase = 2 }
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                "phone_diagnose" -> ToolExecution(buildJsonObject { put("ok", true); put("currentApp", app) })
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        val r = dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos", """{"taskText":"惊喜礼包","rounds":1}"""),
            ActionPass(),
            sub = fake,
        )

        assertEquals(1, r.content["watched"]!!.jsonPrimitive.int)
        // 停在确认框上等够时间，然后按的是「取消」，全程没按「打开」，也没按返回
        assertTrue(taps.any { it.contains("\"ref\":\"@cancel\"") })
        assertTrue(taps.none { it.contains("@open") })
        val rounds = r.content["rounds"]!!.jsonArray.map { it.jsonObject["do"]!!.jsonPrimitive.content }
        assertTrue(rounds.contains("dialog"))
        assertTrue(rounds.contains("dismiss"))
    }

    /**
     * 确认框不换前台 App 的那种：有的系统上「即将打开微信」是画在起点自己窗口里的，
     * `currentApp` 一直报起点，屏上已经不是福利页了。
     *
     * 按前台判断会漏掉这一次跳转，接着去关广告，结果弹出「现在退出就没有奖励哦」。
     * 所以认框要早于认前台：这个用例里前台从头到尾没变，也要走 dialog 那条路。
     */
    @Test
    fun keepsTheUserInsideWhenTheConfirmDialogDoesNotChangeTheForeground() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val taps = mutableListOf<String>()
        var phase = 0
        var dialogUp = false
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> when (text(call.argsJson)) {
                    "惊喜礼包" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("惊喜礼包", "@e1")))
                    "取消" -> if (dialogUp) reply(listOf(match("取消", "@cancel"))) else reply(emptyList())
                    "打开" -> if (dialogUp) reply(listOf(match("打开", "@open"))) else reply(emptyList())
                    else -> reply(emptyList())
                }
                "phone_tap", "phone_gesture" -> {
                    taps += call.argsJson
                    when {
                        call.argsJson.contains("[500,731]") -> dialogUp = true
                        call.argsJson.contains("@cancel") -> { dialogUp = false; phase = 2 }
                        call.argsJson.contains("@e1") -> phase = 1
                    }
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                "phone_diagnose" -> ToolExecution(buildJsonObject { put("ok", true); put("currentApp", HOST) })
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        val r = dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos", """{"taskText":"惊喜礼包","rounds":1}"""),
            ActionPass(),
            sub = fake,
        )

        assertEquals("round_limit", r.content["stopped"]!!.jsonPrimitive.content)
        assertEquals(1, r.content["watched"]!!.jsonPrimitive.int)
        assertTrue(taps.any { it.contains("\"ref\":\"@cancel\"") })
        assertTrue(taps.none { it.contains("@open") })
        val rounds = r.content["rounds"]!!.jsonArray.map { it.jsonObject["do"]!!.jsonPrimitive.content }
        assertTrue(rounds.contains("dialog"))
        assertTrue(rounds.contains("dismiss"))
        assertTrue(!rounds.contains("back"))
    }

    /**
     * 广告里的权限授权弹窗（「允许 / 拒绝」那种）：按「拒绝」，不按「允许」。
     * 广告没有理由要到通知、位置、剪贴板这类权限。
     */
    @Test
    fun refusesPermissionDialogInsteadOfGrantingIt() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val taps = mutableListOf<String>()
        var phase = 0
        var dialogUp = false
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> when (text(call.argsJson)) {
                    "惊喜礼包" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("惊喜礼包", "@e1")))
                    "拒绝" -> if (dialogUp) reply(listOf(match("拒绝", "@deny"))) else reply(emptyList())
                    "允许" -> if (dialogUp) reply(listOf(match("允许", "@allow"))) else reply(emptyList())
                    else -> reply(emptyList())
                }
                "phone_tap", "phone_gesture" -> {
                    taps += call.argsJson
                    when {
                        call.argsJson.contains("[500,731]") -> dialogUp = true
                        call.argsJson.contains("@deny") -> { dialogUp = false; phase = 2 }
                        call.argsJson.contains("@e1") -> phase = 1
                    }
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                "phone_diagnose" -> ToolExecution(buildJsonObject { put("ok", true); put("currentApp", HOST) })
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        val r = dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos", """{"taskText":"惊喜礼包","rounds":1}"""),
            ActionPass(),
            sub = fake,
        )

        assertEquals(1, r.content["watched"]!!.jsonPrimitive.int)
        assertTrue(taps.any { it.contains("\"ref\":\"@deny\"") })
        assertTrue(taps.none { it.contains("@allow") })
    }

    /**
     * 真机上踩到的那个坑：屏上的「已领取」被「领取」这个候选词模糊命中，
     * 于是每一轮都去点灰按钮，`claimed` 涨到 3、广告一次都没播。
     *
     * 这里让「领取」只命中一个 `已领取`：工具必须放过它，转去找任务格。
     */
    @Test
    fun doesNotTapAnAlreadyClaimedButton() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val taps = mutableListOf<String>()
        var phase = 0
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> when (text(call.argsJson)) {
                    "领取" -> reply(listOf(match("已领取", "@gray")))
                    "惊喜礼包" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("惊喜礼包", "@e1")))
                    else -> reply(emptyList())
                }
                "phone_tap", "phone_gesture" -> {
                    taps += call.argsJson
                    when {
                        call.argsJson.contains("[500,731]") -> phase = 2
                        call.argsJson.contains("@e1") -> phase = 1
                    }
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                "phone_diagnose" -> ToolExecution(buildJsonObject { put("ok", true); put("currentApp", HOST) })
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        val r = dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos", """{"taskText":"惊喜礼包","rounds":1}"""),
            ActionPass(),
            sub = fake,
        )

        // 灰按钮一下都没碰，广告照常走完
        assertTrue(taps.none { it.contains("@gray") })
        assertEquals(0, r.content["claimed"]!!.jsonPrimitive.int)
        assertEquals(1, r.content["watched"]!!.jsonPrimitive.int)
    }

    /**
     * 真机上第二个坑：阶梯上那行「惊喜礼包」是标签，点下去页面不动，广告一次都不出来。
     * 能叫出广告的是旁边的「去完成」。标签点不出广告时要退到它，而不是直接报 `ad_not_shown`。
     */
    @Test
    fun fallsBackToTheGoButtonWhenTheLabelDoesNothing() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val taps = mutableListOf<String>()
        var phase = 0
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> when (text(call.argsJson)) {
                    "惊喜礼包" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("惊喜礼包", "@label")))
                    "去完成" -> reply(listOf(match("去完成", "@go")))
                    else -> reply(emptyList())
                }
                "phone_tap", "phone_gesture" -> {
                    taps += call.argsJson
                    when {
                        // 标签点了什么也没发生，phase 不动
                        call.argsJson.contains("@label") -> Unit
                        call.argsJson.contains("@go") -> phase = 1
                        call.argsJson.contains("[500,731]") -> phase = 2
                    }
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                "phone_diagnose" -> ToolExecution(buildJsonObject { put("ok", true); put("currentApp", HOST) })
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        val r = dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos", """{"taskText":"惊喜礼包","rounds":1}"""),
            ActionPass(),
            sub = fake,
        )

        assertEquals("round_limit", r.content["stopped"]!!.jsonPrimitive.content)
        assertEquals(1, r.content["watched"]!!.jsonPrimitive.int)
        assertTrue(taps.any { it.contains("@go") })
        val rounds = r.content["rounds"]!!.jsonArray.map { it.jsonObject["do"]!!.jsonPrimitive.content }
        assertTrue(rounds.contains("entry"))
    }

    /**
     * CTA 位置按屏上的字找，不按写死的坐标：同一批素材里「查看商品」在屏中部（y≈32%），
     * 「去微信看看」在底部（y≈82%）。真机上写死 (500,800) 换算成像素落在广告底部空白，
     * 三次都没点中，最后弹了「现在退出就没有奖励哦」。
     */
    @Test
    fun tapsTheCtaWhereTheTextActuallyIs() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val taps = mutableListOf<String>()
        var phase = 0
        var app = HOST
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> when (text(call.argsJson)) {
                    "惊喜礼包" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("惊喜礼包", "@e1")))
                    else -> reply(emptyList())
                }
                // 广告页无障碍树是空的，只有 OCR 读出来的字；center 本身就是千分比
                "phone_observe" -> ToolExecution(buildJsonObject {
                    put("ok", true)
                    put("visibleText", JsonArray(listOf(buildJsonObject {
                        put("text", "查看商品")
                        put("center", JsonArray(listOf(JsonPrimitive(497), JsonPrimitive(876))))
                    })))
                })
                "phone_tap", "phone_gesture" -> {
                    taps += call.argsJson
                    when {
                        call.argsJson.contains("@e1") -> phase = 1
                        call.argsJson.contains("[497,876]") -> { app = "com.tencent.mm"; phase = 2 }
                    }
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                "phone_diagnose" -> ToolExecution(buildJsonObject { put("ok", true); put("currentApp", app) })
                "phone_back" -> { app = HOST; ToolExecution(buildJsonObject { put("ok", true) }) }
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        val r = dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos", """{"taskText":"惊喜礼包","rounds":1}"""),
            ActionPass(),
            sub = fake,
        )

        assertTrue(taps.any { it.contains("[497,876]") })
        assertEquals(1, r.content["watched"]!!.jsonPrimitive.int)
    }

    /**
     * 广告刚盖上来，素材还在淡入，第一次读屏一个 CTA 字都读不到。
     *
     * 2026-11 真机上有一整支就是这么废掉的：读到 null → 五个兜底坐标挨个落空 →
     * 关了三次 ✕ → 弹「现在退出就没有奖励哦」→ 白跑。可等到挽留页弹出来那会儿，
     * 同一屏又能读到「去微信看看」，说明字一直都在，只是头一次读早了。
     */
    @Test
    fun rereadsTheAdWhenTheCtaTextIsNotThereYet() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val taps = mutableListOf<String>()
        var phase = 0
        var app = HOST
        var reads = 0
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> when (text(call.argsJson)) {
                    "去完成" -> reply(listOf(match("去完成", "@go")))
                    "惊喜礼包" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("惊喜礼包", "@e1")))
                    "激励任务" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("激励任务", "@title")))
                    else -> reply(emptyList())
                }
                "phone_observe" -> {
                    reads++
                    ToolExecution(buildJsonObject {
                        put("ok", true)
                        // 第一眼什么都没有：素材还在淡入
                        if (reads == 1) {
                            put("visibleText", JsonArray(emptyList()))
                        } else {
                            put("visibleText", JsonArray(listOf(
                                buildJsonObject { put("text", "去微信立即玩小游戏"); put("center", JsonArray(listOf(JsonPrimitive(500), JsonPrimitive(680)))) },
                            )))
                        }
                    })
                }
                "phone_tap", "phone_gesture" -> {
                    taps += call.argsJson
                    when {
                        call.argsJson.contains("@go") -> phase = 1
                        call.argsJson.contains("[500,680]") -> { app = "com.tencent.mm"; phase = 2 }
                    }
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                "phone_diagnose" -> ToolExecution(buildJsonObject { put("ok", true); put("currentApp", app) })
                "phone_back" -> { app = HOST; ToolExecution(buildJsonObject { put("ok", true) }) }
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        val r = dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos", """{"taskText":"惊喜礼包","rounds":1}"""),
            ActionPass(),
            sub = fake,
        )

        assertTrue("读不到 CTA 得再读一次", reads >= 2)
        assertTrue("重读之后按字点", taps.any { it.contains("[500,680]") })
        assertTrue("重读读到了就别去戳兜底坐标", taps.none { it.contains("[500,731]") })
        assertEquals(1, r.content["watched"]!!.jsonPrimitive.int)
    }

    /**
     * 挽留弹窗盖上来时，别去点落地页底部那个「去微信看看」。
     *
     * 2026-11 真机凑到的这一屏：弹窗里「点击去浏览」在 y≈611，落地页底部还有个
     * 「去微信看看」在 y≈876——它被遮罩挡着，点上去一点反应都没有。`pickCta` 原来
     * 按 `CTA_TEXTS` 的书写顺序认，先命中「去微信看看」，整支广告就这么空转掉了。
     */
    @Test
    fun tapsTheBrowseButtonInsideTheRetentionSheet() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val taps = mutableListOf<String>()
        var phase = 0
        var app = HOST
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> when (text(call.argsJson)) {
                    "去完成" -> reply(listOf(match("去完成", "@go")))
                    "惊喜礼包" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("惊喜礼包", "@e1")))
                    "激励任务" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("激励任务", "@title")))
                    else -> reply(emptyList())
                }
                "phone_observe" -> ToolExecution(buildJsonObject {
                    put("ok", true)
                    put("visibleText", JsonArray(listOf(
                        buildJsonObject { put("text", "现在退出"); put("center", JsonArray(listOf(JsonPrimitive(281), JsonPrimitive(375)))) },
                        buildJsonObject { put("text", "就没有奖励哦"); put("center", JsonArray(listOf(JsonPrimitive(329), JsonPrimitive(403)))) },
                        buildJsonObject { put("text", "点击广告浏览 0秒"); put("center", JsonArray(listOf(JsonPrimitive(498), JsonPrimitive(497)))) },
                        buildJsonObject { put("text", "点击去浏览"); put("center", JsonArray(listOf(JsonPrimitive(499), JsonPrimitive(611)))) },
                        buildJsonObject { put("text", "放弃奖励"); put("center", JsonArray(listOf(JsonPrimitive(497), JsonPrimitive(681)))) },
                        // 落地页底部那个同名按钮：在遮罩下面，点了不会有事发生
                        buildJsonObject { put("text", "去微信看看"); put("center", JsonArray(listOf(JsonPrimitive(498), JsonPrimitive(876)))) },
                    )))
                })
                "phone_tap", "phone_gesture" -> {
                    taps += call.argsJson
                    when {
                        call.argsJson.contains("@go") -> phase = 1
                        call.argsJson.contains("[499,611]") -> { app = "com.tencent.mm"; phase = 2 }
                    }
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                "phone_diagnose" -> ToolExecution(buildJsonObject { put("ok", true); put("currentApp", app) })
                "phone_back" -> { app = HOST; ToolExecution(buildJsonObject { put("ok", true) }) }
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        val r = dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos", """{"taskText":"惊喜礼包","rounds":1}"""),
            ActionPass(),
            sub = fake,
        )

        assertTrue("弹窗里那个「点击去浏览」才是能点的", taps.any { it.contains("[499,611]") })
        assertTrue("别去点被遮罩盖住的落地页按钮", taps.none { it.contains("[498,876]") })
        assertEquals(1, r.content["watched"]!!.jsonPrimitive.int)
    }

    /**
     * 三次重读都读不到 CTA 时，兜底坐标只戳实测过的两个。
     *
     * 690 / 770 / 800 是早期按「卡片大概在底部」猜的，从没有一次真机命中；
     * 2026-11 有两支广告在那三个位置上白戳了 7 秒多，一次没中。
     */
    @Test
    fun tapsOnlyTheMeasuredPointsWhenTheCtaStaysUnreadable() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val taps = mutableListOf<String>()
        var phase = 0
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> when (text(call.argsJson)) {
                    "去完成" -> reply(listOf(match("去完成", "@go")))
                    "惊喜礼包" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("惊喜礼包", "@e1")))
                    "激励任务" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("激励任务", "@title")))
                    else -> reply(emptyList())
                }
                // 广告页整屏一个字都读不出来，重读多少次都一样
                "phone_observe" -> ToolExecution(buildJsonObject {
                    put("ok", true)
                    put("visibleText", JsonArray(emptyList()))
                })
                "phone_tap", "phone_gesture" -> {
                    taps += call.argsJson
                    if (call.argsJson.contains("@go")) phase = 1
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                "phone_diagnose" -> ToolExecution(buildJsonObject { put("ok", true); put("currentApp", HOST) })
                "phone_back" -> ToolExecution(buildJsonObject { put("ok", true) })
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos", """{"taskText":"惊喜礼包","rounds":1}"""),
            ActionPass(),
            sub = fake,
        )

        // 关闭按钮的候选都在右上角（920 一带），按 [500, 前缀就能把 CTA 那几下单独拎出来
        val ctaTaps = taps.filter { it.contains("[500,") }
        assertEquals("读不到字时就戳实测过的两个位置", 2, ctaTaps.size)
        assertTrue(ctaTaps[0].contains("[500,731]"))
        assertTrue(ctaTaps[1].contains("[500,706]"))
    }

    @Test
    fun stopsWhenTheAdNeverShowsUp() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        var taps = 0
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> if (text(call.argsJson) == "惊喜礼包") reply(listOf(match("惊喜礼包", "@e1"))) else reply(emptyList())
                "phone_tap", "phone_gesture" -> { taps++; ToolExecution(buildJsonObject { put("ok", true) }) }
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        val r = dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos", """{"taskText":"惊喜礼包","rounds":3}"""),
            ActionPass(),
            sub = fake,
        )

        assertEquals("ad_not_shown", r.content["stopped"]!!.jsonPrimitive.content)
        assertEquals(0, r.content["watched"]!!.jsonPrimitive.int)
        // 只点了任务格那一下，没在空屏上乱点
        assertEquals(1, taps)
    }

    @Test
    fun stopsWhenTheTaskEntryIsNotThere() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val fake = SubActions { call ->
            if (call.name == "phone_query") reply(emptyList()) else ToolExecution(buildJsonObject { put("ok", false) })
        }

        val r = dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos", """{"taskText":"不存在的任务","rounds":2}"""),
            ActionPass(),
            sub = fake,
        )

        assertEquals("task_not_found", r.content["stopped"]!!.jsonPrimitive.content)
        assertEquals(0, r.content["taps"]!!.jsonPrimitive.int)
    }

    @Test
    fun claimsOnlyWithoutATaskText() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        // 只有一个奖可领；领掉之后就没有了
        var claimable = true
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> if (text(call.argsJson) == "领取" && claimable) reply(listOf(match("领取", "@e9"))) else reply(emptyList())
                "phone_tap", "phone_gesture" -> { claimable = false; ToolExecution(buildJsonObject { put("ok", true) }) }
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        val r = dispatcher.execute(Part.ToolCall("c1", "phone_watch_reward_videos", "{}"), ActionPass(), sub = fake)

        assertEquals(1, r.content["claimed"]!!.jsonPrimitive.int)
        assertEquals(0, r.content["watched"]!!.jsonPrimitive.int)
        // 领完一轮后没有任务入口可点
        assertEquals("nothing_to_watch", r.content["stopped"]!!.jsonPrimitive.content)
    }

    /**
     * 2026-11 的微信小游戏素材：CTA 是「去微信立即玩小游戏」，旧词表一个都不含，
     * 固定坐标又落在卡片下面的空白里。按文字取「最靠下的那一行」才点得到。
     */
    @Test
    fun tapsTheWechatMiniGameCtaByItsText() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val taps = mutableListOf<String>()
        var phase = 0
        var app = HOST
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> when (text(call.argsJson)) {
                    "去完成" -> reply(listOf(match("去完成", "@go")))
                    "惊喜礼包" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("惊喜礼包", "@e1")))
                    "激励任务" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("激励任务", "@title")))
                    else -> reply(emptyList())
                }
                "phone_observe" -> ToolExecution(buildJsonObject {
                    put("ok", true)
                    put("visibleText", JsonArray(listOf(
                        buildJsonObject { put("text", "开玩 15秒 小游戏"); put("center", JsonArray(listOf(JsonPrimitive(500), JsonPrimitive(250)))) },
                        buildJsonObject { put("text", "灵画师游戏软件"); put("center", JsonArray(listOf(JsonPrimitive(500), JsonPrimitive(400)))) },
                        buildJsonObject { put("text", "去微信立即玩小游戏"); put("center", JsonArray(listOf(JsonPrimitive(500), JsonPrimitive(706)))) },
                    )))
                })
                "phone_tap", "phone_gesture" -> {
                    taps += call.argsJson
                    when {
                        call.argsJson.contains("@go") -> phase = 1
                        // 第一下按文字中心点下去就进了微信：后面的兜底坐标一下都不该再试
                        call.argsJson.contains("[500,706]") -> { app = "com.tencent.mm"; phase = 2 }
                    }
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                "phone_diagnose" -> ToolExecution(buildJsonObject { put("ok", true); put("currentApp", app) })
                "phone_back" -> { app = HOST; ToolExecution(buildJsonObject { put("ok", true) }) }
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        val r = dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos", """{"taskText":"惊喜礼包","rounds":1}"""),
            ActionPass(),
            sub = fake,
        )

        assertTrue(taps.any { it.contains("[500,706]") })
        assertTrue("文字点就已经跳出去了，不该再按兜底坐标戳", taps.none { it.contains("[500,731]") })
        assertEquals(1, r.content["watched"]!!.jsonPrimitive.int)
    }

    /**
     * OCR 读出来的文字中心不一定是按钮热区。
     *
     * 2026-11 的学而思素材就是这样：屏上明明读得到「去微信立即玩小游戏」，按它的中心点下去
     * 既不弹跳转框、前台也没换，连着两轮白跑——文字框比真正能点的那块高了六七十像素。
     * 以前这里二选一（有字就不试兜底坐标），等于把整张表废掉；现在文字点只算第一下。
     */
    @Test
    fun fallsBackToTheTapGridWhenTheTextCenterMisses() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val taps = mutableListOf<String>()
        var phase = 0
        var app = HOST
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> when (text(call.argsJson)) {
                    "去完成" -> reply(listOf(match("去完成", "@go")))
                    "惊喜礼包" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("惊喜礼包", "@e1")))
                    "激励任务" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("激励任务", "@title")))
                    else -> reply(emptyList())
                }
                "phone_observe" -> ToolExecution(buildJsonObject {
                    put("ok", true)
                    put("visibleText", JsonArray(listOf(
                        buildJsonObject { put("text", "开玩 15秒 小游戏"); put("center", JsonArray(listOf(JsonPrimitive(500), JsonPrimitive(250)))) },
                        // 文字框中心偏上，真正能点的那块在 731
                        buildJsonObject { put("text", "去微信立即玩小游戏"); put("center", JsonArray(listOf(JsonPrimitive(500), JsonPrimitive(660)))) },
                    )))
                })
                "phone_tap", "phone_gesture" -> {
                    taps += call.argsJson
                    when {
                        call.argsJson.contains("@go") -> phase = 1
                        call.argsJson.contains("[500,731]") -> { app = "com.tencent.mm"; phase = 2 }
                    }
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                "phone_diagnose" -> ToolExecution(buildJsonObject { put("ok", true); put("currentApp", app) })
                "phone_back" -> { app = HOST; ToolExecution(buildJsonObject { put("ok", true) }) }
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        val r = dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos", """{"taskText":"惊喜礼包","rounds":1}"""),
            ActionPass(),
            sub = fake,
        )

        assertTrue("先按文字中心点一下", taps.any { it.contains("[500,660]") })
        assertTrue("文字点没中，得接着按 731 戳", taps.any { it.contains("[500,731]") })
        assertEquals(1, r.content["watched"]!!.jsonPrimitive.int)
    }

    /**
     * 广告页一个字都读不出来时，靠右上角候选位置关：这批素材的 ✕ 在 (920,82)，
     * 旧代码写死的 (923,115) 落在图标外沿，两下都点空。
     */
    @Test
    fun closesWithTheTopRightXWhenNothingIsReadable() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val taps = mutableListOf<String>()
        var phase = 0
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> when (text(call.argsJson)) {
                    "去完成" -> reply(listOf(match("去完成", "@go")))
                    "惊喜礼包" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("惊喜礼包", "@e1")))
                    "激励任务" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("激励任务", "@title")))
                    else -> reply(emptyList())
                }
                // 广告页读不出字
                "phone_observe" -> ToolExecution(buildJsonObject { put("ok", true); put("visibleText", JsonArray(emptyList())) })
                "phone_tap", "phone_gesture" -> {
                    taps += call.argsJson
                    when {
                        call.argsJson.contains("@go") -> phase = 1
                        call.argsJson.contains("[920,82]") -> phase = 2
                    }
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                "phone_diagnose" -> ToolExecution(buildJsonObject { put("ok", true); put("currentApp", HOST) })
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        val r = dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos", """{"taskText":"惊喜礼包","rounds":1}"""),
            ActionPass(),
            sub = fake,
        )

        assertTrue(taps.any { it.contains("[920,82]") })
        assertEquals(1, r.content["watched"]!!.jsonPrimitive.int)
    }

    /**
     * 页面上好几个「去完成」：要用「激励任务」这块的标题做锚点，点离它最近的那个，
     * 不能一路点「完成 3 个广告任务」或「做任务得白泽宇航员装扮」。
     */
    @Test
    fun picksTheGoButtonNextToTheIncentiveTitle() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val taps = mutableListOf<String>()
        var phase = 0
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> when (text(call.argsJson)) {
                    "去完成" -> reply(listOf(
                        match("去完成", "@go-far", listOf(900, 1850, 1150, 1930)),
                        match("去完成", "@go-incentive", listOf(900, 740, 1150, 820)),
                        match("去完成", "@go-middle", listOf(900, 1280, 1150, 1360)),
                    ))
                    "激励任务" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("激励任务", "@title", listOf(100, 690, 400, 770))))
                    "惊喜礼包" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("惊喜礼包", "@e1")))
                    else -> reply(emptyList())
                }
                "phone_observe" -> ToolExecution(buildJsonObject {
                    put("ok", true)
                    put("visibleText", JsonArray(listOf(buildJsonObject {
                        put("text", "去微信立即玩小游戏")
                        put("center", JsonArray(listOf(JsonPrimitive(500), JsonPrimitive(706))))
                    })))
                })
                "phone_tap", "phone_gesture" -> {
                    taps += call.argsJson
                    when {
                        call.argsJson.contains("@go-incentive") -> phase = 1
                        call.argsJson.contains("[500,706]") -> phase = 2
                    }
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                "phone_diagnose" -> ToolExecution(buildJsonObject { put("ok", true); put("currentApp", HOST) })
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        val r = dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos", """{"taskText":"惊喜礼包","rounds":1}"""),
            ActionPass(),
            sub = fake,
        )

        assertTrue(taps.any { it.contains("@go-incentive") })
        assertTrue(taps.none { it.contains("@go-far") || it.contains("@go-middle") })
        assertEquals(1, r.content["watched"]!!.jsonPrimitive.int)
    }

    /**
     * 真机上 `ad_timeout` 的直接原因：点了 CTA，可是既不弹「即将打开微信」这种确认框，
     * 前台也没换（落地页开在广告自己的 WebView 里）。旧代码认为「什么都没发生」，
     * 2.5 秒后就去点 ✕，广告判定「没浏览够 15 秒」，弹「现在退出就没有奖励哦」。
     *
     * 这条路必须照样把浏览时长耗满，哪怕屏幕上看不出任何变化。
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun waitsOutTheBrowseWindowWhenTheLandingPageStaysInsideTheAd() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val taps = mutableListOf<String>()
        var phase = 0
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> when (text(call.argsJson)) {
                    "惊喜礼包" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("惊喜礼包", "@e1")))
                    else -> reply(emptyList())
                }
                "phone_tap", "phone_gesture" -> {
                    taps += call.argsJson
                    when {
                        call.argsJson.contains("@e1") -> phase = 1
                        // 点了 CTA：广告里的落地页开了，但前台一直是起点
                        call.argsJson.contains("[500,731]") -> phase = 2
                    }
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                "phone_diagnose" -> ToolExecution(buildJsonObject { put("ok", true); put("currentApp", HOST) })
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        val r = dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos", """{"taskText":"惊喜礼包","rounds":1}"""),
            ActionPass(),
            sub = fake,
        )

        assertEquals("round_limit", r.content["stopped"]!!.jsonPrimitive.content)
        assertEquals(1, r.content["watched"]!!.jsonPrimitive.int)
        val rounds = r.content["rounds"]!!.jsonArray.map { it.jsonObject["do"]!!.jsonPrimitive.content }
        assertTrue(rounds.contains("browse"))
        // 正片约 15.6 秒 + 浏览约 15.6 秒；没等浏览那段总时长到不了 30 秒
        assertTrue("只等了 ${testScheduler.currentTime}ms，浏览时长没耗够", testScheduler.currentTime >= 30_000)
    }

    /**
     * 阶梯九格全领完之后，卡片右侧写的是「已领取」，而它下面还是并排着
     * 「完成 3 个广告任务」「完成 1 个广告任务」「做任务得白泽宇航员装扮」各自的「去完成」。
     *
     * 这些「去完成」离「激励任务」标题都差着好几百像素，不是这一块的入口。旧代码会把它们
     * 当成入口点下去，广告照播、奖励记在别的任务上，这一块永远判不出完成。
     */
    @Test
    fun stopsWhenTheIncentiveCardSaysAlreadyClaimed() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val taps = mutableListOf<String>()
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> when (text(call.argsJson)) {
                    // 灰按钮：查询词命中「领取」，但元素自己写的是「已领取」
                    "领取" -> reply(listOf(match("已领取", "@gray")))
                    "激励任务" -> reply(listOf(match("激励任务", "@title", listOf(100, 690, 400, 770))))
                    "去完成" -> reply(listOf(
                        match("去完成", "@go-3ads", listOf(900, 1280, 1150, 1360)),
                        match("去完成", "@go-1ad", listOf(900, 1720, 1150, 1800)),
                        match("去完成", "@go-dress", listOf(900, 2160, 1150, 2240)),
                    ))
                    "已领取" -> reply(listOf(match("已领取", "@claimed", listOf(900, 700, 1150, 780))))
                    "惊喜礼包" -> reply(listOf(match("惊喜礼包", "@label", listOf(200, 860, 400, 900))))
                    else -> reply(emptyList())
                }
                "phone_tap", "phone_gesture" -> {
                    taps += call.argsJson
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                "phone_diagnose" -> ToolExecution(buildJsonObject { put("ok", true); put("currentApp", HOST) })
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        val r = dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos", """{"taskText":"惊喜礼包","rounds":3}"""),
            ActionPass(),
            sub = fake,
        )

        assertEquals("done", r.content["stopped"]!!.jsonPrimitive.content)
        assertEquals(0, r.content["taps"]!!.jsonPrimitive.int)
        assertEquals(0, r.content["watched"]!!.jsonPrimitive.int)
        assertTrue(taps.none {
            it.contains("@gray") || it.contains("@label") ||
                it.contains("@go-3ads") || it.contains("@go-1ad") || it.contains("@go-dress")
        })
    }

    /**
     * 横版素材的 ✕ 不在 OCR 里，但在无障碍树里：优量汇给它的 content-desc 是「点击退出关闭视频」，
     * 还带 ref。2026-11 实测整屏只有这一个可点元素——按坐标猜只会在 2772×1272 上乱戳。
     */
    @Test
    fun closesTheAdByItsAccessibilityNameInsteadOfGuessing() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val taps = mutableListOf<String>()
        // 0 = 福利页，1 = 横版广告盖着，2 = 关掉之后回到福利页
        var phase = 0
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> when (text(call.argsJson)) {
                    "去完成" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("去完成", "@go")))
                    "激励任务" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("激励任务", "@title")))
                    "惊喜礼包" -> if (phase == 1) reply(emptyList()) else reply(listOf(match("惊喜礼包", "@e1")))
                    // ✕ 只有无障碍名字、没有文字：OCR 那一路永远查不到它
                    "退出关闭" -> if (phase == 1) {
                        reply(listOf(match("点击退出关闭视频", "@close", listOf(946, 143, 984, 226))))
                    } else reply(emptyList())
                    else -> reply(emptyList())
                }
                "phone_observe" -> ToolExecution(buildJsonObject {
                    put("ok", true)
                    put("viewport", buildJsonObject { put("width", 2772); put("height", 1272) })
                    put("visibleText", JsonArray(listOf(
                        buildJsonObject {
                            put("text", "开玩 15秒 小游戏")
                            put("center", JsonArray(listOf(JsonPrimitive(499), JsonPrimitive(217))))
                        },
                        buildJsonObject {
                            put("text", "去微信立即玩小游戏")
                            put("center", JsonArray(listOf(JsonPrimitive(499), JsonPrimitive(706))))
                        },
                    )))
                })
                "phone_tap", "phone_gesture" -> {
                    taps += call.argsJson
                    when {
                        call.argsJson.contains("@go") -> phase = 1
                        call.argsJson.contains("@close") -> phase = 2
                    }
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                "phone_diagnose" -> ToolExecution(buildJsonObject { put("ok", true); put("currentApp", HOST) })
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        val r = dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos", """{"taskText":"惊喜礼包","rounds":1}"""),
            ActionPass(),
            sub = fake,
        )

        assertTrue(taps.any { it.contains("@close") })
        // 一次坐标都没猜：名字查得到就不该走到候选点
        assertTrue(taps.none { it.contains("[920,82]") || it.contains("[978,30]") })
        assertEquals(1, r.content["watched"]!!.jsonPrimitive.int)
        assertEquals("round_limit", r.content["stopped"]!!.jsonPrimitive.content)
    }

    /**
     * 不传 `hold` 时按 14~16 摇：广告要的是停留 15 秒，点下去到落地有一两秒延迟，补这段就够；
     * 少于 14 可能被判没看完，多于 16 纯属白等。
     */
    @Test
    fun defaultHoldStaysBetween14And16() {
        val random = Random(7)
        val seen = mutableSetOf<Int>()
        repeat(500) {
            val seconds = defaultHoldSeconds(random)
            assertTrue("hold 秒数越界: $seconds", seconds in 14..16)
            seen += seconds
        }
        assertEquals(setOf(14, 15, 16), seen)
    }

    /**
     * 「激励任务」那张卡今天领满了，不代表并排的「完成 3 个广告任务得奖励」也做完了。
     *
     * 2026-11 真机上就是这么空跑一趟：工具一进来先认「已领取」，直接 break，watched 0、
     * rounds 空。指定任务名时得先按它自己的锚点找「去完成」，找不到才轮到收工判断。
     */
    @Test
    fun runsTheStandaloneTaskEvenWhenTheIncentiveCardIsClaimed() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val taps = mutableListOf<String>()
        // 0 = 福利页，1 = 广告盖着，2 = 退回来之后
        var phase = 0
        var app = HOST
        val fake = SubActions { call ->
            when (call.name) {
                "phone_query" -> when (text(call.argsJson)) {
                    "激励任务" -> if (phase == 1) reply(emptyList())
                        else reply(listOf(match("激励任务", "@title", listOf(100, 690, 400, 770))))
                    "已领取" -> reply(listOf(match("已领取", "@claimed", listOf(900, 690, 1150, 770))))
                    "完成3个广告任务得奖励" -> if (phase == 1) reply(emptyList()) else reply(listOf(
                        match("完成3个广告任务得奖励", "@t3", listOf(100, 1260, 760, 1340)),
                    ))
                    "去完成" -> if (phase == 1) reply(emptyList()) else reply(listOf(
                        match("去完成", "@go-3ads", listOf(900, 1260, 1150, 1340)),
                        match("去完成", "@go-1ad", listOf(900, 1720, 1150, 1800)),
                    ))
                    else -> reply(emptyList())
                }
                "phone_tap", "phone_gesture" -> {
                    taps += call.argsJson
                    if (call.argsJson.contains("@go-3ads")) phase = 1
                    if (call.argsJson.contains("[500,731]")) app = "com.tencent.mm"
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                "phone_observe" -> ToolExecution(buildJsonObject {
                    put("ok", true)
                    put("visibleText", JsonArray(listOf(buildJsonObject {
                        put("text", "广告")
                        put("center", JsonArray(listOf(JsonPrimitive(500), JsonPrimitive(180))))
                    })))
                })
                "phone_diagnose" -> ToolExecution(buildJsonObject { put("ok", true); put("currentApp", app) })
                "phone_back" -> {
                    app = HOST
                    phase = 2
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                else -> ToolExecution(buildJsonObject { put("ok", false) })
            }
        }

        val r = dispatcher.execute(
            Part.ToolCall("c1", "phone_watch_reward_videos",
                """{"taskText":"完成3个广告任务得奖励","rounds":1}"""),
            ActionPass(),
            sub = fake,
        )

        assertEquals(1, r.content["watched"]!!.jsonPrimitive.int)
        assertTrue("没点这条任务自己的入口", taps.any { it.contains("@go-3ads") })
        assertTrue("点到了别人的去完成", taps.none { it.contains("@go-1ad") })
    }
}
