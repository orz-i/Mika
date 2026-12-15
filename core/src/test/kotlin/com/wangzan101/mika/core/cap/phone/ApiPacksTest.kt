package com.wangzan101.mika.core.cap.phone

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 同一份清单在目录、脚本、模板和接口入口的可见性。只解析声明。 */
class ApiPacksTest {
    @get:Rule val temp = TemporaryFolder()
    private val builtin get() = File(temp.root, "capture_plugins_builtin")
    private val external get() = File(temp.root, "capture_plugins")
    private val roots get() = listOf(external, builtin)

    private fun pack(dir: File, name: String, extra: String = ""): File {
        dir.mkdirs()
        File(dir, "image.png").writeText(name)
        return File(dir, "plugin.json").apply {
            writeText(
                """{"id":"declared.id","packages":["a.b"],"declaration":{"name":"$name"},$extra
                   "flows":[{"id":"open","steps":[{"op":"log","text":"$name"}]}],
                   "templates":[{"id":"icon","file":"image.png"}],
                   "apis":[{"id":"list","path":"/list","title":"$name"}]}"""
            )
        }
    }

    private fun assertWinner(origin: String, name: String) {
        val flows = FlowPacks.load(roots)
        val apis = ApiPacks.load(roots)
        val id = "$origin.declared.id"
        assertEquals(id, flows.flows.single().packId)
        assertEquals(name, flows.templates.getValue("$id/icon").file.readText())
        assertEquals(name, AppScriptCatalog.hints(roots).single().packTitle)
        assertEquals(id, apis.apis.single().packId)
        assertEquals(name, apis.apis.single().title)
    }

    @Test fun switchesAndRemovalApplyToEveryEntryPointIncludingPreviouslyCachedPacks() {
        pack(File(builtin, "factory"), "factory")
        assertWinner("builtin", "factory")
        val user = pack(File(external, "hand-copied"), "local")
        assertWinner("external", "local")
        val state = File(temp.root, "capture_plugin_state.txt")
        state.writeText("# note\n external.declared.id  # local\n")
        assertWinner("builtin", "factory")
        assertEquals(listOf("builtin.declared.id/icon"), FlowPacks.ids(FlowPacks.load(roots)))
        assertEquals(setOf("builtin.declared.id"), FlowPacks.load(roots).packTitles.keys)
        state.writeText("external.declared.id\nbuiltin.declared.id\n")
        assertTrue(FlowPacks.load(roots).templates.isEmpty())
        assertTrue(ApiPacks.load(roots).apis.isEmpty())
        assertTrue(AppScriptCatalog.hints(roots).isEmpty())
        state.delete()
        assertWinner("external", "local")
        user.parentFile.deleteRecursively()
        assertWinner("builtin", "factory")
    }

    @Test fun rejectedAndHiddenPacksCannotOverrideValidDeclarations() {
        pack(File(builtin, "factory"), "factory")
        pack(File(external, "off"), "off", """"enabled":false,""")
        pack(File(external, ".install-next"), "hidden")
        pack(File(external, "old"), "old", """"apiVersion":99,""")
        pack(File(external, "broken"), "bad").writeText("{")
        pack(File(external, "huge"), "large").appendText(" ".repeat(512 * 1024))
        pack(File(external, "invalid"), "invalid").writeText("""{"id":"bad id","packages":["a.b"]}""")
        assertWinner("builtin", "factory")
        val flows = FlowPacks.load(roots)
        assertEquals(listOf("builtin.declared.id/icon"), FlowPacks.ids(flows))
        assertEquals(4, flows.errors.size)
        assertEquals(flows.errors, ApiPacks.load(roots).errors)
        assertTrue(flows.errors.toString(), flows.errors.any { "external.declared.id: unsupported_api_99" in it })
    }

    @Test fun replacingOneManifestDoesNotReparseOtherPacksOrExposeStaleEntries() {
        pack(File(builtin, "factory"), "factory")
        val original = FlowPacks.load(roots).flows.single()
        val file = pack(File(external, "local"), "local")
        assertWinner("external", "local")
        val edited = File(file.parentFile, "plugin.tmp")
        edited.writeText(file.readText().replace("local", "other"))
        File(file.parentFile, "image.png").writeText("other")
        edited.setLastModified(file.lastModified())
        assertTrue(file.delete())
        assertTrue(edited.renameTo(file))
        assertWinner("external", "other")
        file.writeText("broken")
        assertWinner("builtin", "factory")
        assertSame(original, FlowPacks.load(roots).flows.single())
    }
}
