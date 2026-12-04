# 风鸟接口与鉴权(4.7.6 / versionCode 47108)

数据来自 `classes6.dex` 的 Retrofit 契约与线上 `m2.riskbird.com/h5/assets/index-*.js` 的打包产物,两边一致。

## 环境

| 用途 | 地址 |
|---|---|
| 生产 API | `https://api.m.riskbird.com/` |
| 生产 API 备用(走站内反代) | `https://m2.riskbird.com/prod-qbb-api/` |
| H5 静态与页面 | `https://m2.riskbird.com/h5/` |
| H5 资源 | `https://m2.riskbird.com/riskbird-mobile-vue3/assets/` |
| 测试 | `https://test.riskbird.com/test-qbb-api/` |
| 开发 | `https://dev.riskbird.com/riskbird-api-dev/` |
| 下载落地页 | `https://fnapk.riskbird.com/fn` |

`prod-qbb-api` 这个路径名说明后端聚合了企查查(qbb)一类的数据源。生产环境用 `api.m.riskbird.com`,H5 打包里两者都出现,运行期按 `config.urlMobile` 选。

## 请求头

H5 的 `getAuthHeader()` 组装,原生侧再补一层(值来自 `AppRequestMetadata`)。下面带 ✅ 的是**真机抓包实测值**,不带的是从代码里读出来的约定:

| 头 | 值 | 说明 |
|---|---|---|
| `authorization` | `<裸 JWT>` | ✅ 登录态。**没有 `Bearer ` 前缀**,加上去反而 401 |
| `authorization` | `Basic a3N1ZGk6a3N1ZGk=` | 匿名位,解出来是 `ksudi:ksudi` |
| `authorization` | `Basic a3N1ZGlfcGM6a3N1ZGlfcGM=` | 匿名位 PC,解出来是 `ksudi_pc:ksudi_pc` |
| `app-device` | `android` | ✅ 固定字面量,**不是设备 id** |
| `app-fromplatform` | `riskbird` | ✅ 固定值,**不是 `android`** |
| `app-uuid` | 安装 UUID | ✅ 形如 `fda89b8d-0a73-4f7c-846d-a5d39e4efcaa`,重装会变 |
| `app-version` / `app-versioncode` | `4.7.6` / `47108` | ✅ 头名是小写 `versioncode`(h2 全小写) |
| `app-env` | `prod` | ✅ |
| `mobile-brand` / `mobile-model` | 原生侧 `OnePlus` / `PLK110`;H5 侧 `Chromium` / `H5-unknown` | ✅ 按来源不同 |
| `user-agent` | 原生 `okhttp/5.1.0`;H5 `Mozilla/5.0 … Chrome/157` | ✅ 能区分请求来自哪一层 |
| `origin` / `referer` | `https://m2.riskbird.com` | ✅ 只有 H5 侧带 |
| `x-requested-with` | `com.xinshucredit.riskbird` | ✅ 只有 H5 侧带 |
| `TENANT-ID` | 用户 tenantId | 有才带 |
| `app-sign` | 签名 | 仅当本地存储 `set_app_sign` 为 `1` 时才带;线上未见启用 |
| `content-type` | `application/x-www-form-urlencoded` | 默认值;`dimension/list/*` 用 `application/json` |

**这一版没有请求签名。** 整包搜不到业务侧 `sign` 计算,`X-Sign` / `X-Signature` / `X-Timestamp` 只出现在 `com.meishu.sdk` 广告 SDK 的归因上报里,`app_signature` 也是广告 SDK 的设备指纹。`app-sign` 是预留位,由服务端配置 `set_app_sign` 打开。所以拿住 token 就能直连接口。

同一批请求里既有原生 OkHttp 发的(`vip-status`、广告),也有 WebView 发的(企业详情、维度)。服务端对两套 UA 都收,直连时随便用哪套都行。

## 返回约定

统一信封 `{code, message, data}`。**成功码是 `20000`**(不是 200),线上实测:

```json
{"code": 20000, "msg": "成功", "data": "...", "success": true}
```

- `20000` 成功
- 其他值按错误处理,原因看 `msg`/`message`
- **`20000` 也不一定真拿到了数据**:没登录(游客)时搜索回的是 HTTP 200 + `code:20000` +
  `data.state:"limit:tourist"` + `data.msg:"游客已超限"`(2026-12-02 真机实测)。所以判断成功要看
  `data` 是不是业务结构,不能只看状态码或 `code`——插件包里的 `search` 等配方都带了
  `errors: [{"path":"data.state","prefix":"limit:","code":"need_login"}]` 这条规则
