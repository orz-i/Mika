/*
 * AAU-Frida agent v2 — 风鸟 WebView 抓包
 *
 * v1 的问题：
 *   1) Java.choose('android.webkit.WebView') 在 ART 上返回 0（堆扫描失效）
 *   2) 依赖 WebChromeClient.onConsoleMessage 回传，uni-app 子类 override 后收不到
 *
 * v2 的做法：
 *   - 用 ActivityThread.mActivities + decorView 递归找 WebView，不靠 choose
 *   - 页面只把请求 push 进 window.__FN_BUF__，由 frida 定时 evaluateJavascript
 *     调 __FN_DRAIN__() 拉回来（ValueCallback 拿返回值），不依赖 console
 *   - 同时 hook setWebViewClient，捕获后续新建的 WebView
 */
import Java from 'frida-java-bridge';

const TAG = 'FN_WEB';
const MAX_BODY = 8192;
const HOST_FILTER = /(riskbird\.com|xinshucredit)/i;
const DRAIN_MS = 1500;

let stopped = false;
let appDir = '/data/local/tmp';
let fout = null;

/* ---------------- 落盘 ---------------- */

function utf8Bytes(s) {
  const out = [];
  for (let i = 0; i < s.length; i++) {
    let c = s.charCodeAt(i);
    if (c < 0x80) out.push(c);
    else if (c < 0x800) out.push(0xc0 | (c >> 6), 0x80 | (c & 0x3f));
    else if (c >= 0xd800 && c <= 0xdbff) {
      const c2 = s.charCodeAt(++i);
      const cp = 0x10000 + ((c - 0xd800) << 10) + (c2 - 0xdc00);
      out.push(0xf0 | (cp >> 18), 0x80 | ((cp >> 12) & 0x3f), 0x80 | ((cp >> 6) & 0x3f), 0x80 | (cp & 0x3f));
    } else if (c >= 0xdc00 && c <= 0xdfff) out.push(0xef, 0xbf, 0xbd);
    else out.push(0xe0 | (c >> 12), 0x80 | ((c >> 6) & 0x3f), 0x80 | (c & 0x3f));
  }
  return out;
}

function writer() {
  if (fout !== null) return fout;
  try {
    fout = Java.use('java.io.FileOutputStream').$new(appDir + '/fengniao_web.jsonl', true);
  } catch (e) {
    fout = false;
  }
  return fout;
}

function emit(rec) {
  const line = JSON.stringify(rec);
  // 不能只靠 console.log：它在 timer 回调里不会转发到客户端。
  send({ __fn: line });
  try {
    const f = writer();
    if (f) {
      f.write(Java.array('byte', utf8Bytes(line + '\n')));
      f.flush();
    }
  } catch (e) { /* 落盘失败不影响上报 */ }
}

/* ---------------- 页面侧 JS ---------------- */

