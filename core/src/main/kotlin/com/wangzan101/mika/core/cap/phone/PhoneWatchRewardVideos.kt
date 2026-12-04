package com.wangzan101.mika.core.cap.phone

import com.agent.use.flow.FlowGuard
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.reward.RewardTaskMove
import com.wangzan101.mika.core.reward.RewardTaskPlan
import com.wangzan101.mika.core.reward.RewardTaskState
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.SubActions
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.str
import com.wangzan101.mika.core.uistate.screen
import com.wangzan101.mika.core.uistate.session
import kotlin.random.Random
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * 默认当作「领奖/收下」的按钮文字，按先试的顺序。
 *
 * `知道了` 是领完奖那张「恭喜获得…」弹窗的关闭键——少了它，弹窗会一直盖在网页上，
 * 后面每一下都点在弹窗外面的遮罩上。
 */
private const val DEFAULT_CLAIM_TEXTS = "领取,立即领奖,知道了,开心收下,确定"

/** 两轮查询之间歇多久。 */
private const val POLL_MS = 1_200L

/** 广告最多等这么大工夫盖上来；按轮询次数算，不按墙上时间（测试里的 `delay` 不真等）。 */
private const val AD_SHOW_POLLS = 10

/** 正片放完要等这么久：起点这批激励广告都是 15 秒。 */
private const val VIDEO_POLLS = 13

/**
 * 等正片时多看这么久。
 *
 * 结算文案出现在倒计时归零那一刻，而「正片时长」和素材自己写的秒数常常差几秒；
 * 2026-12-01 真机上 13 次轮询（15.6 秒）就不够，多等到 21.6 秒才稳。多读几次屏的代价
 * 是每轮慢几秒，比放掉一整支广告划算。
 */
private const val REWARD_POLLS = 5

/** 点进第三方之后要停留这么久：广告上写的是「点击广告浏览 15 秒 即可领取奖励」。 */
private const val BROWSE_POLLS = 13

/** 点一下 CTA 之后等这么久，看有没有离开当前 App。 */
private const val CTA_SETTLE_MS = 2_500L

/**
 * 激励广告的 CTA 跳去的地方。起点这批是微信小程序：包名走 component，scheme 走 `weixin://`。
 *
 * 拦在系统层（aau-hook），目标进程一次都不会起来，广告那边拿到 START_SUCCESS，当成跳转成功了。
 * 只在跑这个工具的那几分钟生效——常驻的话，用户自己点起点里的广告也会被拦。
 */
private val AD_JUMP_PACKAGES = listOf("com.tencent.mm")
private val AD_JUMP_SCHEMES = listOf("weixin")

/**
 * 除了起点自己，微信进程自己发起的那条也要拦。
 *
 * 真机日志里一次 CTA 会产生两条启动：起点发起的（PendingIntent 代发，callingPackage 仍是起点）
 * 和紧接着微信自己发起的 `WXBizEntryActivity`（callingPackage 是 com.tencent.mm）。只按起点匹配
 * 时第一条被拦住、第二条放行，微信界面照样顶到前台——拦了个寂寞。
 */
private const val AD_JUMP_RELAY = "com.tencent.mm"

/**
 * 遮罩盖多久。广告那边要的是「在落地页停留 15 秒」，从点下去到页面真起来有一两秒的反应延迟，
 * 这个延迟本身就是停留时间的一部分，所以取 14~16 就够——多盖没意义，少盖则可能被判没看完。
 * 每次调用摇一次，免得天天同一个秒数像机器。
 */
private const val HOLD_SEC_MIN = 14
private const val HOLD_SEC_MAX = 16

/** 不指定 `hold` 时摇出来的秒数。抽出来是为了让边界能被单测摸到。 */
internal fun defaultHoldSeconds(random: Random = Random.Default): Int =
    random.nextInt(HOLD_SEC_MIN, HOLD_SEC_MAX + 1)

/**
 * 广告刚盖上来读不到 CTA 时，再读几次屏。
 *
 * 素材是淡入的，第一次 `phone_observe` 常常一个 CTA 字都读不出来；这时如果直接按兜底坐标戳，
 * 五下十有八九全空（真机上就这么废掉过一整支广告），等挽留页弹出来反而又读得到字了。
 * 所以先重读几次，每次隔一个 `POLL_MS`。
 */
private const val CTA_REREADS = 3

/** 点一下 ✕ 之后等这么久，看回没回到网页。 */
private const val CLOSE_SETTLE_MS = 2_000L

/**
 * 读不到 CTA 文字时按这几个位置戳（千分比），从上往下试。
 *
 * 只留两个有真机依据的：
 * - 学而思（优量汇）2026-11 那批素材，CTA 中心在 (499,731)，点下去确实进了落地页；
 * - 微信小游戏那批竖版卡片在 y≈706，706 差 25‰ 就落到按钮上沿之外，所以排第二。
 *
 * 690 / 770 / 800 是早期按「卡片大概在底部」瞎猜的，从没有过一次真机命中。
 * 2026-11 有两支广告在这三个位置上各戳了 7 秒多，一次没中，白等了一场。
 */
private val CTA_POINTS = listOf(500 to 731, 500 to 706)

/**
 * 广告里那个「点了就走」的按钮，按优先级。
 *
 * 位置不能写死：这批素材的 CTA 有的在页面中部（「查看商品」在 y≈32%），
 * 有的在底部（「去微信看看」在 y≈82%），写死坐标只会在空白处戳。
 * 所以先读屏上的字，按文字找它的中心；`去浏览` 是挽留页上的同一个按钮。
 *
 * 长词在前：`去微信立即玩小游戏`、`去微信畅玩小游戏` 是 2026-11 的素材，
 * 旧列表里一个都不含，结果整轮只按固定坐标戳空白。
 */
private val CTA_TEXTS = listOf(
    "去微信立即玩", "去微信畅玩", "去微信看看", "去微信", "立即试玩", "立即玩",
    "开始游戏", "去浏览", "查看商品", "立即购买", "立即下载",
    "了解详情", "查看详情", "去逛逛",
)

/**
 * 挽留弹窗里那个「继续浏览」按钮写什么。
 *
 * 2026-11 真机读到的是「点击去浏览」，紧跟在「点击广告浏览 0 秒 / 即可领取奖励」下面。
 * 它是弹窗里唯一能点的那一个：落地页底部同样写着「去微信看看」，但隔着这层遮罩。
 */
private val RETENTION_CTA_TEXTS = listOf("去浏览", "继续浏览", "继续观看")

/**
 * 广告右上角那个 ✕ 的千分比候选，按顺序试。
 *
 * 优量汇这批素材的 ✕ 在 (920, 82)，之前的 (923, 115) 落在图标下沿外，
 * 点两下都关不掉，最后走成 `ad_timeout`。
 */
private val CLOSE_POINTS = listOf(920 to 82, 923 to 115, 940 to 70, 900 to 105, 955 to 125)

