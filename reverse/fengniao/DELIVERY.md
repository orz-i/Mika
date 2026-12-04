# 风鸟 · 交付归档（2026-12-02）

> 这份文档回答三件事：**东西在哪、怎么验、改的时候还要动哪里**。
> 发现过程与证据在 [`REPORT.md`](REPORT.md)，接口契约在
> [`knowledge/apps/fengniao/references/api.md`](../../core/src/main/resources/knowledge/apps/fengniao/references/api.md)。
> 三者分工：REPORT 记「为什么是这样」，api.md 记「契约长什么样」，本文记「怎么用、怎么改」。

## 0. 一句话

风鸟的「搜索 → 建单 → 详情 → 维度」整条链路，已经不用写代码了：插件包
`plugin.json` 里六条声明式配方 + 宿主一个 `phone_app_api` 工具，登录令牌自动带、
响应头轮换的新令牌自动存、业务层拒绝（HTTP 200 但游客超限）能认出来。

## 1. 交付物地图

改动前先看这张表，知道动一处会牵到哪。

| 路径 | 是什么 | 改它要注意 |
|---|---|---|
| `aau/aau-common/src/main/assets/aau_capture_plugins/fengniao/plugin.json` | 六条配方（这个包只有 `apis`，没有 `flow`） | **改完必须 bump `version`**，否则设备上已装的副本不会覆盖；跑 `FengniaoApiRecipeTest` |
| `aau/aau-ui/src/main/java/com/agent/use/api/AppApi.kt` | `apis` 声明式层：单步 / `chain` 多步、参数三种来源、`errors` 规则解析 | 解析失败要能说清是哪条配方哪一步，别吞成空列表 |
| `core/src/main/kotlin/.../core/cap/phone/AppApiRunner.kt` | 执行器：拼 URL、编码 body、带令牌、认轮换、解释 `errors` | 令牌相关行为改动必须补 `AppApiRunnerTest` 的设备用例 |
| `core/src/main/kotlin/.../core/cap/phone/PhoneAppApi.kt` | 工具 `phone_app_api`：空 `api` 列清单，带 hint | 提示文案与 `prompts/tools/phone_app_api.md` 要一起改 |
| `core/src/main/kotlin/.../core/cap/phone/ApiPacks.kt` | 按包名找包内 `apis` | 多包同名配方的取舍规则在这里 |
| `aau/aau-common/src/main/java/.../plugin/external/ExternalCapturePluginLoader.kt` | 外部包加载，`channels` 里报 `api:N` | 计数取自包内 `apis`；解析失败会静默为 0，看到 0 不代表包没配方 |
| `core/src/main/resources/prompts/tools/phone_app_api.md` | 给模型的工具说明 | 改字数会动 `core/src/test/resources/prompt-surface/sizes.txt` 快照，跑测试按提示重生成 |
| `core/src/main/resources/knowledge/apps/fengniao/references/api.md` | 契约事实（请求头、信封、订单制、维度表） | 新增实测结论先写这里，再同步 SKILL.md 与 REPORT §9.5 |
| `core/src/main/resources/skills/fengniao-query/SKILL.md` + `scripts/fengniao.py` | 给 agent 的操作步骤与命令行脚本 | 维度名、参数名的口径必须与 api.md 一致 |
| `reverse/fengniao/tools/replay.py` | 完整命令行客户端：`search` / `order` / `detail` / `dim` / `raw` | 直连调试用；不改业务语义 |
| `reverse/fengniao/tools/verify_dims.py` | 一单多维度批量验证 | 必须带 `content-type: application/json`，否则全报 9999 |
| `reverse/fengniao/REPORT.md` | 逆向报告：体积、鉴权、抓包通路、真机验证 | 结论被推翻时改这里并留日期，不要删旧结论 |

## 2. 契约速查

这几条记不住就会白折腾一小时，全部实测过：

- `authorization` 是**裸 JWT**，加 `Bearer ` 反而 401。
- `app-device: android`、`app-fromplatform: riskbird` 是固定字面量，**不是设备 id**。
- 成功码是 `20000`，不是 HTTP 200。**但 `20000` 也可能没数据**：游客超限回
  `HTTP 200 + code:20000 + data.state:"limit:tourist"`，所以要认 `data.state`。
- 详情是**订单制**：先 `query-orders/create-async` 拿 `orderNo`，再按 `orderNo` 取
  `companies/basic-info/latest?type=jbxxInfo`，维度也按 `orderNo`。
- JWT 的 `exp` 是**客户端写的**，服务端按 `auth/tokens/check` 的 `isExpired` 判。执行器
  只把 `exp` 标成 `tokenState` 提示，不据此拒请求。
- 续期靠**响应头 `token` 轮换**（对应 H5 的 `acceptRotatedToken`）。`api/auth/refresh`
  在生线 404/401，不是可用的路。
- **维度名不要猜**：`GET companies/basic-info/count?orderNo=` 的 `data.apiData.count`
  有 143 个键，键名去掉 `Count` 就是 `dimension/list/<dim>` 的 `dim`。`data: null` 是
  名字不存在，`apiData: []` + `totalCount: 0` 才是「这家企业没这个维度」。
