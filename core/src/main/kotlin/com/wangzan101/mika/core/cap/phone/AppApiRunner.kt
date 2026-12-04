package com.wangzan101.mika.core.cap.phone

import com.agent.use.api.ApiStep
import com.agent.use.api.AppApi
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 跑插件包里的**接口脚本**（`apis`）。
 *
 * 只做 HTTP，不碰界面。三件额外的事都围绕「登录态会过期」：
 *
 * 1. **令牌仓储**：按 `包 id + tokenRef` 存最近一次可用的令牌，脚本不用每次都让模型把
 *    token 念一遍（长 JWT 一旦进上下文，后面每一轮都在重复付费）。
 * 2. **轮换**：风鸟这类服务端会在响应头里下发新 token（`token`）。抓到就存起来，
 *    等于每次调用都顺手把会话往后推一段。
 * 3. **过期判断**：解 JWT 的 `exp`，只用来在结果里标注 `tokenState`——**不拿来提前拒绝**。
 *    风鸟的 `exp` 是客户端写的，实测服务端认的 token 早就过了那个时间；本地拦一次就
 *    白丢一个能用的会话。真正作数的是服务端的 401/403。
 *
 * 不做的事：不自动登录、不猜密码、不绕过验证码。会话真过期了，只能让用户在 App 里
 * 登一次，再把新 token 交给工具。
 */
