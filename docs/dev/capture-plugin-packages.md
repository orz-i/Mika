# 抓包插件：所有 App 规则都是数据

内置包和外部包都用 `plugin.json` 声明抓包规则、应用脚本（`flows`）、接口脚本（`apis`）和图片模板（`templates`）。
这些能力可以单独提供。更新声明无需重编 AAU，自定义解码逻辑可随包提供 dex。

---

## 一、插件来源与内置包更新

| 来源 | 位置 | id 前缀 | 谁维护 |
|---|---|---|---|
| 内置插件包 | `assets/aau_capture_plugins/` → 安装到 `filesDir/capture_plugins_builtin/` | `builtin.` | 随 APK 发布，按 `version` 升级 |
| 外部插件包 | `filesDir/capture_plugins/<名字>/plugin.json` | `external.` | 用户 / 现场 |
| 抓包覆盖配置 | `filesDir/aau_capture_plugins.json` | — | 设置页保存，仅用于抓包规则 |

设置页和 `AppPluginPacks.roots()` 共用 `CapturePluginProfileStore`。抓包规则按内置包、外部包、覆盖配置的顺序加载到
`NetworkCapturePluginRegistry`。脚本和模板直接从两个包目录发现，无需连接手机或初始化抓包注册表。

### 内置包的升级规则

进程内首次使用时检查内置包。仅在磁盘缺少清单或磁盘 `version` 更低时安装，先复制模板等附件，最后写入 `plugin.json`。
安装失败会在下次使用时重试。安装成功且内置根目录仍在时，后续调用复用该目录。
**修改内置包的规则、脚本或图片都要递增 `version`。**

---

## 二、L1：探测规则

设置 › 高级与其他 › 端侧网络抓包 › eBPF 探测规则里可以直接改：

- 库名子串、SSL / Cronet 偏移、Cronet ABI；
- 进程内解码入口（每行 `lib | 方法名, 方法名`），对应 JSON 的 `jniHookRules`。

保存后写入 `filesDir/aau_capture_plugins.json`，下次抓包生效。规则里界面上没展示的字段
（`magic` / `maxBytes` / `captureReturn`）会从原规则继承——否则改个方法名就会把容器魔数弄丢。

**「替换内置」只在真的给了偏移时成立。** 只补进程内入口时不会动内置 SSL 规则，
否则为了拿明文反而把抓包本身拆了。

**覆盖是合并，不是替换。** 覆盖文件里写什么就只改什么，没写的继续用插件包那份：
老设备上存过的「只补了一个 JNI 方法名」的配置，升级到插件包版本后仍然有效，内置包的
SSL 偏移、BZPBlock 管道、加密诊断都还在。反过来说，编辑框里显示的是**覆盖那一版**——
因此覆盖过的条目会多一行提示，免得看到偏移全空就以为配置丢了。

设置页的来源徽标按优先级显示：`偏移已停用` → `已修改` → `外部插件` → `内置`。
判断来源只看插件包声明的包名，不看兜底包（`packages: ["*"]`），否则放一个兜底外部包
会把列表里每一项都说成"外部"。

---

## 三、L2：声明式解码管道

### 3.1 形态

每个 `plugin.json`（或覆盖配置的每个包对象）里可以写：

```json
{
  "id": "bosszhipin",
  "apiVersion": 1,
  "version": 1,
  "packages": ["com.hpbr.bosszhipin", "com.hpbr.bosszhipin.lite"],
  "hostFix": {
    "headerPriority": ["x-bz-host", ":authority", "host"],
    "defaultHost": "www.zhipin.com"
  },
  "responseCodecs": [
    {
      "id": "bzp-block",
      "when": [{ "magic": "BZPBlock" }],
      "steps": [
        { "op": "container", "magic": "BZPBlock", "headerSize": 24,
          "payloadLen": { "at": 12, "width": 4, "endian": "le" },
          "rawLen":     { "at": 16, "width": 4, "endian": "le" },
          "label": "bzp" },
        { "op": "decompress", "algo": "lz4-block", "label": "lz4" }
      ]
    }
  ],
  "diagnose": [
    { "when": [{ "header": "zp-encrypting", "equals": "1" }], "label": "aes" }
  ],
  "ebpfProfile": {
    "sslOffsetRules": [ /* … */ ],
    "jniHookRules": [ /* … */ ]
  }
}
```

