"""风鸟抓包 addon — 落到 jsonl,只留 riskbird 域。

用法:
    mitmdump -p 8080 -s tools/mitm_capture.py --set block_global=false

为什么需要它:风鸟不读系统代理,直接设 http_proxy 抓不到。要么在设备上
iptables DNAT 到这台机器的 8080(Linux 中转),要么用 tools/traffic.js 在
进程内截。这个 addon 只是把到达代理的流量整理干净。
"""

import json
import os
import time

from mitmproxy import http

OUT = os.environ.get("FN_OUT", "fengniao_traffic.jsonl")
KEEP = ("riskbird.com", "xinshucredit")

INTERESTING = (
    "authorization", "tenant-id", "app-device", "app-uuid", "app-sign",
    "app-version", "app-env", "app-fromplatform", "mobile-brand", "mobile-model",
)


def _interesting(headers):
    return {k: v for k, v in headers.items() if k.lower() in INTERESTING}


def response(flow: http.HTTPFlow) -> None:
    host = flow.request.pretty_host
    if not any(k in host for k in KEEP):
        return

    rec = {
        "ts": round(time.time(), 3),
        "method": flow.request.method,
        "url": flow.request.pretty_url,
        "status": flow.response.status_code,
        "req_headers": _interesting(flow.request.headers),
        "req_body": flow.request.get_text(strict=False)[:4096],
        "resp_body": flow.response.get_text(strict=False)[:4096],
    }
    with open(OUT, "a", encoding="utf-8") as f:
        f.write(json.dumps(rec, ensure_ascii=False) + "\n")