/** 横版素材的 ✕：同样四个角都试一遍，横屏下留白比例和竖屏不一样。 */
private val LANDSCAPE_CLOSE_POINTS = listOf(920 to 82, 978 to 30, 978 to 70, 950 to 45, 900 to 40, 60 to 82)

/**
 * 广告 ✕ 在无障碍树里的名字，按优先级。
 *
 * ✕ 是画出来的图标，OCR 的 `visibleText` 里没有它——但优量汇给这个控件写了 `content-desc`，
 * `phone_query` 按描述就能查到，而且带 `ref`：横屏竖屏都不用猜坐标。
 * 2026-11 的横版素材实测只有这一个可点元素：`点击退出关闭视频`。
 *
 * 「坚持退出」是挽留框上的那个按钮（「现在离开就没有奖励哦」下面）。2026-12 的微信小游戏
 * 试玩广告弹出它之后，只认 `content-desc` 的列表就找不到东西可点，工具干等到超时。
 */
private const val CLOSE_NAMES = "坚持退出,退出关闭,关闭视频,关闭广告,跳过广告"

/**
 * 广告自己报「这轮结清了」的那句话。素材播够时长后左上角会从
 * 「观看 N 秒后即可获得奖励」变成这个，此时什么都不用做，直接关广告走人。
 */
private const val REWARD_MARKS = "恭喜获得奖励,已获得奖励,恭喜获得"

/**
 * 跳转确认框/授权弹窗上「不走」这一侧的按钮文字；这里点下去就撤销跳转，人不会被带进别人家 App。
 *
 * `拒绝`/`禁止`/`仅此一次` 是权限授权弹窗那一侧：授权框在广告流程里出现的次数不比跳转框少，
 * 一旦点了「允许」，授予的是「打开微信」之外的运行时权限，没有理由在广告里给出去。
 * 顺序有意：先按「取消」，实在没有这词才按「拒绝」。
 */
private const val DISMISS_TEXTS = "取消,不允许,拒绝,禁止,暂不允许,暂不,仅此一次,以后再说"

/** 跳转确认框上「确认跳转」那一侧的文字；只有它也在这块屏上，才认定这是个确认框。 */
private const val ACCEPT_TEXTS = "打开,确定,允许,继续"

/** 「现在退出就没有奖励哦」这种挽留页上的「就是要走」按钮。 */
private const val LEAVE_TEXTS = "放弃奖励,残忍离开"

/** 福利中心里这一块的标题；广告盖上来时它也会消失，用来确认「真的走了」。 */
private const val TASK_TITLE = "激励任务"

/**
 * 真正的任务入口。福利中心的阶梯上写着奖励名字（`惊喜礼包`），但那是标签，
 * 点它页面不动；能叫出广告的是旁边那个红字「去完成」。标签点不出广告时退到这几个词。
 */
private const val ENTRY_TEXTS = "去完成,立即做任务,做任务"

/**
 * 「激励任务」这一块整块领完之后，卡片右侧按钮上的文字。
 *
 * 它不是入口：点它页面不动，而且说明九阶已经全领完了。真机上就是靠它认「今天没活了」——
 * 否则会去点下面「完成 3 个广告任务」「完成 1 个广告任务」那几行各自的「去完成」，
 * 广告照播、奖励记在别的任务上，这一块永远判不出 `done`。
 */
private const val CLAIMED_TEXTS = "已领取,明天再来,明日再来"

/**
 * 「和标题同一行」的容差（像素）。
 *
 * 福利中心的卡片右侧入口和卡片左上角的标题基本一条水平线；下面几条独立任务
 * （`完成 3 个广告任务` 之类）各自的「去完成」差着好几百像素，不能算同一个入口。
 */
private const val ROW_TOLERANCE = 320

/** 一次运行里给子动作编的号，作用域仅限本次调用；顺带记下最近一屏的尺寸。 */
private class Steps {
    var n = 0
    var width = 0
    var height = 0

    /** 横过来的屏（激励视频有横版素材）：0-999 的点要按横屏那一套算。 */
    val landscape: Boolean get() = width > height && height > 0
}

/**
 * 连看看广告领奖：点任务入口 → 看完一次激励广告 → 收下奖励 → 再来一轮。
 *
 * 这是「真实播放」那条路（`reverse/qidian/VIDEO_TASK.md` 的方案 A）：不伪造任何回调，
 * 用和手点一样的方式把流程走完。起点福利中心的「激励任务」是一个任务九个阶梯，
 * 每看一个广告 `Process` 加一，所以这里按轮次走，每轮处理一个阶梯。
 *
 * 这批广告要的是「点 CTA 之后在外面待够 15 秒」——光等、直接关，弹的是「现在退出就没有奖励哦」。
 * 好在「即将打开微信」这种跳转确认框本身就算一次跳转：停在框上把时间耗掉再按取消，奖励照发，
 * 人也不会被带进微信。所以这里优先认确认框，真跳出去了才按返回。
 *
 * 判定不靠屏幕上的进度条：抓包开着时读任务接口和 `finishWatch` 的响应，`RewardList`
 * 非空才算这阶真的发下来了；没开抓包就只看「广告关掉之后网页回来了没有」。
 *
 * 每一步都是经执行入口的子动作（`phone_query`、`phone_tap`、`phone_back`、`phone_diagnose`），
 * 所以取消、状态记录、屏幕守卫和单步操作完全一致；本工具自己不动界面。
 */
internal object PhoneWatchRewardVideos : PhoneTool {
    override val verb = Verb.Collect
    override val risk = Risk.Write
    override val composite = true
    override val label = "连看看广告任务"
    override val yieldsToSteer = true

    override val def = ToolDef(
        "phone_watch_reward_videos",
        Prompts.tool("phone_watch_reward_videos"),
        mapOf(
            "taskText" to str("Text on the task entry to tap, comma separated. Empty: only claim what is already finished."),
            "claimText" to str("Claim texts, comma separated (default $DEFAULT_CLAIM_TEXTS)."),
            "rounds" to int("Maximum rounds, 1-20 (default 9).", 1, 20),
            "hold" to int("Hold secs", 0, 60),
        ),
    )

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution = ctx.session.textOnly {
        // 工具跑一趟要好几分钟，中途任何一步抛出去都会让调用方只拿到「没成功」，
        // watched / claimed / stopped 全丢。这里兜住，至少把已经走完的轮次报回去。
        //
        // 广告的结算路径不止一条，别混在一起看：
        //
        // 1. 播完自动结算。众安、腾讯视频那批，左上角从「观看 N 秒后即可获得奖励」
        //    变成「恭喜获得奖励」，一次跳转都不用发生。这条路上守卫和遮罩都是多余的，
        //    `watch()` 认到那句就跳过整个 CTA 流程。
        // 2. 点 CTA 才结算，认的是「有一个界面把广告盖住了」。广告 Activity 一失焦，
        //    它自己的计时就开始走——盖住它的是系统框、是我们自己的遮罩，广告分不出来。
        //    京东那类广告走的就是这条：ColorOS 会弹「起点读书想要打开京东」，
        //    停在框上十几秒，奖励照发，人一步没离开起点。所以那个框**本身**就是最正牌的 hold，
        //    不能拿遮罩去盖它——盖掉就等于把现成的 hold 扔了。
        // 3. 「点击后看 15 秒」/微信小程序试玩。微信在 ColorOS 的免拦截名单里
        //    （`mcs_not_intercept_pkg`），点 CTA 直接就跳过去了，框都不弹，
        //    所以这条路上才需要 [holdOverlay]：自己画一层把广告压下去。
        //
        // 守卫管的是另一件事：别真把人送进微信。它在 system_server 静默返回 START_SUCCESS，
        // 调用方以为跳成了，目标进程一个都不起——但它不弹任何框，屏上什么都不会多出来，
        // 所以守卫**不能**当成 hold 用。第 2 条要窗框，还得靠系统自己弹。
        val guarded = installJumpGuard(ctx)
        try {
            run(a, ctx)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolExecution(buildJsonObject {
                put("ok", false)
                put("stopped", "failed")
                put("watched", 0)
                put("claimed", 0)
                put("taps", 0)
                put("error", e.message ?: e::class.simpleName.orEmpty())
            })
        } finally {
            // 规则只在跑这个工具的那几分钟里该生效。任务结束（含取消）必须撤掉，
            // 否则用户自己点起点里的广告也会被拦。
            if (guarded) withContext(NonCancellable) { PhoneGuards.clear(ctx.rootPort) }
        }
    }

