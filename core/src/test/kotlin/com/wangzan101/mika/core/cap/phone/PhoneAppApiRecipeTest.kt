package com.wangzan101.mika.core.cap.phone

import com.agent.use.api.AppApi
import com.agent.use.api.AppApiSpec
import java.io.File
import java.net.URLDecoder
import java.nio.file.Files
import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 发出去的那份 `fengniao/plugin.json` 能不能被执行器跑成**正确的 HTTP 请求**。
 *
 * 契约现在散在三处：`FengniaoApiRecipeTest`（aau-common）守 JSON 的形状，
 * `AppApiRunnerTest` 守执行器的行为，这里是两者的接缝——JSON 里一个键写错（`"in":"path"`
 * 拼成 `"in":"where"`、参数名写成 `dim` 而 path 里是 `${dim}`），前两组都不会响，
 * 只有真的发一次请求才看得出来。
 *
 * 读的是仓库里那份文件本身，域名换成 mock server：路径、参数名、常量、两步链全部来自
 * 插件包，测试里不重抄一遍。
 */
class PhoneAppApiRecipeTest {

    private lateinit var server: MockWebServer
    private lateinit var tokensDir: File
    private lateinit var packText: String

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        tokensDir = Files.createTempDirectory("app-api-recipe-").toFile()
        tokensDir.deleteOnExit()
        packText = packFile().readText()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /** 仓库里的内置包目录；core 的测试工作目录是 `core/`，子模块在旁边的 `aau/` 下。 */
    private fun packFile(): File {
        val candidates = listOf(
            File("../aau/aau-common/src/main/assets/aau_capture_plugins/fengniao/plugin.json"),
            File("aau/aau-common/src/main/assets/aau_capture_plugins/fengniao/plugin.json"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("找不到内置的风鸟插件包，尝试过: " + candidates.joinToString { it.absolutePath })
    }

    private val base: String get() = server.url("/").toString().trimEnd('/')

    private fun api(id: String): AppApi {
        val text = packText.replace("https://api.m.riskbird.com", base)
        val parsed = AppApiSpec.parsePack(text, "builtin.fengniao")
        assertTrue("插件包解析失败: ${parsed.errors}", parsed.errors.isEmpty())
        return parsed.apis.first { it.id == id }
    }

    private fun runner() = AppApiRunner(AppApiTokens(tokensDir))

    /** 没过期的假 JWT：执行器只读 `exp`，不验签。 */
    private fun token(): String {
        fun part(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())
        val exp = System.currentTimeMillis() / 1000 + 3600
        return part("""{"alg":"HS256"}""") + "." + part("""{"exp":$exp,"uid":7}""") + ".sig"
    }

    private fun RecordedRequest.form(): Map<String, String> =
        body.readUtf8().split("&").filter { it.isNotEmpty() }.associate { pair ->
            val i = pair.indexOf('=')
            URLDecoder.decode(pair.substring(0, i), "UTF-8") to URLDecoder.decode(pair.substring(i + 1), "UTF-8")
        }

    private fun RecordedRequest.query(): Map<String, String> =
        path.orEmpty().substringAfter('?', "").split("&").filter { it.isNotEmpty() }.associate { pair ->
            val i = pair.indexOf('=')
            URLDecoder.decode(pair.substring(0, i), "UTF-8") to URLDecoder.decode(pair.substring(i + 1), "UTF-8")
        }

    // ------------------------------------------------------------------ 搜索

    /**
     * 搜索这条最容易写错的地方全在请求上：表单而不是 JSON、`searchKey` 而不是 `keyword`、
     * 裸 token 而不是 `Bearer`。四条一起断言，少一条就会在真机上表现成「查不到这家公司」。
     */
    @Test
    fun searchSendsTheMeasuredFormRequest() {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":20000,"data":[{"entid":"v3r2xik2nNx","name":"阿里巴巴（中国）有限公司"}]}""")
        )
        val jwt = token()

        val result = runner().execute(api("search"), mapOf("searchKey" to "阿里巴巴"), jwt)

        assertTrue("调用失败: ${result.error}", result.ok)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/v1/companies/search", request.path)
        assertEquals("表单给服务端，JSON 体它不认", "application/x-www-form-urlencoded", request.getHeader("content-type"))
        assertEquals("风鸟不收 Bearer 前缀", jwt, request.getHeader("authorization"))
        assertEquals("少了这个头服务端当成 H5 请求", "android", request.getHeader("app-device"))
        assertEquals("riskbird", request.getHeader("app-fromplatform"))
        assertEquals("okhttp/5.1.0", request.getHeader("user-agent"))

        assertEquals(
            mapOf(
                "searchKey" to "阿里巴巴",
                "pageNo" to "1",
                "range" to "10",
                "queryType" to "1",
                // 两个空串常量也要发：少了它们服务端按「缺字段」处理，返回的列表会是空的
                "idUser" to "",
                "selectConditionData" to "",
            ),
            request.form(),
        )

        // 响应原样回到模型手里，`entid` 是下一步详情要用的东西
        val data = (result.json as JsonObject)["data"].toString()
        assertTrue(data, "entid" in data)
        assertEquals("ok", result.tokenState)
    }

