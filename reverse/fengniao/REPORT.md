# 风鸟 4.7.6 拆解与 AAU 插件

> 样本:`com.xinshucredit.riskbird` versionName 4.7.6 / versionCode 47108 / targetSdk 36
> 来源:真机 `adb pull`(PLK110,Android 17),50,327,437 字节
> 方法:manifest 解析 → dex 结构提取(dexdump)→ 线上 H5 产物比对
> 本文区分「已验证」与「推断」,推断处单独标注

---

## 0. 一句话

风鸟是**一层原生壳 + 一整套 uni-app H5**。原生只做启动、登录态、分享、支付和广告;查询业务全在 `m2.riskbird.com/h5/` 的 WebView 里。所以它没有请求签名,鉴权只有 `Bearer` token —— 抓包和直连接口的门槛都很低,难点反而不在协议而在**它不认系统代理**。

抓包这一侧的结论:系统代理无效、Frida 在 Android 17 + kernel 6.12 上稳不住,最后走的是 **eBPF 挂 WebView 的 `SSL_write`/`SSL_read` + Java 层自己解 h2/HPACK**。上行 47/47 个 HEADERS、下行 30/30 条 gzip 响应都实测解开了,不用改 AAU 一行代码(第 8 节)。剩下的只有一件事:**业务接口要登录态**,匿名只能拿配置类接口。

---

## 1. 体积构成

7 个 dex、47MB,但业务只占一小块:

```
29.7MB  classes.dex     广告 SDK(穿山甲/优量汇/快手)与三方库
11.6MB  classes2.dex
 9.6MB  classes7.dex
 8.3MB  classes3.dex
 8.2MB  classes6.dex    ← 风鸟业务在这里,9023 个类
 9.7MB  classes5.dex
 7.7MB  classes4.dex
```

native 库全是广告播放器与归因:`libttmplayer_lite.so`(穿山甲播放器)、`libpanglearmor.so`(穿山甲加固)、`libPglbizssdk_ml.so`、`libltmb*.so`(Mintegral)、`libjutils.so`、`libavmdl_lite.so`。

**没有业务 so,没有加固壳。** 搜不到 `StubApp` / `libjiagu` / `dexhelper`,dex 可直接读。

---

## 2. 包结构

```
com.xinshucredit.riskbird
├── MainActivity / RiskBirdApplication / EnvironmentConfig
├── bridge/AndroidBridgeHostGateway        ← 原生与 H5 的桥
├── core/
│   ├── network/http/                      ← 五个拦截器
│   │   ├── AppRequestMetadataInterceptor
│   │   ├── SessionAuthInterceptor
│   │   ├── SessionTokenRotationInterceptor
│   │   ├── SessionRecoveryInterceptor
│   │   └── ResponseRiskInterceptor
│   ├── network/auth/DefaultSessionManager
│   ├── assets/AssetManifest*              ← H5 资源清单与同步
│   ├── datastore/session/                 ← 登录态持久化
│   └── designsystem/                      ← Compose/View 设计系统(Xs*)
├── ui/                                    ← 原生页面(登录、支付、设置)
└── (业务页面不在这里,在 H5)
```

网络层是 OkHttp + Retrofit,五个拦截器串成一条链:

```
AppRequestMetadataInterceptor   补 app-device / app-uuid / mobile-brand 等
  → SessionAuthInterceptor      补 Authorization: Bearer
  → SessionTokenRotationInterceptor   token 轮换
  → SessionRecoveryInterceptor   401 → refreshAndRetry → 仍失败抛 SessionInvalidatedException
  → ResponseRiskInterceptor      风控码分流
```

`AppRequestMetadata` 是 data class,八个字段:`device` `environment` `fromPlatform` `installationId` `mobileBrand` `mobileModel` `versionCode` `versionName`。

---

## 3. 鉴权:没有签名

**已验证**:整包搜不到业务侧签名计算。出现的 `X-Sign` / `X-Signature` / `X-Timestamp` / `app_signature` 全部属于 `com.meishu.sdk`(广告归因)和穿山甲,与业务接口无关。业务侧只有一个预留开关:`localStorage.set_app_sign === "1"` 时 H5 才带 `app-sign` 头,值由 `getStorageSync("app_sign")` 取 —— 线上未见任何写入点,服务端配置打开才会有。