    /**
     * 给这一趟装上跳转拦截。
     *
     * `from` 取当前前台：从福利页出发时它就是起点，也正是接下来会跳微信的那个 App。读不到
     * 前台就不装——没有 `from` 的规则拦的是所有 App 跳微信，包括用户自己点的。
     *
     * 再加上 [AD_JUMP_RELAY]：一次 CTA 的启动链里有一环是微信进程自己发起的，只认起点会漏。
     */
    private suspend fun installJumpGuard(ctx: ToolContext): Boolean {
        val sub = ctx.sub ?: return false
        val app = runCatching {
            sub.run(Part.ToolCall("${ctx.callId}.g0", "phone_diagnose", "{}"))
        }.getOrNull()?.content?.let { (it["currentApp"] as? JsonPrimitive)?.contentOrNull } ?: return false
        return PhoneGuards.install(
            ctx.rootPort,
            listOf(
                FlowGuard(
                    id = "reward-video-cta",
                    from = (listOf(app, AD_JUMP_RELAY)).distinct(),
                    to = AD_JUMP_PACKAGES,
                    schemes = AD_JUMP_SCHEMES,
                ),
            ),
        )
    }

    private suspend fun run(a: Args, ctx: ToolContext): ToolExecution {
        val sub = ctx.sub ?: return failure("actions_unavailable")
        val steps = Steps()
        val taskTexts = split(a.str("taskText", max = 120))
        val claimTexts = split(a.str("claimText", max = 200)).ifEmpty { split(DEFAULT_CLAIM_TEXTS) }
        val rounds = a.int("rounds", 1, 20) ?: 9
        val hold = a.int("hold", 0, 60) ?: defaultHoldSeconds()
        // 现在前台是谁：从福利页出发时它就是起点，广告把屏带走了才不是它
        val host = foreground(sub, ctx, steps)

        val trace = mutableListOf<JsonObject>()
        var taps = 0
        var watched = 0
        var claimed = 0
        var rewards = 0
        var stopped = "round_limit"
        var state: RewardTaskState? = apiState(ctx)
        // 点过的领奖按钮。灰按钮点下去没反应，靠 key 记住它，别每一轮都去点同一个
        val claimedKeys = mutableSetOf<String>()
        // 这一趟是不是奔着「激励任务」那张卡去的。接口里的九阶进度只描述那张卡，
        // 指定了并排的独立任务（「完成 3 个广告任务」）时，它九阶走完不代表这条也做完——
        // 拿它判收工，独立任务只跑一轮就报 done。
        val forIncentive = taskTexts.isEmpty() || taskTexts.any { it.contains(TASK_TITLE) }

        for (n in 1..rounds) {
            // 第一轮不看接口说的,那一屏可能是几分钟前甚至昨天的:只在自己走过一轮之后再拿它判「今天走完了」
            if (forIncentive && n > 1 && state != null &&
                RewardTaskPlan.nextMove(state) == RewardTaskMove.Done
            ) {
                // 收工前再认一次奖。接口说九阶都走完了，可 `IsReceived` 实测不会置 1，
                // 光看它分不清「领过了」和「还没领」，所以按屏幕上的领奖按钮最后试一下。
                val rest = find(sub, ctx, steps, claimTexts) { it.key !in claimedKeys && !it.name.contains("已领") }
                if (rest != null && tap(sub, ctx, steps, rest)) {
                    claimedKeys += rest.key
                    taps++
                    claimed++
                    trace += round(n, "claim", rest.name)
                }
                stopped = "done"
                break
            }
            // 1. 已达成的阶梯先领掉，别堆着。
            //    「已领取」里含「领取」，光按文字查会把灰按钮当成本轮要点的目标，所以要按元素自己的字排掉。
            val claim = find(sub, ctx, steps, claimTexts) { it.key !in claimedKeys && !it.name.contains("已领") }
            if (claim != null) {
                if (!tap(sub, ctx, steps, claim)) { stopped = "tap_failed"; break }
                claimedKeys += claim.key
                taps++
                claimed++
                trace += round(n, "claim", claim.name)
                continue
            }
            // 2. 点任务入口，把广告叫出来。
            //    福利中心的阶梯文字（「惊喜礼包」）只是标签，点它页面不动；能叫出广告的是
            //    右侧那个「去完成」。2026-11 起「激励任务」整块只有一个「去完成」，
            //    所以先认它，认不到才退回阶梯文字。
            if (taskTexts.isEmpty()) { stopped = "nothing_to_watch"; break }
            // 先找这一趟要点的那个「去完成」，找不到、且「激励任务」这张卡右侧写着「已领取」，
            // 才是真的收工。顺序不能反：以前先判已领取就 break，指定「完成 3 个广告任务得奖励」
            // 这种并排任务时也被这张卡拖着提前结束，一条都没跑就报 done。
            // 当年必须放前面是因为阈值放到 1200px、最后还兜回 entries.first()，先找入口会点错；
            // 现在只认同行（ROW_TOLERANCE）且不兜底，先找入口是安全的。
            val entry = findEntry(sub, ctx, steps, taskTexts)
            if (entry == null && incentiveClaimed(sub, ctx, steps)) {
                stopped = "done"
                break
            }
            val target = entry ?: find(sub, ctx, steps, taskTexts)
            if (target == null) { stopped = "task_not_found"; break }
            if (!tap(sub, ctx, steps, target)) { stopped = "tap_failed"; break }
            taps++
            trace += round(n, if (entry != null) "entry" else "task", target.name)

            // 3. 走完这一次广告
            var ad = watch(sub, ctx, steps, taskTexts, host, n, trace, hold)
            taps += ad.taps
            if (ad.outcome == "no_ad") {
                // 走了另一条路还是没叫出广告，退到剩下那一侧再试一次：
                // 点了「去完成」不出广告就点阶梯标签，点了标签不出广告就点「去完成」。
                val alt = if (entry != null) find(sub, ctx, steps, taskTexts)
                else findEntry(sub, ctx, steps, taskTexts)
                if (alt != null && tap(sub, ctx, steps, alt)) {
                    taps++
                    trace += round(n, if (entry != null) "task" else "entry", alt.name)
                    ad = watch(sub, ctx, steps, taskTexts, host, n, trace, hold)
                    taps += ad.taps
                }
            }
            if (ad.outcome == "no_ad") { stopped = "ad_not_shown"; break }
            // 退出去了但没走到 CTA：屏幕腾出来了，这一阶不算数，接着走下一轮
            if (ad.outcome == "left") { stopped = "ad_left"; continue }
            if (ad.outcome != "closed") { stopped = ad.outcome; break }
            watched++
            // 4. 抓包开着时核对这一阶到底发没发
            if (ctx.network != null) rewards += finishWatchRewards(ctx)
            state = apiState(ctx)
        }

        return ToolExecution(buildJsonObject {
            put("ok", stopped == "round_limit" || stopped == "done")
            put("watched", watched)
            put("claimed", claimed)
            put("taps", taps)
            if (ctx.network != null) put("verifiedRewards", rewards)
            put("stopped", stopped)
            state?.let {
                put("apiProcess", it.process)
                put("apiTotal", it.total)
                put("apiClaimable", it.claimable)
            }
            put("rounds", JsonArray(trace))
        })
    }

