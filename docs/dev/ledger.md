# 遗留账本

一句话：**账本以外没有遗留。** 文档正文里的「不阻塞」「待验」「下次再」「顺手」一律不算数——
要么在这里有一行，要么当它已经做完。

## 怎么用

- **开工先读这张表**，只挑「今天能关闭的」。关不掉的，不许开新的探索。
- 一行只有 `open` / `closed` 两种状态。不写「部分完成」「基本可用」「只差一点」。
- `closed` 要同时有四样，缺一样就还是 `open`：
  1. 代码或脚本改动（commit 或包版本号）；
  2. 一条固化这个场景的测试/快照（现场条件变成可重放的断言）；
  3. 真机在对应的**状态格子**（见下表）里跑过一次——纯静态判据的条目（比如「这个函数怎么切词」）
     允许用「测试即证据」代替真机，但要在证据栏写明为什么不涉及真机；
  4. 证据写进这一行：run json 路径、commit、包版本。
- 新坑先入账（症状 + 触发条件两栏就够），再动手。修完关账，**不许在 `reward-video-tool.md` §8.x 正文里留新尾巴**。
- 收工时若状态没变化，说明今天没关闭任何东西——这是允许的，但要写在当天结论里，不能靠「新增一条遗留」交差。

## 状态矩阵

页面状态不是「今天长什么样」，是几格的组合。每次真机跑必须记录落在哪一格。

| 格子 | 广告额度 | 按钮在树里 | 覆盖情况 |
| --- | --- | --- | --- |
| **S1** | 有 | 有盒子 | 12-11 上午自然跑到（8 轮闭环 244→311）；12-12 起按钮全零盒，这格暂时不存在 |
| **S2** | 已领完 | 有盒子 | 未跑（当前页面不存在这格） |
| **S3** | 有 | 零盒子（新版 H5） | **12-12 已跑通**：v59 两轮目标 round 1 `verifiedRewards=1`；当日完整额度 6 轮 169 步（1,0,0,1,0,0）、`verifiedRewards=2`、`all_claimed`。<br>**12-15 起点 7.9.490**：v59 单轮 33 步 `verifiedRewards=1`；v61 单轮 45 步 `verifiedRewards=1`（1688 挽留框路径 D，`returnto 1 → wait 恭喜 ✓ → reward 1`）；v62 单轮 55 步 `verifiedRewards=1`（得物素材，`hold 15 → 等 8s → wait 恭喜 ✓ → reward 1`，`output/live-v62-s1.jsonl`）；v62 rounds=2 第 1 轮淘宝素材（`dialog confirm`）`verifiedRewards=1`、第 2 轮 `all_claimed`（94 步，`output/live-v62-s2.jsonl`） |
| **S4** | 已领完 | 零盒子 | 12-11 v52 两次（`all_claimed`）；12-12 复跑见下 |

矩阵的意义：S4 绿只证明「判得出领完了」，S3 才证明脚本能干活。

## 已关闭