H5 的 `getAuthHeader()` 原文:

```js
t["app-version"] = o; t["app-versionCode"] = r;
t["app-env"] = a;     t["app-device"] = s;
t["app-uuid"] = c;    t["app-fromPlatform"] = i;
t["mobile-brand"] = u; t["mobile-model"] = d;
```

三种 Authorization:

| 形态 | 值 | 场景 |
|---|---|---|
| 登录 | `Bearer <token>` | 常规接口 |
| 匿名 | `Basic a3N1ZGk6a3N1ZGk=` | `ksudi:ksudi` |
| 匿名 PC | `Basic a3N1ZGlfcGM6a3N1ZGlfcGM=` | `ksudi_pc:ksudi_pc` |

**结论**:拿住 token 就能重放全部接口,不需要逆任何加密。

---

## 4. 抓包:为什么必须落在 WebView 上

### 4.1 系统代理无效

实测:设备设 `http_proxy=192.168.1.13:8080`,`nc` 到代理端口通,但 `flows` 始终 0 字节;强杀重启 App 也一样。而 `network_security_config` 里**没有 pin-set**:

```xml
<base-config cleartextTrafficPermitted="false"/>
<domain-config cleartextTrafficPermitted="true">
  <domain includeSubdomains="false">www.msa-alliance.cn</domain>
</domain-config>
```

装系统 CA(mitm CA 用 bind mount 挂进 `/system/etc/security/cacerts`)是有效的,所以排除「证书固定」。剩下的解释只有一个:**它不读系统代理**。OkHttp 默认读 `ProxySelector.getDefault()`,但只要客户端显式 `.proxy(Proxy.NO_PROXY)` 或用自定义连接池,系统代理就被绕过;风鸟的网络层是 DI 构造的,显式关代理是常见做法。

### 4.2 业务根本不在 OkHttp 上

这是前面漏掉的一环。风鸟是**原生壳 + uni-app H5**:原生只负责启动、登录态、分享、支付、广告,查企业 / 股东 / 风险 / 监控全在 `m2.riskbird.com/h5/` 的 WebView 里。

两条网络栈完全不同:

| 层 | 承载 | `traffic.js`(hook OkHttp) | `webview_capture.js` |
|---|---|---|---|
| OkHttp | 登录、刷新、分享、支付 | 看得到 | 看不到 |
| Chromium(WebView 内嵌) | 全部查询业务 | **看不到** | 看得到 |

所以只挂 OkHttp 抓不到风鸟的业务接口——不是脚本写错,是挂错了层。

### 4.3 eBPF 通路:AAU 已经带 WebView 支持

仓库里现成的:`aau/aau-client/src/main/cpp/aau_ebpf.bpf.c`(1042 行)+ `aau_ebpf_loader.c`(3969 行)。对 WebView 的支持不是"能用",是专门写过:

- **预挂载** `preattach_webview_provider()`:`dumpsys webviewupdate` 取当前 provider → `pm path` 取 APK → 直接对文件下探针。解决的是「先点开始抓包、再打开 H5」时,首屏那批请求在 chromium 被映射之前就发完的问题。
- **偏移换算** `apk_find_member_data()`:Trichrome 把 Chromium 编进 APK(`extractNativeLibs=false`),对 `libwebviewchromium.so` 下 uprobe 的 offset 必须是**APK 内绝对偏移** = zip 成员数据起点 + .so 内文件偏移。loader 自己读 EOCD 和中央目录算,不支持 Zip64。
- **版本校验** `g_webview_profiles[]`:目前只有一条,Chromium **157.0.8103.50 / arm64**,SSL_write `0x3272a14`、SSL_read `0x32784dc`,各带 4 条入口指令签名。签名不匹配就 `WARN:webview-profile-miss` 放弃——设计上宁可抓不到,也不把探针挂到无关函数上。

这条路的天花板要说清楚:

