package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.tool.SubActions
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.uistate.ScreenPort
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跑脚本时「读屏读到了半成品」不该变成「点了没反应」。
 *
 * H5 首进的那几帧，无障碍树已经能读到文字，节点坐标却还没布局完：起点福利中心的
 * 「去完成」拿到的是 `[…,…, …,998]`（中心被钳到屏幕底边）。这种命中要是照单全收，
 * `wait` 会立刻成立、`tap` 按 ref 点一个还没进可视区的元素，`phone_tap` 回 ok、
 * 屏幕一动不动——看起来像点击失灵，实际是读屏读早了。
 *
 * 这里钉住三条：贴底的丢掉、`[0,0,0,0]` 但有 ref 的留着（WebView 的常态）、
 * 被丢到一条不剩时返回 not_found 而不是硬点。
 */
class PhoneRunFlowHitTrustTest {

    /** 一个只放 `probe` 脚本的插件包目录；[steps] 是脚本正文。 */
    private fun pack(steps: String): File {
        val base = Files.createTempDirectory("flow-trust-").toFile()
        base.deleteOnExit()
        val dir = File(base, "capture_plugins/acme")
        dir.mkdirs()
        File(dir, "plugin.json").writeText(
            """{"id":"acme","apiVersion":1,"packages":["com.x"],
               "flows":[{"id":"probe","steps":$steps}]}"""
        )
        return File(base, "capture_plugins")
    }

    private fun screen(roots: File): ScreenPort = object : ScreenPort by FakeScreen() {
        override val flowPackRoots: List<File> get() = listOf(roots)
    }

    /** 一次 query 的返回：[matches] 是 phone_query 的 matches 数组原文。 */
    private fun query(matches: String) =
        """{"ok":true,"snapshotId":"s1","space":"norm","screen":{"width":1080,"height":2400},
           "matches":$matches}"""