这就是 `assets/aau_capture_plugins/bosszhipin/plugin.json` 的骨架。BOSS 的整套行为
（容器 + LZ4、gzip/zstd/br/deflate 兜底、`unknown-host` 补全、加密诊断）全部在这份文件里，
`aau-common` 里没有一行 BOSS 专用 Kotlin。

### 3.2 原子操作

只有四个，够用且稳定：

| `op` | 参数 | 说明 |
|---|---|---|
| `container` | `magic` / `magicHex`、`magicOffset`、`headerSize`、`payloadLen`、`rawLen` | 校验魔数，按头部声明裁出载荷。`payloadLen` 越界时按实际长度处理；`rawLen` 交给下一步（LZ4 block 需要预知输出尺寸） |
| `decompress` | `algo` = `gzip` / `zlib` / `lz4-block` / `zstd` / `br` | 标准解压。解不开返回失败，不会把半截乱码当明文 |
| `base64` | 无 | 标准或 URL-safe base64，自动忽略空白 |
| `stripprefix` | `prefixBytes` | 去掉固定前缀（有的 App 在 JSON 前拼随机盐） |

可选字段：`label`（trace 里显示的名字）、`contentType`（解出来后覆盖 mimeType）、
`stopWhenJson: false`（默认在输入已是明文 JSON 时跳过整条规则；设成 false 表示无论如何都跑一遍）。

### 3.3 条件

`when` 是「全部成立才应用」的数组，元素支持：

- `header` + `equals` / `contains` / `absent`
- `magic`（响应体前缀，UTF-8 文本）
- `magicHex`（二进制魔数，如 `1f8b08` = gzip、`28b52ffd` = zstd）

不写 `when` 表示无条件匹配。多条规则之间的语义是「谁会解谁上」：

1. 依次尝试命中的规则；
2. 某条规则成功且**解出的是明文 JSON** → 立刻返回；
3. 都解不出 JSON → 返回第一条成功的（解压出来但不是 JSON 也算结果）。

这样一份配置里可以同时写「容器 + lz4 + gzip」和「容器 + lz4」，不必让调用方枚举组合。
全都没成功则保留原始字节——宁可让模型看到密文，也不能贴错明文。

### 3.4 `hostFix`

抓包链路在没有 SNI 或连接复用时拿不到域名，URL 会退化成 `://unknown-host`。
`hostFix` 按 `headerPriority` 依次取第一个非空头，兜底用 `defaultHost`，把域名补回去。

- `defaultHostPathContains`：兜底域名只在 URL 含该片段时使用。小红书只在 `/api/sns/`、
  抖音只在 `/aweme/v` 下省略 Host，对这些之外硬补一个域名会编造出不存在的主机。
- `onRequest: false`：只在响应阶段补。请求阶段补会抢在证据之前——解析器本来会从响应的
  `Set-Cookie: Domain=` 学真实域名，再回填下一次请求；提前补等于把这条路堵死。

### 3.5 `diagnose`

解不开时不能只是「什么都没发生」。`diagnose` 命中第一条就把
`x-aau-decode-hint: undecoded:<label>[:k=v,...]:<size>` 写进响应头：

| 场景 | hint |
|---|---|
| 解开了 | `bzp>lz4:643->512` |
| 需要 App 的密钥 | `undecoded:aes:42` |
| 未知容器，但 App 自报了加工方式 | `undecoded:raw:zp-compressing=3:64` |
| zstd 带字典 | `undecoded:zstd-dict:10` |

有 `undecoded:` 就是「抓到了，但解不开」，不是「没抓到」。