1. **loader 本身没有 HTTP/2 解帧,但 Java 层有**。C 侧 `DIRECTION_OUTBOUND_WRITE` / `INBOUND_READ` 出来的是裸字节流;C 侧确实没有 HPACK。但字节流经 stdout 的 `AAUE` 帧进到 `LocalRootEbpfCaptureEngine.readWireFramesLoop` 之后,会交给 `TlsStreamParser`,而后者已经按 `PRI * HTTP/2.0` 和帧头自动分流到 `Http2PlaintextParser` + `Http2HpackDecoder`(RFC 7540 / 7541,outbound/inbound 各一张动态表)。**这条链路 2026-11-29 已用真实抓包验证,见第 8 节。**
2. **cronet 规则对 WebView 无效**。`resolve_cronet_offsets_for_sig()` 第一行就是 `if (!ascii_strcasestr_contains(path, "cronet")) return -1;`——路径不含 `cronet` 直接放弃。WebView 的库叫 `libwebviewchromium.so`,所以 `cronetOffsetRules` / `cronetAbiRule` 在这儿是空转。`generic-cronet` 那份兜底同理,别指望它救 WebView。
3. **版本绑定**。设备已确认是 `com.google.android.webview **157.0.8103.50**`,与 `g_webview_profiles[0]` 完全一致,所以 `SSL_write / SSL_read` 的偏移可用,不必补表。换成别的版本才需要重新补偏移 + 4 条入口签名。

判版本、判能不能挂(需 root):

```bash
# 设备当前 provider 与版本号
adb shell dumpsys webviewupdate | grep "Current WebView"

# loader 只做发现。注意 --uid 要的是数字 uid，不是 pid
UID=$(adb shell dumpsys package com.xinshucredit.riskbird | grep -m1 userId= | tr -d ' \r' | cut -d= -f2)
adb shell su -c "/data/local/tmp/aau_ebpf --uid $UID --discover-only"
```

`sslSource` 是 `webview_apk` 才说明走的是内嵌 chromium 那条路;如果是 `none`,说明签名没对上。这套检查已整理成 `tools/ebpf_webview_check.sh`,连 push loader、取 uid、解析 `sslSource` 一起做。

**本机核对过(不需要设备)**:解出 `app-debug.apk` 里的 `lib/arm64-v8a/libaau_ebpf.so`(139192 字节,strip 后),`webview-prewarm`、`webview-member`、`webview-profile-miss` 三个字符串都在,`0x17068` 处就是 `0x3272a14 / 0x32784dc` 与那 4 条签名。也就是说装上去的 AAU 本身就会去挂 WebView,不是"源码里有、产物里没有"。

这里有个坑值得记下:构建目录里有十几份同名 `libaau_ebpf.so`,11-15 那批(84384 / 299920 字节)不含 WebView 代码。拿旧的去测,只会得到假阴性。

### 4.4 实际三条路

| 路 | 做法 | 能拿到 | 结论 |
|---|---|---|---|
| A. eBPF + HPACK | loader 抓 TLS 明文,`TlsStreamParser` 解 h2 | method、URL、请求头、请求体、状态码、响应体 | **已验证可用**,见第 8 节 |
| B. WebView JS 注入 | `tools/webview_capture.js` hook XHR/fetch | 同上,但依赖 Frida | 代码就绪,受 ART 回滚崩溃限制,未跑通 |
| C. H5 直连 | 拿 token 直接打 API(`tools/replay.py`) | 业务数据本身 | 匿名接口跑通,业务接口需登录 |

C 已经跑通(匿名接口直连有回包)。A 是这次的主线,真假流量都验过。B 只在 zygisk gadget 下验证到"能注入、能拿 Java、能找到 WebView",但每次卸载脚本都 SIGSEGV,**已放弃并从设备禁用模块**。

---

## 5. 风控与反调试

**已验证**:
- 广告 SDK 有 `checkFrida` / `checkXposed`(`AdGainRuntimeSo`),业务侧没有对应检测。
- 无 `android:debuggable`,`allowBackup=false`,`usesCleartextTraffic=false`。
- 有 `ResponseRiskInterceptor`,响应里的业务码会被单独分流;成功码是 `20000`(`getUserInfoAsync` 里就是 `2e4 !== code` 判失败),HTTP 401 才走会话刷新。

**推断**:
- 设备变更(token 不变、`app-uuid` 变)大概率触发二次验证,依据是 `AppRequestMetadata` 里 `installationId` 与 `device` 分开传。
- 高频查询会被限次,依据是 `query-quota/balance` 与 `query-orders/create-async` 的存在。

**没验证**:具体的限频阈值、验证码触发条件。

