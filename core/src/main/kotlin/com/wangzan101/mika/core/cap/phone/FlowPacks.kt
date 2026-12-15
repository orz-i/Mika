package com.wangzan101.mika.core.cap.phone

import com.agent.use.flow.AppFlow
import com.agent.use.flow.FlowStep
import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/**
 * 插件包里的**图片模板**：一张控件小图，给 Flow 的 `source=template` 用。
 *
 * 声明在 `plugin.json` 的 `templates` 里，文件放在包目录内（推荐 `templates/` 子目录）：
 *
 * ```json
 * "templates": [
 *   {"id": "close-x", "file": "templates/close_x.png", "threshold": 0.88, "refWidth": 1080}
 * ]
 * ```
 *
 * [refWidth] 是截这张图时的屏宽。当前屏宽和它不同时按比例缩放，同一份模板在 1080p、1440p
 * 和折叠屏上都能用；省略时按 1080 理解。模板文件不参与抓包校验，但和插件包同一条边界：
 * 只能是包目录里的相对路径、有大小与尺寸上限。
 */
internal data class PackTemplate(
    val id: String,
    val packId: String,
    val file: File,
    val threshold: Double,
    val refWidth: Int?,
    val scales: List<Double>,
    /** 模板所属包的包名。模型侧按当前前台 App 过滤模板时用。 */
    val packages: List<String>,
)

/**
 * 从插件包目录里读**应用脚本**（`plugin.json` 的 `flows`）与**图片模板**（`templates`）。
 *
 * 和抓包共用一份 `plugin.json`、同一批目录（内置包在 `capture_plugins_builtin/`，
 * 用户包在 `capture_plugins/`）：一个 App 一个包，包里既能写解码规则，也能写操作脚本，
 * 还能带控件截图。这里只读 flows 与 templates，不碰抓包注册表——脚本跑不跑和抓包开不开是两件事。
 *
 * 清单与 API 共用缓存。只跟踪声明过的模板文件，包括尚未放进包里的图片。
 */
internal object FlowPacks {

    /** 单个模板文件的上限。控件小图 512 KiB 已经非常宽松。 */
    private const val MAX_TEMPLATE_BYTES = 512L * 1024

    private val TEMPLATE_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
    private val TEMPLATE_EXT = setOf("png", "jpg", "jpeg", "webp")

    data class Snapshot(
        val flows: List<AppFlow> = emptyList(),
        val errors: List<String> = emptyList(),
        val packs: Int = 0,
        /** 键是 `packId/templateId`：不同包里的同名模板互不覆盖。 */
        val templates: Map<String, PackTemplate> = emptyMap(),
        /** 包自己起的名字（`declaration.name`，「起点读书」）。模型侧按人话对号时用。 */
        val packTitles: Map<String, String> = emptyMap(),
    )

    private var discovered: PluginPackFiles.Snapshot? = null
    private var watched = emptyMap<File, PluginPackFiles.Stamp?>()
    private var cache = Snapshot()

    @Synchronized
    fun load(roots: List<File>): Snapshot {
        val packs = PluginPackFiles.load(roots)
        if (packs === discovered && watched.all { (file, stamp) -> PluginPackFiles.stamp(file) == stamp }) return cache

        val byId = LinkedHashMap<String, AppFlow>()
        val parsedTemplates = LinkedHashMap<String, PackTemplate>()
        val files = mutableMapOf<File, PluginPackFiles.Stamp?>()
        val titles = LinkedHashMap<String, String>()
        val errors = packs.errors.toMutableList()
        for (pack in packs.packs) {
            val parsed = pack.flows
            // 同名脚本由外部包覆盖，模板仍按脚本所属包查找。
            parsed.flows.forEach { byId[it.id] = it }
            errors += parsed.errors
            pack.title?.let { titles[pack.id] = it }
            parseTemplates(pack, errors, parsedTemplates, files)
            parsed.flows.forEach { checkTemplateRefs(it, parsedTemplates, errors) }
        }
        cache = Snapshot(byId.values.toList(), errors, packs.packs.size, parsedTemplates, titles)
        discovered = packs
        watched = files
        return cache
    }

