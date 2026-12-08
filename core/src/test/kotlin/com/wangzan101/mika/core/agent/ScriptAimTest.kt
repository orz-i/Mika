package com.wangzan101.mika.core.agent

import com.agent.use.ui.ScreenSnapshot
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.record.RunEvent
import com.wangzan101.mika.core.record.RunSink
import com.wangzan101.mika.core.testing.answerReply
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.uistate.ScreenPort
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 提示只是劝，模型可以不听。
 *
 * 2026-12-07 12:33 真机实测：任务「完成起点读书今日的视频激励任务」命中了 `reward-video`，
 * `task_hint` 也发了（事件里有记录），模型仍然 diagnose → query ×26 自己读屏手搓，一步都没跑脚本。
 * 所以宿主得知道「该先调的那件工具」到底调没调（[com.wangzan101.mika.core.capability.Capability.taskAim]），
 * 没调就把提示再递一次——最多两次，不然每步刷一遍就变成噪音。
 */
class ScriptAimTest {

    private class Events : RunSink {
        val list = mutableListOf<RunEvent>()
        override fun event(e: RunEvent) { list += e }
    }

    private var seq = 0
    private fun call(name: String, args: String = "{}") = Part.ToolCall("s${++seq}", name, args)
    private fun tools(vararg calls: Part.ToolCall) = ModelReply(calls.toList(), StopReason.ToolUse, null)
    private fun finish() = answerReply("done")

    /** 一个内置包形态的目录，脚本本身什么都不做（只测宿主怎么劝，不测脚本怎么走）。 */
    private fun packRoots(): List<File> {
        val base = Files.createTempDirectory("script-aim-").toFile()
        base.deleteOnExit()
        val dir = File(base, "capture_plugins_builtin/qidian")
        dir.mkdirs()
        File(dir, "plugin.json").writeText(
            """{"id":"qidian","apiVersion":1,"packages":["com.qidian.QDReader"],
               "declaration":{"name":"起点读书"},
               "flows":[{"id":"reward-video","title":"连看激励视频领奖",
                         "triggers":["视频激励","激励任务"],
                         "params":{"rounds":{"type":"int","default":"1","description":"最多走几轮"}},
                         "steps":[{"op":"sleep","ms":1}]}]}"""
        )
        return listOf(File(base, "capture_plugins_builtin"))
    }

    private fun screen(roots: List<File>): ScreenPort = object : ScreenPort by FakeScreen() {
        override val flowPackRoots: List<File> get() = roots
    }

    /** 屏上有个按钮，每次读另有新序号：不让「无新数据」把它提前收尾。 */
    private fun idleScreen(roots: List<File>): ScreenPort = object : ScreenPort by FakeScreen() {
        override val flowPackRoots: List<File> get() = roots
        private var reads = 0
        override suspend fun snapshot() = ScreenSnapshot(
            "s${++reads}", "com.qidian.QDReader",
            listOf(
                com.agent.use.ui.UiElement("@e1", "button", "去完成", 540, 1200, listOf(100, 1100, 900, 1300), null, true, false, false),
            ),
            1080, 2400,
        )
    }

    private fun nudgeCount(messages: List<Message>) = messages.sumOf { m ->
        m.parts.filterIsInstance<Part.Text>().count { "Not done yet" in it.text }
    }

    @Test fun theScriptIsPushedAgainWhenTheModelWalksTheScreenByHand() = runTest {
        val roots = packRoots()
        val main = FakeModel(
            tools(call("phone_query", """{"text":"去完成"}""")),
            tools(call("phone_run_flow", """{"flow":"reward-video","params":{"rounds":1}}""")),
            finish(),
        )
        val sink = Events()
        val loop = AgentLoop(main, toolDispatcher(idleScreen(roots)), "BASE", sink = sink)
        loop.run("完成起点读书今日的视频激励任务")

        // 工具本来就在模型手里：第一圈的工具表里就有它，所以「没调」是模型的选择，不是没得选
        assertTrue("phone_run_flow 开局就在工具表里", "phone_run_flow" in main.offeredTools[0])
        // 第一圈走读屏：第二圈问模型之前必须收到「还没调」那句
        assertEquals(1, nudgeCount(main.requests[1]))
        // 调过了就不再劝（第三圈还留着第二圈贴过的那一条，但没有新的）
        assertEquals(1, nudgeCount(main.requests[2]))
        assertEquals(1, sink.list.filterIsInstance<RunEvent.State>().count { it.name == "script_again" })
    }

    @Test fun theNudgeStopsAfterTwoTriesAndNeverBecomesNoise() = runTest {
        val roots = packRoots()
        // 一直不看提示：query 三次，最后硬给个回答
        val main = FakeModel(
            tools(call("phone_query", """{"text":"去完成"}""")),
            tools(call("phone_query", """{"text":"去完成"}""")),
            tools(call("phone_query", """{"text":"去完成"}""")),
            tools(call("phone_query", """{"text":"去完成"}""")),
            finish(),
        )
        val sink = Events()
        AgentLoop(main, toolDispatcher(idleScreen(roots)), "BASE", sink = sink).run("完成起点读书今日的视频激励任务")
        assertEquals(2, sink.list.filterIsInstance<RunEvent.State>().count { it.name == "script_again" })
        // 劝两次就够：到第四圈之后不再多贴
        assertEquals(2, nudgeCount(main.requests.last()))
    }

    @Test fun plainUnrelatedTaskGetsNoScriptTalkAtAll() = runTest {
        val main = FakeModel(tools(call("phone_query", """{"text":"发送"}""")), finish())
        val sink = Events()
        AgentLoop(main, toolDispatcher(screen(packRoots())), "BASE", sink = sink).run("帮我把这周的账单汇总成表格")
        assertFalse(sink.list.filterIsInstance<RunEvent.State>().any { it.name == "script_again" || it.name == "task_hint" })
        assertEquals(0, nudgeCount(main.requests.last()))
    }
}