- HTTP 401 由 `SessionRecoveryInterceptor` 拦下,先 `refreshAndRetry`,刷不动才抛 `SessionInvalidatedException`
- `getUserInfoAsync` 里 `2e4 !== code` 就返回空对象,`2e4` 就是 20000

客户端有三个拦截器串在 OkHttp 上:`AppRequestMetadataInterceptor`(补设备头) → `SessionAuthInterceptor`(补 token) → `SessionTokenRotationInterceptor`(token 轮换) → `SessionRecoveryInterceptor`(401 刷新重试) → `ResponseRiskInterceptor`(风控码)。

## 接口清单

### 登录与账号

```
POST api/v1/auth/sms-codes                 发短信验证码
POST api/v1/auth/sms-sessions              验证码登录
POST api/v1/auth/mobile-encryptions        手机号加密(登录前)
POST api/v1/auth/root-sessions             密码登录
POST api/v1/auth/password-changes          改密码
GET  api/v1/auth/password-sessions         密码登录态
POST api/v1/auth/sessions/logout           退出
POST api/v1/auth/registration-checks       注册校验
POST api/v1/auth/tokens/check              ✅ token 有效性(必须 POST,GET 报 500)
GET  api/v1/account/profile                账号资料
GET  api/v1/account/vip-status             VIP 状态
GET  api/v1/account/invited-friends        邀请好友
POST api/v1/users/me/cancellation          注销
GET  api/v1/users/me/privacy-summary       隐私摘要
POST api/v1/users/me/privacy-export-emails 隐私数据导出
POST api/v1/users/me/protocol-confirmations 协议确认
POST api/v1/users/me/app-version-reports   版本上报
POST api/v1/users/me/profile               改资料
```

### 企业

标 ✅ 的 HTTP 方法是真机实测过的(与 dex 里标注的方法不一致时以 ✅ 为准):

```
POST api/v1/companies/search                   ✅ 企业搜索,form 参数 searchKey/pageNo/range/queryType
GET  api/v1/companies/fast-search                快速联想
GET  api/v1/query-orders/create-async          ✅ 建查询订单,参数 businessId/name/keyType=ent/queryType
GET  api/v1/companies/basic-info/latest        ✅ 基本信息,参数 orderNo[/type]
GET  api/v1/companies/basic-info/old             历史基本信息
GET  api/v1/companies/basic-info/count         ✅ 计数,参数 orderNo
POST api/v1/companies/dimension/list/{extractType}  ✅ 维度列表,JSON body {orderNo,pageSize}
GET  api/v1/companies/dimension/detail/{extractType}   维度详情
GET  api/v1/companies/dimension/countDim/{extractType} 维度计数
GET  api/v1/companies/dimension/searchDim/{extractType} 维度内检索
GET  api/v1/companies/dimension/vc/{extractType}       企查查维度
GET  api/v1/companies/dimension/vc/baseInfo            企查查基本信息
GET  api/v1/companies/dimension/getSfajDataDim         司法案件维度
GET  api/v1/companies/dimension/getSfajDetail          司法案件详情
GET  api/v1/companies/dimension/searchCpwsDetail       裁判文书详情
GET  api/v1/companies/dimension/searchRelateCourtDoc   关联文书
GET  api/v1/companies/dimension/searchRelateCourtDocPccz 破产重整关联文书
GET  api/v1/companies/dimension/invoiceTitle           开票抬头
GET  api/v1/companies/social-insurance/trend           社保趋势
GET  api/v1/persons/search                             查老板
GET  api/v1/judgements/search                          裁判文书检索
GET  api/v1/senior-search/search                       多条件筛企业
GET  api/v1/senior-search/dict/region                  地区字典
GET  api/v1/senior-search/dict/nid                     行业字典
GET  api/v1/senior-search/filter-condition/list        已存筛选条件
POST api/v1/senior-search/filter-condition/save        存筛选条件
POST api/v1/senior-search/filter-condition/delete      删筛选条件
POST api/v1/senior-search/update/filter-condition/rename 改名
GET  api/v1/maps/companyRelation                       股权图谱
GET  api/v1/maps/companyRelation/nodeInfo              图谱节点
GET  api/v1/maps/shareholder-invest                    股东投资
GET  api/v1/shellCompany/analyseShellCompany           空壳分析
GET  api/v1/shellCompany/detail                        空壳详情
GET  api/v1/shellCompany/isCanBeScanned                可否扫描
GET  api/v1/shellCompany/shellTimeJudgment             空壳时间判定
GET  api/v1/dictionaries/industries                    行业字典
GET  api/v1/dictionaries/regions                       地区字典
GET  api/v1/dictionaries/regions-industries            地区行业
```