---

## 四、L3：插件包

### 4.1 目录

```
filesDir/capture_plugins/            # 用户的包
filesDir/capture_plugins_builtin/    # 内置包，由 assets 安装
  acme-market/
    plugin.json      # 必需
    plugin.dex       # 可选，仅当需要自定义逻辑
```

两个根目录都只查找直接子目录中的 `plugin.json`，跳过以 `.` 开头的目录。清单上限为 512 KiB。
同一来源按目录名升序扫描，包的完整 id 由来源前缀和清单 `id` 组成。

### 4.2 `plugin.json`

```json
{
  "id": "acme.market",
  "apiVersion": 1,
  "version": 1,
  "enabled": true,
  "packages": ["com.acme.market"],
  "dex": "plugin.dex",
  "sha256": "……",
  "middlewareClass": "com.acme.capture.AcmeMiddleware",
  "hostFix": { "headerPriority": ["x-acme-host"], "defaultHost": "api.acme.com" },
  "responseCodecs": [ /* 同 L2 */ ],
  "diagnose": [ /* 同 L2 */ ],
  "ebpfProfile": {
    "jniHookRules": [
      { "libSubstring": "libacme.so", "methodNames": ["nativeDecode"], "magic": "ACME" }
    ]
  }
}
```

| 字段 | 必填 | 说明 |
|---|---|---|
| `id` | 是 | `[A-Za-z0-9][A-Za-z0-9._-]{0,63}`，完整 id 为 `external.<id>` 或 `builtin.<id>` |
| `apiVersion` | 否（默认 1） | 必须等于宿主支持的版本，否则直接拒绝 |
| `version` | 否（默认 1） | 内置包按版本升级，外部包按清单 id 替换 |
| `enabled` | 否（默认 true） | 设 false 等于停用这个包 |
| `fallback` | 否（默认 false） | 兜底包：匹配所有包，用户要求「替换内置偏移」时不会被拆掉 |
| `packages` | 是 | 匹配的包名；`*` 表示匹配所有包（兜底包的唯一表达方式） |
| `flows` / `apis` / `templates` | 否 | 应用脚本、接口脚本和图片模板，分别用数组声明 |
| `dex` | 否 | 只能是包目录内的文件名，不允许 `/`、`..` |
| `sha256` | 否 | dex 的 SHA-256，写了就校验 |
| `entryClass` | 否 | 实现 `NetworkCapturePlugin` 的类 |
| `middlewareClass` | 否 | 实现 `NetworkTrafficMiddleware` 的类 |
| `hostFix` / `responseCodecs` / `diagnose` | 否 | 同 L2 |
| `ebpfProfile` | 否 | 偏移 / ABI / JNI 入口，字段同 `aau_capture_plugins.json` |

**纯配置包（没有 dex）就足够覆盖绝大多数新 App。** 只有自定义解密才需要写代码。

### 4.3 边界与安全

插件代码与宿主同进程，JVM 里没有真正的沙箱。这里能做的是「把口子收窄」而不是「事后审计」：

- 只扫描应用私有目录，不认外部存储；
- 校验 `apiVersion`，接口变了旧包会被明确拒绝而不是神秘崩溃；
- 可选 `sha256` 校验 dex 完整性；
- 拒绝路径穿越（`dex` 只能落在包目录内）；
- 接口本身只有两个方法（`onRequest` / `onResponse`），插件拿不到 UI、文件系统、
  网络之外的宿主能力；
- 需要「完全不执行外部代码」时，调用方可以 `allowCode = false`，只加载纯配置包。

---

## 五、兼容性

- `responseCodecs` 的字段名与 `op` 取值是**对外契约**。加字段可以，改语义要慎重；
  宁可多一个 op，也不要让已有配置悄悄变味。
- 原子操作刻意保持少而稳。想解 AES？那是插件包的活，不要往 DSL 里堆。
- `apiVersion` 只在「插件与宿主的接口」变化时 +1，不是每次加字段都 +1。

