package com.wangzan101.mika.core.cap.root

import com.wangzan101.mika.core.capability.Capability
import com.wangzan101.mika.core.capability.CapabilityKey
import com.wangzan101.mika.core.capability.CapabilityStatus
import com.wangzan101.mika.core.capability.PromptEnv
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.root.RootPort
import com.wangzan101.mika.core.tool.AgentTool
import com.wangzan101.mika.core.tool.ToolContext

internal const val ROOT = "root"

/**
 * root 命令:一个工具 [RootRunCommand]。只有用户打开了、App 给了端口才装上;不动屏幕,不收起(只有一个工具)。
 * 会改动东西的命令询问时先问用户(工具按参数声明,见 [RootRunCommand.approvalRisk])。
 */
internal class RootCapability(val port: RootPort) : Capability {
    override val id = ROOT

    override fun status(): CapabilityStatus = CapabilityStatus.Available

    override fun tools(): List<AgentTool> = RootGroup.tools

    override fun sections(env: PromptEnv): List<String> =
        if (RootGroup.tools.any { it.name in env.offered }) listOf(env.gate(Prompts.capability(ROOT))) else emptyList()

    override fun onTaskStart(ctx: ToolContext) {
        ctx[KEY] = this
        // 手机能力要跑 root 命令（把跳转规则写进 system_server）时从这里取，
        // 不必认识 root 能力本身。
        ctx.rootPort = port
    }

    companion object {
        val KEY = CapabilityKey<RootCapability>(ROOT)
    }
}