    /**
     * 走完一次广告：等它盖上来 → 放完 → 点 CTA 待够时长 → 回来 → 关掉。
     *
     * 广告的窗口读屏看不到（起点这批广告是广告 SDK 自己画的，里面一个可读的文字节点都没有），
     * 所以全程不看广告里的字，只看三样：[taskTexts] 还在不在（判广告盖上来没有、关掉没有）、
     * 前台 App 是谁（判 CTA 点出去没有）、点完 ✕ 之后网页回来了没有。
     *
     * 「点 CTA 待够时长」这步不能省：这批广告写的是「点击广告浏览 15 秒 即可领取奖励」，
     * 光等不放直接关，弹的是「现在退出就没有奖励哦」。读不出前台 App 时不敢瞎点，退回到只关掉。
     */
    private suspend fun watch(
        sub: SubActions,
        ctx: ToolContext,
        steps: Steps,
        taskTexts: List<String>,
        host: String?,
        n: Int,
        trace: MutableList<JsonObject>,
        hold: Int,
    ): AdRun {
        var taps = 0
        // 1. 等广告盖上来：网页上的任务入口看不见了，就是它把屏占住了
        var shown = false
        var polls = 0
        while (polls++ < AD_SHOW_POLLS) {
            // 阶梯名可能被滚出可视区，单看它会把「滚了一下」误判成「广告盖上来」；
            // 模块标题一起消失才是真的换屏了。
            if (find(sub, ctx, steps, taskTexts) == null &&
                find(sub, ctx, steps, listOf(TASK_TITLE)) == null
            ) { shown = true; break }
            delay(POLL_MS)
        }
        if (!shown) return AdRun("no_ad", taps)

        // 2. 让正片放完。放完之前点什么都没用，倒计时没走完不给奖励。
        //
        //    有的是播完就直接结算：左上角那句「观看 N 秒后即可获得奖励」变成「恭喜获得奖励」，
        //    一次跳转都不用发生。真机实测（2026-12-01，众安 / 腾讯视频两支）不点 CTA 照样发奖，
        //    点了反而把微信或应用商店叫起来——屏幕被顶走、广告退到后台，还得靠遮罩和拦截兜。
        //    所以这段等待改成边等边看：文案一变就停，立刻去关广告，CTA 那整套一步都不走。
        //    读不到才按原来的路子继续等够时长再点 CTA（少数素材只认点击，不能一并砍掉）。
        var autoRewarded = false
        var waited = 0
        while (waited++ < VIDEO_POLLS + REWARD_POLLS) {
            if (pick(screenWords(sub, ctx, steps), split(REWARD_MARKS)) != null) {
                autoRewarded = true
                break
            }
            delay(POLL_MS)
        }
        if (autoRewarded) trace += round(n, "reward", "auto")

        // 3. 点 CTA，让广告记下「跳出去了」，再待够时长
        var target: String? = null
        var dialog: Hit? = null
        var ctaTapped = false
        var held = 0
        if (host != null && !autoRewarded) {
            // 广告刚盖上来那一刻素材还在淡入，第一次读屏经常一个字都读不到。
            // 2026-11 真机上有一整支就是这么废掉的：读到 null → 五个兜底坐标挨个落空 →
            // 关了三次 ✕、弹出「现在退出就没有奖励哦」→ 白跑。可等到挽留页那会儿，
            // 同一屏又能读到「去微信看看」，说明字一直都在，只是读早了。
            // 所以读不到就隔一会儿再读，多花三四秒，比放掉一支广告划算。
            var cta = pickCta(screenWords(sub, ctx, steps))
            var reread = 0
            while (cta == null && reread < CTA_REREADS) {
                reread++
                delay(POLL_MS)
                cta = pickCta(screenWords(sub, ctx, steps))
            }
            // 记的是「为了等字出现多读了几次」，0 表示第一眼就看到了
            if (reread > 0) trace += round(n, "cta_wait", "$reread")
            val hit = cta
            // 文字中心只算第一次尝试，没反应就接着按实测坐标戳。
            // OCR 给的是文字框的中心，而可点区域是卡片渲染出来的那块，两者差几十像素很常见；
            // 以前这里二选一（有字就不试兜底坐标），等于把兜底表废掉了。
            val points = buildList {
                if (hit != null) add(hit.x to hit.y)
                for (p in CTA_POINTS) if (p != hit?.let { it.x to it.y }) add(p)
            }
            for ((i, point) in points.withIndex()) {
                val (x, y) = point
                if (!tapAt(sub, ctx, steps, x, y)) return AdRun("tap_failed", taps)
                taps++
                ctaTapped = true
                // 第一下按字点的，日志留字方便对照；后面按坐标点的，记坐标
                val where = if (i == 0 && hit != null) hit.text.take(20) else "$x,$y"
                trace += round(n, "cta", where)

                // 点完先看有没有跳转确认框——它是现成的一层 hold，别浪费。
                //
                // 框弹出来那一瞬广告就失焦了，SDK 的「在落地页停留」从这里开始计时；
                // 停在框上十几秒再按取消，奖励照发，人一步都没离开起点。
                // 以前这里上来就盖遮罩，正好把这个框盖掉：京东那类广告只弹这一次，
                // 盖掉之后屏上是我们的倒计时，广告那边什么都没记到。
                delay(CTA_SETTLE_MS)
                dialog = jumpDialog(sub, ctx, steps)
                if (dialog != null) break

                // 没有框，看是不是真跳出去了（少数素材不弹框，直接切前台）
                val app = foreground(sub, ctx, steps)
                if (app != null && app != host) { target = app; break }

                // 既没弹框、前台也没换：ColorOS 的免拦截名单让微信一声不响地跳走，
                // 或者守卫把这次跳转静默吃掉了。屏上什么都没发生，广告不会开始计时，
                // 只能自己画一层把它压到后台——这条路上遮罩是唯一的 hold。
                if (hold > 0) {
                    held = holdOverlay(ctx, hold)
                    trace += round(n, "hold", if (held > 0) "$held" else "fail")
                    if (held > 0) {
                        repeat(BROWSE_POLLS) { delay(POLL_MS) }
                        break
                    }
                }
            }
        }
        if (dialog != null) {
            // 停在框上把时长耗掉，最后按「取消」：广告记到了一次跳转点击，人一次都没进微信。
            // 这条路上不产生任何跨 App 的调用，对方也拿不到这一次唤起。
            trace += round(n, "dialog", "confirm")
            repeat(BROWSE_POLLS) { delay(POLL_MS) }
            // 十几秒过去，认框那份快照早过期了（ref 只在产生它的那次读屏里有效），
            // 拿旧的去点只会回 `ref_expired`。重新认一次，框还在就按它。
            val shut = jumpDialog(sub, ctx, steps)
            if (shut != null && tap(sub, ctx, steps, shut)) {
                taps++
                trace += round(n, "dismiss", shut.name)
                delay(CTA_SETTLE_MS)
            }
            // 按完还在别人家（少数 ROM 的框点了直接放行），按返回把人带回来
            var backs = 0
            while (backs < 3 && foreground(sub, ctx, steps) != host) {
                if (!back(sub, ctx, steps)) return AdRun("tap_failed", taps)
                backs++
                delay(CTA_SETTLE_MS)
            }
            if (backs > 0) trace += round(n, "back", "$backs")
            if (foreground(sub, ctx, steps) != host) return AdRun("stuck_outside", taps)
        } else if (target != null) {
            trace += round(n, "jump", target)
            // 真跳出去了：在这儿把停留时长耗满，再只按返回把人带回来
            repeat(BROWSE_POLLS) { delay(POLL_MS) }
            // 已经没有框可按了：只按返回，不点任何按钮、不授权任何东西，也不去读那边的界面
            var backs = 0
            while (backs < 3 && foreground(sub, ctx, steps) != host) {
                if (!back(sub, ctx, steps)) return AdRun("tap_failed", taps)
                backs++
                delay(CTA_SETTLE_MS)
            }
            trace += round(n, "back", "$backs")
            // 退不回来就别接着点了：后面每一下都会落在别人家的界面上
            if (foreground(sub, ctx, steps) != host) return AdRun("stuck_outside", taps)
        } else if (ctaTapped && held == 0) {
            // `held > 0` 这条不进：遮罩上已经把 15 秒耗完了，再等一遍就是白花 16 秒。
            // 点了 CTA，可既没弹跳转确认框，前台也没换——落地页开在广告自己的 WebView 里。
            // 2026-11 的学而思素材就是这样：广告计的是「在落地页停留 15 秒」，
            // 不看前台是谁。以前这条路会立刻去关广告，结果弹「现在退出就没有奖励哦」，
            // 三轮打完走 `ad_timeout`，一整支广告白放。所以这里照样把时长耗满。
            trace += round(n, "browse", "in_ad")
            repeat(BROWSE_POLLS) { delay(POLL_MS) }
        }

        // 4. 关掉广告，回到网页。
        //    ✕ 是图标，OCR 读不到，但它在无障碍树里有名字（优量汇：`点击退出关闭视频`）且带 ref，
        //    所以先按名字点——这一路横竖屏都准；名字查不到才退回 OCR，最后才是坐标候选。
        var closeTry = 0
        repeat(3) {
            if (find(sub, ctx, steps, taskTexts) != null) return AdRun("closed", taps)
            val named = find(sub, ctx, steps, split(CLOSE_NAMES))
            if (named != null && tap(sub, ctx, steps, named)) {
                taps++
                trace += round(n, "close", named.name.take(20))
                delay(CLOSE_SETTLE_MS)
                return@repeat
            }
            val close = pick(screenWords(sub, ctx, steps), listOf("退出关闭", "关闭", "跳过"))
            val points = if (steps.landscape) LANDSCAPE_CLOSE_POINTS else CLOSE_POINTS
            val x: Int
            val y: Int
            if (close != null) {
                x = close.x
                y = close.y
            } else {
                val point = points[closeTry.coerceAtMost(points.lastIndex)]
                closeTry++
                x = point.first
                y = point.second
            }
            if (!tapAt(sub, ctx, steps, x, y)) return AdRun("tap_failed", taps)
            taps++
            trace += round(n, "close", close?.text?.take(20) ?: "$x,$y")
            delay(CLOSE_SETTLE_MS)
        }
        if (find(sub, ctx, steps, taskTexts) != null) return AdRun("closed", taps)
        // 4.1 还盖着、屏上又是「现在退出就没有奖励哦」：刚才那下 CTA 没算数。
        //     挽留页上那个「点击去浏览」就是同一个按钮，再点一次、待够时长，比直接放弃多一次机会。
        //     奖励已经到账的这轮不再点任何按钮：那时候屏上还挂着广告自带的「点击了解详情」，
        //     认错了就是把一支已经结算的广告再点出去一次。
        val again = if (autoRewarded) null else pickCta(screenWords(sub, ctx, steps))
        if (again != null && tapAt(sub, ctx, steps, again.x, again.y)) {
            taps++
            trace += round(n, "retry", again.text.take(20))
            delay(CTA_SETTLE_MS)
            val app = foreground(sub, ctx, steps)
            if (app != null && app != host) {
                // 这一次真跳出去了：待够时长，只按返回，不在对方界面点任何东西
                repeat(BROWSE_POLLS) { delay(POLL_MS) }
                var backs = 0
                while (backs < 3 && foreground(sub, ctx, steps) != host) {
                    if (!back(sub, ctx, steps)) return AdRun("tap_failed", taps)
                    backs++
                    delay(CTA_SETTLE_MS)
                }
                trace += round(n, "back", "$backs")
                if (foreground(sub, ctx, steps) != host) return AdRun("stuck_outside", taps)
            } else {
                repeat(BROWSE_POLLS) { delay(POLL_MS) }
            }
            var againTry = 0
            repeat(3) {
                if (find(sub, ctx, steps, taskTexts) != null) return AdRun("closed", taps)
                val named = find(sub, ctx, steps, split(CLOSE_NAMES))
                if (named != null && tap(sub, ctx, steps, named)) {
                    taps++
                    trace += round(n, "close", named.name.take(20))
                    delay(CLOSE_SETTLE_MS)
                    return@repeat
                }
                val close = pick(screenWords(sub, ctx, steps), listOf("退出关闭", "关闭", "跳过"))
                val retryPoints = if (steps.landscape) LANDSCAPE_CLOSE_POINTS else CLOSE_POINTS
                val point = retryPoints[againTry.coerceAtMost(retryPoints.lastIndex)]
                againTry++
                val cx = close?.x ?: point.first
                val cy = close?.y ?: point.second
                if (!tapAt(sub, ctx, steps, cx, cy)) return AdRun("tap_failed", taps)
                taps++
                trace += round(n, "close", close?.text?.take(20) ?: "$cx,$cy")
                delay(CLOSE_SETTLE_MS)
            }
            if (find(sub, ctx, steps, taskTexts) != null) return AdRun("closed", taps)
        }
        // 4.2 还是关不掉：认了这次没拿到，把屏腾出来，不然下面几轮全点在广告上。
        //     挽留页的按钮在无障碍树里常常没有，靠 OCR 找「放弃」；横版素材连「放弃」都读不到，
        //     就按一次返回——广告页返回等于退出（有的会先弹挽留页，再点一次「放弃」）。
        val leaveWord = pick(screenWords(sub, ctx, steps), listOf("放弃"))
        if (leaveWord != null && tapAt(sub, ctx, steps, leaveWord.x, leaveWord.y)) {
            taps++
            trace += round(n, "leave", leaveWord.text.take(20))
            delay(CLOSE_SETTLE_MS)
        } else {
            val leave = find(sub, ctx, steps, split(LEAVE_TEXTS))
            if (leave != null && tap(sub, ctx, steps, leave)) {
                taps++
                trace += round(n, "leave", leave.name)
                delay(CLOSE_SETTLE_MS)
            } else {
                // 广告页按返回：退出广告，或弹「现在退出就没有奖励哦」。
                // 退出之后前台可能已经不是起点了（比如任务结束回到 Mika），
                // 那就别再按了——后面每一下都会落在别人家的界面上。
                if (!back(sub, ctx, steps)) return AdRun("tap_failed", taps)
                taps++
                trace += round(n, "back", "1")
                delay(CLOSE_SETTLE_MS)
                if (foreground(sub, ctx, steps) != host) return AdRun("left", taps)
                if (find(sub, ctx, steps, taskTexts) != null) return AdRun("left", taps)
                val quit = pick(screenWords(sub, ctx, steps), listOf("放弃"))
                if (quit != null && tapAt(sub, ctx, steps, quit.x, quit.y)) {
                    taps++
                    trace += round(n, "leave", quit.text.take(20))
                    delay(CLOSE_SETTLE_MS)
                }
            }
        }
        if (find(sub, ctx, steps, taskTexts) == null) return AdRun("ad_timeout", taps)
        // 关是关掉了，但这次没走到 CTA/没等够，只能算「退出来了」，不能算 watched。
        //
        // `autoRewarded` 要算进来：播完自动结算的那批（众安、腾讯视频那种）从头到尾不点 CTA，
        // 广告是靠反复按返回/点放弃才关掉的，走的就是这条收尾。只按「trace 里有没有 cta」判，
        // 它们全被记成 `left`，`watched` 一路是 0——广告明明结算了，报回去却说一支没看。
        val ctaTappedInRound = trace.any {
            it["round"]?.toString() == n.toString() && it["do"]?.toString() == "cta"
        }
        return AdRun(if (ctaTappedInRound || autoRewarded) "closed" else "left", taps)
    }