---

## 六、排查顺序

1. **包有没有加载**：`adb logcat | grep CapturePluginStore`，看 `Rejected capture plugin …`。
   内置包被拒说明 `plugin.json` 写坏了或 `apiVersion` 对不上。
2. **有没有字节**：看响应长度是不是 0。没有字节是偏移 / JNI 入口的问题（L1）。
3. **是不是明文**：`Content-Type` 与首字节。`{` / `[` 开头就是明文，别再解。
4. **`x-aau-decode-hint`**：`undecoded:*` = 抓到了但解不开，看 label 判断原因；
   有 `trace` = 解过，看走了哪几层。
5. **`when` 是否命中**：把条件临时删掉试试，能解就是条件写错了（常见：大小写、
   头的名字带了 `:`、二进制魔数该用 `magicHex`）。
6. **容器头部字段位置**：`payloadLen` / `rawLen` 的 `at` 是相对响应体起点，不是相对头部。

---

## 七、真机验证记录（2026-11-24）

环境：`3B15AN00MNB00000`，KSU root，Mika 0.1.39 debug（`app-debug.apk`，versionCode 见 `app/build.gradle.kts`）。
样本：BOSS 直聘（`com.hpbr.bosszhipin`），场景为「成都 全栈开发 / AI Agent 开发」岗位卡片列表。
**结论：抓包链路通过。**

| 检查项 | 结果 | 证据 |
| --- | --- | --- |
| 内置包已安装 | 4/4 | `files/capture_plugins_builtin/` 下 `bosszhipin`(2490B) `douyin`(1286B) `generic-cronet`(366B) `xiaohongshu`(1001B) 的 `plugin.json` 齐全 |
| 用户覆盖仍在（升级安装后） | 3 条 | `Loaded 3 JSON capture plugin override(s) from …/aau_capture_plugins.json`；文件 mtime 仍是 11-21，说明没被安装覆盖 |
| 进程内通道判断 | 通过 | `prepareCapture(com.hpbr.bosszhipin): enabled=true root=true bridge=true` → 随后 `capturing=true`。这一行是「先加载插件源、再判断要不要 bridge」修复的直接证据——修复前这里恒为 `false`，预热走暖启、错过 native 方法注册的时机 |
| SSL 点位：规则命中 | 通过 | `ssl-offsets …/libzp-sdk-transport.so source=rule write=0x1e1ec8 read=0x1e1a6c`，紧接着 `native attached` |
| SSL 点位：启发式兜底 | 通过 | `libzp-sdk-im.so source=openssl_heuristic write=0x1e1f3c`、`libzp-sdk-rtc.so source=openssl_heuristic`，均 `native attached` |
| ART JNI 探针 | 通过 | `jni_register_probe` / `jni_region_probe` / `jni_array_len_probe` / `jni_array_get_probe`，偏移全部落在 `/apex/com.android.art/lib64/libart.so` |
| 明文 | 通过 | `decoded jni body method=2 bytes=35402`；从磁盘响应体缓存取出该 `/api/zpgeek/app/geek/search/cardlist` 响应，解析出 15 条岗位卡片（含薪资、公司、区域、HR 在线状态）。另一轮 68 步里累计 `decoded jni` 20 次 |

覆盖文件的兼容性单测同时通过：
`:aau-common:testDebugUnitTest --tests '*BuiltinPluginPackagesTest*'` 8/8、
`:app:testDebugUnitTest --tests '*CapturePluginProfileStoreTest*'` 10/10，
含 `replacingOffsetsKeepsTheDecoderPipeline`（只换偏移不动解码管道）、
`replacingOffsetsKeepsTheBuiltinJniSignatures`（只换偏移不动内置签名）、
`oldOverrideStillMergesWithTheBuiltinPackage`（旧格式 override 与内置包合并）、
`wildcardExternalPackageDoesNotRelabelEveryBuiltinEntry`。

### 7.1 三条用户 override 实测（抖音 / 小红书 / 起点）