---

## 6. AAU 插件形态

Mika 的「应用插件」就是 `knowledge/apps/<id>/`,不写代码:

```
core/src/main/resources/knowledge/apps/fengniao/
├── APP.md                 是什么 / 界面 / 功能 / 已知现象
└── references/api.md      环境、请求头、181 个接口、直连示例
```

`APP.md` 只写事实(规范见 `docs/dev/knowledge-format.md`),不提「按某某技能」,不写规定。接口清单放 `references/`,正文里说明进 App 后按需读。

这样安排的理由:风鸟界面全在 H5 里,无障碍树只有 WebView 一层,`a11y` 抓不到细粒度节点;Mika 的内置浏览器能直接开 `m2.riskbird.com/h5/`,登录态另算。两条路都通,知识文件里把「App 内怎么走」和「页面在哪」写清楚就够模型自己选。

抓包工具在仓库里不在 App 里:

```
reverse/fengniao/
├── REPORT.md                本文
├── api_endpoints.txt        181 条原始路径
├── apk/base.apk             样本
├── tools/webview_capture.js Frida WebView 注入(XHR/fetch + CDP)
├── tools/run_webview_capture.py  把上面那份挂到进程上并打日志
├── tools/ebpf_webview_check.sh  WebView 偏移自检(push loader + 实跑判定)
├── tools/traffic.js         Frida OkHttp hook(只管原生壳)
├── tools/mitm_capture.py    mitmproxy addon(落 jsonl)
└── tools/replay.py          直连接口客户端
```

抓包规则是**数据**,进 AAU 的内置包目录,不重编 Kotlin:

```
aau/aau-common/src/main/assets/aau_capture_plugins/fengniao/plugin.json
```

这个文件只写解码管道(`hostFix` / `responseCodecs` / `diagnose`),**刻意不带 `ebpfProfile`**:WebView 的 SSL 偏移交给 loader 按入口签名匹配,写死一次就会在 WebView 升级后挂错。

---

## 7. 真机验证(2026-11-29)

设备:PLK110 / Android 17(SDK 37)/ 内核 `6.12.69-android16-6-...-4k`(4KB 页)/ KernelSU。

### 7.1 eBPF:**通过**

```
INFO:webview-member lib/arm64-v8a/libwebviewchromium.so off=0xddc000 size=0x9c50a48
INFO:ssl-offsets .../com.google.android.webview-.../base.apk source=webview_apk write=0x404ea14 read=0x40544dc sni=0x0
ATTACHED:.../base.apk
INFO:webview-prewarm .../base.apk (com.google.android.webview)
READY:.../base.apk
```

`0xddc000`(zip 成员起点) + `0x3272a14`(.so 内偏移) = `0x404ea14`,与离线从 APK 里读到的常量逐字节一致。探针确实挂在内嵌 chromium 的 `SSL_write` / `SSL_read` 上。

复现:`bash tools/ebpf_webview_check.sh`,输出 `PASS`。

### 7.2 Frida:16.x 被内核挡住,17.x + zygisk 能进但稳不住

先是 16.7.19 的 server:

```
dlopen failed: couldn't map "/memfd:frida-agent-64.so (deleted)" segment 2: Permission denied
```

`systemui`、`settings`、`webview` 全部同样失败,与目标 App 无关;`dmesg` 里没有对应 avc,不是 SELinux 域问题。试过 `setenforce 0`:注入仍失败,而且 **system_server 直接变僵尸**,只能重启。**这条不要再走。**

换到 17.26.4 后结论变了两次:

1. **server 能注入**。v17 改了 agent 加载方式,`attach` 成功、`enumerate_processes` 正常,但脚本里 `typeof Java === 'undefined'`——**frida 17 把 Java/ObjC bridge 从运行时里拆出去了**,必须 `import Java from 'frida-java-bridge'` 并 `frida-compile` 打成 bundle。REPL 里能用只是因为它内联了三个 bridge。spawn 模式也一样,不是 realm 问题。
2. **zygisk gadget 能进 app realm**。把 `zygisk-gadget` 模块里的 gadget 换成 17.26.4(文件名要匹配 `.*-gadget.*arm64\.so$`),`KernelSU` 安装、重启后 `libaau.../frida-gadget-17.26.4-android-arm64.so` 真的映射进进程(从 `/data/data/<pkg>/` 下加载,不走 memfd)。Java 桥可用,能定位到 WebView(它在 Compose 的 `AndroidViewsHandler → ViewFactoryHolder` 下,`Activity.decorView` 取不到)。

