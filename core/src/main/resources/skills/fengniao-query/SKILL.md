---
name: fengniao-query
display: 取风鸟企业数据
description: 用风鸟查企业工商、股东、涉诉、标讯;走接口比点界面稳,也不用等广告
aliases: ["风鸟查企业", "风鸟接口", "查企业工商", "风鸟抓包"]
terms: ["风鸟", "riskbird", "企业查询", "工商信息", "股东", "涉诉", "标讯", "Bearer", "token"]
apps: ["fengniao"]
sites: ["riskbird.com"]
---
## 入口

风鸟的业务页面都在 H5 里(`m2.riskbird.com/h5/`),接口在 `api.m.riskbird.com`。取数有三条路,按有没有登录态选:

1. 有 token:直接跑 `scripts/fengniao.py` 打接口,最快,没有广告和弹窗。
2. 没有 token 但用户在 App 里登录着:先用 `phone_get_network_response` 抓一次企业详情,从请求头拿 `Authorization: Bearer`,再走第一条。
3. 都没有:用内置浏览器开 `https://m2.riskbird.com/h5/`,首页能看热门企业,搜索要登录。

## 步骤

1. 拿 token,任选:
   - 抓一次:`phone_get_network_response` 传包名 `com.xinshucredit.riskbird`,在结果里找 `authorization` 头,去掉 `Bearer ` 前缀。
   - 读本地:`root_run_command` 读 `/data/data/com.xinshucredit.riskbird/app_webview/Local Storage/leveldb/` 下的文件,搜 `token`。
2. 先验 token 是否有效:`fengniao.py --token XXX auth/tokens/check`。
3. 按要查的东西选接口(先 `knowledge_read` 读 `app:fengniao` 的 `references/api.md`,里面是全部 181 条):
   - 找企业:`companies/search`,参数 `keyword`、`pageNum`。
   - 企业详情:`companies/dimension/list/{extractType}` + `companies/basic-info/latest`,参数 `companyId`。
   - `extractType` 是板块代码,取值靠抓一次详情页看请求路径(股东、人员、变更、对外投资各是一个值),不靠猜。
   - 查老板:`persons/search`,参数 `keyword`。
   - 涉诉:`judgements/search` 或 `companies/dimension/searchDim/court`。
   - 标讯:`senior-search/search` 配合地区、行业字典。
   - 股权图谱:`maps/companyRelation`,参数 `companyId`。
   - 监控列表:`monitor/targets`。
4. 跑脚本:
   ```
   args: ["--token", "<token>", "companies/search", "--get", "keyword=阿里巴巴", "pageNum=1"]
   ```
   `source` 填 `skills/fengniao-query`。要用 JSON body 时加 `--data '{...}'`。
5. 结果按 `code` 判断:成功码是 `20000`(不是 200),`data` 里是内容;其他值看 `msg`;HTTP `401` 是 token 失效,要重新登录。

## 容易出错的地方

- 脚本要联网,设置里「允许脚本联网」关着时 `run_bundled_script` 会直接拒。先确认这个开关。
- `app-uuid` 换一个值就是换了设备,同一个 token 会被记设备变更。要沿用抓到的原值,别用默认的 `INSTALL_UUID`。
- 匿名位只有配置类接口能用(`guest/cfg/*`);`companies/search` 匿名返回 401,必须登录态。
- 企业搜索的关键词直接传中文,脚本会做 URL 编码,不用自己编。
- 部分维度接口的 `companyId` 不是统一社会信用代码,是内部 ID,要从搜索结果里取。
- 监控、报告、导出、充值这些接口本身不拦,扣费在服务端,点了就花钱。

## 怎样算办成(核实证据)

- 接口返回 `code: 200`,且 `data` 里有预期字段:搜索有 `list` 或 `records`,企业详情有企业名与统一社会信用代码。
- 拿到的企业名和用户说的对得上;同名的多家要按地区或信用代码确认是哪一家。
- 写回给用户时带来源接口与查询时间,数据更新日期在详情里有。

## 什么时候停下交给用户

- 要下单、开监控、生成报告、导出、充值:这些花钱,先问。
- 出现验证码、滑块、账号异常提示:界面操作交回用户。
- token 反复 401:让用户在 App 里重新登录,不要拿别人的 token 试。
