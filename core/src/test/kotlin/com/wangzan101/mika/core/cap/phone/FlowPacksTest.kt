package com.wangzan101.mika.core.cap.phone

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 插件包目录的读取：内置一套、用户一套，同一个 flow id 由用户那份说了算。
 *
 * 这条规则是「现场改 JSON 就能试」的前提：改了内置包同名脚本却还跑旧的那份，
 * 会让人以为改错了地方。
 */
class FlowPacksTest {

    /** 目录名必须和真机上一致：内置包靠 `capture_plugins_builtin` 这个后缀认出来。 */
    private fun root(kind: String): File {
        val base = Files.createTempDirectory("flowpacks-").toFile()
        base.deleteOnExit()
        return File(base, kind).also { it.mkdirs() }
    }

    private fun pack(root: File, dir: String, flowId: String, label: String) {
        val at = File(root, "$dir/plugin.json")
        at.parentFile.mkdirs()
        at.writeText(
            """{"id":"$dir","apiVersion":1,"packages":["a.b"],"flows":[
               {"id":"$flowId","steps":[{"op":"log","text":"$label"}]}]}"""
        )
    }

    @Test
    fun externalPackOverridesBuiltinFlowWithTheSameId() {
        val builtin = root("capture_plugins_builtin")
        val external = root("capture_plugins")
        pack(builtin, "qidian", "reward-video", "builtin")
        pack(external, "qidian", "reward-video", "external")

        val snapshot = FlowPacks.load(listOf(builtin, external))

        assertEquals("同名脚本不该出现两条", 1, snapshot.flows.size)
        assertEquals("external.qidian", snapshot.flows.single().packId)
    }

    @Test
    fun twoDifferentFlowsBothStay() {
        val builtin = root("capture_plugins_builtin")
        val external = root("capture_plugins")
        pack(builtin, "qidian", "reward-video", "builtin")
        pack(external, "other", "daily", "external")

        val snapshot = FlowPacks.load(listOf(builtin, external))

        assertEquals(
            listOf("builtin.qidian/reward-video", "external.other/daily").sorted(),
            snapshot.flows.map { "${it.packId}/${it.id}" }.sorted(),
        )
    }

    /** 模板声明：合法的进表，路径越界与缺文件的留在 errors 里，不影响同包的 flow。 */
    @Test
    fun templatesAreResolvedInsideThePackOnly() {
        val external = root("capture_plugins")
        val dir = File(external, "acme")
        dir.mkdirs()
        File(dir, "templates").mkdirs()
        File(dir, "templates/close.png").writeBytes(byteArrayOf(1, 2, 3, 4))
        File(dir, "plugin.json").writeText(
            """
            {"id":"acme","apiVersion":1,"packages":["a.b"],
             "templates":[
               {"id":"close-x","file":"templates/close.png","threshold":0.91,"refWidth":1080,"scales":[0.9,1.0]},
               {"id":"escapes","file":"../outside.png"},
               {"id":"missing","file":"templates/none.png"}
             ],
             "flows":[{"id":"f","steps":[{"op":"log","text":"hi"}]}]}
            """.trimIndent()
        )

        val snapshot = FlowPacks.load(listOf(external))

        assertEquals("只有合法模板进表", listOf("external.acme/close-x"), snapshot.templates.keys.toList())
        val close = snapshot.templates.getValue("external.acme/close-x")
        assertEquals(0.91, close.threshold, 0.0001)
        assertEquals(1080, close.refWidth)
        assertEquals(listOf(0.9, 1.0), close.scales)
        assertEquals(listOf("a.b"), close.packages)
        assertEquals("坏模板不该带走脚本", 1, snapshot.flows.size)
        assertTrue(
            snapshot.errors.toString(),
            snapshot.errors.any { it.contains("escapes") } && snapshot.errors.any { it.contains("missing") },
        )
    }

    /** 脚本引用了不在包里的模板：加载时就该报出来，别等运行期变成一句「没找到」。 */
    @Test
    fun flowPointingAtAnUnknownTemplateIsReported() {
        val external = root("capture_plugins")
        val dir = File(external, "acme")
        dir.mkdirs()
        File(dir, "templates").mkdirs()
        File(dir, "templates/close.png").writeBytes(byteArrayOf(1, 2, 3))
        File(dir, "plugin.json").writeText(
            """{"id":"acme","apiVersion":1,"packages":["a.b"],
               "templates":[{"id":"close-x","file":"templates/close.png"}],
               "flows":[{"id":"f","steps":[
                 {"op":"tap","query":{"source":"template","template":"close-x"}},
                 {"op":"tap","query":{"source":"template","template":"close-y"}},
                 {"op":"tap","query":{"source":"template"}}]}]}"""
        )

        val snapshot = FlowPacks.load(listOf(external))

        assertEquals("拼错模板不影响脚本加载", 1, snapshot.flows.size)
        val errors = snapshot.errors.joinToString("\n")
        assertTrue(errors, errors.contains("template_unknown(close-y)"))
        assertTrue(errors, errors.contains("template_id_missing"))
        assertFalse("已有的模板不该报错", errors.contains("template_unknown(close-x)"))
    }

    @Test
    fun replacingATemplateFileInvalidatesTheCache() {        val external = root("capture_plugins")
        val dir = File(external, "acme")
        dir.mkdirs()
        File(dir, "templates").mkdirs()
        val png = File(dir, "templates/close.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        File(dir, "plugin.json").writeText(
            """{"id":"acme","apiVersion":1,"packages":["a.b"],
               "templates":[{"id":"close-x","file":"templates/close.png"}]}"""
        )

        val first = FlowPacks.load(listOf(external))
        png.writeBytes(byteArrayOf(9, 9, 9, 9))
        png.setLastModified(png.lastModified() + 2_000)
        val second = FlowPacks.load(listOf(external))

        // 缓存命中会原样返回同一个 Snapshot；换了模板文件就必须重读。
        assertNotSame(first, second)
        assertEquals(
            first.templates.getValue("external.acme/close-x").file,
            second.templates.getValue("external.acme/close-x").file,
        )
    }
}