| ID | 是什么 | 关闭证据 |
| --- | --- | --- |
| **L-01** | `within` 在任务标题滚出屏时一律不命中，白跑一轮 | v54/v55：轮次头双向找任务区（往下 4 次、往回 3 次），找不到停 `task_not_found`。<br>真机 12-12：`phone_gesture` 出现在 round 1（此前 0 次），随后 `tap 去完成@834,591 ok`。<br>run：`output/live-v55b.json`、`output/live-v59.json` |
| **L-02** | 测试 within 写 120、生产写 30，测试守不住真机边界 | 测试常量改 30；新增 `withinMissesTheButtonOneRowBelowBySixty`（差 60 必须不命中），`MixedRowHost` 加了 `rowGap`（真机同行 0–10）。`:aau-ui:test` 全 124 例绿（`FlowRunnerTest` 42 例） |
| **L-03** | OCR 长度闸（`textHits`）没有任何单测 | 抽出纯函数 `textLineHits` + `TextLineHitsTest` 7 例（7 字过闸、4 字被挡、3 字不吞长句、1–2 字不兜底、整行相等优先、空词表原样、锚点跳闸）。`:core:test` 3153 例绿。<br>证据是测试：纯静态判据，不涉及真机格子 |
| **L-04** | `VisibleText.missing` 只测了默认去重路径，`keepAll` 无测试 | `VisibleTextTest.forcedTextKeepsLinesTheTreeAlreadyHas`：同一棵有「去完成」的树，默认 `observe` 剔掉、`{"text":true}` 保留并带 `center`。<br>证据是测试（同上） |
| **L-07** | **OCR 坐标点击在真机上从未成功点出过奖励** | 12-12 S3 格：v59 两轮，round 1 `tap 去完成@834,760 → tap 点击了解详情@499,891 → hold 20 → wait 恭喜 ✓ → reward 1`，`verifiedRewards=1`（抓包抓到 finishWatch）。<br>run：`output/live-v59.json` |
| **L-08** | 起点读书更新 7.9.490 后插件包没复验（三份是否同一份 + 基础流程还通不通） | 12-15：仓库 / APK / 设备内置三份 v59 哈希一致（`94208105…`）；设备 `files/capture_plugins/` 无覆盖；v59 单轮 33 步 `verifiedRewards=1`、`round_limit`（`output/live-sync-1215.json`）。升到 v61 再跑同格 45 步 `verifiedRewards=1`（`output/live-v61-s4.json`）；v62 三份一致（`8aeec1f51599`）单轮 55 步 `verifiedRewards=1`（`output/live-v62-s1.jsonl`） |
| **L-09** | 1688（阿里巴巴）/ 得物（POIZON）素材的挽留框（路径 D：「点击去浏览」只在挽留框里出现）没接在失败分支上，v59 撞上就判 `not_in_welfare` | v60/v61/v62：失败分支关一次广告后见 `exitNoticeTexts` → 点「点击去浏览」→ `dialog 20s` → 无系统框则 `hold 15`；v62 再原地等 8s 恭喜，没等到才 `returnto`（v61）。<br>12-15 S3 真机 1688：`tap 点击去浏览@496,611 → dialog none → hold 15 → returnto 1 → wait 恭喜 ✓ → reward 1`，v61 单轮 `verifiedRewards=1`（45 步，`output/live-v61-s4.json`）。<br>12-15 S3 真机 得物：`tap 点击去浏览@497,611 → dialog none → hold 15 → wait 恭喜 8s 超时 → sleep 1200 → wait 恭喜 ✓ → tap ✕ miss ×2 → returnto → tap ✕ → reward 1`，v62 单轮 `verifiedRewards=1`（55 步，`output/live-v62-s1.jsonl`） |
| **N-04** | 设备外部包会盖住内置包（排查方向错） | `docs/dev/reward-video-tool.md` §10 第 0 步给了检查命令（`ls files/capture_plugins/qidian/plugin.json` + 内置包 `version`）；12-15 实测三段：无覆盖→内置 59、v60 外部覆盖→60、装 v61 后删覆盖→内置 61 |

## 当前遗留

| ID | 症状 | 影响的判据 | 触发条件 | 关闭判据 | 状态 |
| --- | --- | --- | --- | --- | --- |
| **N-01** | 试玩类广告的 CTA 文案会换（12-12 是「去微信立即开玩」，比旧词多一个「开」） | 换素材就三次 CTA 全 miss，白等 50 秒 | 运营换素材 | 词表按周对齐一次真实素材（`ctaTexts` 已有「去微信立即开玩/去微信玩15秒」）；再出现新写法时**先补词再跑**，不靠重试 | open（本轮已补词，机制没解决） |
| **N-02** | 「看到恭喜」被当成「这一轮领到了」：12-12 完整额度跑出 `reward` = 1,0,0,1,0,0——**每 3 个广告才结算一次**（任务文案就写着「再完成3个广告任务得10点章节卡」）。所以 `reward 0` + 屏上有「恭喜」是常态，不能当失败，也不能当成功 | 汇报口径（「确认获得 2 次」）与真实结算次数；配额轮容易误报 | 一条任务要连看 3 个广告时 | 判据改成「`reward ≥1` 或 这行变已领取 / 变成下一个阶梯」；把「3 次一个奖」写进脚本参数（`adsPerReward`），别让模型自己数 | open |
| **N-03** | 关掉试玩广告不回到福利中心（实测落详情页），welfareTexts 等 6 秒为空 | 误判 `not_in_welfare` | 试玩广告关闭 | v59 已补「我 → 福利中心」；真机 12-12 两轮均未再因此判死，但仍需在 S3 连跑 3 轮确认 | open（待复验） |
| **L-05** | 主仓 10 个、aau 5 个提交只在本地 | 可追溯性 | 换机器、换人接手 | 与 origin 无差异；或明确写下「本项目按家风不 push」并划掉 | open |
| **L-06** | `roadmap.md` 第 9 条「真机待验证」把 8 类场景压成一行 | 无法逐项关闭 | 想起要验的时候 | 拆成 8 行（或在本账本建子表），每行有自己的触发条件与验收动作 | open |

## 关闭顺序

1. **N-02**：这是唯一会「看起来成功其实没领到」的判据，优先级高于一切文案问题。
2. **N-03**：S3 连跑 3 轮复验；顺带把 N-02 一起验。
3. **N-04**：做一条检查命令，别让下一个人再踩。
4. **L-05 / L-06**：账面动作，随手做，但不许拿来当「今天的成果」。