上表是 BOSS 的整链路；这一节单独跑设备上那三条 override，绕开 Agent 直接用 Mika 自带的
`libaau_ebpf.so` 抓指定 uid，参数与 Mika 运行时一致（`--ssl-offsets` / `--cronet-offsets` /
`--cronet-abi` / `--cronet-slots` / `--cronet-sig`），stdout 按 `wire_tls_hdr`
（magic `AAUE`，60 字节头 + 原始明文）解析。这样出来的结论不再受 Agent 跑偏影响。

| App | 版本 | 目标库 | 解析来源 | 抓到什么 |
| --- | --- | --- | --- | --- |
| 抖音 `com.ss.android.ugc.aweme` | 41.1.0 | `libttboringssl.so` | `dynsym` | 10,859 帧 / 31.7 MB：`HTTP/1.1 200` 响应头、`ftypheic` 图片、`ftypisom`+`moov/mvhd` 视频 |
| 小红书 `com.xingin.xhs` | 9.54.0 | `libcronet.114.0.5735.38.so` | **`rule`** | 1,090 帧 / 3.7 MB：cronet 路径（dir=4/6）90–100% 为可读 JSON，含真实 feed（`{"code":0,...,"data":[{"id":"6ae16d…","name":"成都60天线下新版AIGC实操班来咯！"…`） |
| 起点 `com.qidian.QDReader` | 7.9.486 | `libssl.so` | `dynsym` | 104 帧 / 420 KB：完整 `POST /ywslogcpt/… HTTP/1.1` 请求明文、`HTTP/1.1 200 … application/json` 响应 |

三条的点位证据：

```
# 抖音
INFO:ssl-offsets …/libttboringssl.so source=dynsym write=0x44bb0 read=0x4494c sni=0x45ec4
ATTACHED:…/libttboringssl.so
# 小红书（唯一真正走规则分支的）
INFO:ssl-offsets …/libcronet.114.0.5735.38.so source=rule write=0x4ea720 read=0x4ea438 sni=0x4eb0c8
ATTACHED:…/libcronet.114.0.5735.38.so
ATTACHED_CRONET:…/libcronet.114.0.5735.38.so
# 起点
INFO:ssl-offsets …/libssl.so source=dynsym write=0x3d364 read=0x3d2b8 sni=0x0
ATTACHED:…/libssl.so
```

**偏移语义**：引擎给 uprobe PMU 的是**文件偏移**（`attr.config2`）。抖音符号表里
`SSL_write=0x48bb0`，可执行段 `p_vaddr - p_offset = 0x4000`，所以文件偏移是 `0x44bb0` ——
与覆盖值一致；`resolve_elf_symbol_offset()` 里也做了这层换算（`(vaddr - p_vaddr) + p_offset`），
符号路径和规则路径因此是同一套坐标。起点 `libssl.so` 的可执行段 `p_offset == p_vaddr`，
两者相等，所以两种写法看起来一样。

**两条记在案的结论**：

1. **有符号表的库上 `sslOffsetRules` 走不到。** 解析顺序是 dynsym → rule → heuristic
   （见 `inspect_library_offsets`，注释说明了原因：规则按子串匹配，一条 `libssl.so:…`
   会同时命中 `/apex` 和 `/system` 下偏移完全不同的同名库）。抖音、起点都带 `.dynsym`，
   所以这两条 override 属于「值正确但未被使用」。要让覆盖真正生效，只能针对无符号表的库
   （如小红的 `libcronet`）。
2. **覆盖不能顺手把内置签名一起吃掉。** 抖音内置包给了两条 cronet JNI 签名，用户覆盖只写了
   一条；`replaceBuiltinOffsets` 跳过内置包时若只保留 `declarative`，签名会剩一条。
   已改为把被跳过插件的 `responseCodecs` / `diagnose` / `hostFix` /
   `cronetAbiRule.jniSignatures` 都并进来，只让 ABI **布局**听覆盖的。