- 维度接口必须 `content-type: application/json`，按 form 发回 `code:9999 system error`——
  看着像名字错，其实是编码错。

## 3. 怎么验

三层，从便宜到贵：

```bash
# 1. 纯逻辑（不连网、不连设备）
./gradlew :core:test
./gradlew :aau-common:testDebugUnitTest

# 2. 配方结构（不连网）：plugin.json 能被解析、参数与 errors 规则齐全
./gradlew :aau-common:testDebugUnitTest --tests '*FengniaoApiRecipeTest'

# 3. 真机（需要一个注入过令牌的设备）
./gradlew :app:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.wangzan101.mika.cap.phone.AppApiDeviceTest
```

设备用例三条，第三条是真正的端到端：跑 `detail` 两步链拿 `orderNo`，再按 `orderNo`
取 `propertyTm`（商标），断言一万五千条、首屏 10 行——它把「插件包配方 → 执行器 →
令牌仓储 → 真接口」四段钉在一起。用例会备份并恢复 `tokens.json`，不会污染现场登录态。

命令行复现（不走 App）：

```bash
cd reverse/fengniao
python tools/replay.py --token-file token.txt search --key 腾讯
python tools/replay.py --token-file token.txt detail --business-id <id> --name '<公司名>'
python tools/verify_dims.py --token-file token.txt --business-id <id> --name '<公司名>'
```

## 4. 提交清单

两仓各一组，同一件事在两边的落点不同（Mika 是宿主与提示，aau 是解析层与包）。
下表只列**风鸟这条线**的提交；两仓还有起点广告与 flow 相关的提交未列。

**Mika**

| 提交 | 内容 |
|---|---|
| `b15d6c2b` | 维度名从 `basic-info/count` 取全表，纠正 `data:null` 判据 |
| `7be1b487` | 本地 `exp` 不再拒绝请求；设备用例隔离 |
| `d96ee543` | 维度补全来源与复现方式写进 REPORT |
| `503f7b64` | `phone_app_api` 认「200 但业务拒绝」，链路钉到设备 |
| `8a98da96` | `phone_app_api` 按配方打接口，搜索到详情一次调用 |
| `7c25f16b` | 登录后实测的接口契约取代旧推断 |

**aau**

| 提交 | 内容 |
|---|---|
| `f521b03` | 风鸟包补 `dimensions` / `dimension` 两条配方 |
| `44d8566` | 配方可声明业务层失败，风鸟补游客超限规则 |
| `24e51c5` | `plugin.json` 支持接口配方（`apis` 层），风鸟补五条 |

验收结果：`core` 3116 条、`aau-common` 189 条（两个模块的全量）、`AppApiDeviceTest` 3 条，全绿（2026-12-02）。

## 5. 改动影响面

问「改这个要动几处」时查这四条：

| 你改了 | 必须一起看 |
|---|---|
| `plugin.json` 任何配方 | bump `version`；`FengniaoApiRecipeTest`；设备用例是否还过 |
| `phone_app_api` 的行为或文案 | `AppApiRunnerTest` + `prompts/tools/phone_app_api.md` + `sizes.txt` 快照 |
| 维度名或判据 | `api.md` + `SKILL.md` + `REPORT.md §9.5` + `verify_dims.py` 的候选名单 |
| 令牌处理 | `AppApiRunner` + `AppApiRunnerTest` 的 `expiredTokenStillReachesTheServerSoItCanJudge` + 设备用例 |

## 6. 遗留与边界

| 项 | 状态 | 入口 |
|---|---|---|
| 143 个维度键只验了 46 个 | 抽样的 38 个通过、0 报错；剩余未逐个打 | 改 `verify_dims.py` 的候选名单重跑 |
| H5 二级页面接口 | 只覆盖了详情页那一批；其他页面未展开 | REPORT §9.5 有分包复现命令 |
| 计费点阈值 | 接口不拦，扣费在服务端，阈值未测 | 建单/监控/导出都算花钱，点之前问用户 |
| `app-sign` 真实算法 | 线上未启用，无样本可逆 | 若服务端打开 `set_app_sign`，需重新抓包 |
| `token-check` 的 body | 照抓包形态 `{"token":""}`，令牌走 header | 若服务端改为读 body，配方 `const` 要补 |
| `apis` 解析层的畸形输入 | 无专门单测，只有 `FengniaoApiRecipeTest` 对真包做正向断言 | 写坏一个配方只会静默少一条，建议补反向用例（缺 `path`、`chain` 里引用了不存在的步骤） |
| zygisk frida | 注入可用但 ART 上回滚必崩，已禁用 | 不要作为常规手段 |

## 7. 这份文档什么时候更新

只在这三种情况动它：

1. 新增配方或改配方语义 → 更新 §1 与 §4；
2. 推翻一条契约结论（如维度判据）→ 更新 §2，并在 REPORT 对应节留日期，旧结论划掉别删；
3. 遗留项清掉一项 → §6 改状态，写明依据的提交。

日常改代码不需要动本文；本文只记「对外可依赖的事实」与「维护入口」。