    private suspend fun run(
        roots: File,
        queryJson: String,
        taps: MutableList<String>,
        gestures: MutableList<String>,
        ocrJson: String = """{"ok":true,"visibleText":[]}""",
    ): JsonObject {
        val dispatcher = toolDispatcher(screen(roots))
        dispatcher.ctx.sub = SubActions { call ->
            when (call.name) {
                "phone_query" -> ToolExecution(Json.parseToJsonElement(queryJson).jsonObject)
                "phone_observe" -> ToolExecution(Json.parseToJsonElement(ocrJson).jsonObject)
                "phone_tap" -> {
                    taps += call.argsJson
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                "phone_gesture" -> {
                    gestures += call.argsJson
                    ToolExecution(buildJsonObject { put("ok", true) })
                }
                else -> ToolExecution(buildJsonObject { put("ok", true) })
            }
        }
        return PhoneRunFlow.execute(
            Args(PhoneRunFlow.def, Json.parseToJsonElement("""{"flow":"probe"}""").jsonObject),
            dispatcher.ctx,
        ).content
    }

    @Test
    fun misplacedBoxIsNotTapped() = runTest {
        val roots = pack("""[{"op":"tap","query":{"text":"去完成"}}]""")
        val taps = mutableListOf<String>()
        val gestures = mutableListOf<String>()
        val out = run(
            roots,
            query("""[{"ref":"@b1","actionRef":"@b1","name":"去完成","bounds":[700,993,900,999],"clickable":true}]"""),
            taps,
            gestures,
        )

        assertFalse("贴底的命中不该被点", out["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("not_found:去完成", out["stopped"]!!.jsonPrimitive.content)
        assertTrue("一次都不该点：$taps", taps.isEmpty())
        assertTrue("也不该按坐标兜：$gestures", gestures.isEmpty())
        assertTrue(
            "日志里要能看出被挡了几条：${out["log"]}",
            out["log"].toString().contains("misplaced"),
        )
    }

    @Test
    fun refWithoutBoxIsStillTapped() = runTest {
        // WebView 的 H5 节点常态：四个 0，但 ref 有效，ACTION_CLICK 派的到 JS。
        val roots = pack("""[{"op":"tap","query":{"text":"去完成"}}]""")
        val taps = mutableListOf<String>()
        val gestures = mutableListOf<String>()
        val out = run(
            roots,
            query("""[{"ref":"@b2","actionRef":"@b2","name":"去完成","bounds":[0,0,0,0],"clickable":true}]"""),
            taps,
            gestures,
        )

        assertTrue("应当点通", out["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(1, taps.size)
        assertTrue(taps.single().contains("@b2"))
    }

    @Test
    fun properlyPlacedBoxIsTappedByRef() = runTest {
        val roots = pack("""[{"op":"tap","query":{"text":"去完成"}}]""")
        val taps = mutableListOf<String>()
        val gestures = mutableListOf<String>()
        val out = run(
            roots,
            query("""[{"ref":"@b3","actionRef":"@b3","name":"去完成","bounds":[700,300,900,340],"clickable":true}]"""),
            taps,
            gestures,
        )

        assertTrue(out["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(1, taps.size)
    }

    /**
     * `phone_query` 是包含匹配，查「我」会把整页含这个字的节点全撒回来。
     * 脚本要的是底栏 tab「我」，不是书评里那句「我年轻时，比你还漂亮呢」——
     * 后者更靠下，`pick:maxY` 正好会选它，点下去就跳进书评页。
     */
    @Test
    fun exactTextWinsOverLongerLinesThatContainIt() = runTest {
        val roots = pack("""[{"op":"tap","query":{"text":"我","pick":"maxY"}}]""")
        val taps = mutableListOf<String>()
        val gestures = mutableListOf<String>()
        val out = run(
            roots,
            query(
                """[
                   {"ref":"@long1","actionRef":"@long1","name":"江湖传说 · 起初，江湖上都传十年前我","bounds":[30,400,900,460],"clickable":true},
                   {"ref":"@long2","actionRef":"@long2","name":"我年轻时，比你还漂亮呢","bounds":[30,900,900,940],"clickable":true}
                 ]"""
            ),
            taps,
            gestures,
            // 树里没有名为「我」的独立节点（底栏是纯图标 + 自绘文字），OCR 按行给得出。
            ocrJson = """{"ok":true,"visibleText":[
                {"text":"江湖传说 · 起初，江湖上都传十年前我","center":[400,420]},
                {"text":"我年轻时，比你还漂亮呢","center":[400,920]},
                {"text":"我","center":[940,965]}
            ]}""",
        )

        assertTrue("应当点通：${out["stopped"]}", out["ok"]!!.jsonPrimitive.content.toBoolean())
        assertTrue("不该点 a11y 里那些长句：$taps", taps.isEmpty())
        assertEquals(1, gestures.size)
        assertTrue("应落到底栏那行（940,965）：${gestures.single()}", gestures.single().contains("940"))
    }

    /**
     * 三四个字的按钮词也会被整句吃掉。真机 2026-12-08 09:47：`giftTexts` 里的「知道了」
     * 命中了广告素材上的「听一分钟就知道了」，close 那圈连点五次、一次没关掉。
     * 兜底命中只认「这个词就是这个名字，只是带了后缀」，名字比词长一倍还多就是一句话。
     */
    @Test
    fun longSentenceIsNotAButtonEvenWhenItContainsTheWord() = runTest {
        val roots = pack("""[{"op":"tap","query":{"text":"知道了"}}]""")
        val taps = mutableListOf<String>()
        val gestures = mutableListOf<String>()
        val out = run(
            roots,
            query("""[{"ref":"@ad1","actionRef":"@ad1","name":"听一分钟就知道了","bounds":[200,600,880,660],"clickable":true}]"""),
            taps,
            gestures,
            ocrJson = """{"ok":true,"visibleText":[{"text":"听一分钟就知道了","center":[500,630]}]}""",
        )

        assertFalse("整句不该当按钮点", out["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("not_found:知道了", out["stopped"]!!.jsonPrimitive.content)
        assertTrue("一次都不该点：$taps", taps.isEmpty())
        assertTrue("也不该按坐标兜：$gestures", gestures.isEmpty())
    }

    /** 同一套判据下，真正的奖励按钮「开心收下」带后缀（「开心收下 +10」）仍然点得动。 */
    @Test
    fun suffixedButtonStillMatches() = runTest {
        val roots = pack("""[{"op":"tap","query":{"text":"开心收下"}}]""")
        val taps = mutableListOf<String>()
        val gestures = mutableListOf<String>()
        val out = run(
            roots,
            query("""[{"ref":"@g1","actionRef":"@g1","name":"开心收下 +10","bounds":[300,900,780,960],"clickable":true}]"""),
            taps,
            gestures,
        )

        assertTrue("带后缀的按钮要能点：${out["stopped"]}", out["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(1, taps.size)
        assertTrue(taps.single().contains("@g1"))
    }
}
