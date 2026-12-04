---
name: fengniao-query
display: 取风鸟企业数据
description: 用风鸟查企业工商、股东、高管、动态;走接口比点界面稳,也不用等广告
aliases: ["风鸟查企业", "风鸟接口", "查企业工商", "风鸟抓包"]
terms: ["风鸟", "riskbird", "企业查询", "工商信息", "股东", "涉诉", "标讯", "token", "orderNo"]
apps: ["fengniao"]
sites: ["riskbird.com"]
---
## 入口

风鸟的业务页面都在 H5 里(`m2.riskbird.com/h5/`),接口在 `api.m.riskbird.com`。取数有三条路,按有没有登录态选:

1. 有 token:直接跑 `scripts/fengniao.py` 打接口,最快,没有广告和弹窗。
2. 没有 token 但用户在 App 里登录着:先用 `phone_get_network_response` 抓一次企业详情,从请求头拿 `authorization`,再走第一条。
3. 都没有:用内置浏览器开 `https://m2.riskbird.com/h5/`,首页能看热门企业,搜索要登录。

## 接口契约(实测,别按常规猜)

- 鉴权头是 `authorization: <裸 JWT>` ——**没有 `Bearer ` 前缀**,加上去反而 401。
- `app-device` 是固定字面量 `android`(不是设备 id);`app-fromplatform` 是 `riskbird`(不是 `android`);安装标识在 `app-uuid`。
- 成功码是 **`20000`**,不是 200。但**`20000` 也可能没数据**:没登录时搜索回 `200 + code:20000 + data.state:"limit:tourist"`(游客已超限),这时 `data` 里没有列表。见到 `data.state` 就该去拿 token,别把空结果当成「这家公司不存在」。
- 企业搜索是 **POST + form**,参数 `searchKey` / `pageNo` / `range` / `queryType=1`。用 `keyword`、`pageNum`、`pageSize` 会被静默忽略,返回空列表而不报错。
- 详情是**订单制**:每次查询先建一单拿 `orderNo`,再按 `orderNo` 取各维度。`businessId` 就是搜索结果里的 `entid`。

## 步骤

1. 拿 token:抓一次带 `authorization` 头的请求,或 `root_run_command` 读 `app_webview/Local Storage/leveldb/` 搜 `token`。
2. 验 token(可选):
   ```
   args: ["--token", "<token>", "raw", "/api/v1/auth/tokens/check", "--post", "token="]
   ```
   返回 `data.isExpired == false` 即有效;`401` 就要用户重新登录。
3. 搜企业:
   ```
   args: ["--token", "<token>", "search", "阿里巴巴", "--range", "10"]
   ```
   每行给出企业名 / 状态 / 法人 / 注册资本 / `entid`。
4. 取详情(自动建单):
   ```
   args: ["--token", "<token>", "detail",
          "--business-id", "<entid>", "--name", "<搜索结果里的完整企业名>"]
   ```
   `--name` 必须与搜索结果**字面一致**,否则建单失败。返回 `data.apiData.list.jbxxInfo`,含信用代码、法人、地址、邮箱、电话、参保人数等。
5. 取维度(需要上一步的 `orderNo`,脚本会在 stderr 打印):
   ```
   args: ["--token", "<token>", "dim", "shareHolderGs", "--order-no", "<orderNo>"]
   ```
   常用的:`propertyTm`(商标)、`propertyPatent`(专利)、`sfaj`(司法案件)、`judgement`(裁判文书)、`job`(招聘)、`companyInvest`(对外投资)、`shareHolderGs`(股东)、`companyExecutive`(主要人员)、`recentNews`(动态)。

   **维度名不要猜。** 先数一遍:
   ```
   args: ["--token", "<token>", "raw", "companies/basic-info/count?orderNo=<orderNo>"]
   ```
   返回的 `data.apiData.count` 里,键名去掉 `Count` 后缀就是维度名(实测 143 个)。
6. 其他接口用 `raw`,路径前缀 `api/v1/` 会自动补:
   ```
   args: ["--token", "<token>", "raw", "companies/dimension/list/recentNews",
          "--data", "{\"orderNo\":\"<orderNo>\",\"page\":1,\"size\":5}"]
   ```
   全部 181 条在 `knowledge_read app:fengniao` 的 `references/api.md`。

## 容易出错的地方

- 脚本要联网,设置里「允许脚本联网」关着时 `run_bundled_script` 会直接拒。
- `app-uuid` 换值等于换设备,同一个 token 会被记设备变更。沿用抓到的原值,别用默认值。
- 匿名位(脚本的 `--basic guest`)只对 `guest/*` 配置类接口有效;`companies/*` 匿名返回 401。
- 搜索返回的 `data` 直接是数组,不是 `{list: [...]}`;别写成 `data.list`。
- 维度返回 `data.apiData: []` 且 `totalCount: 0` 才是「这家企业没数据」;`data: null` 是**维度名不存在**,换个名字。
- 维度接口必须 `content-type: application/json`;按 form 发会回 `code:9999 system error`,看起来像是名字错了。
- 建单、监控、报告、导出、充值都算花钱的动作,服务端扣费,点之前先问用户。

## 怎样算办成(核实证据)

- 搜索:`code == 20000` 且 `data` 是非空数组,每项有 `entName` 与 `entid`。
- 详情:`code == 20000` 且 `data.apiData.list.jbxxInfo.uniscid` 有值,企业名与用户说的对得上;同名的多家要按地区或信用代码确认。
- 写回给用户时带来源接口与查询时间;数据更新日期在详情字段里。

## 什么时候停下交给用户

- 要下单、开监控、生成报告、导出、充值:花钱,先问。
- 出现验证码、滑块、账号异常:界面操作交回用户。
- token 反复 401:先用 `auth/tokens/check` 看 `isExpired`;确实是过期就让用户在 App 里重新登录,不要拿别人的 token 试。
