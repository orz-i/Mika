# SPDX-License-Identifier: Apache-2.0
# Copyright (c) 2026 Mika authors
"""Get company data from Fengniao over its HTTP API.

Usage:
    fengniao.py --help
    fengniao.py --token XXX companies/search --get keyword=阿里巴巴 pageNum=1
    fengniao.py --token XXX companies/dimension/list/ shareholders --get companyId=xxx
    fengniao.py --basic guest guest/cfg/query --get cfgName=system.login

token 从设备上取:root 读 WebView localStorage,或抓一次带 Authorization 的请求。
"""

import argparse
import json
import sys
import urllib.error
import urllib.parse
import urllib.request

ENVS = {
    "prod": "https://api.m.riskbird.com/",
    "proxy": "https://m2.riskbird.com/prod-qbb-api/",
    "test": "https://test.riskbird.com/test-qbb-api/",
}
BASIC = {"guest": "a3N1ZGk6a3N1ZGk=", "guest-pc": "a3N1ZGlfcGM6a3N1ZGlfcGM="}


def main():
    p = argparse.ArgumentParser(description="风鸟接口取数")
    p.add_argument("path", nargs="?", help="接口路径,如 companies/search(默认补 api/v1/ 前缀)")
    p.add_argument("--token", default="")
    p.add_argument("--token-file", default="", help="从文件读 token")
    p.add_argument("--basic", choices=list(BASIC), default=None, help="匿名位")
    p.add_argument("--env", choices=list(ENVS), default="prod")
    p.add_argument("--device", default="ANDROID_ID")
    p.add_argument("--uuid", default="INSTALL_UUID")
    p.add_argument("--brand", default="OPPO")
    p.add_argument("--model", default="PLK110")
    p.add_argument("--get", nargs="+", action="extend", default=[], metavar="K=V")
    p.add_argument("--post", nargs="+", action="extend", default=[], metavar="K=V")
    p.add_argument("--data", default="", help="原始 JSON body")
    p.add_argument("--raw", action="store_true")
    args = p.parse_args()

    if not args.path:
        p.print_help()
        return 2

    token = args.token
    if args.token_file:
        try:
            token = open(args.token_file, encoding="utf-8").read().strip()
        except OSError as e:
            sys.exit(f"读不了 token 文件: {e}")
    if not token and not args.basic:
        sys.exit("缺少 --token / --token-file / --basic")

    def pairs(items):
        out = []
        for kv in items:
            if "=" not in kv:
                sys.exit(f"参数要写成 K=V: {kv}")
            k, v = kv.split("=", 1)
            out.append((k, v))
        return out

    path = args.path if args.path.startswith("api/") else "api/v1/" + args.path.lstrip("/")
    url = ENVS[args.env] + path
    if args.get:
        url += ("&" if "?" in url else "?") + urllib.parse.urlencode(pairs(args.get))

    if args.data:
        body = args.data.encode()
        ctype = "application/json"
    elif args.post:
        body = urllib.parse.urlencode(pairs(args.post)).encode()
        ctype = "application/x-www-form-urlencoded"
    else:
        body, ctype = None, "application/x-www-form-urlencoded"

    headers = {
        "authorization": "Basic " + BASIC[args.basic] if args.basic else "Bearer " + token,
        "app-version": "4.7.6",
        "app-versionCode": "47108",
        "app-env": args.env,
        "app-device": args.device,
        "app-uuid": args.uuid,
        "app-fromPlatform": "android",
        "mobile-brand": args.brand,
        "mobile-model": args.model,
        "content-type": ctype,
        "user-agent": "okhttp/4.12.0",
    }

    req = urllib.request.Request(url, data=body, headers=headers,
                                 method="POST" if body else "GET")
    try:
        with urllib.request.urlopen(req, timeout=25) as r:
            text, status = r.read().decode("utf-8", "replace"), r.status
    except urllib.error.HTTPError as e:
        text, status = e.read().decode("utf-8", "replace"), e.code
    except urllib.error.URLError as e:
        sys.exit(f"连不上 {url}: {e.reason}")

    if args.raw:
        print(text)
    else:
        try:
            print(json.dumps(json.loads(text), ensure_ascii=False, indent=2))
        except json.JSONDecodeError:
            print(text)

    if status >= 400:
        print(f"HTTP {status}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
