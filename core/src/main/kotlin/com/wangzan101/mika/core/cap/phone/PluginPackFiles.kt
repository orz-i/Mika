package com.wangzan101.mika.core.cap.phone

import com.agent.use.api.AppApiSpec
import com.agent.use.flow.AppFlowSpec
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

/** 设置、Flow 和 API 共用磁盘上的开关。清单发现不要求手机已连接或抓包注册表已初始化。 */
object PluginPackFiles {
    const val STATE_FILE_NAME = "capture_plugin_state.txt"

    fun disabledIds(file: File?): Set<String> {
        if (file == null || !file.isFile) return emptySet()
        return file.useLines { lines ->
            lines.map { it.substringBefore('#').trim() }.filter(String::isNotEmpty).toSet()
        }
    }

    // 与 AAU ExternalCapturePluginLoader 的声明式清单契约一致。core 是 JVM 模块，不依赖 Android。
    private const val MAX_SPEC_BYTES = 512 * 1024
    private val idPattern = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
    private val packagePattern = Regex("[A-Za-z0-9_*]+(\\.[A-Za-z0-9_*]+)*")

    internal class Pack(
        val dir: File,
        val id: String,
        val root: JsonObject,
        val enabled: Boolean,
        val packages: List<String>,
        val title: String?,
    ) {
        val flows by lazy { AppFlowSpec.parsePack(root, id) }
        val apis by lazy { AppApiSpec.parsePack(root, id) }
    }

    internal class Snapshot(val packs: List<Pack>, val errors: List<String>)

    /** 改名覆盖时长度和时间可能相同，文件系统提供的文件标识也参与比较。 */
    internal data class Stamp(val modified: FileTime, val size: Long, val key: Any?)

    internal fun stamp(file: File): Stamp? = runCatching {
        val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        if (attrs.isRegularFile) Stamp(attrs.lastModifiedTime(), attrs.size(), attrs.fileKey()) else null
    }.getOrNull()

    private data class Source(val file: File, val stamp: Stamp)
    private var cache = emptyMap<Source, Result<Pack>>()
    private var disabled = emptySet<String>()
    private var snapshot = Snapshot(emptyList(), emptyList())

    /** 只扫根下的直接子目录。按清单复用解析结果，开关变化只重建可见列表。 */
    @Synchronized
    internal fun load(roots: List<File>): Snapshot {
        val dirs = roots.distinct().sortedBy { !it.name.endsWith("_builtin") }
        val off = dirs.map { File(it.parentFile, STATE_FILE_NAME) }.distinct().flatMapTo(mutableSetOf()) {
            runCatching { disabledIds(it) }.getOrDefault(emptySet())
        }
        val sources = dirs.flatMap { root ->
            root.listFiles().orEmpty().filterNot { it.name.startsWith('.') }.sortedBy { it.name }
                .mapNotNull { dir ->
                    val file = File(dir, "plugin.json")
                    stamp(file)?.let { Source(file, it) }
                }
        }
        if (off == disabled && sources == cache.keys.toList()) return snapshot

        cache = sources.associateWith { source -> cache[source] ?: runCatching { read(source) } }
        disabled = off
        val visible = linkedMapOf<String, Pack>()
        val errors = mutableListOf<String>()
        for ((source, result) in cache) {
            val pack = result.getOrNull()
            if (pack == null) {
                errors += "${prefix(source.file)}${source.file.parentFile.name}: ${result.exceptionOrNull()?.message ?: "invalid_json"}"
                continue
            }
            if (!pack.enabled || pack.id in off) continue
            val api = (pack.root["apiVersion"] as? JsonPrimitive)?.intOrNull ?: 1
            if (api != AppFlowSpec.API_VERSION) {
                errors += "${pack.id}: unsupported_api_$api"
                continue
            }
            // AAU 按目录名顺序注册，同源同 id 只留下最后一个启用的包。
            visible.remove(pack.id)
            visible[pack.id] = pack
        }
        return Snapshot(visible.values.toList(), errors).also { snapshot = it }
    }

    private fun prefix(file: File) = if (file.parentFile.parentFile.name.endsWith("_builtin")) "builtin." else "external."

    private fun read(source: Source): Pack {
        val file = source.file
        require(source.stamp.size <= MAX_SPEC_BYTES) { "spec_too_large:${source.stamp.size}" }
        val text = runCatching { file.readText() }.getOrElse { error("unreadable") }
        val root = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrElse { error("invalid_json") }
        val id = (root["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        require(idPattern.matches(id)) { "spec_invalid_id:$id" }
        val packages = (root["packages"] as? JsonArray).orEmpty().mapNotNull {
            (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim()?.takeIf(String::isNotEmpty)
        }.distinct()
        require(packages.isNotEmpty()) { "spec_no_packages" }
        packages.firstOrNull { !packagePattern.matches(it) }?.let { error("spec_invalid_package:$it") }
        val enabled = (root["enabled"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: true
        val title = ((root["declaration"] as? JsonObject)?.get("name") as? JsonPrimitive)
            ?.takeIf { it.isString }?.content?.trim()?.takeIf(String::isNotEmpty)
        return Pack(file.parentFile, prefix(file) + id, root, enabled, packages, title)
    }
}