但**稳定不住**,两个致命点:

- gadget 默认 `on_load=wait`,新进程主线程阻塞到有人 `resume()`,没人 attach 就被系统杀掉 → App 启动即死。
- 卸载脚本时 frida 回滚 ART 方法 hook,**必然 SIGSEGV**(`fault addr 0x10`,tid 是 frida 的 Thread-14),`try/catch` 拦不住 native crash。

结论:**这条路放弃**,模块已 `touch disable` 并从设备移除影响。抓包改走 eBPF + HPACK,见第 8 节。

### 7.3 加解密:**不需要业务解密**

| 证据 | 结果 |
|---|---|
| 响应头(匿名接口) | `Content-Type: application/json`,协商压缩后仅 `Content-Encoding: gzip` |
| `h5_index.js` 搜 `CryptoJS/JSEncrypt/sm2/sm4/AES` | **0 命中** |
| 唯一的 `encrypt` | `api/v1/auth/mobile-encryptions` — 登录时给手机号做 DES,**不是响应解密** |
| `atob` / `btoa` | 图片 base64 转 blob / webpack sourceMap,与业务无关 |
| **下行响应实测**(补测,见 8.7) | 78 个请求 / 30 条 gzip 响应,`gzip.decompress` 全部成功,解出 `{"code":20000,"msg":"成功"}` |

也就是说:抓到 TLS 明文后,只要做 HTTP 解压(gzip / br)就能读,不存在自定义信封、字段级加密或二次编码。插件里的 `responseCodecs` 已经覆盖。

这套 `responseCodecs` 不是"写在 JSON 里就算数"——`FengniaoResponseCodecTest` 直接加载**发出去的那份 plugin.json**,用 7 个用例把命中条件与解码结果钉住(gzip 魔数命中、头缺失仍解、deflate 走 zlib、明文不许动、br/zstd 命中契约、hostFix 从 `:authority` 兜底,最后一条用的是真机抓到的响应体)。`aau-common` 全量 **180 个用例全绿**。

### 7.4 接码:**需要**,业务接口不接受匿名

| 尝试 | 结果 |
|---|---|
| `--basic guest companies/search` | 401 |
| 过期 token + `app-uuid` + `android_id` + 品牌型号 | 401 |
| `--basic guest` 打 `guest/cfg/query` | 200,`{"code":20000,...}` |
| WebView Cookie 库(`app_webview/Default/Cookies`) | 只有 `_c_WBKFRo`、`_nb_ioWEgULi` 这类风控指纹,没有会话 |
| `localStorage/leveldb` 与 `DCStorage` | 只有已过期的 JWT(`exp` 早于当前时间) |

登录态只走 `Authorization: Bearer <JWT>`,设备绑定值在 JWT 的 `uuid` 字段里。

实测那枚 token 的 `exp` 已过 58 分钟,App 页面仍显示用户信息——那是本地缓存,不是有效会话。所以**要跑通业务接口,必须让 App 重新登录一次**(`api/v1/auth/sms-sessions` 短信验证码,或微信登录),这就是"接码"的实际含义;拿到新 token 后,查询、股东、风险这些接口不需要任何额外处理。

### 7.5 这次之后仍然缺的

- 有效 token(需要一次人工登录)
- `ws/gs/companyDetailInfo` 的帧格式

---

## 8. HTTP/2 + HPACK:实测可读(2026-11-29)

这一节回答"eBPF 只有裸字节,拿不到 header"这个旧结论——**它是错的**,错在只看了 C 侧。

### 8.1 抓法

关键在时序:先把 loader 起起来,再冷启动 App。这样首屏和后续所有请求都落在抓包窗口内,不依赖 `webview-prewarm` 的运气。

```bash
adb shell am force-stop com.xinshucredit.riskbird
# 先起 loader(--uid 是数字 uid,10382 来自 cmd package list -U)
adb exec-out su -c "timeout 75 /data/local/tmp/aau_ebpf --uid 10382 2>/data/local/tmp/cap.err" > cap.bin
# 再冷启动,然后在窗口内点搜索
adb shell am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER \
  -n com.xinshucredit.riskbird/.MainActivity
```

