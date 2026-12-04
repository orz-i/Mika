package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.str
import com.wangzan101.mika.core.uistate.Located
import com.wangzan101.mika.core.uistate.LocalIconRegion
import com.wangzan101.mika.core.uistate.ScreenTemplate
import com.wangzan101.mika.core.uistate.TemplateResult
import com.wangzan101.mika.core.uistate.located
import com.wangzan101.mika.core.uistate.locatedInfo
import com.wangzan101.mika.core.uistate.screen
import com.wangzan101.mika.core.uistate.session
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 在屏上找插件包里的图片模板。
 *
 * 存在的场景：OCR 认不出图标、自定义字体、被裁掉的半个字；无障碍树里 H5 按钮没有名字。
 * 这类控件人一眼能找到，文字层却一无所有——一张小图比任何描述都可靠。
 *
 * 模板来自插件包（`plugin.json` 的 `templates`），模型不能凭空生成模板；找回来的点按 `find_visually`
 * 同一套编号登记，`phone_tap` 点它时会重新截图核对画面没变。
 */
internal object PhoneMatchTemplate : PhoneTool {
    override val verb = Verb.FindTemplate
    override val risk = Risk.Read
    override val label = "查找图片模板"
    override val routable = false
    override val yieldsToSteer = true

    override val def = ToolDef(
        "phone_match_template",
        Prompts.tool("phone_match_template"),
        mapOf(
            "template" to str("Template id from the app's plugin pack; packId/id when two packs share an id."),
            "region" to str("whole (default), top or bottom third.", listOf("whole", "top", "bottom")),
        ),
        listOf("template"),
    )

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val wanted = a.str("template", max = 80)?.trim()?.takeIf(String::isNotEmpty)
            ?: return failure("missing_template")
        val region = when (a.str("region", max = 16) ?: "whole") {
            "top" -> LocalIconRegion.Top
            "bottom" -> LocalIconRegion.Bottom
            else -> LocalIconRegion.Whole
        }
        val limit = 5

        if (ctx.screen.isProtected()) return miss("protected_content", TemplateResult.Miss.Protected.message)
        val snapshot = FlowPacks.load(ctx.screen.flowPackRoots)
        if (snapshot.templates.isEmpty()) {
            return miss("no_templates", "No plugin pack on this phone declares an image template.")
        }
        val app = ctx.session.lastSnapshot?.packageName
        val exact = snapshot.templates[wanted]
        val candidates = if (exact != null) listOf(exact) else snapshot.templates.values.filter { it.id == wanted }
        val scoped = if (candidates.size > 1 && app != null) {
            candidates.filter { t -> t.packages.any { it == "*" || it.equals(app, ignoreCase = true) } }
        } else candidates
        if (scoped.isEmpty()) {
            return failure("template_not_found", "available" to JsonArray(FlowPacks.ids(snapshot).take(30).map(::JsonPrimitive)))
        }
        if (scoped.size > 1) {
            return failure("template_ambiguous", "matches" to JsonArray(scoped.map { JsonPrimitive("${it.packId}/${it.id}") }))
        }
        val spec = scoped.single()
        val bytes = runCatching { spec.file.readBytes() }.getOrNull()
            ?: return failure("template_unreadable")
        val result = try {
            ctx.screen.matchTemplate(
                ScreenTemplate(
                    id = spec.id,
                    image = bytes,
                    threshold = spec.threshold,
                    refWidth = spec.refWidth,
                    scales = spec.scales,
                ),
                region,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return miss("template_unavailable", TemplateResult.Miss.Unavailable.message)
        }
        if (result is TemplateResult.Miss) return miss(result.reason, result.message)

        val matches = (result as TemplateResult.Found).matches.take(limit)
        // 编号要能点：拿一张当前截图算哈希，点之前 `phone_tap` 会重新截图核对。
        val ops = ctx.config.vision?.ops
        val png = if (ops != null) runCatching { ctx.screen.screenshotPng() }.getOrNull() else null
        val hash = png?.let { runCatching { ops!!.aHash(it) }.getOrNull() }
        return ToolExecution(buildJsonObject {
            put("ok", true)
            put("found", true)
            put("template", spec.id)
            put("pack", spec.packId)
            put("count", matches.size)
            put("matches", buildJsonArray {
                matches.forEach { box ->
                    add(buildJsonObject {
                        hash?.let { h ->
                            val (ref, snapshotId) = ctx.located.put(box.centerX, box.centerY, h)
                            ctx.locatedInfo[ref] = Located("template ${spec.id}", null, null, unverified = true)
                            put("ref", ref)
                            put("snapshotId", snapshotId)
                        }
                        put("score", box.score)
                        put("box", buildJsonArray {
                            add(JsonPrimitive(box.left)); add(JsonPrimitive(box.top))
                            add(JsonPrimitive(box.right)); add(JsonPrimitive(box.bottom))
                        })
                        put("center", buildJsonArray { add(JsonPrimitive(box.centerX)); add(JsonPrimitive(box.centerY)) })
                        put("unverified", true)
                    })
                }
            })
        })
    }

    private fun miss(reason: String, message: String) = ToolExecution(buildJsonObject {
        put("ok", true)
        put("found", false)
        put("reason", reason)
        put("message", message)
    })

    private fun failure(error: String, vararg extra: Pair<String, JsonElement>) =
        ToolExecution(buildJsonObject {
            put("ok", false)
            put("error", error)
            extra.forEach { (k, v) -> put(k, v) }
        })
}