internal class AppApiRunner(
    private val tokens: AppApiTokens,
    private val timeoutMs: Int = 20_000,
) {

    data class StepRun(
        val id: String,
        val status: Int,
        val ms: Long,
        val body: String,
        val json: JsonElement?,
    )

    data class Result(
        val ok: Boolean,
        val status: Int,
        val error: String? = null,
        /** 配方自带的说明（`errors[].message`），比错误码更好让模型理解。 */
        val message: String = "",
        val body: String = "",
        val json: JsonElement? = null,
        val bound: Map<String, String> = emptyMap(),
        val steps: List<StepRun> = emptyList(),
        val tokenState: String = "",
        val rotated: Boolean = false,
        val tokenRef: String = "",
    )

    fun execute(
        api: AppApi,
        params: Map<String, String>,
        tokenArg: String?,
        explicitTokenRef: String? = null,
    ): Result {
        val bound = LinkedHashMap<String, String>()
        val runs = ArrayList<StepRun>(api.steps.size)
        var tokenRef = explicitTokenRef.orEmpty()
        var token = tokenArg?.trim()?.takeIf { it.isNotEmpty() }
        var rotated = false

        for (step in api.steps) {
            val auth = step.auth
            if (auth != null) {
                if (tokenRef.isEmpty()) tokenRef = auth.tokenRef.ifEmpty { api.packId }
                if (token == null) token = tokens.get(api.packId, tokenRef)
                // 模型这次给的 token 直接落盘：长 JWT 不该在每一轮上下文里重复出现。
                if (tokenArg != null && tokenRef.isNotEmpty()) tokens.put(api.packId, tokenRef, tokenArg)
            }

            val state = tokenState(token)
            // 本地 `exp` 只当提示，不当命令：风鸟的 `exp` 是客户端自己写的，实测服务端认的
            // token 早过了这个时间（`auth/tokens/check` 仍回 `isExpired:false`）。提前拦下来
            // 等于白拒一个能用的会话，所以照常发请求——401/403 才是权威答案。
            // 真过期了，服务端会回 401，一样会走到 `token_rejected`。

            val resolved = resolve(step, params, bound, allowExtra = api.steps.size == 1)
            if (resolved.missing != null) {
                return Result(false, 0, error = "missing_param:${resolved.missing}", steps = runs, tokenState = state, tokenRef = tokenRef)
            }

            val url = buildUrl(api, step, resolved)
            val body = if (step.encoding == "none") null else encodeBody(step, resolved)
            val headers = LinkedHashMap<String, String>()
            headers.putAll(step.headers)
            headers["accept-encoding"] = "identity"
            when (step.encoding) {
                "json" -> headers["content-type"] = "application/json; charset=utf-8"
                "form" -> headers["content-type"] = "application/x-www-form-urlencoded"
            }
            val hadToken = !token.isNullOrEmpty()
            if (hadToken && auth != null) headers[auth.header] = auth.value(token!!)

            val started = System.currentTimeMillis()
            val raw = try {
                http(step.method, url, body, headers)
            } catch (t: Throwable) {
                return Result(false, 0, error = "http_failed:${t.message ?: t::class.simpleName}", steps = runs, tokenState = state, tokenRef = tokenRef)
            }
            val ms = System.currentTimeMillis() - started

            // 轮换：服务端在响应头里给新 token 就换掉，别等过期。
            raw.headers["token"]?.trim()?.takeIf { it.length > 20 }?.let { next ->
                if (hadToken) {
                    token = next
                    rotated = true
                    if (tokenRef.isNotEmpty()) tokens.put(api.packId, tokenRef, next)
                }
            }

            val json = runCatching { Json.parseToJsonElement(raw.body) }.getOrNull()
            runs += StepRun(step.id, raw.status, ms, raw.body, json)

            if (raw.status == 401 || raw.status == 403) {
                val hint = when {
                    !hadToken -> "need_token"
                    else -> "token_rejected"
                }
                return Result(false, raw.status, error = hint, body = raw.body, json = json, steps = runs, tokenState = tokenState(token), tokenRef = tokenRef)
            }
            if (raw.status !in 200..299) {
                return Result(false, raw.status, error = "http_${raw.status}", body = raw.body, json = json, steps = runs, tokenState = tokenState(token), tokenRef = tokenRef)
            }

            // HTTP 200 不等于成功。风鸟没登录时回 `code:20000 + data.state:"limit:tourist"`，
            // 只看状态码就会把「游客额度用完」当成功，模型拿着空数据硬说查到了。
            step.errors.firstOrNull { matches(it, json) }?.let { hit ->
                return Result(
                    false, raw.status, error = hit.code, message = hit.message,
                    body = raw.body, json = json, steps = runs, tokenState = tokenState(token), tokenRef = tokenRef,
                )
            }

            // 绑定字段给后面几步用；抽不到不算错，让下一步的 missing_param 说话。
            step.bind.forEach { (name, path) -> extract(json, path)?.let { bound[name] = it } }
        }

        val last = runs.lastOrNull()
        return Result(
            ok = true,
            status = last?.status ?: 0,
            body = last?.body.orEmpty(),
            json = last?.json,
            bound = bound,
            steps = runs,
            tokenState = tokenState(token),
            rotated = rotated,
            tokenRef = tokenRef,
        )
    }

    // ---- 参数 ----

    private class Resolved(
        val values: Map<String, String>,
        val missing: String?,
    )

    /**
     * @param allowExtra 允许把没声明的入参一起发出去。只在**单步**配方上开：那种情况下多带一个
     * 参数最多被服务端忽略，还能让模型临时加个包作者没想到的筛选条件。多步链不能开——
     * 详情链第一步的 `businessId`/`name` 会跟着漏进第二步的查询串，而第二步的接口根本不认识它们。
     */
    private fun resolve(step: ApiStep, input: Map<String, String>, bound: Map<String, String>, allowExtra: Boolean): Resolved {
        val values = LinkedHashMap<String, String>()
        for ((name, spec) in step.params) {
            val raw = input[name]
                ?: bound[name]
                ?: spec.defaultValue?.let { fillTemplate(it, input, bound) }
            val value = raw ?: if (spec.required) return Resolved(values, name) else ""
            values[name] = value
        }
        if (allowExtra) input.forEach { (k, v) -> if (k !in values) values[k] = v }
        return Resolved(values, null)
    }

    private fun fillTemplate(text: String, input: Map<String, String>, bound: Map<String, String>): String {
        if (!text.contains("\${")) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val start = text.indexOf("\${", i)
            val end = if (start < 0) -1 else text.indexOf('}', start + 2)
            if (start < 0 || end < 0) {
                out.append(text, i, text.length)
                break
            }
            out.append(text, i, start)
            val key = text.substring(start + 2, end)
            out.append(input[key] ?: bound[key] ?: "")
            i = end + 1
        }
        return out.toString()
    }

    private fun buildUrl(api: AppApi, step: ApiStep, resolved: Resolved): String {
        val path = fillTemplate(step.path, resolved.values, emptyMap())
        val absolute = if (path.startsWith("http")) path
        else api.baseUrl.trimEnd('/') + (if (path.startsWith("/")) path else "/$path")

        val query = StringBuilder()
        if (step.method == "GET" || step.encoding == "none") {
            for ((name, value) in resolved.values) {
                if (value.isEmpty() || isPathParam(step, name)) continue
                query.append(if (query.isEmpty()) "" else "&").append(enc(name)).append('=').append(enc(value))
            }
            for ((name, value) in step.const) {
                query.append(if (query.isEmpty()) "" else "&").append(enc(name)).append('=').append(enc(value))
            }
        }
        if (query.isEmpty()) return absolute
        return absolute + (if ('?' in absolute) "&" else "?") + query
    }

    /** 写在 path 里的参数（`${dim}`）不再重复进查询串或请求体。 */
    private fun isPathParam(step: ApiStep, name: String): Boolean {
        val spec = step.params[name]
        if (spec != null && spec.inWhere == "path") return true
        return step.path.contains("\${$name}")
    }

    private fun encodeBody(step: ApiStep, resolved: Resolved): String {
        val pairs = LinkedHashMap<String, String>()
        resolved.values.forEach { (k, v) -> if (!isPathParam(step, k)) pairs[k] = v }
        pairs.putAll(step.const)
        return if (step.encoding == "json") {
            // 按声明的类型出值：`pageSize` 声明成 number 就得发 `10` 而不是 `"10"`。
            // 服务端对这种差别往往不报错，只是静默忽略——和参数名写错时一样的症状。
            JsonObject(pairs.mapValues { (k, v) -> jsonValue(step.params[k]?.type, v) }).toString()
        } else {
            pairs.entries.filter { it.value.isNotEmpty() || it.key in step.const.keys }
                .joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        }
    }

    private fun jsonValue(type: String?, value: String): JsonPrimitive = when (type) {
        "number" -> value.toDoubleOrNull()?.let { d ->
            // 整数就发整数：`10.0` 有些后端也不认。
            if (d == Math.floor(d) && !d.isInfinite()) JsonPrimitive(d.toLong()) else JsonPrimitive(d)
        } ?: JsonPrimitive(value)
        "bool" -> JsonPrimitive(value.equals("true", ignoreCase = true) || value == "1")
        else -> JsonPrimitive(value)
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    // ---- 响应 ----

    private class Raw(val status: Int, val body: String, val headers: Map<String, String>)

    private fun http(method: String, url: String, body: String?, headers: Map<String, String>): Raw {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.instanceFollowRedirects = true
            headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
            if (body != null) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val map = LinkedHashMap<String, String>()
            connection.headerFields.forEach { (name, values) ->
                if (name != null) map[name.lowercase()] = values.joinToString(", ")
            }
            return Raw(status, text, map)
        } finally {
            connection.disconnect()
        }
    }

    /** 这条业务错误规则命不命中：字段读到才判，读不到就当没这条。 */
    private fun matches(rule: com.agent.use.api.ApiErrorRule, root: JsonElement?): Boolean {
        val value = extract(root, rule.path) ?: return false
        return when {
            rule.equals.isNotEmpty() -> value == rule.equals
            rule.prefix.isNotEmpty() -> value.startsWith(rule.prefix)
            // 只写了 path：字段在就算命中（例如只有出错时才出现的字段）
            else -> true
        }
    }

    /** `data.apiData.list.jbxxInfo` 这类点路径；数组用下标（`data.0.id`）。 */
    private fun extract(root: JsonElement?, path: String): String? {
        var current: JsonElement = root ?: return null
        for (part in path.split('.')) {
            if (part.isEmpty()) continue
            current = when (val node = current) {
                is JsonObject -> node[part] ?: return null
                is JsonArray -> node.getOrNull(part.toIntOrNull() ?: return null) ?: return null
                else -> return null
            }
        }
        return when (val node = current) {
            is JsonPrimitive -> node.contentOrNull
            is JsonObject, is JsonArray -> node.toString()
        }
    }

    // ---- 令牌 ----

    companion object {
        const val STATE_OK = "ok"
        const val STATE_EXPIRED = "expired"
        const val STATE_MISSING = "missing"

        /** 只读 `exp`，不做验签；验签没有意义（我们本来就拿着服务端发的串）。 */
        fun jwtExp(token: String?): Long? {
            if (token.isNullOrBlank()) return null
            val parts = token.split('.')
            if (parts.size < 2) return null
            val payload = runCatching {
                val raw = parts[1].replace('-', '+').replace('_', '/')
                Base64.getDecoder().decode(raw + "=".repeat((4 - raw.length % 4) % 4))
            }.getOrNull() ?: return null
            val text = runCatching { String(payload, Charsets.UTF_8) }.getOrNull() ?: return null
            // 也吃 `"exp":"1796205139"` 这种字符串形态：规范要求数字，线上确实有实现发字符串。
            // 9~12 位是守卫：Unix 秒是 9~10 位，超出这个范围的多半不是 exp，读不到比读错好。
            return Regex("\"exp\"\\s*:\\s*\"?(\\d{9,12})\"?").find(text)?.groupValues?.get(1)?.toLongOrNull()
        }

        fun tokenState(token: String?): String {
            if (token.isNullOrBlank()) return STATE_MISSING
            val exp = jwtExp(token) ?: return STATE_OK
            return if (exp * 1000 <= System.currentTimeMillis()) STATE_EXPIRED else STATE_OK
        }
    }
}