`exec-out` 不要换成 `shell`:AAUE 帧是二进制,`adb shell` 的 pty 会做换行转换,直接把帧头和 payload 弄坏。

两个解析脚本已经收进 `tools/`(只依赖 `pip install hpack`):

| 脚本 | 干什么 |
|---|---|
| `tools/pair_h2.py` | 上下行按 `ssl_ptr` 配对、两侧各起一个 HPACK 解码器,输出「方法 / 状态 / 编码 / 线长 / 明文长 / URL」表,并把一条无个人信息的真响应存成 `fixture.gz` |
| `tools/inbound_bodies.py` | 只看下行,列出 `content-encoding` 与 gzip 魔数命中情况,用来快速回答"这批响应到底加没加密" |

实测产出 **569 KB / 320 帧 / 43 个连接**,全部来自主进程。其中 HTTP/1.1 有 72 帧(广告 SDK、日志上报),**h2 帧 161 个,HEADERS 占 93 个**。

### 8.2 解出来的东西

按 `ssl_ptr` 聚合每个连接的出向字节,顺序喂 HPACK(`python-hpack` 4.2.0)后 **47/47 个 HEADERS 全部解码成功,0 失败**:

```
GET  m2.riskbird.com/riskbird-mobile-vue3/assets/manifest.prod.json?v=1795942973016
GET  api.m.riskbird.com/api/v1/guest/cfg/query?cfgName=app.cfg.index.options.v3
GET  api.m.riskbird.com/api/v1/account/vip-status
GET  api.m.riskbird.com/api/v1/home/hot-news
POST api.m.riskbird.com/api/v1/banner/list-v3
GET  api.m.riskbird.com/api/v1/advertisement/guest?idUser=...&brand=OnePlus&model=PLK110
POST api.m.riskbird.com/api/v1/companies/search          ← 业务接口
OPTIONS api.m.riskbird.com/api/v1/companies/search       ← CORS 预检
GET  api.m.riskbird.com/api/v1/query-history/recent-records?queryType=1
```

`OPTIONS` 预检、`POST` 搜索、字典接口混在同一条连接里,静态表命中与增量索引都走到了,不是人工构造的样本。

### 8.3 AAU 不用改

`TlsStreamParser` 早就有这条路,只是没人从 eBPF 这端验证过:

```
loader stdout(AAUE) → readWireFramesLoop → onOutboundData/onInboundData
  → resolveOrUpgradeProtocol → Protocol.HTTP_2
  → Http2PlaintextParser.feedOutbound → Http2HpackDecoder(RFC 7541)
```

`Http2HpackDecoder` + `Http2Huffman` + `Http2PlaintextParser` 共 935 行,配了 14 个 conformance 用例(动态表驱逐、索引复用、逐字节喂入、截断流、随机垃圾)。

### 8.4 顺手修掉一个真 bug

拿真实字节回放时暴露出来的:

```kotlin
// 修之前
val determined = if (isH2) Protocol.HTTP_2 else Protocol.HTTP_1_1
```

`isHttp2Traffic()` 只看**当前 chunk**。eBPF 的 SSL_write 按内核事件切包,首个 chunk 完全可能只有几字节,此时 `isH2` 必然是 false,连接被直接锁成 HTTP/1.1;而后面的"升级"分支同样只看当前 chunk,永远等不到 `PRI * HTTP/2.0` 的完整前 24 字节——**整条连接的可读性就永久丢了**。

修法是"判不了就先不判":协议未定时把字节攒进 `boundaryBuffers`,用累积数据重判;`preface` 只收到一半(`PRI * HT`)时也继续等,不当成 HTTP/1。另外加 64 KB 上限,不明协议不会把缓冲撑爆。

修复后 `:aau-common:testDebugUnitTest` **173 个用例全绿**(加上 8.6 的 7 个,现在 180)。

### 8.5 回归测试

`aau-common/src/test/.../EbpfH2ReplayTest.kt` —— 把上面那条真实连接(2120 字节出向流)内嵌进测试,覆盖四件事:

