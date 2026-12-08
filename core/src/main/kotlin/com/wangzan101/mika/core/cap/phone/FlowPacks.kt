package com.wangzan101.mika.core.cap.phone

import com.agent.use.flow.AppFlow
import com.agent.use.flow.AppFlowSpec
import com.agent.use.flow.FlowStep
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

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
 * 每次按「每份 plugin.json 的路径 + 修改时间 + 大小 + 模板目录内容」判断要不要重读。
 * 插件包是用户能改的文件，缓存不能只认路径；换掉一张模板图也要立刻生效。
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

    private var cacheKey: String = ""
    private var cache = Snapshot()

    @Synchronized
    fun load(roots: List<File>): Snapshot {
        val files = roots.filter { it.isDirectory }.flatMap { root ->
            root.listFiles().orEmpty()
                .filter { it.isDirectory }
                .mapNotNull { dir -> File(dir, "plugin.json").takeIf(File::isFile)?.let { dir to it } }
                .sortedBy { it.first.name }
        }
        val key = files.joinToString("|") { (dir, file) -> packStamp(dir, file) }
        if (key == cacheKey) return cache

        val parsedFlows = ArrayList<AppFlow>()
        val parsedTemplates = LinkedHashMap<String, PackTemplate>()
        val titles = LinkedHashMap<String, String>()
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
            val parsed = AppFlowSpec.parsePack(text, packId)
            parsedFlows += parsed.flows
            errors += parsed.errors
            val root = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
            if (root != null) {
                string(root["declaration"] as? JsonObject ?: JsonObject(emptyMap()), "name")?.let { titles[packId] = it }
                parseTemplates(root, dir, packId, errors, parsedTemplates)
            }
            // 模板表要先于脚本引用检查准备好，所以放这里而不是循环里就地做。
            parsed.flows.forEach { checkTemplateRefs(it, parsedTemplates, errors) }
        }
        // 用户包覆盖内置包：同一个 flow id 以外部目录里的为准（外部目录排在后面）。
        // 这样「现场改 JSON 试新文案」不用先删内置包，也不会因为 id 重复被判 flow_ambiguous。
        val byId = LinkedHashMap<String, AppFlow>()
        parsedFlows.forEach { byId[it.id] = it }
        val flows = byId.values.toList()
        cache = Snapshot(flows, errors, files.size, parsedTemplates, titles)
        cacheKey = key
        return cache
    }

    /** 一份包的重读判据：plugin.json、包目录本身，以及包内每个文件（模板图换了也要生效）。 */
    private fun packStamp(dir: File, spec: File): String {
        val contents = dir.walkTopDown()
            .filter { it.isFile && it.name != "plugin.json" }
            .sortedBy { it.path }
            .joinToString(",") { "${it.relativeTo(dir).path}:${it.lastModified()}:${it.length()}" }
        return "${dir.absolutePath}:${dir.lastModified()}:${spec.lastModified()}:${spec.length()}:$contents"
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
        fun walk(steps: List<FlowStep>, path: String) {
            steps.forEachIndexed { index, step ->
                val at = "$path#$index:${step.op}"
                // `until` 也是选择器（`returnto` 用它把「到家」从包名收紧到页面），
                // 写错模板 id 在同一屏上的表现和 `query` 完全一样，得一起查。
                listOf("query", "until").forEach { key ->
                    val query = step.raw[key] as? JsonObject ?: return@forEach
                    if ((query["source"] as? JsonPrimitive)?.contentOrNull != "template") return@forEach
                    val id = (query["template"] as? JsonPrimitive)?.contentOrNull?.trim()
                    when {
                        id.isNullOrEmpty() -> errors += "${flow.packId}/${flow.id}$at.$key: template_id_missing"
                        !templates.containsKey("${flow.packId}/$id") ->
                            errors += "${flow.packId}/${flow.id}$at.$key: template_unknown($id)"
                    }
                }
                walk(step.then, "$at.then")
                walk(step.otherwise, "$at.otherwise")
                walk(step.body, "$at.body")
                // `branch` 的子步骤挂在 cases 上，不在 then/otherwise/body 里：
                // 漏掉这一支，case 里写错模板 id 就查不出来，现场表现为「那一路永远不成立」。
                step.cases.forEachIndexed { i, case ->
                    walk(case.then, "$at.case$i")
                }
            }
        }
        walk(flow.steps, "")
    }

    private fun parseTemplates(
        root: JsonObject,
        dir: File,
        packId: String,
        errors: MutableList<String>,
        out: MutableMap<String, PackTemplate>,
    ) {
        val array = root["templates"] as? JsonArray ?: return
        val packages = stringList(root, "packages")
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
            val file = resolveTemplateFile(dir, path)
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
                packages = packages,
            )
        }
    }

    /** 包目录里的相对路径；绝对路径、`..`、盘符、非图片扩展名、超限的一律不算。 */
    private fun resolveTemplateFile(dir: File, path: String): File? {
        val clean = path.replace('\\', '/').trim()
        if (clean.isEmpty() || clean.startsWith("/") || clean.contains(':')) return null
        if (clean.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        val target = runCatching { File(dir, clean).canonicalFile }.getOrNull() ?: return null
        val base = runCatching { dir.canonicalFile }.getOrNull() ?: return null
        if (!target.path.startsWith(base.path + File.separator)) return null
        if (!target.isFile) return null
        if (target.length() <= 0 || target.length() > MAX_TEMPLATE_BYTES) return null
        if (target.extension.lowercase() !in TEMPLATE_EXT) return null
        return target
    }

    private fun string(obj: JsonObject, key: String): String? =
        (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    private fun stringList(obj: JsonObject, key: String): List<String> = when (val value = obj[key]) {
        is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
        is JsonPrimitive -> value.contentOrNull?.split(',')?.map(String::trim)?.filter(String::isNotEmpty).orEmpty()
        else -> emptyList()
    }

    /** 给工具回执与调试用：当前所有模板 id。 */
    fun ids(snapshot: Snapshot): List<String> = snapshot.templates.keys.sorted()
}