## 实测链路:搜索 → 建单 → 详情

风鸟是**订单制**。搜索只返回 `entid`(`businessId`),不含详情;要取详情必须先建一单拿 `orderNo`,后续所有维度都按这个 `orderNo` 取。这条链路 2026-12-02 在真机上完整跑通,不是从 dex 推的。

**第 1 步:搜索**

```
POST /api/v1/companies/search
content-type: application/x-www-form-urlencoded

idUser=&searchKey=腾讯&pageNo=1&range=10&queryType=1&selectConditionData=
```

参数名是 `searchKey` / `pageNo` / `range`。写成 `keyword` / `pageNum` / `pageSize` 不会报错,只是返回空列表 —— 这是最容易踩的坑。

返回 `data` **直接是数组**(不是 `{list: [...]}`),每项含 `entName`、`entid`、`uniscid`、`faren`、`regConcat`、`entStatus`、`tels`、`emails`、`tags`。

**第 2 步:建单**

```
GET /api/v1/query-orders/create-async?businessId=757HLcSHedY&name=<完整企业名>&keyType=ent&queryType=1
```

- `businessId` = 搜索结果里的 `entid`
- `name` 必须与搜索结果**字面一致**(含括号全角、空格),否则 `code: 9999`
- `fuzzyId` / `position` 抓包里有,但实测可省
- 返回 `data.orderNo`,形如 `APP202612021657307002227`
- 名字叫 `-async`,但实测**建完立刻可读**,不需要轮询 `state`

**第 3 步:取详情**

```
GET /api/v1/companies/basic-info/latest?orderNo=APP202612021657307002227&type=jbxxInfo
```

返回 `data.apiData.list.jbxxInfo`,62 个字段:信用代码、注册号、法人、注册资本、成立日期、地址、经营范围、邮箱数组、电话数组、参保人数、标签等。`type` 去掉也返回 `jbxxInfo`,但显式带上更稳。

**第 4 步:取维度**

```
POST /api/v1/companies/dimension/list/shareHolderGs
content-type: application/json

{"orderNo":"APP202612021657307002227","pageSize":10}
```

`content-type` 必须显式写成 `application/json`。按 form 发出去服务端读不到 body,一律回
`code:9999 system error`——这个错看起来像「维度名不对」,其实是编码问题,别被它带偏。

返回 `data.apiData` 数组 + `data.totalCount`。

**维度名不用猜:从 `basic-info/count` 里取**

```
GET /api/v1/companies/basic-info/count?orderNo=APP...
```

`data.apiData.count` 是一张计数表,**键名去掉 `Count` 就是 `dimension/list/<dim>` 的 `dim`**。
2026-12-02 实测这张表有 143 个键。按这个规律抽 46 个去打,38 个通过、0 个报错;没通过的
8 个全是 `data:null` 的旧猜测名(`trademark` / `patent` / `cpwsList` / `judicialCase` /
`conRatio` / `gqcz` / `dcdy` / `qsxx`),一个都没蒙对。

所以想知道某家企业有哪些维度、每个维度多少条,**先打 count,别猜名字**。

**怎么判断维度名对不对**

| 响应 | 含义 |
|---|---|
| `data.apiData` 是数组,`totalCount` 有值 | 名字对,这是该企业的数据 |
| `data.apiData: []` 且 `totalCount: 0` | 名字对,这家企业该维度没有数据 |
| `data: null` | 名字**不存在**(不是「没数据」) |

判据是大企业试出来的:阿里巴巴不可能没有商标和裁判文书,而 `trademark` / `cpwsList`
都返回 `data: null`——名字错,不是没数据。

**实测通过的名字(38 个,阿里巴巴(中国)有限公司)**