| 用例 | 锁什么 |
|---|---|
| `realCaptureYieldsReadableRequests` | 真实字节能解出请求,host 还原为 `api.m.riskbird.com` |
| `companiesSearchSurvivesHpackDecoding` | 业务搜索接口可读(含 `POST`) |
| `corsPreflightIsDecodedToo` | `OPTIONS` 预检也走同一套 HPACK |
| `splittingAnywhereDoesNotChangeResult` | 按 1/2/3/7/16/64/512 字节切分,请求列表必须与整块喂入一致 |

最后一条就是 8.4 那个 bug 的守门人。测试里的 fixture 来自本机测试设备与测试账号,只用于解析回归。

### 8.6 解码管道也从"推断"变成"实测"

`aau-common/src/test/.../FengniaoResponseCodecTest.kt` —— 不另写配置,直接读 `src/main/assets/aau_capture_plugins/fengniao/plugin.json`,所以"测试里是好的、发出去的包不是"这种事在这里不可能发生:

| 用例 | 锁什么 |
|---|---|
| `shippedGzipRuleDecodesARealResponse` | 真机上那种 `application/json` + `gzip` 能解回原文,`trace` 恰好是 `gzip` |
| `gzipRuleMatchesOnMagicEvenWithoutEncodingHeader` | 按 `1f8b08` 魔数命中,头被抹掉也照解 |
| `deflateRuleTreatsBodyAsZlibWrapped` | HTTP 的 `deflate` 是 zlib 包装,不是裸 deflate |
| `plainJsonIsLeftAlone` | 明文 JSON 不许被任何规则改写(带 gzip 头但无魔数时也不许) |
| `brotliAndZstdRulesKeepTheirMatchingContract` | br 靠头、zstd 靠 `28b52ffd` 魔数,大小写无关 |
| `hostIsRecoveredFromPseudoHeaderFirst` | h2 没有 `host`,靠 `:authority` 兜底到 `api.m.riskbird.com` |
| `capturedGuestCfgBodyDecodesWithRealHeaders` | **真机抓到的 661B gzip 响应体**用真响应头解回 2513B 明文,字节数逐字节对得上 |

最后一条是关键:`EbpfH2ReplayTest` 那是**上行**的真实字节,这条是**下行**的真实字节。两个方向都有实测样本之后,"AAU 能读懂风鸟"就不再依赖任何推断。

### 8.7 下行也能读:78 个请求,30 条 gzip 响应全部解开

同一次冷启动抓包里,上行 207 帧、**下行 814 帧(3.66 MB)**,54 条连接。上下行按 `ssl_ptr` 配对、各自过一套 HPACK 解码器(`python-hpack` 4.2.0)后,请求与响应对上了:

```
请求 78 条,200 的 77 条   ← 只有一条 sdk/config/v2a 是 304
METHOD STATUS ENC        WIRE   PLAIN  URL
GET    200    gzip        237     342  https://api.m.riskbird.com/api/v1/account/vip-status
GET    200    gzip        247     390  https://api.m.riskbird.com/api/v1/advertisement/guest?idUser=...&brand=OnePlus&model=PLK110
POST   200    gzip        528    1963  https://api.m.riskbird.com/api/v1/banner/list-v3
GET    200    gzip        661    2513  https://api.m.riskbird.com/api/v1/guest/cfg/query?cfgName=app.cfg.index.options.v3
GET    200    gzip       5378   15235  https://api.m.riskbird.com/api/v1/home/hot-news
GET    200    gzip        190     430  https://api.m.riskbird.com/api/v1/point/publicity
POST   200    gzip         70      56  https://api.m.riskbird.com/api/v1/user-event/collect
GET    200    gzip        172     190  https://api.m.riskbird.com/api/v2/advertisement/feed?source=TAB_HOME
GET    200    gzip         75      56  https://api.m.riskbird.com/api/v2/app-notices?checkUpdate=0&versionCode=47108
GET    200    gzip       6449   27416  https://m2.riskbird.com/riskbird-mobile-vue3/assets/manifest.prod.json
```

**30 条带 gzip 魔数的响应体,`gzip.decompress` 全部成功,0 失败**。`api.m.riskbird.com` 的每一条都是 `content-type: application/json` + `code:20000`,解出来就是 `{"code":20000,"msg":"成功","data":...}`。

响应头也原样抄一份(`stream 9`,`guest/cfg/query`):

