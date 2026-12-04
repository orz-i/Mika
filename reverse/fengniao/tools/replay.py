#!/usr/bin/env python3
"""风鸟取数客户端 —— 只靠一个 token,不需要设备、不需要抓包。

下面是**真机实测**出来的契约(2026-12-02,4.7.6 / versionCode 47108),不是从响应头猜的:

1. `authorization` 是**裸 JWT**,没有 `Bearer ` 前缀。加了 Bearer 一律 401。
2. `app-device` 是固定字面量 `android`,不是设备 id;`app-fromplatform` 是 `riskbird`。
   (`app-uuid` 才是每次安装的 UUID。)
3. 企业搜索是 **POST + form**,参数是 `searchKey` / `pageNo` / `range` / `queryType=1`。
   之前试的 `keyword` / `pageNum` / `pageSize` 全部被忽略,返回空列表而不报错。
4. 详情是**订单制**:先 `GET query-orders/create-async?businessId=&name=&keyType=ent&queryType=1`
   拿 `orderNo`,再用 `GET companies/basic-info/latest?orderNo=&type=jbxxInfo` 取数。
   `businessId` 就是搜索结果里的 `entid`;`name` 必须和搜索结果**完全一致**。
5. 维度列表是 `POST companies/dimension/list/<dim>`,body `{"orderNo": ..., "pageSize": 10}`。

用法 / Usage:
    python replay.py --token-file token.txt search 腾讯
    python replay.py --token-file token.txt detail --business-id 757HLcSHedY \
        --name '腾讯云计算（北京）有限责任公司'
    python replay.py --token-file token.txt raw /api/v1/account/vip-status
"""

import argparse
import gzip
import json
import sys
import urllib.error
import urllib.parse
import urllib.request
import zlib


def decompress(raw, encoding):
    """按 content-encoding 解压。br 需要装 brotli,没装就原样返回。"""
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
    if enc == "br":
        try:
            import brotli
            return brotli.decompress(raw)
        except ImportError:
            return raw
    return raw

ENVS = {
    "prod": "https://api.m.riskbird.com/",
    "proxy": "https://m2.riskbird.com/prod-qbb-api/",
    "test": "https://test.riskbird.com/test-qbb-api/",
}

# 匿名位:Basic base64("ksudi:ksudi"),只对 guest/* 有效
BASIC = {"guest": "a3N1ZGk6a3N1ZGk=", "guest-pc": "a3N1ZGlfcGM6a3N1ZGlfcGM="}


class Client:
    def __init__(self, args):
        self.env = args.env
        self.base = ENVS[args.env]
        self.uuid = args.uuid
        self.token = args.token
        self.basic = args.basic
        self.brand = args.brand
        self.model = args.model
        self.verbose = args.verbose

    # ---- 传输 ----
    def headers(self, form=True):
        h = {
            "app-version": "4.7.6",
            "app-versioncode": "47108",
            "app-env": self.env,
            "app-device": "android",          # 字面量,不是设备号
            "app-uuid": self.uuid,
            "app-fromplatform": "riskbird",    # 不是 android
            "mobile-brand": self.brand,
            "mobile-model": self.model,
            "accept-encoding": "gzip, deflate",
            "user-agent": "okhttp/5.1.0",
        }
        if form:
            h["content-type"] = "application/x-www-form-urlencoded"
        if self.basic:
            h["authorization"] = "Basic " + BASIC[self.basic]
        else:
            h["authorization"] = self.token      # 裸 JWT,不加 Bearer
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
                if ctype == "application/json":
                    data = json.dumps(body, ensure_ascii=False).encode()
                else:
                    data = urllib.parse.urlencode(body).encode()
            else:
                data = body.encode()
            method = "POST"

        h = self.headers(form=(ctype != "application/json"))
        if ctype:
            h["content-type"] = ctype

        req = urllib.request.Request(url, data=data, headers=h, method=method)
        try:
            with urllib.request.urlopen(req, timeout=25) as r:
                raw = r.read()
                # 自己发了 accept-encoding,urllib 不会替我们解
                raw = decompress(raw, r.headers.get("content-encoding"))
                text, status = raw.decode("utf-8", "replace"), r.status
        except urllib.error.HTTPError as e:
            raw = decompress(e.read(), e.headers.get("content-encoding"))
            text, status = raw.decode("utf-8", "replace"), e.code
        except urllib.error.URLError as e:
            sys.exit(f"连不上 {url}: {e.reason}")

        if self.verbose:
            print(f"# {status} {method} {url}", file=sys.stderr)
            if data:
                print(f"# body: {data.decode('utf-8', 'replace')[:200]}", file=sys.stderr)
        try:
            return json.loads(text)
        except json.JSONDecodeError:
            return {"_raw": text, "_status": status}

    # ---- 业务 ----
    def search(self, keyword, page=1, size=10):
        """企业搜索。data 直接是数组,不是 {list: [...]}。"""
        return self.call(
            "companies/search",
            ctype="application/x-www-form-urlencoded",
            body={
                "idUser": "",
                "searchKey": keyword,
                "pageNo": str(page),
                "range": str(size),
                "queryType": "1",
                "selectConditionData": "",
            },
        )

    def create_order(self, business_id, name):
        """建查询订单,返回 (orderNo, 原始 json)。fuzzyId / position 可省。"""
        js = self.call(
            "query-orders/create-async",
            query={
                "businessId": business_id,
                "name": name,
                "keyType": "ent",
                "queryType": "1",
            },
        )
        data = js.get("data") or {}
        return data.get("orderNo"), js

    def detail(self, business_id, name, extract="jbxxInfo"):
        """建单 + 取详情。返回 (orderNo, 详情 json)。"""
        order_no, created = self.create_order(business_id, name)
        if not order_no:
            return None, created
        js = self.call(
            "companies/basic-info/latest",
            query={"orderNo": order_no, "type": extract},
        )
        return order_no, js

    def dimension(self, order_no, dim, page_size=10):
        """维度列表:shareHolderGs / companyExecutive / recentNews …"""
        return self.call(
            f"companies/dimension/list/{dim}",
            ctype="application/json",
            body={"orderNo": order_no, "pageSize": page_size},
        )


