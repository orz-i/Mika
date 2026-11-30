package com.wangzan101.mika.core.cap.phone

import com.agent.use.flow.FlowGuard
import com.wangzan101.mika.core.cap.root.RootPort
import com.wangzan101.mika.core.cap.root.RootRun
import java.util.Base64
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话规则的写法：给 aau-hook 的那份 JSON 必须原样落盘，`from` 缺了宁可不写。
 *
 * 这里不碰真机：命令是字符串，base64 解回来就能看见 aau-hook 将读到什么。
 */
class PhoneGuardsTest {

    private class FakePort : RootPort {
        val commands = mutableListOf<String>()
        var exitCode = 0

        override suspend fun run(command: String, timeoutMs: Long): RootRun {
            commands += command
            return RootRun.Done(exitCode, false, "", "", 0, 1)
        }
    }

    private val guard = FlowGuard(
        id = "block-wechat",
        from = listOf("com.qidian.QDReader"),
        to = listOf("com.tencent.mm"),
        schemes = listOf("weixin"),
    )

    @Test
    fun skipsWithoutRootInsteadOfBlindlyBlocking() = runTest {
        assertTrue(!PhoneGuards.install(null, listOf(guard)))
    }

    @Test
    fun refusesRulesWithoutCaller() = runTest {
        // 只知道「跳微信」不知道「谁跳」，拦的就是所有 App，包括用户自己点的
        val port = FakePort()
        assertTrue(!PhoneGuards.install(port, listOf(guard.copy(from = emptyList()))))
        assertTrue(port.commands.isEmpty())
    }

    @Test
    fun writesTheRulesIntoTheSessionFile() = runTest {
        val port = FakePort()

        assertTrue(PhoneGuards.install(port, listOf(guard)))

        val command = port.commands.single()
        assertTrue(command, command.contains("/data/system/aau/hook/session.json"))
        val encoded = Regex("echo (\\S+) \\| base64 -d").find(command)!!.groupValues[1]
        val json = String(Base64.getDecoder().decode(encoded))
        assertEquals(
            "{\"rules\":[{\"id\":\"block-wechat\",\"from\":[\"com.qidian.QDReader\"],"
                + "\"to\":[\"com.tencent.mm\"],\"schemes\":[\"weixin\"],\"action\":\"block\",\"result\":0}]}",
            json,
        )
    }

    @Test
    fun clearRemovesTheSameFile() = runTest {
        val port = FakePort()
        assertTrue(PhoneGuards.clear(port))
        assertEquals("rm -f /data/system/aau/hook/session.json", port.commands.single())
    }

    @Test
    fun reportsFailureWhenRootRejectsTheCommand() = runTest {
        val port = FakePort().apply { exitCode = 1 }
        assertTrue(!PhoneGuards.install(port, listOf(guard)))
    }
}