    /** 一次广告的结果：[outcome] 见 [watch] 的返回说明，[taps] 是这一趟按了几次。 */
    private data class AdRun(val outcome: String, val taps: Int)

    /**
     * 在任务所在的那块虚拟屏上盖一个带倒计时的「正在打开…」窗口，到点自己消失。
     *
     * 激励广告认的是「点了 CTA，起点被切到后台，人在别处待够 15 秒」。系统那份
     * 「是否允许打开微信」的确认框正好满足，可 ColorOS 把微信放进了免拦截名单
     * （`mcs_not_intercept_pkg`，移除后重启服务也不弹），点 CTA 直接跳走。
     * 那就自己画一层，条件跟系统框一样：起点失焦、屏上有个框、时间在走。
     *
     * 走 `am start --display`：`phone_system_command` 那条路认得出是启动 App，
     * 第一次提醒、第二次直接拦下，跑一轮里只能成功一回。
     *
     * 这是**兜底**：点完 CTA 先看系统自己有没有弹「想要打开…」的框，弹了就停在框上耗时间，
     * 根本不走到这儿。只有既不弹框、前台也没换的时候才需要自己画一层。
     *
     * @return 实际盖上去的秒数；没盖成返回 0
     */
    private suspend fun holdOverlay(ctx: ToolContext, seconds: Int): Int {
        val command = "am start --display \$MIKA_DISPLAY_ID " +
            "-n com.wangzan101.mika/.cap.phone.hold.HoldOverlayActivity --ei seconds $seconds"
        val result = runCatching { ctx.screen.systemCommand(command) }.getOrNull() ?: return 0
        if (result.exitCode != 0) return 0
        return seconds
    }

