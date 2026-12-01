#!/usr/bin/env python3
"""把上下行按 ssl_ptr 配对：出向 HEADERS 给路径，入向 HEADERS+DATA 给响应体。

产出「路径 → 状态 → 编码 → 明文长度」这张表，用来回答"风鸟的接口到底加没加密"。
"""
import gzip
import json
import os
import struct
import sys
from collections import defaultdict

HDR = 60
MAGIC = 0x45554141
PREFACE = b"PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"
FH = 9


def frames(path):
    blob = open(path, "rb").read()
    off, n = 0, len(blob)
    while off + HDR <= n:
        magic, pid, uid, direction, length = struct.unpack_from("<IIIII", blob, off)
        if magic != MAGIC:
            off += 1
            continue
        ssl_ptr = struct.unpack_from("<Q", blob, off + 20)[0]
        start = off + HDR
        end = start + length
        if end > n:
            break
        yield direction, ssl_ptr, blob[start:end]
        off = end


def strip_pad(payload, flags):
    if flags & 0x8 and payload:
        pad = payload[0]
        payload = payload[1:]
        if pad:
            payload = payload[:-pad]
    return payload


def read_frames(buf):
    off = 0
    while off + FH <= len(buf):
        ln = int.from_bytes(buf[off:off + 3], "big")
        ftype = buf[off + 3]
        flags = buf[off + 4]
        sid = int.from_bytes(buf[off + 5:off + 9], "big") & 0x7FFFFFFF
        payload = buf[off + FH:off + FH + ln]
        if len(payload) < ln:
            return
        off += FH + ln
        yield ftype, flags, sid, payload


def decode_side(buf, is_request):
    import hpack
    if is_request and buf[:len(PREFACE)] == PREFACE:
        buf = buf[len(PREFACE):]
    dec = hpack.Decoder()
    heads, bodies = {}, defaultdict(bytearray)
    for ftype, flags, sid, payload in read_frames(buf):
        if ftype == 0x04 and not flags & 0x1:
            for i in range(0, len(payload) - 5, 6):
                if int.from_bytes(payload[i:i + 2], "big") == 0x1:
                    dec.header_table_size = min(int.from_bytes(payload[i + 2:i + 6], "big"), 65536)
        elif ftype == 0x01:
            block = strip_pad(payload, flags)
            if flags & 0x20:
                block = block[5:]
            try:
                heads.setdefault(sid, {}).update(dict(dec.decode(block)))
            except Exception:  # noqa: BLE001
                pass
        elif ftype == 0x00:
            bodies[sid].extend(strip_pad(payload, flags))
        elif ftype == 0x03:
            bodies.setdefault(sid, bytearray())
    return heads, bodies


def main(path):
    out_buf = defaultdict(bytearray)
    in_buf = defaultdict(bytearray)
    order = []
    for direction, ssl_ptr, payload in frames(path):
        if direction == 1:
            out_buf[ssl_ptr].extend(payload)
        elif direction == 2:
            if ssl_ptr not in order:
                order.append(ssl_ptr)
            in_buf[ssl_ptr].extend(payload)

    rows = []
    for key in order:
        req, req_bodies = decode_side(bytes(out_buf.get(key, b"")), True)
        resp, resp_bodies = decode_side(bytes(in_buf[key]), False)
        for sid, hdrs in req.items():
            method = hdrs.get(":method", "?")
            scheme = hdrs.get(":scheme", "https")
            auth = hdrs.get(":authority", hdrs.get("host", "?"))
            p = hdrs.get(":path", "/")
            rh = resp.get(sid, {})
            body = bytes(resp_bodies.get(sid, b""))
            raw = None
            if body[:3] == b"\x1f\x8b\x08":
                try:
                    raw = gzip.decompress(body)
                except Exception:  # noqa: BLE001
                    raw = None
            elif body[:4] == b"\x28\xb5\x2f\xfd":
                raw = None
            elif body.startswith(b"{"):
                raw = body
            rows.append({
                "method": method,
                "url": f"{scheme}://{auth}{p}",
                "req_len": len(req_bodies.get(sid, b"")),
                "status": rh.get(":status", "-"),
                "enc": rh.get("content-encoding", ""),
                "ctype": rh.get("content-type", "")[:32],
                "wire": len(body),
                "plain": None if raw is None else len(raw),
                "json": None if raw is None else raw,
                "gzip": body if body[:3] == b"\x1f\x8b\x08" else None,
            })

    ok = [r for r in rows if r["status"] == "200"]
    print(f"请求 {len(rows)} 条，200 的 {len(ok)} 条")
    print(f"{'METHOD':<7}{'STATUS':<7}{'ENC':<7}{'WIRE':>8}{'PLAIN':>8}  URL")
    for r in sorted(rows, key=lambda x: (x["url"])):
        print(f"{r['method']:<7}{r['status']:<7}{r['enc'] or '-':<7}{r['wire']:>8}"
              f"{('-' if r['plain'] is None else r['plain']):>8}  {r['url'][:110]}")

    # 选一条无个人信息、结构完整的业务响应留作 fixture：优先 guest/cfg，其次最长的
    cand = [r for r in rows if r["gzip"] and r["json"]]
    cand.sort(key=lambda r: (0 if "guest/cfg" in r["url"] else 1, -len(r["json"] or b"")))
    if cand:
        r = cand[0]
        obj = json.loads(r["json"])
        print(f"\nfixture 候选: {r['method']} {r['url']}")
        print(f"  wire={r['wire']}B plain={len(r['json'])}B code={obj.get('code')} keys={list(obj)[:6]}")
        out_dir = os.path.dirname(os.path.abspath(path))
        open(os.path.join(out_dir, "fixture.gz"), "wb").write(r["gzip"])
        open(os.path.join(out_dir, "fixture.json"), "wb").write(r["json"])
        print(f"  已存 fixture.gz ({len(r['gzip'])}B) / fixture.json")


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "cap_resp.bin")