Mika 自身链路回归（装新包后跑「打开抖音，往下刷三条视频」）：
`prepareCapture(com.ss.android.ugc.aweme): enabled=true root=true bridge=false`
（抖音没有 `jniHookRules`，不需要进程内通道）→ `Loaded 3 JSON capture plugin override(s)`
→ `READY:…/libttboringssl.so` → `TlsStreamParser: no wait … already plaintext`。


---

## 八、插件声明、启停与更新

### 8.1 包自述

`plugin.json` 的可选字段 `declaration` 提供名称、摘要、作者和说明。省略它不影响加载。

```json
"declaration": {
  "name": "BOSS 直聘",
  "summary": "把 BOSS 的加密/压缩响应还原成明文，并按 x-bz-host 补全请求域名。",
  "author": "Mika",
  "notes": [
    "读 libzp-sdk-transport.so 的 SSL 写/读偏移",
    "观察 libyzwg.so 的 nativeDecodeContent 返回值（只读，不改目标进程）"
  ]
}
```

### 8.2 设置页的插件列表

设置页复用本次加载的 `PackInfo`，显示来源、版本、适用包名、自述、通道和停用或出错原因。
`PackInfo.channels` 中的 `flow:1`、`api:2`、`template:1` 等数字来自清单数组长度，实际可用条目由各自的解析器确定。
只有脚本或模板的包也列在「插件包」中，不向抓包注册表写入空规则。

### 8.3 禁用与同名回退

用户停用的完整 id 写在 `filesDir/capture_plugin_state.txt`，每行一个。`builtin.demo` 与 `external.demo` 可独立开关。
清单中 `enabled=false` 或用户停用都会让整包退出抓包、脚本和模板的可用列表。加载器把停用包列入 `skipped`，设置页仍可查看。
清单自行停用或加载出错时，界面开关不可用。

`PluginPackFiles` 先读内置包，再读外部包。清单无效、超限或 `apiVersion` 不兼容的包不能覆盖有效声明。
同一完整 id 只保留最后一个有效且启用的包。若它只提供脚本或模板，旧副本的抓包规则也会退出注册表。
`FlowPacks` 与 `ApiPacks` 共用清单和禁用状态，按需解析各自的条目。

| 声明 | 使用入口 | 同名处理 |
|---|---|---|
| `flows` | `phone_run_flow`、聊天入口、模型脚本目录 | 按 Flow id 取最后一条解析成功的脚本 |
| `apis` | `phone_app_api` | 按 API id 独立取最后一条解析成功的接口脚本 |
| `templates` | Flow 选择器、`phone_match_template` | 按 `packId/templateId` 区分，Flow 只用所属包的模板 |

停用或删除外部包后，同名 Flow 和 API 回退到仍启用的内置条目。两边都停用时，相关条目从目录中消失。
`phone_app_api` 未指定 `api` 时默认列出匹配当前应用的接口。`phone_match_template` 可用完整键消除同名歧义。

未变的清单复用解析结果。`FlowPacks` 另行跟踪 `templates[].file`，只接受包内相对路径指向的 PNG、JPEG 或 WebP 图片，单张上限 512 KiB。
模板引用缺失会记入 `errors`，补齐或替换图片后下次加载可见。

### 8.4 聊天可见性

`AppScriptCatalog` 从当前可用的 Flow 生成聊天入口。设置页导入、更新、删除或切换开关后，
`loadIntoRegistry()` 重建注册表并通知已打开的聊天页刷新。点击入口只把 `prompt` 填入输入框，未声明时用插件名称和脚本标题组合。
任务匹配先看 `triggers`，再看 `declaration.name`。单独的 API 或图片模板不生成聊天入口。

### 8.5 外部包的安装与更新

设置页接受单份 `plugin.json` 或 ZIP。导入器在 `capture_plugins_staging/` 中检查路径、大小和清单，
ZIP 在根目录或最多三层子目录内只能有一份可识别的清单。源文件和解压总量各限 8 MiB，单文件限 4 MiB，最多 512 项。
`inspectPackage()` 静态校验接口版本及所声明的 dex 和校验值，确认安装前不加载代码。