括号里是该企业的条数,只说明这个维度有货,不代表别的企业也有。

| 类别 | dimension 名 |
|---|---|
| 工商 | `jbxxInfo`(走 basic-info 不走 dimension)、`shareHolderGs`(1)、`companyExecutive`(3)、`companyBranch`(3)、`companyIndustryCommerceChange`(41)、`companyGroup`(1)、`companyAr`(13)、`qualification`(41)、`punishmentXzcf`(1) |
| 股权 | `actualController`(1)、`beneficialOwner`(1)、`beneficiary`(1)、`beneficiaryShareHolderGraphics`、`companyInvest`(60)、`companyInvestDirect`(60)、`companyInvestPenetration`(2012)、`stockImpawnNow`(28) |
| 司法风险 | `sfaj`(427 司法案件)、`judgement`(258 裁判文书)、`courtNotice`(499 法院公告)、`court`(51 法院)、`courtLian`(271 法院关联)、`deliveryNotice`(50 送达公告) |
| 知识产权 | `propertyTm`(15072 商标)、`propertyPatent`(7702 专利)、`propertyCopyright`(239 著作权)、`propertyCopyrightSoftware`(163 软件著作权)、`propertyStandardGroup`(151 团体标准)、`propertyIcp`(36 ICP)、`propertyApp`(14 App) |
| 经营 | `job`(139447 招聘)、`managementBidNotice`(16 中标)、`listingNoticeEnt`(603 上市公告)、`companySupplier`(3)、`companyClient`(1)、`companyVcCompetitor`(69) |
| 动态 | `recentNews`、`newsEventV2`(76 新闻事件)、`headOffice`(0) |

上市公司的 `ssxxBasic` / `ssxxTenStockHolder` / `ssxxTenDynamicStockHolder` / `ssxxPerson` /
`listingNotice` / `ssxxStockStructure` 也都验证通过(这家是非上市,全是 0 条)。

**一个例外**:`appAndMiniprogram` 在 count 里是 14,但 `dimension/list/appAndMiniprogram`
返回 `data:null`——它是 tab 名不是维度名,App/小程序要走 `propertyApp`。

`jbxxInfo` 不是维度接口的参数:它是 `basic-info/latest?type=jbxxInfo`,走第 3 步。

另外这族接口都在 `dimension/` 下,维度名同样进 path:`detail/{extractType}`(单条详情)、
`countDim/{extractType}`(计数)、`searchDim/{extractType}`(维度内检索)。

同一次查询还有这些跟着发:

```
GET  api/v1/companies/basic-info/count?orderNo=...            分项计数
GET  api/v2/riskscan/overview?orderNo=...&entId=...           风险总览
GET  api/v1/user-collect/existence?entId=...                  是否已收藏
GET  api/v2/monitor/targets/status?targetType=ENTERPRISE&targetId=... 是否在监控
POST api/v1/companies/dimension/list/recentNews               {"orderNo":...,"page":1,"size":5}
```

### 风险

```
GET  api/v1/risks/search                   风险检索
GET  api/v1/risks/dimensions/search        风险维度检索
GET  api/v1/risks/dimensions/count         风险维度计数
GET  api/v1/riskscan/data/list             风险扫描数据
GET  api/v1/riskscan/data/dimension        扫描维度
GET  api/v2/riskscan/overview              扫描总览
GET  api/v2/riskscan/related/overview      关联方总览
GET  api/v2/riskscan/related/data/list     关联方数据
GET  api/v1/riskscan/riskItem/selfRiskItemCodeList 自选风险项
GET  api/v1/riskscan/selfOrHistory/overview 自查/历史总览
GET  api/v1/riskscan/userfocus/list        关注项
POST api/v1/riskscan/userfocus/update      更新关注项
GET  api/v1/debt-assessments               欠款回收评估
GET  api/v1/debt-assessments/config        评估配置
GET  api/v1/debt-assessments/recent        最近评估
GET  api/v1/debt-assessments/records       评估记录
GET  api/v1/debt-assessments/{no}          评估详情
GET  api/v1/debt-assessments/{no}/status   评估状态
GET  api/v1/debt-assessments/{id}/leads    线索
```

### 监控

