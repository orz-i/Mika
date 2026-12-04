# SPDX-License-Identifier: Apache-2.0
# Copyright (c) 2026 Mika authors
"""取风鸟企业数据 —— 只靠一个 token,不需要设备、不需要抓包。

契约来自真机实测(风鸟 4.7.6 / versionCode 47108,2026-12-02),不是猜的:

- `authorization` 是**裸 JWT**,没有 `Bearer ` 前缀(加了就 401)。
- `app-device` 是字面量 `android`;`app-fromplatform` 是 `riskbird`。
- 企业搜索是 **POST + form**:`searchKey` / `pageNo` / `range` / `queryType=1`。
  `data` 直接是数组。
- 详情是**订单制**:先建单拿 `orderNo`,再按 `orderNo` 取数。
  `businessId` 等于搜索结果里的 `entid`,`name` 必须与搜索结果完全一致。
- 成功码是 `20000`。

用法 / Usage:
    fengniao.py --token-file t.txt search 腾讯
    fengniao.py --token-file t.txt detail --business-id 757HLcSHedY \
        --name '腾讯云计算（北京）有限责任公司'
    fengniao.py --token-file t.txt dim shareHolderGs --order-no APP2026...
    fengniao.py --basic guest raw /api/v1/guest/cfg/query --get cfgName=system.login
"""

import argparse
import gzip
import json
import sys
import urllib.error
import urllib.parse
import urllib.request
import zlib

ENVS = {
    "prod": "https://api.m.riskbird.com/",
    "proxy": "https://m2.riskbird.com/prod-qbb-api/",
    "test": "https://test.riskbird.com/test-qbb-api/",
}
BASIC = {"guest": "a3N1ZGk6a3N1ZGk=", "guest-pc": "a3N1ZGlfcGM6a3N1ZGlfcGM="}


def decompress(raw, encoding):
    enc = (encoding or "").lower().strip()
    if not enc or enc == "identity":
        return raw
    if enc == "gzip" or raw[:3] == b"\x1f\x8b\x08":
        return gzip.decompress(raw)
    if enc in ("deflate", "zlib"):
        try:
            return zlib.decompress(raw)
        except zlib.error:
            return zlib.decompress(raw, -zlib.MAX_WBITS)
    return raw


class Client:
    def __init__(self, args):
        self.base = ENVS[args.env]
        self.env = args.env
        self.uuid = args.uuid
        self.token = args.token
        self.basic = args.basic
        self.brand = args.brand
        self.model = args.model

    def headers(self, ctype=None):
        h = {
            "app-version": "4.7.6",
            "app-versioncode": "47108",
            "app-env": self.env,
            "app-device": "android",
            "app-uuid": self.uuid,
            "app-fromplatform": "riskbird",
            "mobile-brand": self.brand,
            "mobile-model": self.model,
            "accept-encoding": "gzip, deflate",
            "content-type": ctype or "application/x-www-form-urlencoded",
            "user-agent": "okhttp/5.1.0",
        }
        h["authorization"] = ("Basic " + BASIC[self.basic]) if self.basic else self.token
        return h

    def call(self, path, method="GET", query=None, body=None, ctype=None):
        path = path.lstrip("/")
        if not path.startswith("api/"):
            path = "api/v1/" + path
        url = self.base + path
        if query:
            url += ("&" if "?" in url else "?") + urllib.parse.urlencode(query)

        data = None
        if body is not None:
            if isinstance(body, dict):
                data = (json.dumps(body, ensure_ascii=False).encode()
                        if ctype == "application/json" else urllib.parse.urlencode(body).encode())
            else:
                data = body.encode()
            method = "POST"

        req = urllib.request.Request(url, data=data, headers=self.headers(ctype),
                                    method=method)
        try:
            with urllib.request.urlopen(req, timeout=25) as r:
                raw = decompress(r.read(), r.headers.get("content-encoding"))
                text, status = raw.decode("utf-8", "replace"), r.status
        except urllib.error.HTTPError as e:
            raw = decompress(e.read(), e.headers.get("content-encoding"))
            text, status = raw.decode("utf-8", "replace"), e.code
        except urllib.error.URLError as e:
            sys.exit(f"连不上 {url}: {e.reason}")

        try:
            js = json.loads(text)
        except json.JSONDecodeError:
            js = {"_raw": text}
        if status >= 400:
            js["_status"] = status
        return js

    def search(self, keyword, page=1, size=10):
        return self.call("companies/search", ctype="application/x-www-form-urlencoded",
                         body={"idUser": "", "searchKey": keyword, "pageNo": str(page),
                               "range": str(size), "queryType": "1",
                               "selectConditionData": ""})

    def create_order(self, business_id, name):
        js = self.call("query-orders/create-async",
                       query={"businessId": business_id, "name": name,
                              "keyType": "ent", "queryType": "1"})
        return (js.get("data") or {}).get("orderNo"), js

    def detail(self, business_id, name, extract="jbxxInfo"):
        order_no, created = self.create_order(business_id, name)
        if not order_no:
            return None, created
        return order_no, self.call("companies/basic-info/latest",
                                   query={"orderNo": order_no, "type": extract})

    def dimension(self, order_no, dim, size=10):
        return self.call(f"companies/dimension/list/{dim}",
                         ctype="application/json",
                         body={"orderNo": order_no, "pageSize": size})