    // ------------------------------------------------------------------ 详情

    /**
     * 详情是两步：先建单，再按 `orderNo` 取。这条用例盯的是「第一步拿到的 `orderNo`
     * 真的进了第二步的查询串」——模型只传 `businessId` 和 `name`，中间值不该它操心。
     */
    @Test
    fun detailChainCarriesTheOrderNumberIntoTheSecondStep() {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":20000,"data":{"orderNo":"APP202612021659055573036"}}""")
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":20000,"data":{"name":"阿里巴巴（中国）有限公司","creditCode":"91330100799655058B"}}""")
        )

        val result = runner().execute(
            api("detail"),
            mapOf("businessId" to "v3r2xik2nNx", "name" to "阿里巴巴（中国）有限公司"),
            token(),
        )

        assertTrue("调用失败: ${result.error}", result.ok)
        assertEquals("两步都要真的跑", 2, result.steps.size)

        val order = server.takeRequest()
        assertEquals("GET", order.method)
        assertEquals("/api/v1/query-orders/create-async", order.path.orEmpty().substringBefore('?'))
        assertEquals(
            mapOf(
                "businessId" to "v3r2xik2nNx",
                "name" to "阿里巴巴（中国）有限公司",
                "keyType" to "ent",
                "queryType" to "1",
            ),
            order.query(),
        )

        val basic = server.takeRequest()
        assertEquals("GET", basic.method)
        assertEquals("/api/v1/companies/basic-info/latest", basic.path.orEmpty().substringBefore('?'))
        assertEquals(
            mapOf("orderNo" to "APP202612021659055573036", "type" to "jbxxInfo"),
            basic.query(),
        )

        assertEquals("APP202612021659055573036", result.bound["orderNo"])
        assertEquals("模型拿到的是第二步（详情）的响应", 200, result.status)
        assertTrue(result.body, "creditCode" in result.body)
    }

    // ------------------------------------------------------------------ 维度

    /**
     * 维度名在 path 里、`orderNo` 在 JSON 体里，`pageSize` 是**数字**。
     * 最后这条是这次实测补上的：声明成 `number` 却发 `"10"`，服务端不报错、直接当没传。
     */
    @Test
    fun dimensionPutsTheNameInThePathAndSendsANumberPageSize() {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":20000,"data":[{"name":"马云","ratio":"1.5%"}]}""")
        )

        val result = runner().execute(
            api("dimension"),
            mapOf("dim" to "shareHolderGs", "orderNo" to "APP202612021659055573036"),
            token(),
        )

        assertTrue("调用失败: ${result.error}", result.ok)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("维度名在 path 里，不能又进查询串", "/api/v1/companies/dimension/list/shareHolderGs", request.path)
        assertEquals("application/json; charset=utf-8", request.getHeader("content-type"))

        val body = request.body.readUtf8().let { kotlinx.serialization.json.Json.parseToJsonElement(it).jsonObject }
        assertEquals("APP202612021659055573036", (body["orderNo"] as JsonPrimitive).content)
        val pageSize = body["pageSize"] as JsonPrimitive
        assertFalse("pageSize 必须是数字，不能加引号", pageSize.isString)
        assertEquals(10, pageSize.intOrNull)
        assertFalse("dim 已经写在 path 里了，不该再进请求体", "dim" in body)
    }
}