def dump(obj):
    print(json.dumps(obj, ensure_ascii=False, indent=2))


def main():
    p = argparse.ArgumentParser(
        description="风鸟取数客户端",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=__doc__,
    )
    p.add_argument("--token", default="")
    p.add_argument("--token-file", default="", help="从文件读 token")
    p.add_argument("--basic", choices=list(BASIC), default=None, help="匿名位")
    p.add_argument("--env", choices=list(ENVS), default="prod")
    p.add_argument("--uuid", default="fda89b8d-0a73-4f7c-846d-a5d39e4efcaa")
    p.add_argument("--brand", default="OnePlus")
    p.add_argument("--model", default="PLK110")
    p.add_argument("-v", "--verbose", action="store_true")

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
    d.add_argument("--type", default="jbxxInfo", help="维度,默认工商基本信息")

    m = sub.add_parser("dim", help="维度列表(需已有 orderNo)")
    m.add_argument("dim")
    m.add_argument("--order-no", required=True)
    m.add_argument("--size", type=int, default=10)

    r = sub.add_parser("raw", help="任意接口")
    r.add_argument("path")
    r.add_argument("--get", nargs="+", action="extend", default=[], metavar="K=V")
    r.add_argument("--post", nargs="+", action="extend", default=[], metavar="K=V")
    r.add_argument("--data", default="", help="原始 JSON body")
    r.add_argument("--method", default="", help="强制方法")

    args = p.parse_args()

    if args.token_file:
        try:
            args.token = open(args.token_file, encoding="utf-8").read().strip()
        except OSError as e:
            sys.exit(f"读不了 token 文件: {e}")
    if not args.token and not args.basic:
        sys.exit("需要 --token / --token-file / --basic")

    c = Client(args)

    if args.cmd == "search":
        js = c.search(args.keyword, args.page, args.range)
        rows = js.get("data") if isinstance(js.get("data"), list) else []
        if not rows:
            dump(js)
            return 0
        print(f"# {len(rows)} 条", file=sys.stderr)
        for i, it in enumerate(rows, 1):
            print(
                f"{i:2}. {it.get('entName')} | {it.get('entStatus')} | "
                f"{it.get('faren')} | {it.get('regConcat')} | entid={it.get('entid')}"
            )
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
        body = None
        ctype = None
        if args.data:
            body, ctype = args.data, "application/json"
        elif args.post:
            body = dict(tuple(kv.split("=", 1)) for kv in args.post)
        dump(c.call(args.path, method=args.method or "GET", query=query,
                    body=body, ctype=ctype))

    return 0


if __name__ == "__main__":
    sys.exit(main())