const PAGE_JS = `(function () {
  if (window.__FN_HOOKED__) return 'already';
  window.__FN_HOOKED__ = 1;
  var MAX = ${MAX_BODY};
  window.__FN_BUF__ = window.__FN_BUF__ || [];
  function clip(s) {
    if (s == null) return null;
    if (typeof s !== 'string') { try { s = JSON.stringify(s); } catch (e) { return null; } }
    return s.length > MAX ? s.slice(0, MAX) + '...[+' + (s.length - MAX) + ']' : s;
  }
  function push(rec) {
    rec.src = 'page';
    rec.t = Date.now();
    try { window.__FN_BUF__.push(rec); } catch (e) {}
    if (window.__FN_BUF__.length > 200) window.__FN_BUF__.splice(0, 100);
  }
  window.__FN_DRAIN__ = function () {
    var a = window.__FN_BUF__ || [];
    window.__FN_BUF__ = [];
    try { return JSON.stringify(a); } catch (e) { return '[]'; }
  };
  function hdrToObj(h) {
    var o = {};
    if (!h) return o;
    try {
      if (typeof h.forEach === 'function' && !Array.isArray(h)) h.forEach(function (v, k) { o[k] = v; });
      else if (Array.isArray(h)) { for (var i = 0; i < h.length; i++) o[h[i][0]] = h[i][1]; }
      else { for (var k in h) o[k] = h[k]; }
    } catch (e) {}
    return o;
  }

  var XO = XMLHttpRequest.prototype.open, XS = XMLHttpRequest.prototype.send, XH = XMLHttpRequest.prototype.setRequestHeader;
  XMLHttpRequest.prototype.open = function (m, u) {
    this.__fn = { method: (m || 'GET').toUpperCase(), url: String(u), headers: {}, t0: Date.now() };
    return XO.apply(this, arguments);
  };
  XMLHttpRequest.prototype.setRequestHeader = function (k, v) {
    if (this.__fn) this.__fn.headers[k] = v;
    return XH.apply(this, arguments);
  };
  XMLHttpRequest.prototype.send = function (body) {
    var self = this;
    if (self.__fn) {
      self.__fn.body = clip(body);
      self.addEventListener('loadend', function () {
        var rec = self.__fn;
        rec.status = self.status;
        rec.ms = Date.now() - rec.t0;
        rec.rt = self.responseType || 'text';
        try {
          if (!rec.rt || rec.rt === 'text') rec.response = clip(self.responseText);
          else if (rec.rt === 'json') rec.response = clip(self.response);
          else rec.response = '<' + rec.rt + '>';
        } catch (e) { rec.response = '<unreadable>'; }
        try {
          var raw = self.getAllResponseHeaders ? self.getAllResponseHeaders() : '';
          rec.respHeaders = raw.split(/\\r?\\n/).reduce(function (a, l) {
            var i = l.indexOf(':');
            if (i > 0) a[l.slice(0, i).trim()] = l.slice(i + 1).trim();
            return a;
          }, {});
        } catch (e) {}
        push(rec);
      });
    }
    return XS.apply(this, arguments);
  };

  if (window.fetch) {
    var OF = window.fetch;
    window.fetch = function (input, init) {
      var url = (typeof input === 'string') ? input : (input && input.url) || '';
      var method = ((init && init.method) || (input && input.method) || 'GET').toUpperCase();
      var headers = hdrToObj((init && init.headers) || (input && input.headers));
      var body = clip(init && init.body);
      var t0 = Date.now();
      return OF.apply(this, arguments).then(function (res) {
        var rec = { method: method, url: url, headers: headers, body: body, status: res.status, ms: Date.now() - t0 };
        try { rec.respHeaders = hdrToObj(res.headers); } catch (e) {}
        try {
          res.clone().text().then(function (t) { rec.response = clip(t); push(rec); }, function () { push(rec); });
        } catch (e) { push(rec); }
        return res;
      });
    };
  }

  return 'ok';
})();`;

/* ---------------- 注入与取数 ---------------- */

/* 逐层独立容错：Compose 的节点会抛各种方法异常，任何一层失败都不能中断整棵树 */
function collectFromView(v, out, depth) {
  if (v === null || depth > 40) return;

  let clsName = '';
  try { clsName = v.getClass().getName(); } catch (e) { return; }

  if (clsName.indexOf('WebView') >= 0) {
    try { out.push(Java.cast(v, Java.use('android.webkit.WebView'))); } catch (e) {}
  }

  let vg = null;
  let n = 0;
  try {
    vg = Java.cast(v, Java.use('android.view.ViewGroup'));
    n = vg.getChildCount();
  } catch (e) {
    return; // 叶子节点
  }

  for (let i = 0; i < n; i++) {
    let child = null;
    try { child = vg.getChildAt(i); } catch (e) { continue; }
    collectFromView(child, out, depth + 1);
  }
}

/* 兜底发现：只认「已 attach 且已加载页面」的 WebView。
 * 广告容器里 url=null 的实例绝不能碰 —— evaluateJavascript 会 SIGSEGV。
 * 页面加载需要时间，所以这里循环扫，直到拿到第一个安全实例。 */
let discoverHits = 0;
let lastDetail = '';