新包默认装到 `capture_plugins/<id>/`。更新按清单 id 找到原目录，即使目录改过名也沿用，保留用户的禁用状态。
若目标目录已被其他包占用或清单损坏、无法确认 id，则拒绝覆盖。替换前先备份旧目录，新目录改名失败时尝试恢复。

手动放入多个同 id 副本时，设置页会在名称旁显示目录名。更新优先选目录名排序最后、校验通过且清单启用的副本。
只有停用或出错的副本时，优先更新清单有效的那份。用户开关按完整 id 对所有副本生效。
删除只移除选中的目录。仍有同 id 副本时保留开关状态，删掉最后一份才清除禁用记录。内置包只能停用。

---

## 九、L4 应用脚本（`flows`）

`aau-ui` 的 `AppFlowSpec` 解析脚本，`FlowRunner` 解释步骤，Mika 通过 `FlowHost` 实现读屏和动作。
脚本只能使用已定义的操作。未知字段会被忽略，未知 `op` 使所在脚本解析失败，同包其他脚本仍可用。

### 9.1 脚本选择与参数

`phone_run_flow` 指定 `flow` 时按 id 查找，省略时要求当前前台应用恰好匹配一条脚本。
脚本未指定 `packages` 时继承包的声明。`params` 是 JSON 对象，如 `{"rounds":2}`，标量值覆盖脚本默认值。
`${name}` 引用未定义的变量会报 `missing_var`。

起点读书 `assets/aau_capture_plugins/qidian/plugin.json` 中的 `reward-video` 用 `loop` 和 `branch` 判断当前页面。
下面节选导航循环中的一个分支，条件和点击使用同一组文字。

```json
{
  "op": "branch",
  "cases": [{
    "when": {"query": {"textAny": ["${giftTexts}"]}},
    "then": [
      {"op": "tap", "query": {"textAny": ["${giftTexts}"]}, "optional": true},
      {"op": "sleep", "ms": 800}
    ]
  }]
}
```

### 9.2 操作与条件

| `op` | 主要字段 | 行为 |
|---|---|---|
| `tap` | `query` 或 `at`、`coords`、`retries`、`retryMs` | 点击目标或指定坐标。按选择器点击时 `retries` 是总尝试次数（1–5） |
| `swipe` | `from`、`to`、`durationMs` | 按千分比坐标滑动 |
| `wait` | `query`、`gone`、`timeoutMs`、`stop`、`optional` | 等待出现，`gone=true` 时等待消失 |
| `sleep` | `ms` | 固定等待 |
| `launch` / `back` | `package`、`cold`、`settleMs` / `times` | 在任务屏启动应用或按返回键 |
| `returnto` | `package`、`until`、`max`、`settleMs`、`strict`、`as` | 逐次返回并检查前台包名和可选的页面选择器，仍未到达时尝试重新拉起应用 |
| `if` / `branch` | 条件、`then`、`else` / `cases`、`else` | `branch` 按顺序执行首个 `when` 成立的分支 |
| `repeat` | `times`、`as`、`steps` | 定次循环，轮次从 1 开始，变量名默认 `round` |
| `loop` | `until`、`max`、`pollMs`、`steps`、`as` | 每轮先判断条件，`as` 记录实际执行轮数 |
| `dialog` | `seconds`、`dismiss`、`as` | 等待前后分别用 OCR 核对确认和取消两侧，按新位置点击取消侧 |
| `hold` / `reward` | `seconds`、`as` / `as` | 分别记录遮罩秒数和奖励条数。奖励核对通道未开启时记 `-1` |
| `stop` / `log` | `reason` / `text` | 正常结束并写入 `stopped`，或仅记录日志 |

