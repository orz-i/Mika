package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.capability.PromptEnv
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.uistate.ScreenPort
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「完成起点读书今日的视频激励任务」这种一句话，要能落到具体脚本上。
 *
 * 两件事缺一不可：
 * 1. 目录进提示词 —— 模型得知道这台机上有哪条脚本、管什么事，才可能挑对；
 * 2. 开局就展开手机那组 —— 目录段只在手机组展开时注入，等到模型猜着展开就已经多花了几步。
 */
class AppScriptsTest {

    /** 一个内置包形态的目录：`capture_plugins_builtin/qidian/plugin.json`。 */
    private fun pack(flow: String = FLOW, declaration: String = """"name":"起点读书""""): List<File> {
        val base = Files.createTempDirectory("app-scripts-").toFile()
        base.deleteOnExit()
        val dir = File(base, "capture_plugins_builtin/qidian")
        dir.mkdirs()
        File(dir, "plugin.json").writeText(
            """{"id":"qidian","apiVersion":1,"packages":["com.qidian.QDReader"],
               "declaration":{$declaration},
               "flows":[$flow]}"""
        )
        return listOf(File(base, "capture_plugins_builtin"))
    }

    private fun screen(roots: List<File>): ScreenPort = object : ScreenPort by FakeScreen() {
        override val flowPackRoots: List<File> get() = roots
    }

    private fun snapshot(roots: List<File>) = FlowPacks.load(roots)

    @Test fun catalogNamesTheAppThePackageAndWhatTheFlowDoes() {
        val snapshot = snapshot(pack())
        val text = AppScripts.catalog(snapshot)
        assertNotNull(text)
        assertTrue(text!!.contains("起点读书"))
        assertTrue(text.contains("com.qidian.QDReader"))
        assertTrue(text.contains("reward-video"))
        assertTrue(text.contains("连看激励视频领奖"))
        // 参数默认值露出来，模型才知道能收窄什么
        assertTrue(text.contains("taskText=激励任务"))
        assertTrue(text.contains("rounds=9"))
    }

    @Test fun nothingInstalledMeansNoSectionAtAll() {
        val empty = Files.createTempDirectory("app-scripts-empty-").toFile()
        empty.deleteOnExit()
        assertNull(AppScripts.catalog(snapshot(listOf(empty))))
        assertNull(AppScripts.match("完成起点读书今日的视频激励任务", snapshot(listOf(empty))))
    }

    @Test fun plainWordsHitTheFlowWithoutNamingIt() {
        val snapshot = snapshot(pack())
        assertNotNull("App 名在话里就够了", AppScripts.match("完成起点读书今日的视频激励任务", snapshot))
        assertNotNull("triggers 不用先提 App 名", AppScripts.match("把今天的视频激励跑一下", snapshot))
        assertNull("不相干的话不该展开手机", AppScripts.match("帮我把这周的账单汇总成表格", snapshot))
    }

    @Test fun capabilityOffersTheCatalogAndPreloadsOnPlainWords() {
        val roots = pack()
        val capability = PhoneCapability(screen(roots), deepLinks = false)
        val env = PromptEnv(
            offered = setOf("phone_launch_app", "phone_list_apps", "phone_run_flow"),
            inlineScreen = false,
        )
        val text = capability.sections(env).joinToString("\n")
        assertTrue(text.contains("App scripts"))
        assertTrue(text.contains("reward-video"))
        assertTrue(capability.preload("完成起点读书今日的视频激励任务"))
        assertFalse(capability.preload("帮我把这周的账单汇总成表格"))
        // 提示是劝，这句是判据：模型没调它，循环才会再劝一次（见 ScriptAimTest）
        assertEquals("phone_run_flow", capability.taskAim("完成起点读书今日的视频激励任务"))
        assertNull(capability.taskAim("帮我把这周的账单汇总成表格"))
    }

    @Test fun catalogStaysOutWhenTheRunFlowToolIsNotOffered() {
        val capability = PhoneCapability(screen(pack()), deepLinks = false)
        val env = PromptEnv(offered = setOf("phone_launch_app", "phone_list_apps"), inlineScreen = false)
        // phone.md 里提了「App scripts」这个段名，所以按目录本身的行来判断
        assertFalse(capability.sections(env).joinToString("\n").contains("reward-video"))
    }

    private companion object {
        val FLOW = """
            {"id":"reward-video","title":"连看激励视频领奖",
             "description":"自己走到福利中心「激励任务」那一屏，然后每轮点一次「去完成」，看完广告、点 CTA、认框或盖遮罩、关掉广告、领奖。走不到就停 not_in_welfare，把位置交回调用方。",
             "triggers":["视频激励","激励视频","激励任务","福利中心"],
             "params":{"taskText":{"type":"string","default":"激励任务","description":"入口锚点"},
                       "rounds":{"type":"int","default":"9","description":"最多走几轮"},
                       "package":{"type":"string","default":"com.qidian.QDReader","description":"目标包名"},
                       "closeTexts":{"type":"string","default":"跳过,关闭广告,我知道了,点击退出关闭视频","description":"关广告词表"}},
             "steps":[{"op":"sleep","ms":1}]}
        """.trimIndent()
    }
}