    /**
     * 点屏幕上的一个千分比位置（`x`/`y` 都是 0-999），广告里那些读不到字的地方只能这么点。
     *
     * 走的是 `phone_gesture` 而不是 `phone_tap` 的 x/y：脚本通道里「点到什么」必须能解析出来，
     * 而广告是广告 SDK 自绘的全屏页，无障碍树是空的（`treeQuality: unusable`），
     * `phone_tap` 带坐标会被判 `target_unresolved` 直接拦下——真机上就停在 `tap_failed`。
     * 路径手势不做目标解析，落下去就是落下去。
     */
    private suspend fun tapAt(sub: SubActions, ctx: ToolContext, steps: Steps, x: Int, y: Int): Boolean {
        val point = JsonArray(listOf(JsonPrimitive(x), JsonPrimitive(y)))
        val args = buildJsonObject {
            put("paths", JsonArray(listOf(JsonArray(listOf(point, point)))))
            put("durationMs", 80)
        }
        val result = runCatching {
            sub.run(Part.ToolCall("${ctx.callId}.tap${steps.n++}", "phone_gesture", args.toString()))
        }.getOrNull() ?: return false
        return result.content["ok"] == JsonPrimitive(true)
    }

    /**
     * 屏幕上是不是「即将打开微信」这种跳转确认框：同一个屏上既有取消、又有打开。
     *
     * 只要一个「取消」不算——正经 App 里到处都是取消；两边都在才敢当确认框，才敢按取消。
     */
    private suspend fun jumpDialog(sub: SubActions, ctx: ToolContext, steps: Steps): Hit? {
        // 顺序不能反：`phone_query` 每查一次就刷新一次屏快照，ref 只在产生它的那次读屏里有效
        // （带旧 snapshotId 去点会直接回 `ref_expired`）。所以先确认「打开」在，最后再查「取消」，
        // 这样拿到的 ref 才是当前快照里的。
        if (find(sub, ctx, steps, split(ACCEPT_TEXTS)) == null) return null
        return find(sub, ctx, steps, split(DISMISS_TEXTS))
    }