```
GET  api/v2/monitor/overview                   监控总览
GET  api/v2/monitor/targets                    监控对象
POST api/v2/monitor/enterprise                 加企业
POST api/v2/monitor/person                     加人
POST api/v2/monitor/targets/{id}/delete        删对象
POST api/v2/monitor/targets/{id}/view-toggle   显隐
GET  api/v2/monitor/targets/status             对象状态
GET  api/v2/monitor/timeline                   动态时间线
GET  api/v2/monitor/timeline/days/{day}        按天
GET  api/v2/monitor/event-options              事件类型
GET  api/v2/monitor/events/{id}                事件详情
GET  api/v2/monitor/search/enterprise          监控内搜索
GET  api/v2/monitor/collection-candidates      收藏候选
GET  api/v2/monitor/person/candidates          人名候选
GET  api/v2/monitor/add/quote                  报价
GET  api/v2/monitor/coupon                     优惠券
GET  api/v2/monitor/coupon/logs                券使用记录
GET  api/v2/monitor/renewal/quote              续费报价
POST api/v2/monitor/renewal/order              续费下单
POST api/v2/monitor/renewal/{id}/confirm-free  免费续
GET  api/v2/monitor/renewal/candidates         续费候选
GET  api/v2/monitor/orders/{id}/status         订单状态
GET  api/v2/monitor/push-setting               推送设置
GET  api/v2/monitor/push/wechat/qrcode         微信绑定码
GET  api/v2/monitor/push/wechat/bind-status    微信绑定状态
POST api/v2/monitor/push/wechat/unbind         解绑微信
POST api/v2/monitor/push/email/send-confirm    邮箱确认码
POST api/v2/monitor/push/email/confirm         邮箱确认
POST api/v2/monitor/push/email/unbind          解绑邮箱
POST api/v2/monitor/push/email/empty-switch    空推送开关
GET  api/v2/monitor/guide/dynamic-summary      引导摘要
POST api/v2/monitor/guide/confirm              引导确认
POST api/v2/monitor/guide/reserve              引导预约
POST api/v2/monitor/guide/release              引导释放
```

### 收藏、历史、积分

```
POST api/v1/user-collect/add            收藏
POST api/v1/user-collect/cancel         取消收藏
GET  api/v1/user-collect/records        收藏记录
GET  api/v1/user-collect/existence      是否已收藏
GET  api/v1/user-collect/get-group      收藏分组
POST api/v1/user-collect/set-group      设置分组
POST api/v1/collect-group/add           建分组
POST api/v1/collect-group/update        改分组
POST api/v1/collect-group/delete        删分组
GET  api/v1/collect-group/records       分组成员
GET  api/v1/query-history/recent-records 最近查询
GET  api/v1/query-history/records       历史记录
POST api/v1/query-history/records-delete 删历史
GET  api/v1/point/overview              积分总览
GET  api/v1/point/transactions          积分流水
GET  api/v1/point/publicity             积分公示
GET  api/v1/query-quota/balance         次数余额
GET  api/v1/balance/account             账户余额
GET  api/v1/balance/transactions        余额流水
GET  api/v1/user-coupons                优惠券
GET  api/v1/coupon-quotes               券报价
POST api/v1/coupon-close-events         券关闭事件
```

### 报告、导出、支付

```
GET  api/v1/company-reports/modules       报告模块
GET  api/v1/company-reports/existence     报告是否存在
GET  api/v1/company-reports/validity      报告有效期
GET  api/v1/company-reports/balance       报告余额
POST api/v1/company-reports/create        生成报告
POST api/v1/company-reports/recreate      重新生成
GET  api/v1/company-reports/query         查报告
POST api/v1/company-reports/resend        重发
GET  api/v1/company-maps-exports/create   图谱导出
GET  api/v1/company-maps-exports/picture  图谱图片
GET  api/v1/exports/email-addresses       导出邮箱
GET  api/v1/query-orders/create-async     ✅ 建查询订单(见上文实测链路)
POST api/v1/query-orders/create-ent-async 企业异步订单(不是取详情的入口,别用)
GET  api/v1/quota/pay/getPayConfig        支付配置
POST api/v1/quota/pay/app/createOrder     下单
GET  api/v1/quota/pay/queryPayStatus      支付状态
POST payment/createPreOrder               预下单
POST pay/updatePayOrder                   更新订单
POST recharge/queryProductInfo            充值商品
GET  api/v1/assist/prepare                助力
GET  api/v1/assist/qrcode                 助力码
POST api/v1/assist/scan                   助力扫码
```

