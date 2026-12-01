#!/usr/bin/env python3
"""从 AAUE 帧里把**下行**（direction=2）的 h2 响应解出来，取真实 gzip 响应体。

只做一件事：证明 responseCodecs 说的那层 gzip 确实存在于真响应上，
并且解出来的 JSON 是什么形状。
"""
import gzip
import json
import struct
import sys
from collections import defaultdict

HDR = 60
MAGIC = 0x45554141
DIR_INBOUND = 2
FRAME_HDR = 9


def frames(path):
    with open(path, "rb") as f:
        blob = f.read()
    off = 0
    n = len(blob)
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


def parse_h2(stream, sink, conn_key):
    """解一个连接的下行字节流，把 (stream_id, headers, body) 交给 sink。"""
    try:
        import hpack
    except ImportError:
        sys.exit("需要 python-hpack: python -m pip install hpack")

    dec = hpack.Decoder()
    buf = stream
    off = 0
    heads = {}
    bodies = defaultdict(bytearray)
    done = set()
    while off + FRAME_HDR <= len(buf):
        ln = int.from_bytes(buf[off:off + 3], "big")
        ftype = buf[off + 3]
        flags = buf[off + 4]
        sid = int.from_bytes(buf[off + 5:off + 9], "big") & 0x7FFFFFFF
        payload = buf[off + FRAME_HDR:off + FRAME_HDR + ln]
        if len(payload) < ln:
            break
        off += FRAME_HDR + ln
        if ftype == 0x04:  # SETTINGS
            if flags & 0x1 == 0 and len(payload) >= 6:
                for i in range(0, len(payload) - 5, 6):
                    ident = int.from_bytes(payload[i:i + 2], "big")
                    val = int.from_bytes(payload[i + 2:i + 6], "big")
                    if ident == 0x1:
                        dec.header_table_size = min(val, 65536)
        elif ftype == 0x01:  # HEADERS
            block = payload
            pad = 0
            if flags & 0x8:
                pad = block[0]
                block = block[1:]
            if flags & 0x20:
                block = block[5:]
            if pad:
                block = block[:-pad]
            try:
                heads[sid] = dict(dec.decode(block))
            except Exception as e:  # noqa: BLE001
                heads[sid] = {"_error": str(e)}
        elif ftype == 0x00:  # DATA
            body = payload
            if flags & 0x8 and body:
                pad = body[0]
                body = body[1:]
                if pad:
                    body = body[:-pad]
            bodies[sid].extend(body)
            if flags & 0x1:
                done.add(sid)
        elif ftype == 0x03:  # RST_STREAM
            done.add(sid)

    for sid, hdrs in heads.items():
        if sid == 0:
            continue
        body = bytes(bodies.get(sid, b""))
        sink(conn_key, sid, hdrs, body, sid in done)


def main(path):
    inbound = defaultdict(bytearray)
    order = []
    counts = defaultdict(int)
    for direction, ssl_ptr, payload in frames(path):
        counts[direction] += 1
        if direction != DIR_INBOUND:
            continue
        key = ssl_ptr
        if key not in inbound:
            order.append(key)
        inbound[key].extend(payload)

    print(f"方向分布: {dict(sorted(counts.items()))}")
    print(f"下行连接数: {len(order)}  下行字节: {sum(len(v) for v in inbound.values())}")

    found = []

    def sink(conn_key, sid, hdrs, body, finished):
        enc = hdrs.get("content-encoding", "")
        ctype = hdrs.get("content-type", "")
        status = hdrs.get(":status", "?")
        if status != "200" or not body:
            return
        found.append({
            "conn": conn_key, "sid": sid, "status": status,
            "content_encoding": enc, "content_type": ctype,
            "len": len(body), "body": body,
            "gzip": body[:3] == b"\x1f\x8b\x08",
        })

    for key in order:
        parse_h2(bytes(inbound[key]), sink, key)

    print(f"解出响应: {len(found)} 条")
    gz = [f for f in found if f["gzip"]]
    print(f"其中 gzip 魔数: {len(gz)} 条")
    for f in gz[:8]:
        try:
            raw = gzip.decompress(f["body"])
        except Exception as e:  # noqa: BLE001
            print(f"  sid={f['sid']} {f['len']}B 解压失败: {e}")
            continue
        head = raw[:120].decode("utf-8", "replace").replace("\n", " ")
        print(f"  sid={f['sid']:>3} {f['len']:>7}B → {len(raw):>7}B  {f['content_type'][:30]:<30} {head}")
        f["decoded"] = raw

    # 挑一条"形状像业务响应"的留下：code 字段 + data
    best = None
    for f in gz:
        raw = f.get("decoded")
        if not raw:
            continue
        try:
            obj = json.loads(raw)
        except Exception:  # noqa: BLE001
            continue
        if not isinstance(obj, dict) or "code" not in obj:
            continue
        score = len(raw)
        if best is None or score > best[1]:
            best = (f, score, obj)
    if best:
        f, _, obj = best
        print("\n选中的响应:")
        print(f"  sid={f['sid']} code={obj.get('code')} keys={list(obj)[:8]}")
        with open("picked.json", "w", encoding="utf-8") as out:
            out.write(json.dumps(obj, ensure_ascii=False, indent=2)[:4000])
        with open("picked.gz", "wb") as out:
            out.write(f["body"])
        print(f"  原始 gzip {len(f['body'])}B 已存 picked.gz；解出 JSON 见 picked.json")


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "cap_resp.bin")
