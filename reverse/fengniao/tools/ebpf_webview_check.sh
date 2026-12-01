#!/usr/bin/env bash
# 风鸟 WebView 抓包可行性自检
#
# 为什么需要它：
#   eBPF 对 WebView 的 SSL 偏移不是扫出来的，是查表 + 校验函数入口指令签名。
#   loader 里目前只有一条 profile（Chromium 157.0.8103.50 / arm64），版本一变就
#   WARN:webview-profile-miss 放弃。所以"抓不到"时第一步不是怀疑权限，而是确认
#   sslSource 到底是不是 webview_apk。
#
# 用法：
#   bash tools/ebpf_webview_check.sh             # 只读检查
#   bash tools/ebpf_webview_check.sh --start     # 顺带把风鸟拉起来再查
#   bash tools/ebpf_webview_check.sh --loader /path/to/aau_ebpf
#
# 需要：adb、设备已 root（KernelSU su）、loader 二进制（默认从构建产物里找）。
set -u

# 不管在哪个目录调用，都按仓库根解析相对路径
ROOT=$(cd "$(dirname "$0")/../../.." && pwd)
cd "$ROOT" || exit 1

PKG=com.xinshucredit.riskbird
EXPECT_VERSION="157.0.8103.50"
REMOTE=/data/local/tmp/aau_ebpf
START=0
LOADER=""

while [ $# -gt 0 ]; do
  case "$1" in
    --start) START=1; shift ;;
    --loader) LOADER="${2:-}"; shift 2 ;;
    -h|--help) sed -n '2,18p' "$0"; exit 0 ;;
    *) echo "未知参数: $1" >&2; exit 2 ;;
  esac
done

say() { printf '%s\n' "$*"; }
fail() { printf 'FAIL  %s\n' "$*" >&2; exit 1; }

# ---------- 1. 设备 ----------
if ! adb get-state >/dev/null 2>&1; then
  fail "设备未连接（adb devices 为空）。连上后重跑。"
fi
say "设备 : $(adb shell getprop ro.product.model 2>/dev/null | tr -d '\r') / $(adb shell getprop ro.build.version.release 2>/dev/null | tr -d '\r')"
say "ABI  : $(adb shell getprop ro.product.cpu.abi 2>/dev/null | tr -d '\r')"

# ---------- 2. WebView provider ----------
DUMPSYS=$(adb shell dumpsys webviewupdate 2>/dev/null | tr -d '\r')
LINE=$(printf '%s\n' "$DUMPSYS" | grep -m1 "Current WebView package")
if [ -z "$LINE" ]; then
  fail "读不到 dumpsys webviewupdate，设备可能没有 WebView。"
fi
say "WebView: $LINE"

WV_PKG=$(printf '%s\n' "$LINE" | sed -n 's/.*): (\([^,]*\), *\([^)]*\)).*/\1/p')
WV_VER=$(printf '%s\n' "$LINE" | sed -n 's/.*): (\([^,]*\), *\([^)]*\)).*/\2/p')
say "解析  : pkg=$WV_PKG ver=$WV_VER"

if [ "$WV_VER" = "$EXPECT_VERSION" ]; then
  say "版本  : 命中 loader 内建 profile（expected $EXPECT_VERSION）"
else
  say "版本  : 不匹配！loader 只有 $EXPECT_VERSION 一条 profile，"
  say "        探针会 WARN:webview-profile-miss 后放弃；需要补偏移 + 4 条入口签名。"
fi