### 配置与其他

```
GET  api/v1/guest/cfg/query           配置查询
GET  api/v1/guest/cfg/default         默认配置
POST api/v1/canary/status             灰度状态
GET  api/v1/isMaintaining             维护中
GET  api/v1/banner/list-v3            首页 banner
GET  api/v1/home/hot-news             热门资讯
GET  api/v1/ai-analysis/news-content  AI 资讯解读
POST api/v1/complaints/commit         投诉提交
GET  api/v1/complaints/records        投诉记录
GET  api/v1/complaints/record-info    投诉信息
GET  api/v1/complaints/objections/pending 异议待处理
GET  api/v1/complaints/data-dimension-visibility 维度可见性
GET  api/v1/complaints/latest-contact-email 联系邮箱
POST api/v1/complaints/send-sms-code  短信码
POST api/v1/complaints/validate-sms-code 校验码
GET  api/v1/user-notice/records       通知
POST api/v1/user-notice/read          标记已读
GET  api/v1/user-rating/should-show-popup 评分弹窗
POST api/v1/user-rating/submit-rating 提交评分
POST api/v1/user-event/collect        行为埋点
GET  api/v2/activity/lucky-bag/status 福袋状态
GET  api/v2/activity/lucky-bag/rule   福袋规则
POST api/v2/activity/lucky-bag/claim  领福袋
GET  api/v2/advertisement/regional    区域广告
GET  api/v2/survey/entry/status       问卷入口
POST api/v2/survey/event              问卷事件
POST api/v2/survey/response           问卷提交
GET  api/v2/survey/version/detail     问卷版本
GET  ws/gs/companyDetailInfo          企业详情(长连接通道)
```

## 直连示例

```bash
TOKEN='...'   # 抓一次带 authorization 的请求即可;登录后 H5 也会写进 localStorage
UUID='fda89b8d-0a73-4f7c-846d-a5d39e4efcaa'   # 沿用抓到的,别换

# 搜索(POST + form)
curl -s --compressed 'https://api.m.riskbird.com/api/v1/companies/search' \
  -H "authorization: $TOKEN" \
  -H 'app-version: 4.7.6' -H 'app-versioncode: 47108' -H 'app-env: prod' \
  -H 'app-device: android' -H 'app-fromplatform: riskbird' -H "app-uuid: $UUID" \
  -H 'mobile-brand: OnePlus' -H 'mobile-model: PLK110' -H 'user-agent: okhttp/5.1.0' \
  -H 'content-type: application/x-www-form-urlencoded' \
  --data 'idUser=&searchKey=腾讯&pageNo=1&range=10&queryType=1&selectConditionData='

# 建单 → 拿 orderNo
curl -s --compressed -G 'https://api.m.riskbird.com/api/v1/query-orders/create-async' \
  -H "authorization: $TOKEN" \
  --data-urlencode 'businessId=757HLcSHedY' \
  --data-urlencode 'name=腾讯云计算（北京）有限责任公司' \
  --data 'keyType=ent' --data 'queryType=1'

# 取详情
curl -s --compressed -G 'https://api.m.riskbird.com/api/v1/companies/basic-info/latest' \
  -H "authorization: $TOKEN" \
  --data-urlencode 'orderNo=APP202612021657307002227' --data 'type=jbxxInfo'
```

匿名接口可用 Basic 位:

```bash
curl -s 'https://api.m.riskbird.com/api/v1/guest/cfg/query?cfgName=system.login' \
  -H 'authorization: Basic a3N1ZGk6a3N1ZGk='
```

## 注意

- `authorization` 是**裸 JWT**。加 `Bearer ` 前缀 → 401,这是最容易踩的一个坑。
- 建单时 `name` 与搜索结果不一致 → `code: 9999 / system error`;`businessId` 缺失也是 `9999`。
- 搜索参数名写错不报错,只返回空列表 —— 空结果时先怀疑参数名,再怀疑词。
- `app-uuid` 是安装维度,重装即变;同一 token 换 uuid 会被风控记为设备变更。
- 多次 401 会触发 `SessionInvalidatedException`,客户端直接退出登录,不是重试能恢复的。
- 监控、报告、导出都是计费动作,接口本身不拦,扣费在服务端。
