package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.net.NetworkCaptureStatus
import com.wangzan101.mika.core.net.NetworkRequestSummary
import com.wangzan101.mika.core.net.PhoneNetworkPort
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.tool.SubActions
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.uistate.LocalIconRegion
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenTemplate
import com.wangzan101.mika.core.uistate.TemplateBox
import com.wangzan101.mika.core.uistate.TemplateResult
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 用临时清单跑真实的 PhoneRunFlow 和 FlowRunner，按顺序回放读屏与动作回执。 */
class PhoneRunFlowFrameTest {
    @get:Rule val temp = TemporaryFolder()
    private val root get() = temp.root.resolve("capture_plugins")
    private var rootReads = 0

    private fun pack(steps: String, id: String = "probe", image: String? = null): File {
        val dir = root.resolve(id).apply { mkdirs() }
        val templates = if (image == null) "[]" else {
            dir.resolve("icon.png").writeText(image)
            """[{"id":"icon","file":"icon.png"}]"""
        }
        dir.resolve("plugin.json").writeText(
            """{"id":"$id","apiVersion":1,"packages":["com.x"],"templates":$templates,
                "flows":[{"id":"$id","steps":[$steps]}]}""",
        )
        return dir
    }

    private fun json(raw: String) = Json.parseToJsonElement(raw).jsonObject

    private suspend fun execute(sub: SubActions, port: ScreenPort = FakeScreen(), byId: Boolean = true): JsonObject {
        val screen = object : ScreenPort by port {
            override val flowPackRoots get() = listOf(root).also { rootReads++ }
        }
        val ctx = toolDispatcher(screen).ctx
        ctx.sub = sub
        rootReads = 0
        val args = if (byId) """{"flow":"probe"}""" else "{}"
        return PhoneRunFlow.execute(Args(PhoneRunFlow.def, json(args)), ctx).content
    }

    private data class Turn(val name: String, val args: String, val reply: String = """{"ok":true}""")

    private fun observe(vararg lines: Pair<String, Int>): Turn {
        val items = lines.joinToString { (text, y) -> """{"text":"$text","center":[500,$y]}""" }
        return Turn("phone_observe", """{"text":true}""", """{"ok":true,"visibleText":[$items]}""")
    }

    private fun query(value: String, name: String? = null, snapshot: String = "s1", field: String = "text"): Turn {
        val match = if (name == null) "" else
            """{"name":"$name","ref":"@child","actionRef":"@$snapshot","bounds":[450,300,550,350]}"""
        return Turn(
            "phone_query", """{"$field":"$value","limit":100}""",
            """{"ok":true,"snapshotId":"$snapshot","space":"norm","matches":[$match]}""",
        )
    }

    private fun tapRef(snapshot: String) = Turn("phone_tap", """{"ref":"@$snapshot","snapshotId":"$snapshot"}""")
    private fun gesture(y: Int) = Turn("phone_gesture", """{"paths":[[[500,$y],[500,$y]]],"durationMs":80}""")

    private suspend fun replay(
        vararg turns: Turn,
        byId: Boolean = true,
        port: ScreenPort = FakeScreen(),
        ok: Boolean = true,
    ): JsonObject {
        val calls = mutableListOf<Part.ToolCall>()
        val sub = SubActions { call ->
            val turn = turns.getOrNull(calls.size)
            calls += call
            ToolExecution(json(turn?.reply ?: """{"ok":false}"""))
        }
        val out = execute(sub, port, byId)
        // 在宿主边界外断言，避免把回放不匹配当作普通端口失败。
        assertEquals(out.toString(), turns.map { it.name }, calls.map { it.name })
        turns.zip(calls).forEach { (turn, call) -> assertEquals(turn.name, json(turn.args), json(call.argsJson)) }
        assertEquals(out.toString(), JsonPrimitive(ok), out["ok"])
        return out
    }

    @Test fun loopCasesAnchorsAndFirstTapUseOneOcrThenReadAgain() = runTest {
        pack(
            """{"op":"loop","max":1,"until":{"query":{"source":"text","text":"已完成"}},"steps":[
                {"op":"branch","cases":[
                    {"when":{"query":{"source":"text","text":"知道了"}},"then":[{"op":"stop"}]},
                    {"when":{"query":{"source":"text","text":"任务列表"}},"then":[
                        {"op":"tap","query":{"source":"text","text":"前往","pick":"nearest",
                            "near":"本周任务","within":30,"between":["进行中","已过期"]}}
                    ]}
                ]}
            ]}""",
        )
        val out = replay(
            observe(
                "听一分钟就知道了" to 60, "任务列表" to 100, "前往" to 209, "进行中" to 210,
                "本周任务还剩最后三个可选项目" to 215, "前往" to 230, "已过期" to 245, "前往" to 250,
            ),
            gesture(230), observe("已完成" to 300),
        )
        assertEquals(JsonPrimitive("done"), out["stopped"])
    }

