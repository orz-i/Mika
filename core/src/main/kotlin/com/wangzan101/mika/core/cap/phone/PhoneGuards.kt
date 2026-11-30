package com.wangzan101.mika.core.cap.phone

import com.agent.use.flow.FlowGuard
import com.wangzan101.mika.core.cap.root.RootPort
import com.wangzan101.mika.core.cap.root.RootRun
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 把「这一趟要挡的跳转」交给 aau-hook 的会话规则文件。
 *
 * 为什么是会话层而不是常驻规则：拦截是给某一次操作准备的，跑完就该失效。常驻规则一旦写下去，
 * 用户自己点起点里的广告也会被拦，排查起来还没人记得是哪次留下的。这里写的是
 * `/data/system/aau/hook/session.json`，hook 侧只在文件存在时叠加，删掉就回到平时的行为。
 *
 * 为什么必须 root：这个路径归 system，只有 root 写得进；而 system_server 读不了 shell 的地盘
 * （`/data/local/tmp` 的 SELinux 标签是 shell_data_file，实测 EACCES）。没 root 时
 * [install] 直接返回 false，调用方按「没拦住」继续跑。
 */
internal object PhoneGuards {

    private const val DIR = "/data/system/aau/hook"
    private const val FILE = "$DIR/session.json"

    /**
     * 写会话规则。任一条规则没有 `from` 就整份不写：只知道「跳微信」却不知道「谁跳」，
     * 拦的就是所有 App，包括用户自己点的。
     */
    suspend fun install(port: RootPort?, guards: List<FlowGuard>): Boolean {
        if (port == null || guards.isEmpty()) return false
        if (guards.any { it.from.isEmpty() }) return false
        if (guards.any { it.to.isEmpty() && it.schemes.isEmpty() }) return false

        val payload = buildJsonObject {
            put("rules", buildJsonArray {
                guards.forEach { guard ->
                    add(buildJsonObject {
                        put("id", guard.id)
                        put("from", strings(guard.from))
                        put("to", strings(guard.to))
                        if (guard.schemes.isNotEmpty()) put("schemes", strings(guard.schemes))
                        put("action", "block")
                        put("result", guard.result)
                    })
                }
            })
        }.toString()
        // 规则来自插件包（外部数据），不能拼进 shell：base64 送进去交给 root 侧解码，
        // 引号、换行、`$` 都原样落盘。
        val encoded = Base64.getEncoder().encodeToString(payload.toByteArray())
        val command = "mkdir -p $DIR && echo $encoded | base64 -d > $FILE" +
            " && chown system:system $FILE && chmod 644 $FILE"
        return ok(port.run(command, 15_000))
    }

    /** 撤会话规则。文件本来就不在也算成功：`rm -f` 的退出码是 0。 */
    suspend fun clear(port: RootPort?): Boolean {
        if (port == null) return false
        return ok(port.run("rm -f $FILE", 10_000))
    }

    private fun strings(values: List<String>): JsonArray =
        JsonArray(values.map { JsonPrimitive(it) })

    private fun ok(run: RootRun): Boolean =
        run is RootRun.Done && !run.timedOut && run.exitCode == 0
}
