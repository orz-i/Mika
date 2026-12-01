"""风鸟接口直连客户端 — 不需要设备,不需要抓包。

鉴权只有 Bearer token(4.7.6 没有业务签名),所以拿住 token 就能取数。

用法:
    python tools/replay.py --token "$TOKEN" companies/search --keyword 阿里巴巴
    python tools/replay.py --token "$TOKEN" companies/basic-info/latest --id 91110000600037341L
    python tools/replay.py --token "$TOKEN" persons/search --keyword 马云

    # 匿名接口
    python tools/replay.py --basic guest guest/cfg/query

token 位置:设备上 /data/data/com.xinshucredit.riskbird/ 下的 WebView localStorage,
或登录后 H5 的 setUserSession 写入处。https 直连不校验证书链以外的额外 pin。
"""

import argparse
import json
import sys
import urllib.parse
import urllib.request

ENVS = {
    "prod": "https://api.m.riskbird.com/",
    "prod-proxy": "https://m2.riskbird.com/prod-qbb-api/",
    "test": "https://test.riskbird.com/test-qbb-api/",
    "dev": "https://dev.riskbird.com/riskbird-api-dev/",
}

BASIC = {
    "guest": "a3N1ZGk6a3N1ZGk=",      # ksudi:ksudi
    "guest-pc": "a3N1ZGlfcGM6a3N1ZGlfcGM=",  # ksudi_pc:ksudi_pc
}


def headers(args):
    h = {
        "app-version": "4.7.6",
        "app-versionCode": "47108",
        "app-env": args.env,
        "app-device": args.device,
        "app-uuid": args.uuid,
        "app-fromPlatform": "android",
        "mobile-brand": args.brand,
        "mobile-model": args.model,
        "content-type": "application/x-www-form-urlencoded",
        "user-agent": "okhttp/4.12.0",
    }
    if args.basic:
        h["authorization"] = "Basic " + BASIC[args.basic]
    else:
        h["authorization"] = "Bearer " + args.token
    return h


def main():
    p = argparse.ArgumentParser()
    p.add_argument("path", help="接口路径,如 companies/search")
    p.add_argument("--token", default="")
    p.add_argument("--basic", choices=list(BASIC), default=None)
    p.add_argument("--env", choices=list(ENVS), default="prod")
    p.add_argument("--device", default="ANDROID_ID")
    p.add_argument("--uuid", default="INSTALL_UUID")
    p.add_argument("--brand", default="OPPO")
    p.add_argument("--model", default="PLK110")
    p.add_argument("--get", nargs="+", action="extend", metavar="K=V", default=[])
    p.add_argument("--post", nargs="+", action="extend", metavar="K=V", default=[])
    p.add_argument("--raw", action="store_true", help="原样输出 body")
    args = p.parse_args()

    if not args.token and not args.basic:
        sys.exit("需要 --token 或 --basic")

    path = args.path if args.path.startswith("api/") else "api/v1/" + args.path.lstrip("/")
    url = ENVS[args.env] + path

    def pairs(items):
        return [tuple(kv.split("=", 1)) for kv in items]

    data = urllib.parse.urlencode(pairs(args.post)).encode() if args.post else None
    if args.get:
        url += ("&" if "?" in url else "?") + urllib.parse.urlencode(pairs(args.get))

    req = urllib.request.Request(url, data=data, headers=headers(args),
                                 method="POST" if data else "GET")
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            body = r.read().decode("utf-8", "replace")
            status = r.status
    except urllib.error.HTTPError as e:
        body = e.read().decode("utf-8", "replace")
        status = e.code

    print(f"# {status} {url}", file=sys.stderr)
    if args.raw:
        print(body)
        return
    try:
        print(json.dumps(json.loads(body), ensure_ascii=False, indent=2))
    except json.JSONDecodeError:
        print(body)


if __name__ == "__main__":
    main()
