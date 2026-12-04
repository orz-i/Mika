package com.wangzan101.mika.cap.phone

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.DeviceTaskState
import com.wangzan101.mika.cap.phone.a11y.DeviceSupport
import com.wangzan101.mika.cap.phone.a11y.DeviceSupport.pollUntil
import com.wangzan101.mika.cap.phone.a11y.DeviceSupport.sh
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.task.ScriptedModel
import com.wangzan101.mika.task.TaskEnvironment
import com.wangzan101.mika.task.TaskService
import com.wangzan101.mika.task.testTasks
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * 插件包里的接口脚本（`apis`）在真机上跑通：装包 → 认出配方 → 真的发出请求。
 *
 * 和 `FlowPackDeviceTest` 同一条路（脚本模型 + 真任务），区别是这里不看屏幕：
 * `phone_app_api` 应当一次调用就把 `plugin.json` 里写的 URL、请求头、参数发到服务端。
 *
 * 不带 token 打一次是有意的：风鸟对无效登录态一律回 401，对**不存在的路径**回 404。
 * 所以「收到 401」这件事同时证明了四件：内置包在设备上装好了、配方被解析了、
 * 工具注册了、路径与请求头服务端认。而且 401 不建单、不花额度。
 */
@RunWith(AndroidJUnit4::class)
class AppApiDeviceTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val model = ScriptedModel()

    /** `phone_app_api` 的令牌存档；用例会临时增删，结束后恢复原状，不污染设备。 */
    private val tokenFile = File(context.filesDir, "app_api/tokens.json")
    private var tokenBackup: String? = null

    @Before
    fun setUp() {
        tokenBackup = tokenFile.takeIf { it.isFile }?.readText()
        DeviceSupport.shell()
        DeviceSupport.service()
        sh("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
        testTasks.modelFactory = { _, _ -> model }
        testTasks.lightModelFactory = { _, _ -> null }
        testTasks.visionModelFactory = { _, _ -> null }
    }

    @After
    fun tearDown() {
        TaskService.cancel(context)
        pollUntil(15_000) { DeviceTaskState.busy.value.takeIf { !it } }
        testTasks.modelFactory = TaskEnvironment.defaultModelFactory
        testTasks.lightModelFactory = TaskEnvironment.defaultLightModelFactory
        testTasks.visionModelFactory = TaskEnvironment.defaultVisionModelFactory
        // 每条用例可能删/改令牌，恢复成进来时的样子。
        val backup = tokenBackup
        if (backup != null) {
            tokenFile.parentFile?.mkdirs()
            tokenFile.writeText(backup)
        } else {
            tokenFile.delete()
        }
    }

    private fun lastToolResult(call: ScriptedModel.Call): String =
        call.messages.last { it.role == Role.Tool }.parts.filterIsInstance<Part.ToolResult>().first().content

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun startTask(goal: String) =
        TaskService.start(context, goal, "app-api-${UUID.randomUUID()}")

    private fun ids(list: JsonObject): List<String> = list["apis"]?.jsonArray
        .orEmpty().map { it.jsonObject["id"]!!.jsonPrimitive.content }

    /**
     * 空 `api` 列清单：模型要能看见这个 App 有哪些配方、每条要什么参数，否则它只能猜。
     * 顺带证明内置包已经在设备上装到了磁盘（`capture_plugins_builtin/`）并被解析。
     */
    @Test
    fun builtinFengniaoPackListsItsRecipesOnDevice() {
        startTask("查一家企业的工商信息")
        model.awaitCall()
        model.feed("phone_app_api", """{"app":"com.xinshucredit.riskbird"}""")
        val result = json(lastToolResult(model.awaitCall()))

        assertTrue(result.toString(), result["ok"]?.jsonPrimitive?.content == "true")
        assertEquals(
            "设备上的内置包没带 apis，或版本没升到 2",
            listOf("search", "order", "detail", "dimensions", "dimension", "token-check"),
            ids(result),
        )

        // 详情那条的参数只有 businessId + name：中间的 orderNo 由链自己接。
        val detail = result["apis"]!!.jsonArray.map { it.jsonObject }.first { it["id"]!!.jsonPrimitive.content == "detail" }
        assertEquals("builtin.fengniao", detail["pack"]?.jsonPrimitive?.content)
        val params = detail["params"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertEquals(listOf("businessId", "name", "orderNo", "type"), params)

        model.answer("看见了")
        val end = pollUntil(60_000) {
            DeviceTaskState.state.value.takeIf { it is TaskState.Succeeded || it is TaskState.Failed }
        }
        assertTrue("$end", end is TaskState.Succeeded)
    }

    /**
     * 不带 token 发一次搜索：真机上风鸟回的是 `200 + code:20000 + data.state:"limit:tourist"`
     * （游客额度用完），不是 401。
     *
     * 这条用例守两件事：
     * 1. 插件包里的路径、请求头在真机上是对的——真正打到接口了，服务端认了这个请求；
     * 2. **HTTP 200 没有被当成成功**：配方里的 `errors` 规则把业务拒绝翻译成 `ok:false` +
     *    `need_login` + 一句 hint。否则模型会拿着空的 `data` 说「查到了」。
     */
    @Test
    fun searchWithoutLoginIsRefusedByTheBusinessLayerNotTheStatusCode() {
        // 这条守的是**没有登录态**的路径。设备上可能已经存了令牌（手动注入或别的用例），
        // 先清掉，否则会走到另一个分支上去。tearDown 会恢复。
        tokenFile.delete()

        startTask("用风鸟查一下腾讯")
        model.awaitCall()
        model.feed("phone_app_api", """{"api":"search","params":{"searchKey":"腾讯"}}""")
        val result = json(lastToolResult(model.awaitCall(60_000)))

        // 没有网就没有这组断言可言，跳过而不是报失败（真机上一般是关掉了 Wi-Fi）
        assumeTrue("设备没网: $result", result["error"]?.jsonPrimitive?.content?.startsWith("http_failed") != true)

        assertEquals("builtin.fengniao", result["pack"]?.jsonPrimitive?.content)
        assertEquals("路径不对会是 404: $result", "200", result["status"]?.jsonPrimitive?.content)
        assertEquals(
            "200 + code:20000 但 data.state 说游客超限，必须判成失败: $result",
            "false",
            result["ok"]?.jsonPrimitive?.content,
        )
        assertEquals("need_login", result["error"]?.jsonPrimitive?.content)
        assertEquals("missing", result["tokenState"]?.jsonPrimitive?.content)
        assertTrue(
            "要给模型一句能照做的话: $result",
            result["hint"]?.jsonPrimitive?.content?.contains("额度") == true,
        )

        model.answer("被要求登录了")
        val end = pollUntil(60_000) {
            DeviceTaskState.state.value.takeIf { it is TaskState.Succeeded || it is TaskState.Failed }
        }
        assertTrue("$end", end is TaskState.Succeeded)
    }

    /**
     * 有令牌时真的把数据取回来：配方 → 执行器 → 令牌仓储 → 真接口，整条链在设备上跑通。
     *
     * 令牌不写在代码里。跑之前用 adb 塞进 `files/app_api/tokens.json`：
     *
     * ```
     * adb shell run-as com.wangzan101.mika sh -c 'mkdir -p files/app_api && \
     *   echo "{\"builtin.fengniao|fengniao\":{\"token\":\"<jwt>\",\"savedAt\":0}}" \
     *   > files/app_api/tokens.json'
     * ```
     *
     * 设备上没有令牌时**跳过**而不是失败——这条守的是「取到数据」，不是「设备一定登录过」。
     */
    @Test
    fun dimensionFetchesRealDataWithTheStoredToken() {
        startTask("帮我查阿里巴巴（中国）有限公司的商标")
        model.awaitCall()

        model.feed(
            "phone_app_api",
            """{"api":"detail","params":{"businessId":"v3r2xik2nNx","name":"阿里巴巴（中国）有限公司"}}""",
        )
        val detail = json(lastToolResult(model.awaitCall(90_000)))
        assumeTrue("没网: $detail", detail["error"]?.jsonPrimitive?.content?.startsWith("http_failed") != true)
        assumeTrue("设备上没有令牌，这条跳过: $detail", detail["tokenState"]?.jsonPrimitive?.content != "missing")
        assertEquals("$detail", "true", detail["ok"]?.jsonPrimitive?.content)
        // 链的第一步 create-async 拿到的 orderNo 要能被第二步用上，工具得把它报出来。
        val orderNo = detail["bound.orderNo"]?.jsonPrimitive?.content
            ?: error("链没把 orderNo 接出来: $detail")

        // 维度名是实测出来的：商标是 propertyTm，不是 trademark。
        model.feed("phone_app_api", """{"api":"dimension","params":{"dim":"propertyTm","orderNo":"$orderNo"}}""")
        val dim = json(lastToolResult(model.awaitCall(90_000)))
        assertEquals("$dim", "true", dim["ok"]?.jsonPrimitive?.content)
        val total = dim["data"]?.jsonObject?.get("data")?.jsonObject
            ?.get("totalCount")?.jsonPrimitive?.content?.toIntOrNull() ?: 0
        assertTrue("阿里巴巴的商标应该是四位以上: $dim", total > 1000)
        // 空列表也算成功——判的是「接口通了且有内容」，不是「条数好看」。
        val rows = dim["data"]?.jsonObject?.get("data")?.jsonObject?.get("apiData")?.jsonArray
        assertTrue("第一次取就该有 10 条: $dim", (rows?.size ?: 0) > 0)

        model.answer("取到了")
        val end = pollUntil(60_000) {
            DeviceTaskState.state.value.takeIf { it is TaskState.Succeeded || it is TaskState.Failed }
        }
        assertTrue("$end", end is TaskState.Succeeded)
    }
}