`if`、`branch.cases[].when` 和 `loop.until` 都支持 `query`、`not`、`foreground` 或 `var` 条件。
`foreground` 可用 `!` 取反，`var` 按 `equals` 比较，默认比较 `yes`。
`returnto.until` 直接写选择器。回到目标应用但页面不符时默认记录 `stuck_in_page` 并继续，`strict=true` 时失败。
返回失败或仍在应用外会以 `back_failed` 或 `stuck_outside` 结束。

### 9.3 选择器与落指

**Mika 默认用 `ref` 点击无障碍节点**，同时传回对应的 `snapshotId`。无有效边界框但有 `ref` 的节点仍可点击。
`ref` 缺失或点击失败时，不自动改点节点中心。Flow 的 OCR 行和模板命中按中心坐标落指。
显式写 `coords=true` 且中心有效时优先点坐标，`at` 则直接指定 0–999 的坐标。

| `source` | 查找规则 |
|---|---|
| `a11y`（默认） | `text` / `textAny` 按词查树。整串相等时直接采用，只有包含匹配时优先采用整行相等的 OCR 结果。树未命中时再按 OCR 行匹配。只给 `role` 或 `id` 时仅查树 |
| `text` | 直接匹配 OCR 行，忽略大小写，优先整行相等。词表全是一两个字时不做包含匹配。包含匹配要求行长不超过词长的两倍加一，OCR 锚点免除此长度限制 |
| `template` | 按 `template` 在脚本所属包中找图。`region` 可选 `whole`、`top` 或 `bottom`，`threshold` 可覆盖模板阈值。缺图或无法匹配按未命中处理 |

`exclude` 排除含指定词的候选。`pick` 支持 `first`、`last`、`maxY`、`minY` 和 `nearest`。
文字目标用 `nearest` 配合 `near` 选最近项。缺锚点时默认取首项，指定 `within` 后则必须找到锚点且垂直距离在指定的千分比范围内。
`between` 限定上下标题之间的区域，上界必须存在，下界缺失时延伸到屏底。

### 9.4 决策帧

`FlowDecision` 按需复用一次判断中的前台包名和相同选择器的结果，包含空结果。`loop.until`、循环体开头的
`if` 或 `branch` 以及选中路径第一步的 `tap` 可以共用一帧。只计算实际走到的条件，后续步骤、点击重试、下一轮循环和每次 `wait` 轮询都重新判断。

锚点先于目标查询。判断存在性可复用先前的结果，落指只能直接复用最近一次实际读取的目标。
中间另查过前台或其他目标，即使未命中，再点先前查过的目标也会换帧，重新读取锚点和目标坐标。
首次 OCR 可能刷新快照，若仍需使用先前的树节点，Mika 会重新取回配套的 `ref` 与 `snapshotId`。

宿主可通过 `FlowHost.newFrame()` 提供按需读取的 `FlowFrame`。默认返回 `null`，引擎直接调用 `find`。
Mika 在帧内按需读取一次 OCR 行表，各选择器独立筛选。模板通过 `findTemplate` 匹配，单次运行沿用选脚本时的模板清单，只缓存最近一张模板的文件内容，每轮重新匹配当前画面。

### 9.5 轮询与取消

- `wait` 按单调时钟检查截止时间，预算包含锚点查询、目标查询和轮询间隔。预算为零时不读屏。阻塞调用可能晚于截止时间返回，迟到的结果不能判为命中或消失。超时优先按 `stop` 正常结束，其次按 `optional` 继续，否则报 `timeout`。
- `loop` 按正数 `pollMs` 等待。未指定正间隔且本轮没有实际动作或等待时，使用引擎轮询间隔。跑满 `max` 后再检查一次 `until`，仍不满足则正常停止并记录 `loop_exhausted`，`optional=true` 时继续。单次运行最多执行 2,000 步。
- 外层取消和宿主自身的超时向上传递，不触发降级或重试。脚本结束、出错或取消时，引擎在 `NonCancellable` 中限时尝试撤销可能已安装的 `guards`，保留原始取消原因。