/**
 * 令牌仓储：一个 JSON 文件，键是 `packId|tokenRef`。
 *
 * 落在 `filesDir/app_api/` 而不是每个包自己目录里：插件包目录用户能改，令牌不该跟着包走
 * （换个包版本不该把登录态弄丢）；反过来，清缓存/卸载会一并没掉，这也符合预期。
 */
internal class AppApiTokens(private val dir: File?) {

    private data class Entry(val token: String, val savedAt: Long)

    private val cache = ConcurrentHashMap<String, Entry>()
    private var loaded = false

    private val file: File? get() = dir?.let { File(it, "tokens.json") }

    private fun load() {
        if (loaded) return
        loaded = true
        val text = runCatching { file?.takeIf(File::isFile)?.readText() }.getOrNull() ?: return
        val root = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
        root.forEach { (key, value) ->
            val obj = value as? JsonObject ?: return@forEach
            val token = (obj["token"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
            val savedAt = (obj["savedAt"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L
            cache[key] = Entry(token, savedAt)
        }
    }

    fun get(packId: String, tokenRef: String): String? {
        load()
        return cache["$packId|$tokenRef"]?.token
    }

    fun put(packId: String, tokenRef: String, token: String) {
        load()
        cache["$packId|$tokenRef"] = Entry(token, System.currentTimeMillis())
        persist()
    }

    fun savedAt(packId: String, tokenRef: String): Long {
        load()
        return cache["$packId|$tokenRef"]?.savedAt ?: 0L
    }

    private fun persist() {
        val target = file ?: return
        runCatching {
            target.parentFile?.mkdirs()
            val obj = JsonObject(
                cache.mapValues { (_, e) ->
                    JsonObject(mapOf("token" to JsonPrimitive(e.token), "savedAt" to JsonPrimitive(e.savedAt)))
                },
            )
            val temp = File(target.parentFile, "${target.name}.tmp")
            temp.writeText(obj.toString())
            if (!temp.renameTo(target)) {
                target.delete()
                temp.renameTo(target)
            }
        }
    }
}
