package com.wangzan101.mika.core.cap.phone

import com.agent.use.api.AppApi
import java.io.File

/**
 * 从插件包目录里读**接口脚本**（`plugin.json` 的 `apis`）。
 *
 * 和 `FlowPacks` 共用同一批目录、同一份 `plugin.json`：包里写解码规则（抓包）、
 * 写操作脚本（点界面）、写接口脚本（打接口），三种能力互不依赖。
 *
 * 与 Flow 共用已解析的清单和启停状态，接口脚本按需解析。
 */
internal object ApiPacks {

    data class Snapshot(
        val apis: List<AppApi> = emptyList(),
        val errors: List<String> = emptyList(),
        val packs: Int = 0,
    ) {
        fun forPackage(pkg: String?): List<AppApi> = apis.filter { it.matchesPackage(pkg) }
    }

    private var cache = Snapshot()
    private var discovered: PluginPackFiles.Snapshot? = null

    @Synchronized
    fun load(roots: List<File>): Snapshot {
        val packs = PluginPackFiles.load(roots)
        if (packs === discovered) return cache

        val byId = LinkedHashMap<String, AppApi>()
        val errors = packs.errors.toMutableList()
        for (pack in packs.packs) {
            val result = pack.apis
            result.apis.forEach { byId[it.id] = it }
            errors += result.errors
        }
        cache = Snapshot(byId.values.toList(), errors, packs.packs.size)
        discovered = packs
        return cache
    }
}
