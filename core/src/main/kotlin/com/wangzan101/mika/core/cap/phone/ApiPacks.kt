package com.wangzan101.mika.core.cap.phone

import com.agent.use.api.AppApi
import com.agent.use.api.AppApiSpec
import java.io.File

/**
 * 从插件包目录里读**接口脚本**（`plugin.json` 的 `apis`）。
 *
 * 和 `FlowPacks` 共用同一批目录、同一份 `plugin.json`：包里写解码规则（抓包）、
 * 写操作脚本（点界面）、写接口脚本（打接口），三种能力互不依赖。
 *
 * 缓存键仍然是「每份 plugin.json 的路径 + 修改时间 + 大小」。插件包是用户能改的文件，
 * 改了就该立刻生效，不能只认路径。
 */
internal object ApiPacks {

    data class Snapshot(
        val apis: List<AppApi> = emptyList(),
        val errors: List<String> = emptyList(),
        val packs: Int = 0,
    ) {
        fun forPackage(pkg: String?): List<AppApi> = apis.filter { it.matchesPackage(pkg) }
    }

    private var cacheKey: String = ""
    private var cache = Snapshot()

    fun load(roots: List<File>): Snapshot {
        val files = roots.filter { it.isDirectory }.flatMap { root ->
            root.listFiles().orEmpty()
                .filter { it.isDirectory }
                .mapNotNull { dir -> File(dir, "plugin.json").takeIf(File::isFile)?.let { dir to it } }
                .sortedBy { it.first.name }
        }
        val key = files.joinToString("|") { (dir, file) -> "${dir.absolutePath}:${file.lastModified()}:${file.length()}" }
        if (key == cacheKey) return cache

        val parsed = ArrayList<AppApi>()
        val errors = ArrayList<String>()
        for ((dir, file) in files) {
            val rootName = dir.parentFile?.name.orEmpty()
            val origin = if (rootName.endsWith("_builtin")) "builtin" else "external"
            val packId = "$origin.${dir.name}"
            val text = runCatching { file.readText() }.getOrNull()
            if (text == null) {
                errors += "$packId: unreadable"
                continue
            }
            val result = AppApiSpec.parsePack(text, packId)
            parsed += result.apis
            errors += result.errors
        }
        // 用户包覆盖内置包：同一个 api id 以外部目录里的为准（外部目录排在后面）。
        val byId = LinkedHashMap<String, AppApi>()
        parsed.forEach { byId[it.id] = it }
        val apis = byId.values.toList()
        cache = Snapshot(apis, errors, files.size)
        cacheKey = key
        return cache
    }
}