def dump(obj):
    print(json.dumps(obj, ensure_ascii=False, indent=2))


def main():
    p = argparse.ArgumentParser(description="取风鸟企业数据")
    p.add_argument("--token", default="")
    p.add_argument("--token-file", default="")
    p.add_argument("--basic", choices=list(BASIC), default=None, help="匿名位")
    p.add_argument("--env", choices=list(ENVS), default="prod")
    p.add_argument("--uuid", default="fda89b8d-0a73-4f7c-846d-a5d39e4efcaa")
    p.add_argument("--brand", default="OnePlus")
    p.add_argument("--model", default="PLK110")

    sub = p.add_subparsers(dest="cmd", required=True)

    s = sub.add_parser("search", help="企业搜索")
    s.add_argument("keyword")
    s.add_argument("--page", type=int, default=1)
    s.add_argument("--range", type=int, default=10)

    o = sub.add_parser("order", help="只建查询订单")
    o.add_argument("--business-id", required=True)
    o.add_argument("--name", required=True)

    d = sub.add_parser("detail", help="建单 + 取详情")
    d.add_argument("--business-id", required=True)
    d.add_argument("--name", required=True)
    d.add_argument("--type", default="jbxxInfo")

    m = sub.add_parser("dim", help="维度列表(需已有 orderNo)")
    m.add_argument("dim")
    m.add_argument("--order-no", required=True)
    m.add_argument("--size", type=int, default=10)

    r = sub.add_parser("raw", help="任意接口")
    r.add_argument("path")
    r.add_argument("--get", nargs="+", action="extend", default=[], metavar="K=V")
    r.add_argument("--post", nargs="+", action="extend", default=[], metavar="K=V")
    r.add_argument("--data", default="", help="原始 JSON body")

    args = p.parse_args()

    if args.token_file:
        try:
            args.token = open(args.token_file, encoding="utf-8").read().strip()
        except OSError as e:
            sys.exit(f"读不了 token 文件: {e}")
    if not args.token and not args.basic:
        sys.exit("缺少 --token / --token-file / --basic")

    c = Client(args)

    if args.cmd == "search":
        js = c.search(args.keyword, args.page, args.range)
        rows = js.get("data") if isinstance(js.get("data"), list) else []
        if not rows:
            dump(js)
        else:
            print(f"# {len(rows)} 条", file=sys.stderr)
            for i, it in enumerate(rows, 1):
                print(f"{i:2}. {it.get('entName')} | {it.get('entStatus')} | "
                      f"{it.get('faren')} | {it.get('regConcat')} | entid={it.get('entid')}")
            dump(rows)
    elif args.cmd == "order":
        no, js = c.create_order(args.business_id, args.name)
        print(f"# orderNo={no}", file=sys.stderr)
        dump(js)
    elif args.cmd == "detail":
        no, js = c.detail(args.business_id, args.name, args.type)
        print(f"# orderNo={no}", file=sys.stderr)
        dump(js)
    elif args.cmd == "dim":
        dump(c.dimension(args.order_no, args.dim, args.size))
    else:
        query = [tuple(kv.split("=", 1)) for kv in args.get]
        body = ctype = None
        if args.data:
            body, ctype = args.data, "application/json"
        elif args.post:
            body = dict(tuple(kv.split("=", 1)) for kv in args.post)
        dump(c.call(args.path, query=query, body=body, ctype=ctype))

    return 0


if __name__ == "__main__":
    sys.exit(main())
