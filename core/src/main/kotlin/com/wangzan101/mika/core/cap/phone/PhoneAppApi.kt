package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.objectArg
import com.wangzan101.mika.core.tool.str
import com.wangzan101.mika.core.uistate.session
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * 打插件包声明的接口（`plugin.json` 的 `apis`）。
 *
 * 和 `phone_run_flow` 是一对：那个点界面，这个打接口。有了它，「查一家企业的工商信息」
 * 从「打开 App → 搜索 → 点结果 → 等广告 → 读屏」变成一次带参数的工具调用，
 * 而且接口契约写在插件包里，现场能改。
 *
 * 登录态不是每次让模型念：首次给 `token` 之后落在 `filesDir/app_api/tokens.json`，
 * 后面按 `tokenRef` 自动带；服务端在响应头下发新 token 时顺手换掉（风鸟就是这样续期的）。
 */
internal object PhoneAppApi : PhoneTool {
    override val verb = Verb.PhoneGetNetworkResponse
    override val risk = Risk.Read
    override val label = "调应用接口"
    override val offScreen = true

    override val def = ToolDef(
        "phone_app_api",
        Prompts.tool("phone_app_api"),
        mapOf(
            "api" to str("API id declared by the app's plugin package. Empty: list what this app offers."),
            "params" to objectArg("API parameters as a JSON object, e.g. {\"searchKey\":\"腾讯\"}. Keys the recipe declares."),
            "token" to str("Login token for this app, if you have one. Saved after the first call; omit afterwards."),
            "app" to str("Package name. Empty: the app on screen."),
            "all" to str("Set \"1\" to list every packaged API, not just the current app's."),
        ),
    )

    override fun available(ctx: ToolContext): Boolean = ctx.config.appApiDir != null

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution = ctx.session.textOnly {
        try {
            run(a, ctx)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            // 配方是外部数据，解析炸了不该把任务带走。
            failure(t.message ?: t::class.simpleName.orEmpty())
        }
    }

    private suspend fun run(a: Args, ctx: ToolContext): ToolExecution {
        val dir = ctx.config.appApiDir ?: return failure("api_unavailable")
        val snapshot = ApiPacks.load(ctx.phone.screen.flowPackRoots)
        if (snapshot.apis.isEmpty()) {
            return ToolExecution(buildJsonObject {
                put("ok", false)
                put("error", "no_apis")
                put("packs", snapshot.packs)
                put("parseErrors", JsonArray(snapshot.errors.map(::JsonPrimitive)))
            })
        }

        val app = a.str("app", max = 200)?.trim()?.takeIf { it.isNotEmpty() } ?: foreground(ctx)
        val listAll = a.str("all", max = 4) == "1"
        val candidates = if (listAll) snapshot.apis else snapshot.apis.filter { it.matchesPackage(app) }
        val wanted = a.str("api", max = 80)?.trim()?.takeIf { it.isNotEmpty() }

        if (wanted == null) {
            return ToolExecution(buildJsonObject {
                put("ok", true)
                put("app", app ?: "")
                put("apis", buildJsonArray {
                    candidates.forEach { api ->
                        add(buildJsonObject {
                            put("id", api.id)
                            put("title", api.title)
                            put("pack", api.packId)
                            api.description.takeIf { it.isNotEmpty() }?.let { put("description", it) }
                            put("params", buildJsonArray {
                                api.steps.flatMap { it.params.entries }.forEach { (name, p) ->
                                    add(buildJsonObject {
                                        put("name", name)
                                        put("type", p.type)
                                        if (p.required) put("required", true)
                                        p.defaultValue?.let { put("default", it) }
                                    })
                                }
                            })
                        })
                    }
                })
            })
        }

        val api = snapshot.apis.firstOrNull { it.id.equals(wanted, ignoreCase = true) }
            ?: return ToolExecution(buildJsonObject {
                put("ok", false)
                put("error", "api_not_found")
                put("api", wanted)
                put("apis", JsonArray(candidates.map { JsonPrimitive(it.id) }))
            })

        val params = a.obj("params")?.entries
            ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }
            ?.toMap()
            .orEmpty()

        val runner = AppApiRunner(AppApiTokens(dir))
        val result = runner.execute(api, params, a.str("token", max = 4096))

        return ToolExecution(buildJsonObject {
            put("ok", result.ok)
            put("api", api.id)
            put("pack", api.packId)
            put("status", result.status)
            result.error?.let { put("error", it) }
            put("tokenState", result.tokenState)
            if (result.rotated) put("tokenRotated", true)
            result.bound.forEach { (k, v) -> put("bound.$k", v) }
            put("steps", buildJsonArray {
                result.steps.forEach { s ->
                    add(buildJsonObject {
                        put("id", s.id)
                        put("status", s.status)
                        put("ms", s.ms)
                        put("bytes", s.body.length)
                    })
                }
            })
            val payload = result.json
            when {
                payload != null -> put("data", payload)
                result.body.isNotEmpty() -> put("body", result.body.take(4000))
            }
            // 少一次试错：把「为什么失败、下一步该做什么」直接写进结果。
            // 配方自己带说明时以它为准——那是写包的人对这个 App 的判断，比通用文案准。
            (result.message.takeIf { it.isNotEmpty() } ?: when (result.error) {
                "need_token" -> "没有登录态。先用 phone_get_network_response 抓一次该 App 带 authorization 的请求，把值传给 token。"
                "token_rejected" -> "token 被拒（可能已失效）。重新抓一次新的 authorization 传进来。"
                // HTTP 200 但业务拒绝：这类失败只看状态码看不出来，配方里的 errors 规则认得它
                "need_login" -> "HTTP 通了但业务拒绝了，这次没有数据。拿到有效登录态再调一次。"
                else -> null
            })?.let { put("hint", it) }
        })
    }

    private suspend fun foreground(ctx: ToolContext): String? {
        val sub = ctx.sub ?: return null
        val result = runCatching {
            sub.run(Part.ToolCall("${ctx.callId}.api", "phone_diagnose", "{}"))
        }.getOrNull() ?: return null
        return (result.content["currentApp"] as? JsonPrimitive)?.contentOrNull
    }

    private fun failure(error: String) = ToolExecution(buildJsonObject {
        put("ok", false)
        put("error", error)
    })
}
