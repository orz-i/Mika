/*
 * 风鸟 (com.xinshucredit.riskbird) 抓包插件 — OkHttp 层
 *
 * 为什么不走 mitmproxy：
 *   4.7.6 的 network_security_config 里没有 <pin-set>，装系统 CA 就能解密；
 *   但它完全不读 http_proxy（系统代理设了也没流量），所以要么透明代理要么在进程内截。
 *   进程内截的好处是：TLS 之前的明文、签名后的 header、以及 OkHttp 自己的重试/缓存全都能看到。
 *
 * 用法：
 *   frida -U -f com.xinshucredit.riskbird -l traffic.js --no-pause
 *   frida -H 127.0.0.1:27042 -n com.xinshucredit.riskbird -l traffic.js
 *
 * 输出：
 *   logcat  tag=FN_TRAFFIC
 *   /data/local/tmp/fengniao_traffic.jsonl
 */
'use strict';

const TAG = 'FN_TRAFFIC';
const OUT = '/data/local/tmp/fengniao_traffic.jsonl';
const MAX_BODY = 4096;
const HOST_FILTER = /(riskbird\.com|xinshucredit|msa-alliance)/i;

let fout = null;
function writer() {
  if (fout !== null) return fout;
  try {
    const FOS = Java.use('java.io.FileOutputStream');
    fout = FOS.$new(OUT, true);
  } catch (e) {
    fout = false;
  }
  return fout;
}

function emit(rec) {
  const line = JSON.stringify(rec);
  console.log(line.slice(0, 4000));
  try {
    const f = writer();
    if (f) {
      f.write(Java.array('byte', Array.from(new java.lang.String(line + '\n').getBytes('UTF-8'))));
      f.flush();
    }
  } catch (e) { /* 落盘失败不影响抓包 */ }
}

function hdrs(obj) {
  const out = {};
  try {
    const hv = obj.headers().toMultimap();
    const it = hv.entrySet().iterator();
    while (it.hasNext()) {
      const e = it.next();
      out[String(e.getKey())] = String(e.getValue());
    }
  } catch (e) { }
  return out;
}

function bodyOf(req) {
  try {
    const b = req.body();
    if (b === null) return null;
    const Buffer = Java.use('okio.Buffer');
    const buf = Buffer.$new();
    b.writeTo(buf);
    const s = buf.readUtf8();
    return s.length > MAX_BODY ? s.slice(0, MAX_BODY) + '…(' + s.length + ')' : s;
  } catch (e) {
    try { return String(req.body()); } catch (e2) { return null; }
  }
}

function respBody(resp) {
  try {
    const peek = resp.peekBody(MAX_BODY);
    return peek.string();
  } catch (e) { return null; }
}

Java.perform(function () {
  console.log('[' + TAG + '] attached, pid=' + Process.id);

  // ---- 1. 请求出口：RealInterceptorChain.proceed(Request) ----
  try {
    const Chain = Java.use('okhttp3.internal.http.RealInterceptorChain');
    const proceed = Chain.proceed.overload('okhttp3.Request');
    proceed.implementation = function (req) {
      let url = '';
      try { url = String(req.url().toString()); } catch (e) { }
      if (HOST_FILTER.test(url)) {
        emit({
          t: Date.now(), dir: 'req', m: String(req.method()), url: url,
          h: hdrs(req), body: bodyOf(req)
        });
      }
      return proceed.call(this, req);
    };
  } catch (e) { console.log('[' + TAG + '] no RealInterceptorChain: ' + e); }

  // ---- 2. 响应回程：hook Response 构造太重，改 hook Call.execute 的返回值包装 ----
  try {
    const RealCall = Java.use('okhttp3.internal.connection.RealCall');
    RealCall.getResponseWithInterceptorChain.overload().implementation = function () {
      const resp = this.getResponseWithInterceptorChain();
      try {
        const req = resp.request();
        const url = String(req.url().toString());
        if (HOST_FILTER.test(url)) {
          emit({
            t: Date.now(), dir: 'resp', m: String(req.method()), url: url,
            code: resp.code(), h: hdrs(resp), body: respBody(resp)
          });
        }
      } catch (e) { }
      return resp;
    };
  } catch (e) { console.log('[' + TAG + '] no RealCall: ' + e); }

  // ---- 3. 会话凭证：Authorization / token 写入点 ----
  try {
    const Session = Java.use('com.xinshucredit.riskbird.core.network.auth.DefaultSessionManager');
    const names = Session.class.getDeclaredMethods();
    console.log('[' + TAG + '] DefaultSessionManager methods=' + names.length);
  } catch (e) { }

  // ---- 4. 设备指纹/签名：AppRequestMetadataInterceptor 的入参 ----
  try {
    const M = Java.use('com.xinshucredit.riskbird.core.network.http.AppRequestMetadataInterceptor');
    const ms = M.class.getDeclaredMethods();
    ms.forEach(function (m) {
      console.log('[' + TAG + '] meta: ' + m.getName() + m.getParameterTypes().length);
    });
  } catch (e) { console.log('[' + TAG + '] meta class: ' + e); }
});