```
:status: 200
server: nginx
content-type: application/json
cache-control: private, no-store, no-cache, must-revalidate, max-age=0
x-content-type-options: nosniff
x-frame-options: DENY
referrer-policy: no-referrer
content-encoding: gzip
```

没有 `x-sign`、没有自定义 `x-enc-*`、没有第二个编码层。所谓"风鸟是不是加密了"到这里可以收口了:**它只是 gzip**。

广告 SDK(穿山甲 / 1rtb / pangle)的流量也在同一次抓包里,同样能读——那部分走的是各家自己的 `libssl` 或 `libttboringssl.so`,说明 loader 的多库发现(`scan_and_attach_lib_dirs`)对这些内嵌 .so 同样有效。

---

## 9. 未解与下一步

| 项 | 状态 |
|---|---|
| `app-sign` 真实算法 | 线上未启用,无样本可逆;打开后需重新抓 |
| `ws/gs/companyDetailInfo` 长连接协议 | 只在 H5 里见到路径,没抓到帧 |
| H5 业务分包 chunk | 只下了入口 `index-*.js`(1MB),分包没展开,接口可能还有几十个 |
| 监控/报告的计费点 | 接口不拦,扣费在服务端,阈值未测 |
| 设备 WebView 版本 | 已确认 157.0.8103.50,命中 profile 表 |
| eBPF 挂载 | **已实测 PASS**,`source=webview_apk`,write=0x404ea14 |
| h2 可读性(上行) | **已实测 PASS**,真实抓包 93 个 HEADERS,HPACK 解出 47/47,含 `POST /api/v1/companies/search` |
| h2 可读性(下行) | **已实测 PASS**,78 请求 / 54 连接,30 条 gzip 响应全部解开(8.7) |
| 协议识别分片 | **已修**,首包不足 9 字节不再锁死 HTTP/1;180 个用例全绿 |
| `responseCodecs` 命中 | **已实测**,7 个用例直接读发出去的 `plugin.json`,含真机 661B gzip 响应体 |
| 加解密 | **不需要**,明文 JSON + gzip |
| 有效登录态 | 缺;需要人工登录一次(短信验证码或微信) |
| zygisk frida | 注入与 Java 桥可用,但 ART 上回滚 hook 必崩,已从设备禁用 |

下一步:

1. **取一次有效 token**。App 里重新登录后,`riskbird_session` 会写入新 JWT;h2 可读之后,也可以直接从抓包里的 `Authorization` 头取。拿到后跑:

```bash
python tools/replay.py --token "$TOKEN" --uuid "$UUID" companies/search --get keyword=阿里巴巴 pageNum=1
```

2. **在 Mika 里跑通一次**。入口不用新写,链路已经在了:

```
TaskRun(screen.target 变化)
  → FeatureFlags.networkCaptureEnabled()
  → PhoneNetworkManager.attachToPackage(pkg, networkCaptureMode())   // 默认 CaptureMode.AUTO
  → AgentNetworkManager.enable → activateEbpf()
  → LocalRootEbpfCaptureEngine.startCapture(config, listener)        // targetUid 走 cmd package list -U
  → TlsStreamParser → HttpRequestEvent
  → startApiCapture → ApiTraceCollector → ApiTraceStore
```

`AUTO` 在"有 root 且内核 ≥5.4"时优选 eBPF,失败才回退 VpnService;风鸟绕过系统代理,所以实际只有 eBPF 这一条走得通。要额外确认两点:一是 `FeatureFlags.effectiveApiGraphLearn` 得开着,否则 `startApiCapture` 直接 return,抓到了也不落 trace;二是 `premature exit`:loader 在 `g_attached_lib_count == 0 && !jni_hook_enabled` 时返回 3,冷启动场景要依赖 `preattach_webview_provider` 先注册(它在 `main` 里无条件调用,不依赖插件的 `ebpfProfile`)。

3. **补 `ws/gs/companyDetailInfo`**。同一次抓包里若出现 WebSocket 升级,载荷是裸帧,不需要 HPACK;抓一次详情页滑动即可。这次冷启动抓包里没有出现(`h2` 全是 `HEADERS`/`DATA`/`SETTINGS`,没有 `CONNECT` 升级),要抓它得进到企业详情页。