# ---------- 3. loader 二进制 ----------
# 优先用已打进 APK 的那一份：它才是设备上真正会跑的 loader。
# 构建目录里有多份同名产物，旧的那份（11-15 之前）没有 WebView 代码，
# 拿错了会得出"设备不支持"的错误结论。
TMP_LOADER=""
if [ -z "$LOADER" ]; then
  APK=$(ls -t app/build/outputs/apk/debug/*.apk 2>/dev/null | head -1)
  if [ -n "$APK" ]; then
    TMP_LOADER=$(mktemp -d)/libaau_ebpf.so
    unzip -o -q "$APK" "lib/arm64-v8a/libaau_ebpf.so" -d "$(dirname "$TMP_LOADER")/x" 2>/dev/null &&
      cp "$(dirname "$TMP_LOADER")/x/lib/arm64-v8a/libaau_ebpf.so" "$TMP_LOADER" 2>/dev/null &&
      LOADER="$TMP_LOADER"
  fi
fi
if [ -z "$LOADER" ]; then
  for c in \
    aau/aau-client/build/intermediates/merged_native_libs/debug/mergeDebugNativeLibs/out/lib/arm64-v8a/libaau_ebpf.so \
    aau/aau-client/build/intermediates/cmake/debug/obj/arm64-v8a/libaau_ebpf.so
  do
    [ -f "$c" ] && { LOADER="$c"; break; }
  done
fi
if [ -z "$LOADER" ] || [ ! -f "$LOADER" ]; then
  fail "找不到 loader，先构建（./gradlew :aau-client:externalNativeBuildDebug）或 --loader 指定。"
fi
say "loader: $LOADER ($(stat -c%s "$LOADER" 2>/dev/null || echo '?') bytes)"

# 这份 loader 到底带不带 WebView 代码，看三个字符串就知道
if LC_ALL=C grep -qa "webview-prewarm" "$LOADER" 2>/dev/null; then
  say "WebView: loader 内含 prewarm / profile 逻辑"
else
  say "WebView: 这份 loader 不含 WebView 代码（旧产物），换一份再测——测下去只会得到假阴性。"
  exit 3
fi

case "$LOADER" in
  *armeabi-v7a*) fail "这是 32 位 loader，设备是 arm64，换成 arm64-v8a 的。" ;;
esac

# ---------- 4. 推上去 ----------
MSYS_NO_PATHCONV=1 adb push "$LOADER" "$REMOTE" >/dev/null 2>&1 \
  || fail "push 失败，检查 adb 是否可写 /data/local/tmp。"
MSYS_NO_PATHCONV=1 adb shell "chmod 755 $REMOTE" >/dev/null 2>&1

if ! MSYS_NO_PATHCONV=1 adb shell "su -c 'id'" 2>/dev/null | grep -q "uid=0"; then
  fail "拿不到 root（su -c id 失败）。eBPF 需要 root。"
fi

# ---------- 5. 目标进程 ----------
if [ "$START" = "1" ]; then
  adb shell "monkey -p $PKG -c android.intent.category.LAUNCHER 1" >/dev/null 2>&1
  sleep 3
fi

UID_NUM=$(adb shell "cmd package list packages -U | grep \"package:$PKG \"" 2>/dev/null \
  | tr -d '\r' | sed -n 's/.*uid:\([0-9]*\).*/\1/p' | head -1)
if [ -z "$UID_NUM" ]; then
  fail "$PKG 未安装（cmd package list packages -U 里没有它）。"
fi
PID=$(adb shell "pidof $PKG" 2>/dev/null | tr -d '\r')
if [ -z "$PID" ]; then
  RUNNING=0
else
  RUNNING=$(printf '%s\n' "$PID" | wc -w | tr -d ' ')
fi
say "uid   : $UID_NUM（进程数 $RUNNING${PID:+, pid=$PID}）"
if [ "${RUNNING:-0}" = "0" ]; then
  say "提示  : 进程没在跑，prewarm 仍会挂 WebView provider，但拿不到业务流量。加 --start。"
fi

# ---------- 6. 实跑（discover-only 对 WebView 是盲的）----------
# 为什么不用 --discover-only：
#   它只收 /proc/<pid>/maps 里以 .so 结尾的行，而 Trichrome/独立 WebView 的
#   chromium 代码页映射的是 base.apk（内核 mmap 的整个 APK，路径不带 .so）。
#   所以 discover 永远看不到 libwebviewchromium.so，只能看实际 attach 的日志。
say ""
say "---- aau_ebpf 实跑 8 秒（只看 stderr）----"
OUT=$(MSYS_NO_PATHCONV=1 adb shell "su -c 'timeout 8 $REMOTE --uid $UID_NUM >/dev/null 2>/data/local/tmp/fn_ebpf.err; cat /data/local/tmp/fn_ebpf.err'" 2>&1 | tr -d '\r')
printf '%s\n' "$OUT" | head -30
say "-----------------------------------------"

# ---------- 7. 判定 ----------
if printf '%s\n' "$OUT" | grep -q "source=webview_apk"; then
  say ""
  say "PASS  探针挂在内嵌 chromium 上（source=webview_apk）。"
  OFF=$(printf '%s\n' "$OUT" | grep -m1 "source=webview_apk" | sed 's/.*write=\([^ ]*\) read=\([^ ]*\).*/write=\1 read=\2/')
  say "      偏移: $OFF"
  say "      注意 write 是 APK 内绝对偏移（zip 成员起点 + .so 内偏移），不是文件内偏移。"
  say ""
  say "      接下来要可读的 header 与响应体，跑 JS 注入："
  say "      frida -U -f $PKG -l tools/webview_capture.js --no-pause"
elif printf '%s\n' "$OUT" | grep -q "webview-member"; then
  say ""
  say "PART  找到了 APK 内的 chromium，但没打出 ssl-offsets（探针未挂上）。"
  say "      看上面是否有 WARN:webview-profile-miss——版本变了，签名对不上。"
else
  say ""
  say "WARN  没看到 webview 相关日志。检查：root 是否给了、App 是否在前台、"
  say "      loader 是否含 WebView 代码（上面那行 'WebView: loader 内含 ...'）。"
fi