    @Test fun eachWaitPollTapRetryAndFollowingActionGetsFreshLines() = runTest {
        val target = """{"source":"text","text":"确认","between":["表单标题","页脚"]}"""
        pack(
            """{"op":"wait","query":$target},
               {"op":"tap","query":$target,"retries":2,"retryMs":0},
               {"op":"tap","query":$target}""",
        )
        fun page(y: Int) = observe("表单标题" to 100, "确认" to y, "页脚" to 900)
        replay(
            observe("表单标题" to 100, "页脚" to 900), page(200),
            page(300), gesture(300).copy(reply = """{"ok":false}"""),
            page(400), gesture(400), page(500), gesture(500),
        )
    }

    @Test fun emptyOcrIsSharedAcrossCasesButNotAcrossSteps() = runTest {
        pack(
            """{"op":"branch","cases":[
                {"when":{"query":{"source":"text","text":"第一项"}}},
                {"when":{"query":{"source":"text","text":"第二项"}}}
            ]},{"op":"tap","query":{"source":"text","text":"第二项"}}""",
        )
        replay(observe(), observe("第二项" to 600), gesture(600))
    }

    @Test fun treeMissAndBoundedMatchShareOcrAndExactLineWins() = runTest {
        pack(
            """{"op":"if","query":{"text":"设置页"},"then":[
                {"op":"tap","query":{"text":"去设置"}}
            ]}""",
        )
        replay(
            query("设置页"), observe("设置页" to 100, "去设置" to 650),
            query("去设置", "去设置 +1"), gesture(650),
        )
    }

    @Test fun idOrRoleAloneAcceptsNamedTreeMatchesWithoutOcr() = runTest {
        pack(
            """{"op":"tap","query":{"id":"com.x:id/save"}},
               {"op":"tap","query":{"role":"Button"}}""",
        )
        replay(
            query("com.x:id/save", "保存本次编辑的内容", "save", field = "resourceId"), tapRef("save"),
            query("Button", "确认", "confirm", field = "role"), tapRef("confirm"),
        )
    }

    @Test fun missingIdOrRoleNeverUsesUnrelatedOcrEvenWhenAlreadyCached() = runTest {
        pack(
            """{"op":"tap","query":{"id":"missing"},"optional":true},
               {"op":"if","query":{"source":"text","text":"无关文字"},"then":[
                   {"op":"tap","query":{"role":"Switch"}}
               ]}""",
        )
        val out = replay(
            query("missing", field = "resourceId"), observe("无关文字" to 400), query("Switch", field = "role"),
            ok = false,
        )
        assertEquals(JsonPrimitive("not_found:Switch"), out["stopped"])
    }

    @Test fun immediateExactRefNeedsNoOcrButInterveningReadInvalidatesIt() = runTest {
        val tap = """{"op":"tap","query":{"text":"查看"}}"""
        pack(
            """{"op":"if","query":{"text":"查看"},"then":[$tap]},
               {"op":"if","query":{"text":"查看"},"then":[
                   {"op":"if","not":{"text":"不可用"},"then":[$tap]}
               ]}""",
        )
        replay(
            query("查看", "查看", "first"), tapRef("first"),
            query("查看", "查看", "old"), query("不可用"), observe("查看" to 890),
            query("查看", "查看", "fresh"), tapRef("fresh"),
        )
    }

    @Test fun foregroundReadBeforeTapRefreshesOcrCoordinatesAndAnchorsTogether() = runTest {
        val target = """{"source":"text","text":"保存","near":"当前项目","pick":"nearest","within":30}"""
        pack(
            """{"op":"if","query":$target,"then":[
                 {"op":"if","foreground":"com.x","then":[{"op":"tap","query":$target}]}
               ]}""",
        )
        replay(
            observe("当前项目" to 300, "保存" to 310),
            Turn("phone_diagnose", "{}", """{"ok":true,"currentApp":"com.x"}"""),
            observe("当前项目" to 600, "保存" to 610), gesture(610),
        )
    }

    @Test fun firstOcrInvalidatesBoundedRefAndRejectedRefNeverFallsBackToCoordinates() = runTest {
        pack("""{"op":"tap","query":{"text":"去设置"}}""")
        val out = replay(
            query("去设置", "去设置 +1", "old"), observe("去设置 +1" to 200),
            query("去设置", "去设置 +1", "new"), tapRef("new").copy(reply = """{"ok":false}"""),
            ok = false,
        )
        assertEquals(JsonPrimitive("tap_failed:去设置"), out["stopped"])
    }

