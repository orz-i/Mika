package com.wangzan101.mika.core.cap.phone

import com.agent.use.api.AppApi
import com.agent.use.api.AppApiSpec
import java.io.File
import java.nio.file.Files
import java.util.Base64
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 接口脚本的执行：参数怎么填、令牌怎么带、两步链怎么把 `orderNo` 传到下一步。
 *
 * 都用本地 mock server，不碰真接口：这里要钉的是「配方解释得对不对」，
 * 不是「风鸟今天返回什么」。真接口的契约由 aau-common 的
 * `FengniaoApiRecipeTest` 对着插件包文件钉住。
 */
class AppApiRunnerTest {

    private lateinit var server: MockWebServer
    private lateinit var tokensDir: File

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        tokensDir = Files.createTempDirectory("app-api-").toFile()
        tokensDir.deleteOnExit()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private val base: String get() = server.url("/").toString().trimEnd('/')

    private fun api(json: String): AppApi {
        val result = AppApiSpec.parsePack(json, "builtin.test")
        assertTrue("解析失败: ${result.errors}", result.errors.isEmpty())
        return result.apis.single()
    }

    private fun runner() = AppApiRunner(AppApiTokens(tokensDir))

    /**
     * @param expJson 直接拼进 payload 的 exp 字面量，可以带引号，用来测字符串形态
     */
    private fun jwt(expJson: String): String = jwtPayload("""{"exp":$expJson,"userId":1}""")

    private fun jwt(expSeconds: Long): String = jwt("$expSeconds")

    private fun jwtPayload(payload: String): String {
        fun part(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())
        return part("""{"alg":"HS256"}""") + "." + part(payload) + ".sig"
    }

    // ---- 单步 ----

