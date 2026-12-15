package com.wangzan101.mika.cap.phone.network

import com.agent.use.common.network.plugin.NetworkCapturePluginRegistry
import com.wangzan101.mika.core.cap.phone.AppScriptCatalog
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 导入插件包：解包 → 校验 → 搬进 `capture_plugins/<id>`。
 *
 * 这些用例都在 JVM 上跑，所以覆盖的是真正的解析与安装逻辑；把 uri 拷成文件那一层
 * （[CapturePluginProfilesScreen] 里的 `stagePickedPack`）只剩 contentResolver 的胶水。
 */
class CapturePluginImporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val staging: File get() = File(tempFolder.root, CapturePluginImporter.STAGING_DIR_NAME)

    @After
    fun tearDown() {
        NetworkCapturePluginRegistry.clearJsonProfileOverrides()
    }

    private fun spec(
        id: String = "acme.market",
        version: Int = 1,
        apiVersion: Int = 1,
        name: String = "Acme Market",
        extra: String = "",
    ): String = """
        {
          "id": "$id",
          "version": $version,
          "apiVersion": $apiVersion,
          "packages": ["com.acme.$id"],
          "declaration": { "name": "$name", "notes": ["reads responses"] },
          "responseCodecs": [ { "when": [{"header": "x-acme-enc", "equals": "1"}],
                                "steps": [{"op": "decompress", "algo": "gzip"}] } ]
          $extra
        }
    """.trimIndent()

    private fun zip(name: String, entries: Map<String, String>): File {
        val file = File(tempFolder.root, name)
        ZipOutputStream(file.outputStream()).use { out ->
            entries.forEach { (path, text) ->
                out.putNextEntry(ZipEntry(path))
                out.write(text.toByteArray())
                out.closeEntry()
            }
        }
        return file
    }

    private fun stageReady(source: File, name: String = source.name): CapturePluginImporter.Staged {
        val outcome = CapturePluginImporter.stage(source, name, staging)
        assertTrue("stage failed: $outcome", outcome is CapturePluginImporter.Outcome.Ready)
        return (outcome as CapturePluginImporter.Outcome.Ready).staged
    }

    private fun newStore(): CapturePluginProfileStore =
        CapturePluginProfileStore.forDirectory(tempFolder.root, builtinAssetRoot()).also {
            // 内置包要先装再加载，否则下面「内置包不给删」那条会因为压根没注册而假通过。
            it.loadIntoRegistry()
        }

    private fun builtinAssetRoot(): File {
        val candidates = listOf(
            File("../aau/aau-common/src/main/assets/aau_capture_plugins"),
            File("aau/aau-common/src/main/assets/aau_capture_plugins"),
            File("../aau-common/src/main/assets/aau_capture_plugins"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("找不到内置插件包目录: " + candidates.joinToString { it.absolutePath })
    }

    // ------------------------------------------------------------------ 解包

    @Test
    fun zipWithManifestAtItsRootBecomesAPackage() {
        val archive = zip(
            "acme.zip",
            mapOf("plugin.json" to spec(extra = ", \"dex\": \"plugin.dex\""), "plugin.dex" to "not-really-a-dex"),
        )
        val staged = stageReady(archive)

        // id 带 external. 前缀；目录名要用裸 id，重装才会覆盖同一处。
        assertEquals("external.acme.market", staged.info.id)
        assertEquals("acme.market", staged.specId)
        assertEquals("Acme Market", staged.info.title)
        assertEquals(listOf("reads responses"), staged.info.declares)
        assertEquals(1, staged.info.codecs)
        assertTrue(staged.info.hasCode)
        // dex 声明存在但文件不是真 dex；校验只到「文件在不在、sha 对不对」，所以这步仍算通过。
        assertEquals(null, staged.info.error)
    }

    @Test
    fun packageInsideASingleFolderIsFoundAndSiblingsAreDropped() {
        val archive = zip(
            "nested.zip",
            mapOf(
                "acme/plugin.json" to spec(),
                "notes.txt" to "读我",
                "__MACOSX/._acme" to "junk",
            ),
        )
        val staged = stageReady(archive)
        assertEquals("external.acme.market", staged.info.id)
        // 包目录里只有包自己的东西：打包时夹带的说明和 macOS 垃圾不进设备。
        assertEquals(listOf("plugin.json"), staged.dir.list()!!.toList().sorted())
    }

    @Test
    fun aPlainJsonFileIsAPackageToo() {
        val file = File(tempFolder.root, "plugin.json").apply { writeText(spec(id = "solo.pack")) }
        val staged = stageReady(file)
        assertEquals("external.solo.pack", staged.info.id)
    }

    @Test
    fun anArchiveThatEscapesItsFolderIsRejected() {
        val archive = zip("evil.zip", mapOf("plugin.json" to spec(), "../escape.txt" to "x"))
        val outcome = CapturePluginImporter.stage(archive, "evil.zip", staging)
        assertEquals(
            CapturePluginImporter.Reason.UnsafeEntry,
            (outcome as CapturePluginImporter.Outcome.Failed).reason,
        )
        // 失败不留暂存目录：下一次扫描不该看见半个包。
        assertTrue(staging.listFiles().isNullOrEmpty())
    }

    @Test
    fun twoManifestsInOneArchiveAreAmbiguous() {
        val archive = zip(
            "two.zip",
            mapOf("a/plugin.json" to spec(id = "a.pack"), "b/plugin.json" to spec(id = "b.pack")),
        )
        val outcome = CapturePluginImporter.stage(archive, "two.zip", staging)
        assertEquals(
            CapturePluginImporter.Reason.Ambiguous,
            (outcome as CapturePluginImporter.Outcome.Failed).reason,
        )
        assertTrue(staging.listFiles().isNullOrEmpty())
    }

    @Test
    fun anOuterManifestDoesNotHideASecondPackageInAZip() {
        val archive = zip("nested.zip", mapOf("plugin.json" to spec(), "other/plugin.json" to spec(id = "other")))
        val result = CapturePluginImporter.stage(archive, "nested.zip", staging)
        assertEquals(CapturePluginImporter.Reason.Ambiguous, (result as CapturePluginImporter.Outcome.Failed).reason)
    }

    @Test
    fun anArchiveWithoutAManifestIsNotAPackage() {
        val archive = zip("empty.zip", mapOf("readme.txt" to "nothing here"))
        val outcome = CapturePluginImporter.stage(archive, "empty.zip", staging)
        assertEquals(
            CapturePluginImporter.Reason.NotAPackage,
            (outcome as CapturePluginImporter.Outcome.Failed).reason,
        )
    }

    @Test
    fun aPackageThatFailsValidationNeverReachesTheDisk() {
        val archive = zip("old.zip", mapOf("plugin.json" to spec(apiVersion = 99)))
        val outcome = CapturePluginImporter.stage(archive, "old.zip", staging)
        val failed = outcome as CapturePluginImporter.Outcome.Failed
        assertEquals(CapturePluginImporter.Reason.Invalid, failed.reason)
        assertEquals("api_version_mismatch:99!=1", failed.detail)
        assertTrue(staging.listFiles().isNullOrEmpty())
    }

    @Test
    fun anOversizedFileIsRejectedBeforeItIsRead() {
        val huge = File(tempFolder.root, "huge.zip")
        // 稀疏文件：只改长度，不真占 9 MB。
        java.io.RandomAccessFile(huge, "rw").use { it.setLength(CapturePluginImporter.MAX_PACKAGE_BYTES + 1) }
        val outcome = CapturePluginImporter.stage(huge, "huge.zip", staging)
        assertEquals(
            CapturePluginImporter.Reason.TooLarge,
            (outcome as CapturePluginImporter.Outcome.Failed).reason,
        )
    }

    // ------------------------------------------------------------------ 安装

    @Test
    fun installingPutsThePackageWhereTheLoaderLooks() {
        val store = newStore()
        val staged = stageReady(zip("acme.zip", mapOf("plugin.json" to spec())))

        val result = store.importPack(staged)
        assertTrue("import failed: $result", result is CapturePluginImporter.InstallResult.Installed)
        assertFalse((result as CapturePluginImporter.InstallResult.Installed).replaced)

        val dir = File(store.pluginsDir, "acme.market")
        assertTrue(File(dir, "plugin.json").isFile)
        assertTrue(NetworkCapturePluginRegistry.listPluginIds().contains("external.acme.market"))
        // 装完暂存区就空了，不会在 /data 里留第二份。
        assertTrue(staging.listFiles().isNullOrEmpty())
    }

    @Test
    fun importingTheSameIdAgainReplacesInsteadOfStacking() {
        val store = newStore()
        store.importPack(stageReady(zip("v1.zip", mapOf("plugin.json" to spec(version = 1, name = "Acme v1")))))
        val second = store.importPack(
            stageReady(zip("v2.zip", mapOf("plugin.json" to spec(version = 2, name = "Acme v2")))),
        )
        assertTrue(second is CapturePluginImporter.InstallResult.Installed)
        assertTrue((second as CapturePluginImporter.InstallResult.Installed).replaced)

        assertEquals(1, store.pluginsDir!!.listFiles()!!.count { it.name == "acme.market" })
        val packs = store.snapshotPacks().filter { it.id == "external.acme.market" }
        assertEquals(1, packs.size)
        assertEquals("Acme v2", packs.single().info.title)
        assertEquals(2, packs.single().info.version)
    }

    private fun flowOnly(name: String, version: Int = 1) = """{
        "id":"demo","version":$version,"packages":["com.example"],
        "declaration":{"name":"$name"},
        "flows":[{"id":"open","steps":[{"op":"log","text":"hello"}]}]
    }"""

    @Test
    fun settingsAndAnOpenChatSeeTheSameFlowOnlyPackageAcrossItsLifetime() = runBlocking {
        val assets = tempFolder.newFolder("assets")
        val builtin = File(assets, "factory").apply { mkdirs() }
        File(builtin, "plugin.json").writeText(flowOnly("factory"))
        val store = CapturePluginProfileStore.forDirectory(tempFolder.root, assets)
        val hints = store.scriptHints.produceIn(this)
        suspend fun expect(title: String?) {
            val expected = listOfNotNull(title)
            assertEquals(expected, withTimeout(5_000) { hints.receive() }.map { it.packTitle })
            assertEquals(expected, AppScriptCatalog.hints(store.roots()).map { it.packTitle })
        }
        try {
            expect("factory") // 尚未打开设置或加载注册表。
            val staged = stageReady(zip("flow.zip", mapOf("demo/plugin.json" to flowOnly("custom"))))
            assertEquals(listOf("flow:1"), staged.info.channels)
            store.importPack(staged)
            expect("custom")
            assertEquals(listOf("builtin.demo", "external.demo"), store.loadedPacks.map { it.id })
            assertTrue(store.snapshotEntries().none { it.packageName == "com.example" })
            store.setPackEnabled("external.demo", false)
            expect("factory")
            store.importPack(stageReady(zip("v2.zip", mapOf("plugin.json" to flowOnly("v2", 2)))))
            assertTrue(store.loadedPacks.single { it.isExternal }.info.disabledByUser)
            assertEquals("factory", AppScriptCatalog.hints(store.roots()).single().packTitle)
            store.setPackEnabled("external.demo", true)
            expect("v2")
            assertTrue(store.removePack("external.demo"))
            expect("factory")
            store.setPackEnabled("builtin.demo", false)
            expect(null)
            store.setPackEnabled("builtin.demo", true)
            expect("factory")
        } finally {
            hints.cancel()
        }
    }

    @Test
    fun aLostStagingDirectoryCannotReplaceTheInstalledPack() {
        val store = CapturePluginProfileStore.forDirectory(tempFolder.root)
        val staged = stageReady(zip("demo.zip", mapOf("plugin.json" to flowOnly("original"))))
        store.importPack(staged)
        val replacement = stageReady(zip("v2.zip", mapOf("plugin.json" to flowOnly("new"))))
        store.clearStaging()
        assertTrue(store.importPack(replacement) is CapturePluginImporter.InstallResult.Failed)
        assertEquals("original", AppScriptCatalog.hints(store.roots()).single().packTitle)
    }

    @Test
    fun importingOverAManuallyNamedPackReplacesByManifestIdAndPreservesOtherPacks() {
        val store = CapturePluginProfileStore.forDirectory(tempFolder.root)
        val manual = File(store.pluginsDir, "unrelated-name").apply { mkdirs() }
        File(manual, "plugin.json").writeText(flowOnly("manual"))
        val occupied = File(store.pluginsDir, "demo").apply { mkdirs() }
        File(occupied, "plugin.json").writeText(spec(id = "another"))
        val result = store.importPack(stageReady(zip("demo.zip", mapOf("plugin.json" to flowOnly("replacement")))))
        assertEquals(CapturePluginImporter.InstallResult.Installed("demo", true), result)
        assertEquals("replacement", AppScriptCatalog.hints(store.roots()).single().packTitle)
        assertTrue(store.removePack("external.demo"))
        assertFalse(manual.exists())
        assertEquals("external.another", store.snapshotPacks().single().id)
        val blocked = store.importPack(stageReady(zip("demo.zip", mapOf("plugin.json" to flowOnly("new")))))
        assertTrue(blocked is CapturePluginImporter.InstallResult.Failed)
        assertEquals("external.another", store.snapshotPacks().single().id)
    }

    @Test
    fun updateFollowsTheEffectiveManifestAndRemovalPreservesAnotherDisabledCopy() {
        val store = CapturePluginProfileStore.forDirectory(tempFolder.root)
        val original = File(store.pluginsDir, "demo").apply { mkdirs() }
        val active = File(store.pluginsDir, "z-custom").apply { mkdirs() }
        File(original, "plugin.json").writeText(flowOnly("original"))
        File(active, "plugin.json").writeText(flowOnly("active"))
        fun title() = AppScriptCatalog.hints(store.roots()).singleOrNull()?.packTitle
        assertEquals("active", title())
        store.importPack(stageReady(zip("v2.zip", mapOf("plugin.json" to flowOnly("updated", 2)))))
        assertEquals("updated", title())
        store.setPackEnabled("external.demo", false)
        assertTrue(store.removePack("external.demo"))
        assertFalse(active.exists())
        assertTrue(original.isDirectory)
        assertNull(title())
        store.setPackEnabled("external.demo", true)
        assertEquals("original", title())
    }

    @Test
    fun removingASelectedCopyChecksTheDirectoryAndTheCurrentId() {
        val store = CapturePluginProfileStore.forDirectory(tempFolder.root)
        val original = File(store.pluginsDir, "demo").apply { mkdirs() }
        val active = File(store.pluginsDir, "z-custom").apply { mkdirs() }
        File(original, "plugin.json").writeText(flowOnly("original"))
        File(active, "plugin.json").writeText(flowOnly("active"))
        val selected = store.snapshotPacks().first().info
        assertTrue(store.removePack(selected.id, selected.dir))
        assertFalse(original.exists())
        assertEquals("active", AppScriptCatalog.hints(store.roots()).single().packTitle)
        original.mkdirs()
        File(original, "plugin.json").writeText(spec(id = "replacement"))
        assertFalse(store.removePack(selected.id, selected.dir))
        assertTrue(original.isDirectory)
        assertTrue(active.isDirectory)
    }

    @Test
    fun invalidManifestDirectoryIsNotAnInstallationOfTheSameName() {
        val store = CapturePluginProfileStore.forDirectory(tempFolder.root)
        val dir = File(store.pluginsDir, "demo").apply { mkdirs() }
        val file = File(dir, "plugin.json").apply { writeText("{") }
        val result = store.importPack(stageReady(zip("demo.zip", mapOf("plugin.json" to flowOnly("new")))))
        assertTrue(result is CapturePluginImporter.InstallResult.Failed)
        assertEquals("{", file.readText())
    }

    @Test
    fun aPackWithoutADeclarationIsListedByItsBareId() {
        val store = newStore()
        val bare = """{ "id": "bare.pack", "apiVersion": 1, "packages": ["com.bare.pack"] }"""
        store.importPack(stageReady(zip("bare.zip", mapOf("plugin.json" to bare))))
        val pack = store.snapshotPacks().first { it.id == "external.bare.pack" }
        assertNull(pack.info.title)
        // 列表里不该出现 `external.` 这个注册表前缀。
        assertEquals("bare.pack", pack.displayTitle)
    }

    @Test
    fun reimportingDoesNotSilentlyTurnAPackBackOn() {
        val store = newStore()
        store.importPack(stageReady(zip("v1.zip", mapOf("plugin.json" to spec(version = 1)))))
        store.setPackEnabled("external.acme.market", false)
        assertFalse(store.snapshotPacks().first { it.id == "external.acme.market" }.enabled)

        store.importPack(stageReady(zip("v2.zip", mapOf("plugin.json" to spec(version = 2)))))
        // 关掉是用户的决定，升级不该替他改回去。
        assertFalse(store.snapshotPacks().first { it.id == "external.acme.market" }.enabled)
        assertTrue(NetworkCapturePluginRegistry.listPluginIds().none { it == "external.acme.market" })
    }

    @Test
    fun onlyExternalPackagesCanBeDeleted() {
        val store = newStore()
        store.importPack(stageReady(zip("acme.zip", mapOf("plugin.json" to spec()))))
        val externalDir = File(store.pluginsDir, "acme.market")
        assertTrue(externalDir.isDirectory)

        assertTrue(store.removePack("external.acme.market"))
        assertFalse(externalDir.exists())
        assertFalse(NetworkCapturePluginRegistry.listPluginIds().contains("external.acme.market"))

        // 内置包在 assets 里，删了下次启动又回来——拒绝，让它走「关掉开关」。
        assertFalse(store.removePack("builtin.bosszhipin"))
        assertNotNull(store.builtinPluginsDir)
        assertTrue(NetworkCapturePluginRegistry.listPluginIds().contains("builtin.bosszhipin"))
    }

    @Test
    fun leftoverStagingFromAKilledProcessIsCleanedUp() {
        val stale = File(staging, "import-dead").apply { mkdirs() }
        File(stale, "unpacked").mkdirs()
        CapturePluginImporter.clearStaging(staging)
        assertTrue(staging.listFiles().isNullOrEmpty())
    }
}