    @Test fun implicitFlowChecksForegroundAndDialogRechecksBothSidesBeforeTapping() = runTest {
        val dialog = """{"op":"dialog","seconds":0}"""
        pack("$dialog,$dialog,$dialog,$dialog")
        replay(
            Turn("phone_diagnose", "{}", """{"ok":true,"currentApp":"com.x"}"""),
            observe("打开" to 100), observe("不允许" to 120),
            observe("打开" to 100, "取消" to 200), observe("取消" to 250),
            observe("打开" to 100, "取消" to 300), observe("打开" to 100, "拒绝" to 310, "取消" to 400),
            gesture(400), byId = false,
        )
    }

    @Test fun templatePollReadsOneManifestAndMatchesLiveScreenWithOwnPackUntilNextRun() = runTest {
        val wait = """{"op":"wait","query":{"source":"template","template":"icon"}}"""
        pack(wait, id = "another", image = "other")
        val dir = pack(wait, image = "first")
        val images = mutableListOf<String>()
        val port = object : ScreenPort by FakeScreen() {
            override suspend fun matchTemplate(template: ScreenTemplate, region: LocalIconRegion): TemplateResult {
                images += template.image.decodeToString()
                if (images.size == 1) {
                    dir.resolve("icon.png").writeText("updated")
                    return TemplateResult.Miss.NotFound
                }
                return TemplateResult.Found(listOf(TemplateBox(10, 10, 20, 20, 0.98)))
            }
        }
        replay(port = port)
        assertEquals(1, rootReads)
        replay(port = port)
        assertEquals(1, rootReads)
        assertEquals(listOf("first", "first", "updated"), images)
    }

    @Test fun cancellationFromSubActionStopsBeforeFallbackOrRetry() = runTest {
        pack("""{"op":"tap","query":{"text":"确认"},"retries":2,"optional":true}""")
        val calls = mutableListOf<String>()
        val cancel = CancellationException("cancel query")
        expectCancellation(cancel) {
            execute(SubActions { call -> calls += call.name; throw cancel })
        }
        assertEquals(listOf("phone_query"), calls)
    }

    @Test fun cancelledJobStopsEvenWhenQueryReturnsNormally() = runTest {
        pack("""{"op":"tap","query":{"text":"确认"}}""")
        val calls = mutableListOf<String>()
        var returned = false
        val job = launch {
            execute(SubActions { call ->
                calls += call.name
                currentCoroutineContext().cancel()
                ToolExecution(json("""{"ok":true,"matches":[]}"""))
            })
            returned = true
        }
        job.join()
        assertFalse(returned)
        assertEquals(listOf("phone_query"), calls)
    }

    @Test fun cancellationFromDirectPortsEscapesBestEffortSteps() = runTest {
        val cancel = CancellationException("cancel port")
        var cancelAtStatus = true
        val port = object : ScreenPort by FakeScreen() {
            override suspend fun openApp(packageName: String, cold: Boolean): Nothing = throw cancel
            override suspend fun systemCommand(command: String): Nothing = throw cancel
            override val network = object : PhoneNetworkPort {
                override suspend fun captureStatus(): NetworkCaptureStatus {
                    if (cancelAtStatus) throw cancel
                    return NetworkCaptureStatus(capturing = true)
                }
                override suspend fun getResponseBody(
                    requestId: String?, urlPattern: String?, asString: Boolean,
                ): Nothing = throw cancel
                override suspend fun inspectNetwork(limit: Int, filter: String?) = emptyList<NetworkRequestSummary>()
                override suspend fun waitForResponse(urlPattern: String, timeoutMs: Long) = null
            }
        }
        val sub = SubActions { ToolExecution(json("""{"ok":true}""")) }
        pack("""{"op":"launch","package":"com.x","cold":true}""")
        expectCancellation(cancel) { execute(sub, port) }
        pack("""{"op":"hold"}""")
        expectCancellation(cancel) { execute(sub, port) }
        pack("""{"op":"reward"}""")
        expectCancellation(cancel) { execute(sub, port) }
        cancelAtStatus = false
        expectCancellation(cancel) { execute(sub, port) }
    }

    private suspend fun expectCancellation(expected: CancellationException, block: suspend () -> Unit) {
        try {
            block()
            fail("取消不应变成工具回执")
        } catch (e: CancellationException) {
            assertSame(expected, e)
        }
    }
}