    @Test
    fun formParamsAndTokenHeaderReachTheServer() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"code":20000,"data":[{"entid":"X"}]}"""))
        val api = api(
            """
            {"apiVersion":1,"baseUrl":"$base","packages":["a.b"],"apis":[{
              "id":"search","method":"POST","path":"/api/v1/companies/search","encoding":"form",
              "auth":{"header":"authorization","tokenRef":"test"},
              "headers":{"app-device":"android"},
              "params":{"searchKey":{"type":"string","required":true},
                        "pageNo":{"type":"number","default":"1"}},
              "const":{"idUser":"","selectConditionData":""}
            }]}
            """.trimIndent()
        )

        val result = runner().execute(api, mapOf("searchKey" to "腾讯"), "TKN-1")

        assertTrue(result.error ?: "", result.ok)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/v1/companies/search", request.path)
        assertEquals("TKN-1", request.getHeader("authorization"))
        assertEquals("android", request.getHeader("app-device"))
        val body = request.body.readUtf8()
        assertTrue(body, body.contains("searchKey=%E8%85%BE%E8%AE%AF"))
        assertTrue(body, body.contains("pageNo=1"))
        // 常量即使为空也要发出去：风鸟后端把缺参和空串当两种意思
        assertTrue(body, body.contains("idUser="))
        assertTrue(body, body.contains("selectConditionData="))
        assertEquals("20000", (result.json as kotlinx.serialization.json.JsonObject)["code"].toString().trim('"'))
    }

    @Test
    fun pathParamsStayOutOfBody() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"code":20000}"""))
        val api = api(
            """
            {"apiVersion":1,"baseUrl":"$base","packages":["a.b"],"apis":[{
              "id":"dimension","method":"POST","path":"/api/v1/companies/dimension/list/${'$'}{dim}","encoding":"json",
              "params":{"dim":{"type":"string","required":true,"in":"path"},
                        "orderNo":{"type":"string","required":true},
                        "pageSize":{"type":"number","default":"10"}}
            }]}
            """.trimIndent()
        )

        val result = runner().execute(api, mapOf("dim" to "shareHolderGs", "orderNo" to "APP1"), null)

        assertTrue(result.error ?: "", result.ok)
        val request = server.takeRequest()
        assertEquals("/api/v1/companies/dimension/list/shareHolderGs", request.path)
        val body = request.body.readUtf8()
        assertFalse("dim 不该进请求体: $body", body.contains("dim"))
        assertTrue(body, body.contains("\"orderNo\":\"APP1\""))
        // 声明成 number 就按数字发：`"10"` 服务端多半不报错、直接当没传。
        assertTrue(body, body.contains("\"pageSize\":10"))
    }

    /**
     * HTTP 200 但业务拒绝：风鸟没登录时就是 `code:20000` + `data.state:"limit:tourist"`。
     * 只看状态码的话这一步会被当成成功，模型拿着空 data 硬说查到了——所以配方要能声明
     * 「业务失败长什么样」，执行器照它把 `ok` 判成 false 并带上说明。
     */
    @Test
    fun businessFailureOnHttp200IsNotSuccess() {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":20000,"msg":"成功","data":{"state":"limit:tourist","msg":"游客已超限"},"success":true}""")
        )
        val api = api(
            """
            {"apiVersion":1,"baseUrl":"$base","packages":["a.b"],"apis":[{
              "id":"search","method":"POST","path":"/api/v1/companies/search","encoding":"form",
              "auth":{"header":"authorization","tokenRef":"test"},
              "params":{"searchKey":{"type":"string","required":true}},
              "errors":[{"path":"data.state","prefix":"limit:","code":"need_login","message":"游客额度用完了"}]
            }]}
            """.trimIndent()
        )

        val result = runner().execute(api, mapOf("searchKey" to "腾讯"), null)

        assertFalse("200 + code:20000 也不等于成功", result.ok)
        assertEquals("need_login", result.error)
        assertEquals(200, result.status)
        assertEquals("配方里的说明要原样带给模型", "游客额度用完了", result.message)
        // 原文要留着：模型有时能从 msg 里看出更具体的原因
        assertTrue(result.body.contains("limit:tourist"))
    }

    /** 成功响应不该被同一条规则误伤：`data.state` 不在（或值不对）时什么都不发生。 */
    @Test
    fun businessRuleIgnoresAHealthyResponse() {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":20000,"data":[{"entid":"X"}]}""")
        )
        val api = api(
            """
            {"apiVersion":1,"baseUrl":"$base","packages":["a.b"],"apis":[{
              "id":"search","method":"POST","path":"/api/v1/companies/search","encoding":"form",
              "params":{"searchKey":{"type":"string","required":true}},
              "errors":[{"path":"data.state","prefix":"limit:","code":"need_login"}]
            }]}
            """.trimIndent()
        )

        val result = runner().execute(api, mapOf("searchKey" to "腾讯"), null)

        assertTrue(result.error ?: "", result.ok)
        assertEquals(200, result.status)
    }

    // ---- 两步链 ----

    @Test
    fun chainFeedsBoundOrderNumberIntoTheNextStep() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"code":20000,"data":{"orderNo":"APP2026X"}}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"code":20000,"data":{"apiData":{"list":{"jbxxInfo":{"entName":"腾讯"}}}}}"""))
        val api = api(
            """
            {"apiVersion":1,"baseUrl":"$base","packages":["a.b"],"apis":[{
              "id":"detail","chain":[
                {"id":"order","method":"GET","path":"/api/v1/query-orders/create-async","encoding":"none",
                 "params":{"businessId":{"type":"string","required":true},"name":{"type":"string","required":true}},
                 "const":{"keyType":"ent"},
                 "bind":{"orderNo":"data.orderNo"}},
                {"id":"basic","method":"GET","path":"/api/v1/companies/basic-info/latest","encoding":"none",
                 "params":{"orderNo":{"type":"string","required":true,"default":"${'$'}{orderNo}"},
                           "type":{"type":"string","default":"jbxxInfo"}}}
              ]
            }]}
            """.trimIndent()
        )

        val result = runner().execute(api, mapOf("businessId" to "757HLcSHedY", "name" to "腾讯云计算"), null)

        assertTrue(result.error ?: "", result.ok)
        assertEquals(2, result.steps.size)
        assertEquals("APP2026X", result.bound["orderNo"])
        val first = server.takeRequest()
        assertTrue(first.path, first.path!!.startsWith("/api/v1/query-orders/create-async?"))
        assertTrue(first.path, first.path!!.contains("keyType=ent"))
        val second = server.takeRequest()
        assertTrue(second.path, second.path!!.contains("orderNo=APP2026X"))
        assertTrue(second.path, second.path!!.contains("type=jbxxInfo"))
        assertEquals(20000, (result.json as kotlinx.serialization.json.JsonObject)["code"].toString().toInt())
    }

    @Test
    fun missingRequiredParamFailsBeforeAnyRequest() {
        val api = api(
            """
            {"apiVersion":1,"baseUrl":"$base","packages":["a.b"],"apis":[{
              "id":"search","method":"POST","path":"/api/v1/companies/search","encoding":"form",
              "params":{"searchKey":{"type":"string","required":true}}
            }]}
            """.trimIndent()
        )

        val result = runner().execute(api, emptyMap(), null)

        assertFalse(result.ok)
        assertEquals("missing_param:searchKey", result.error)
        assertEquals(0, server.requestCount)
    }

    // ---- 令牌 ----

    @Test
    fun tokenIsRememberedSoTheNextCallOnlyNeedsParams() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"code":20000}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"code":20000}"""))
        val api = api(
            """
            {"apiVersion":1,"baseUrl":"$base","packages":["a.b"],"apis":[{
              "id":"vip","method":"GET","path":"/api/v1/account/vip-status","encoding":"none",
              "auth":{"header":"authorization","tokenRef":"test"}
            }]}
            """.trimIndent()
        )
        val runner = runner()

        runner.execute(api, emptyMap(), "TKN-1")
        assertEquals("TKN-1", server.takeRequest().getHeader("authorization"))

        // 第二次不传 token：按 tokenRef 从仓储里取
        runner.execute(api, emptyMap(), null)
        assertEquals("TKN-1", server.takeRequest().getHeader("authorization"))
    }

    @Test
    fun rotatedTokenFromResponseHeaderIsSavedAndUsedNextTime() {
        val next = jwt(System.currentTimeMillis() / 1000 + 3600)
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("token", next)
                .setBody("""{"code":20000}""")
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"code":20000}"""))
        val api = api(
            """
            {"apiVersion":1,"baseUrl":"$base","packages":["a.b"],"apis":[{
              "id":"vip","method":"GET","path":"/api/v1/account/vip-status","encoding":"none",
              "auth":{"header":"authorization","tokenRef":"test"}
            }]}
            """.trimIndent()
        )
        val runner = runner()

        val first = runner.execute(api, emptyMap(), jwt(System.currentTimeMillis() / 1000 + 60))
        assertTrue(first.error ?: "", first.ok)
        assertTrue("响应头里的新 token 应当被收下", first.rotated)
        server.takeRequest()

        runner.execute(api, emptyMap(), null)
        assertEquals(next, server.takeRequest().getHeader("authorization"))
    }

    @Test
    fun rejectedTokenSaysSoInsteadOfSwallowingTheBody() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"code":401,"msg":"Unauthorized"}"""))
        val api = api(
            """
            {"apiVersion":1,"baseUrl":"$base","packages":["a.b"],"apis":[{
              "id":"vip","method":"GET","path":"/api/v1/account/vip-status","encoding":"none",
              "auth":{"header":"authorization","tokenRef":"test"}
            }]}
            """.trimIndent()
        )

        val result = runner().execute(api, emptyMap(), "BAD")

        assertFalse(result.ok)
        assertEquals("token_rejected", result.error)
        assertEquals(401, result.status)
        assertTrue(result.body.contains("Unauthorized"))
    }

    /**
     * `exp` 已经过了，但**照样发请求**。
     *
     * 这是真机上踩出来的:风鸟的 `exp` 是客户端写的,服务端认的 token 可能早过了那个时间
     * (`auth/tokens/check` 仍回 `isExpired:false`)。原来这里提前返回 `token_expired`,
     * 结果把一个完全能用的会话拒了。现在 `tokenState` 只作为提示随结果返回,
     * 让服务的 401/403 决定成败。
     */
    @Test
    fun expiredTokenStillReachesTheServerSoItCanJudge() {
        val expired = jwt(System.currentTimeMillis() / 1000 - 60)
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"code":20000,"data":{"ok":1}}"""))
        val api = api(
            """
            {"apiVersion":1,"baseUrl":"$base","packages":["a.b"],"apis":[{
              "id":"vip","method":"GET","path":"/api/v1/account/vip-status","encoding":"none",
              "auth":{"header":"authorization","tokenRef":"test"}
            }]}
            """.trimIndent()
        )

        val result = runner().execute(api, emptyMap(), expired)

        assertTrue("本地 exp 过期不该拦请求: ${result.error}", result.ok)
        assertEquals(1, server.requestCount)
        // 但仍然照实告诉调用方「这枚 token 看着是过期的」，方便它提前准备续期。
        assertEquals(AppApiRunner.STATE_EXPIRED, result.tokenState)
    }

    /**
     * 到期时间是从 payload 里**读**出来的，不验签——验签要有密钥，而宿主只想知道
     * "这个 token 是不是已经过期了"，宁可放过一次请求（服务端 401 会告诉我们）。
     *
     * 也接受 `"exp":"1796205139"` 这种字符串形态：JWT 规范要求数字，但线上确实有实现发字符串，
     * 读到字符串当过期时间比"读不到就当没过期"更接近事实。
     */
    @Test
    fun jwtExpIsReadWithoutVerifying() {
        assertEquals(1_796_205_139L, AppApiRunner.jwtExp(jwt(1_796_205_139)))
        assertEquals(1_796_205_139L, AppApiRunner.jwtExp(jwt("\"1796205139\"")))

        assertNull(AppApiRunner.jwtExp("not-a-jwt"))
        assertNull(AppApiRunner.jwtExp(null))
        assertNull("空串不该被当成有效 token", AppApiRunner.jwtExp(""))
        // payload 里没有 exp：读不出来就是读不出来，不能编一个。
        assertNull(AppApiRunner.jwtExp(jwtPayload("""{"userId":1}""")))
        // 位数守卫：1 位数不是 Unix 秒（那是 1970 年），当成"没有 exp"比当成"早就过期"安全——
        // 误判成过期会让一个本来能用的 token 被直接拒绝，且没有任何办法自愈。
        assertNull(AppApiRunner.jwtExp(jwt(1)))
    }
}