    /**
     * 脚本写了 `source=template` 但模板 id 不在包里，是最难查的一类错：运行期只是永远找不到，
     * trace 里和「这屏没有那个按钮」长得一模一样。加载时就留在 `errors` 里，拼错一眼能看见。
     */
    private fun checkTemplateRefs(
        flow: AppFlow,
        templates: Map<String, PackTemplate>,
        errors: MutableList<String>,
    ) {
        fun selector(query: JsonObject?, path: String) {
            if (query == null || !string(query, "source").equals("template", ignoreCase = true)) return
            val id = string(query, "template")
            val at = "${flow.packId}/${flow.id}$path"
            when {
                id == null -> errors += "$at: template_id_missing"
                "${flow.packId}/$id" !in templates -> errors += "$at: template_unknown($id)"
            }
        }
        fun condition(obj: JsonObject, path: String) {
            selector(obj["query"] as? JsonObject, "$path.query")
            val not = obj["not"] as? JsonObject ?: return
            selector(not["query"] as? JsonObject ?: not, "$path.not")
        }
        fun walk(steps: List<FlowStep>, path: String) {
            steps.forEachIndexed { index, step ->
                val at = "$path#$index:${step.op}"
                condition(step.raw, at)
                // returnto.until 是选择器，loop.until 则是条件。
                (step.raw["until"] as? JsonObject)?.let { until ->
                    if (step.op == "loop") condition(until, "$at.until") else selector(until, "$at.until")
                }
                walk(step.then, "$at.then")
                walk(step.otherwise, "$at.otherwise")
                walk(step.body, "$at.body")
                // `branch` 的子步骤挂在 cases 上，不在 then/otherwise/body 里：
                // 漏掉这一支，case 里写错模板 id 就查不出来，现场表现为「那一路永远不成立」。
                step.cases.forEachIndexed { i, case ->
                    condition(case.whenRaw, "$at.case$i.when")
                    walk(case.then, "$at.case$i")
                }
            }
        }
        walk(flow.steps, "")
    }

    private fun parseTemplates(
        pack: PluginPackFiles.Pack,
        errors: MutableList<String>,
        out: MutableMap<String, PackTemplate>,
        files: MutableMap<File, PluginPackFiles.Stamp?>,
    ) {
        val array = pack.root["templates"] as? JsonArray ?: return
        val packId = pack.id
        array.forEachIndexed { index, element ->
            val obj = element as? JsonObject
            if (obj == null) {
                errors += "$packId/templates#$index: not_object"
                return@forEachIndexed
            }
            val id = string(obj, "id")
            if (id == null || !TEMPLATE_ID.matches(id)) {
                errors += "$packId/templates#$index: bad_id"
                return@forEachIndexed
            }
            val path = string(obj, "file")
            if (path == null) {
                errors += "$packId/templates/$id: missing_file"
                return@forEachIndexed
            }
            val file = resolveTemplateFile(pack.dir, path, files)
            if (file == null) {
                errors += "$packId/templates/$id: bad_file"
                return@forEachIndexed
            }
            val key = "$packId/$id"
            if (out.containsKey(key)) {
                errors += "$packId/templates/$id: duplicate"
                return@forEachIndexed
            }
            val threshold = (obj["threshold"] as? JsonPrimitive)?.doubleOrNull
                ?.takeIf { it > 0.2 && it < 1.0 } ?: 0.86
            val refWidth = (obj["refWidth"] as? JsonPrimitive)?.intOrNull
                ?.takeIf { it in 200..4096 }
            val scales = (obj["scales"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.doubleOrNull?.takeIf { v -> v in 0.2..3.0 } }
                .take(8)
            out[key] = PackTemplate(
                id = id,
                packId = packId,
                file = file,
                threshold = threshold,
                refWidth = refWidth,
                scales = scales,
                packages = pack.packages,
            )
        }
    }

    /** 包目录里的相对路径；绝对路径、`..`、盘符、非图片扩展名、超限的一律不算。 */
    private fun resolveTemplateFile(dir: File, path: String, files: MutableMap<File, PluginPackFiles.Stamp?>): File? {
        val clean = path.replace('\\', '/').trim()
        if (clean.isEmpty() || clean.startsWith("/") || clean.contains(':')) return null
        if (clean.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        val file = File(dir, clean)
        val target = runCatching { file.canonicalFile }.getOrNull() ?: return null
        val base = runCatching { dir.canonicalFile }.getOrNull() ?: return null
        if (!target.path.startsWith(base.path + File.separator)) return null
        if (target.extension.lowercase() !in TEMPLATE_EXT) return null
        val stamp = PluginPackFiles.stamp(file)
        files[file] = stamp
        return target.takeIf { stamp != null && stamp.size in 1..MAX_TEMPLATE_BYTES }
    }

    private fun string(obj: JsonObject, key: String): String? =
        (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    /** 给工具回执与调试用：当前所有模板 id。 */
    fun ids(snapshot: Snapshot): List<String> = snapshot.templates.keys.sorted()
}