    /**
     * 屏上读得出来的字（无障碍树缺失时由截图 OCR 补）。
     *
     * `visibleText[].center` **已经是 0-999 的千分比**（与 `phone_tap` 的 x/y 同一套网格），
     * 不要再按 viewport 折算一次——真机上就是这么把所有点击都打到屏幕左上角的。
     */
    private suspend fun screenWords(sub: SubActions, ctx: ToolContext, steps: Steps): List<ScreenWord> {
        val result = runCatching {
            sub.run(Part.ToolCall("${ctx.callId}.o${steps.n++}", "phone_observe", "{}"))
        }.getOrNull() ?: return emptyList()
        if (result.content["ok"] != JsonPrimitive(true)) return emptyList()
        (result.content["viewport"] as? JsonObject)?.let { view ->
            (view["width"] as? JsonPrimitive)?.intOrNull?.let { steps.width = it }
            (view["height"] as? JsonPrimitive)?.intOrNull?.let { steps.height = it }
        }
        val list = result.content["visibleText"] as? JsonArray ?: return emptyList()
        return list.mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            val text = (o["text"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            val c = (o["center"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull } ?: return@mapNotNull null
            if (c.size < 2) return@mapNotNull null
            ScreenWord(text, c[0].coerceIn(0, 999), c[1].coerceIn(0, 999))
        }
    }

    /** 按候选词的顺序挑第一个出现在屏上的；一个都没读到给 null。 */
    private fun pick(words: List<ScreenWord>, keys: List<String>): ScreenWord? {
        for (k in keys) words.firstOrNull { it.text.contains(k) }?.let { return it }
        return null
    }

    /**
     * 广告里那个「点了就走」的按钮。
     *
     * 同一批素材里正文也会出现「微信」（「去微信立即玩小游戏」的落地页尤其多），
     * 单取第一个命中会点到标题上。CTA 永远在卡片底部，所以同一个词取 y 最大的那行。
     *
     * 但挽留弹窗（「现在退出就没有奖励哦」）盖上来以后，这条规则会点错地方：
     * 落地页底部那个「去微信看看」还在 OCR 里（y≈876），可它被这层遮罩挡着，
     * 点上去什么都不会发生；弹窗里真正能点的是「点击去浏览」（y≈611）。
     * 真机上就这么空转过一整支广告。所以先认弹窗，认到了只点弹窗里的按钮。
     */
    private fun pickCta(words: List<ScreenWord>): ScreenWord? {
        if (words.any { it.text.contains("没有奖励") || it.text.contains("放弃奖励") }) {
            pick(words, RETENTION_CTA_TEXTS)?.let { return it }
        }
        for (k in CTA_TEXTS) {
            val hit = words.filter { it.text.contains(k) }.maxByOrNull { it.y }
            if (hit != null) return hit
        }
        return null
    }

    /** 屏上的一句话和它的千分比中心。 */
    private data class ScreenWord(val text: String, val x: Int, val y: Int)

    /** 现在前台是哪个 App；读不出来给 null（读不出来就不敢按位置瞎点）。 */
    private suspend fun foreground(sub: SubActions, ctx: ToolContext, steps: Steps): String? {        val result = runCatching {
            sub.run(Part.ToolCall("${ctx.callId}.d${steps.n++}", "phone_diagnose", "{}"))
        }.getOrNull() ?: return null
        return (result.content["currentApp"] as? JsonPrimitive)?.contentOrNull
    }

    /** 返回键。 */
    private suspend fun back(sub: SubActions, ctx: ToolContext, steps: Steps): Boolean {
        val result = runCatching {
            sub.run(Part.ToolCall("${ctx.callId}.b${steps.n++}", "phone_back", "{}"))
        }.getOrNull() ?: return false
        return result.content["ok"] == JsonPrimitive(true)
    }

    /** 这次广告服务端发了几条奖励；抓包没开着、或这段时间没有 `finishWatch` 时为 0。 */
    private suspend fun finishWatchRewards(ctx: ToolContext): Int {
        val net = ctx.network ?: return 0
        val status = runCatching { net.captureStatus() }.getOrNull()
        if (status != null && !status.capturing) return 0
        val body = runCatching { net.getResponseBody(null, FINISH_WATCH, asString = true) }.getOrNull() ?: return 0
        val text = body.body ?: return 0
        if (RewardTaskPlan.succeeded(text) == false) return 0
        return RewardTaskPlan.rewardCount(text).coerceAtLeast(0)
    }

    /** 抓包开着时读一次任务接口，读不到就当作不知道（返回 null，完全按屏幕走）。 */
    private suspend fun apiState(ctx: ToolContext): RewardTaskState? {
        val net = ctx.network ?: return null
        val status = runCatching { net.captureStatus() }.getOrNull()
        if (status == null || !status.capturing) return null
        val body = runCatching { net.getResponseBody(null, MAIN_PAGE, asString = true) }.getOrNull() ?: return null
        return body.body?.let { RewardTaskPlan.readMainPage(it) }
    }

    /**
     * 按候选文字依次查，返回第一个满足 [accept] 的命中。
     *
     * [accept] 是用来把「领过了」的按钮排掉的：`已领取` 里含 `领取`，只按文字模糊匹配会一直命中它，
     * 于是一轮轮点灰按钮、`claimed` 一路上涨，广告一次都没播——真机第一次跑就是这么卡住的。
     */
    private suspend fun find(
        sub: SubActions,
        ctx: ToolContext,
        steps: Steps,
        texts: List<String>,
        accept: (Hit) -> Boolean = { true },
    ): Hit? {
        for (text in texts) {
            val args = buildJsonObject { put("text", text); put("limit", 5) }
            val result = runCatching {
                sub.run(Part.ToolCall("${ctx.callId}.q${steps.n++}", "phone_query", args.toString()))
            }.getOrNull() ?: continue
            if (result.content["ok"] != JsonPrimitive(true)) continue
            hits(result.content, text).firstOrNull(accept)?.let { return it }
        }
        return null
    }

    /** 一次查询里的所有可点命中；元素自己的文字留在 [Hit.name]，用来判断它是不是「已领取」。 */
    private fun hits(content: JsonObject, label: String): List<Hit> {
        val snapshotId = (content["snapshotId"] as? JsonPrimitive)?.contentOrNull ?: return emptyList()
        val matches = (content["matches"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: return emptyList()
        return matches.mapNotNull { match ->
            val ref = ((match["actionRef"] ?: match["ref"]) as? JsonPrimitive)?.takeIf { it.isString }?.content
            val bounds = (match["bounds"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull } ?: emptyList()
            if (ref == null && bounds.size < 4) return@mapNotNull null
            val name = ((match["name"] ?: match["text"]) as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: label
            Hit(snapshotId, ref, bounds, label, name)
        }
    }

    /**
     * 点一下。有可点的编号就按编号点；只有位置的就点文字中心。
     *
     * 网页（WebView）里的文字常常没有可点击的编号，只有位置——福利中心就是这种，
     * 只按编号点会一直点不动，所以位置这一路必须留着。
     */
    private suspend fun tap(sub: SubActions, ctx: ToolContext, steps: Steps, hit: Hit): Boolean {
        // 有可点的编号就按编号点；没有编号的走手势（原因见 tapAt）
        val ref = hit.ref
        if (ref != null) {
            val args = buildJsonObject { put("ref", ref); put("snapshotId", hit.snapshotId) }
            val result = runCatching {
                sub.run(Part.ToolCall("${ctx.callId}.tap${steps.n++}", "phone_tap", args.toString()))
            }.getOrNull() ?: return false
            return result.content["ok"] == JsonPrimitive(true)
        }
        // `phone_query` 的 bounds 是像素，手势路径要的是 0–999。以前直接拿像素当千分比，
        // 在 WebView 这种「有文字、没编号」的节点上必然越界（y 上千），点一下就报参数错。
        // 这里改成按文字去 OCR 那棵树里找同一行的 center——它本来就是千分比。
        val words = screenWords(sub, ctx, steps)
        val spot = words.filter { it.text.contains(hit.name) || hit.name.contains(it.text) }
            .maxByOrNull { it.text.length }
            ?: return false
        return tapAt(sub, ctx, steps, spot.x, spot.y)
    }

    /** 按候选文字查一次，返回这一屏上全部命中（用来在多个同名按钮里挑一个）。 */
    private suspend fun findAll(
        sub: SubActions,
        ctx: ToolContext,
        steps: Steps,
        texts: List<String>,
        limit: Int = 10,
    ): List<Hit> {
        for (text in texts) {
            val args = buildJsonObject { put("text", text); put("limit", limit) }
            val result = runCatching {
                sub.run(Part.ToolCall("${ctx.callId}.q${steps.n++}", "phone_query", args.toString()))
            }.getOrNull() ?: continue
            if (result.content["ok"] != JsonPrimitive(true)) continue
            val all = hits(result.content, text)
            if (all.isNotEmpty()) return all
        }
        return emptyList()
    }

    /**
     * 「激励任务」这一块今天是不是已经领满了。
     *
     * 判据是卡片右侧那个按钮的文字：它跟标题在同一条水平线上，写着「已领取」「明天再来」这类字。
     * 不能只看「屏上有没有已领取」——别的任务也可能已经领过，那会把还有阶梯要走的一天误判成收工。
     *
     * 查询顺序同样是为了 ref 不过期：标题先查，按钮后查。
     */
    private suspend fun incentiveClaimed(sub: SubActions, ctx: ToolContext, steps: Steps): Boolean {
        val anchor = find(sub, ctx, steps, listOf(TASK_TITLE)) ?: return false
        if (anchor.bounds.size < 4) return false
        val ay = (anchor.bounds[1] + anchor.bounds[3]) / 2
        val claimed = find(sub, ctx, steps, split(CLAIMED_TEXTS)) ?: return false
        if (claimed.bounds.size < 4) return false
        val cy = (claimed.bounds[1] + claimed.bounds[3]) / 2
        return kotlin.math.abs(cy - ay) < ROW_TOLERANCE
    }

    /**
     * 「激励任务」这张卡片右侧的「去完成」。
     *
     * 2026-11 起福利中心把任务入口收成了卡片右侧一个「去完成」，阶梯上的奖励名只是标签，
     * 点了页面不动；而页面上还并排着「完成 3 个广告任务」「完成 1 个广告任务」
     * 「做任务得白泽宇航员装扮」几个同样叫「去完成」的按钮，按文字取第一个会点错卡片。
     * 所以用「激励任务」标题做锚点，取离它最近的那一个。
     */
    private suspend fun findEntry(
        sub: SubActions,
        ctx: ToolContext,
        steps: Steps,
        taskTexts: List<String>,
    ): Hit? {
        // 指定了任务名就先拿它当锚点：屏上并排着「完成 3 个广告任务」「完成 1 个广告任务」，
        // 各有各的「去完成」。一律按「激励任务」去找，要么点到别人那张卡，要么那张卡已领满
        // （右侧压根没有按钮）时一个都取不到。
        // 指定词只是阶梯奖品的标签时不跟任何按钮同一行，nearestEntry 会返回 null，
        // 自然回落到标题，行为跟以前一样。
        val named = taskTexts.firstOrNull()?.takeIf { it != TASK_TITLE }
        if (named != null) {
            val anchor = find(sub, ctx, steps, listOf(named))
            if (anchor != null) nearestEntry(sub, ctx, steps, anchor)?.let { return it }
        }
        val anchor = find(sub, ctx, steps, listOf(TASK_TITLE)) ?: return null
        return nearestEntry(sub, ctx, steps, anchor)
    }

    /**
     * 离 [anchor] 最近的那个「去完成」，只认同一行的。
     *
     * 阈值以前放到 1200px、最后还会 `?: entries.first()` 兜回一个，于是阶梯领完之后
     * 一直去点别人的「去完成」，广告照播、奖励记在别的任务上。现在超出容差就是没有。
     */
    private suspend fun nearestEntry(
        sub: SubActions,
        ctx: ToolContext,
        steps: Steps,
        anchor: Hit,
    ): Hit? {
        // 顺序同样是为了 ref 不过期：锚点先查，要点的「去完成」最后查。
        val entries = findAll(sub, ctx, steps, split(ENTRY_TEXTS))
        if (entries.isEmpty()) return null
        if (anchor.bounds.size < 4) return entries.first()
        val ay = (anchor.bounds[1] + anchor.bounds[3]) / 2
        return entries.asSequence()
            .filter { it.bounds.size >= 4 }
            .map { it to kotlin.math.abs((it.bounds[1] + it.bounds[3]) / 2 - ay) }
            .filter { (_, dy) -> dy < ROW_TOLERANCE }
            .minByOrNull { (_, dy) -> dy }
            ?.first
    }

    private fun round(n: Int, what: String, label: String) = buildJsonObject {
        put("round", n); put("do", what); put("on", label.take(40))
    }

    private fun split(raw: String?): List<String> =
        raw.orEmpty().split(',', '，', '|').map(String::trim).filter(String::isNotEmpty).take(8)

    private fun failure(error: String) = ToolExecution(buildJsonObject { put("ok", false); put("error", error) })

    private data class Hit(
        val snapshotId: String,
        val ref: String?,
        val bounds: List<Int>,
        /** 当初查它用的词。 */
        val label: String,
        /** 元素自己写的字，可能是 `已领取`、`领取` 这种跟查询词不完全一样的。 */
        val name: String,
    ) {
        /** 同一块屏上的同一个元素。领过一次之后按这个排掉，免得一轮轮点同一个灰按钮。 */
        val key: String get() = "$snapshotId|${ref ?: bounds.joinToString(",")}"
    }

    /** 抓包时用来核对的两个接口。 */
    private const val FINISH_WATCH = "video/adv/finishWatch"
    private const val MAIN_PAGE = "video/adv/mainPage"
}