function discoverSafe() {
  if (stopped) return;
  Java.scheduleOnMainThread(function () {
    try {
      const list = Java.use('android.view.WindowManagerGlobal').getInstance().mViews.value;
      const n = list.size();
      let safe = 0;
      const detail = [];
      for (let i = 0; i < n; i++) {
        const found = [];
        collectFromView(list.get(i), found, 0);
        for (const v of found) {
          let att = false;
          let url = null;
          try { att = v.isAttachedToWindow(); } catch (e) {}
          try { url = v.getUrl(); } catch (e) {}
          detail.push((att ? 'A' : '-') + ':' + (url ? String(url).slice(0, 50) : 'null'));
          if (att && url) {
            safe++;
            track(v, 'discover');
          }
        }
      }
      const sig = n + '|' + detail.join(',');
      if (sig !== lastDetail) {
        lastDetail = sig;
        discoverHits = safe;
        emit({ kind: 'discover', roots: n, safe: safe, detail: detail.slice(0, 6) });
      }
    } catch (e) {
      emit({ kind: 'discover-fail', err: String(e) });
    }
  });
  setTimeout(discoverSafe, discoverHits > 0 ? 8000 : 2000);
}

let CallbackClass = null;
function callbackClass() {
  if (CallbackClass !== null) return CallbackClass;
  const VC = Java.use('android.webkit.ValueCallback');
  CallbackClass = Java.registerClass({
    name: 'com.aau.frida.DrainCb' + (Date.now() % 100000),
    implements: [VC],
    methods: {
      onReceiveValue: function (value) {
        if (!value) return;
        let arr;
        try { arr = JSON.parse(String(value)); } catch (e) { return; }
        if (!Array.isArray(arr)) {
          emit({ kind: 'probe', v: arr });
          return;
        }
        if (arr.length === 0 && drainProbes <= 4) emit({ kind: 'probe-empty', probed: drainProbes });
        for (const rec of arr) {
          if (!HOST_FILTER.test(rec.url || '')) continue;
          rec.kind = 'http';
          emit(rec);
        }
      }
    }
  });
  return CallbackClass;
}

function inject(view) {
  Java.scheduleOnMainThread(function () {
    try {
      view.evaluateJavascript(PAGE_JS, null);
    } catch (e) {
      emit({ kind: 'inject-failed', err: String(e) });
    }
  });
}

let drainProbes = 0;

function drain(view) {
  Java.scheduleOnMainThread(function () {
    try {
      const cb = callbackClass().$new();
      if (drainProbes < 4) {
        drainProbes++;
        view.evaluateJavascript(
          'JSON.stringify({hooked: window.__FN_HOOKED__ || 0, buf: (window.__FN_BUF__||[]).length, drain: typeof window.__FN_DRAIN__})',
          cb
        );
        return;
      }
      view.evaluateJavascript('window.__FN_DRAIN__ ? window.__FN_DRAIN__() : "[]"', cb);
    } catch (e) { /* WebView 已销毁就忽略 */ }
  });
}

/* 只跟踪被 loadUrl / setWebViewClient 触碰过的实例。
 * 不要去扫 WindowManagerGlobal 硬注入 —— Compose 广告容器里的 WebView
 * 可能已处于销毁态，evaluateJavascript 会直接 SIGSEGV（JS try 拦不住）。 */
const tracked = [];

function track(view, why) {
  const key = String(view);
  for (const t of tracked) if (t.key === key) return t;
  const rec = { key: key, view: view, why: why };
  tracked.push(rec);
  emit({ kind: 'webview-tracked', why: why });
  inject(view);
  return rec;
}

function pump() {
  if (stopped) return;
  for (const rec of tracked) drain(rec.view);
  setTimeout(pump, DRAIN_MS);
}

/* ---------------- 入口 ---------------- */

Java.perform(function () {
  try {
    appDir = Java.use('android.app.ActivityThread').currentApplication().getFilesDir().getAbsolutePath();
  } catch (e) {}
  emit({ kind: 'start', appDir: appDir, pid: Process.id, mode: 'discover+drain' });

  // 不再 hook loadUrl / setWebViewClient：
  // 在 ART 上回滚方法 hook 会让进程 SIGSEGV，抓包脚本不该带这个副作用。
  // WebView 的发现完全交给 discover 轮询。

  Java.scheduleOnMainThread(function () {
    try {
      Java.use('android.webkit.WebView').setWebContentsDebuggingEnabled(true);
      emit({ kind: 'cdp-enabled' });
    } catch (e) {
      emit({ kind: 'cdp-failed', err: String(e) });
    }
  });

  setTimeout(pump, DRAIN_MS);
  setTimeout(discoverSafe, 600);
});

/* 让 python 能在 detach 前把定时器停掉，避免回调打在已卸载的脚本上 */
rpc.exports = {
  stop: function () {
    stopped = true;
    return true;
  }
};
