/*
 * 风鸟 (com.xinshucredit.riskbird) 抓包插件 — WebView 层
 *
 * 为什么必须有这一份：
 *   traffic.js 挂的是 OkHttp。风鸟 4.7.6 只有原生壳的登录/分享/支付走 OkHttp，
 *   查企业、股东、风险全在 m2.riskbird.com/h5/ 的 WebView 里，走的是 APK 内嵌
 *   libwebviewchromium.so 的 Chromium 网络栈，OkHttp 那一层一个字节都看不到。
 *
 * 两条通路同时开：
 *   1) JS 注入：hook XMLHttpRequest / fetch，拿 method、完整 URL、请求头、请求体、
 *      状态码、响应体。uni-app 的 H5 版底层就是 XHR，够用。
 *   2) CDP：调 WebView.setWebContentsDebuggingEnabled(true)，之后可用
 *      chrome://inspect 或 tools/cdp_capture.py 走 DevTools 协议看 Network 面板。
 *
 * 用法：
 *   frida -U -f com.xinshucredit.riskbird -l tools/webview_capture.js --no-pause
 *   frida -H 127.0.0.1:27042 -n com.xinshucredit.riskbird -l tools/webview_capture.js
 *
 * 输出：
 *   logcat  tag=FN_WEB
 *   <app files>/fengniao_web.jsonl（无 root 也能 pull：adb shell run-as ... cat）
 */
'use strict';

const TAG = 'FN_WEB';
const MAX_BODY = 8192;
const HOST_FILTER = /(riskbird\.com|xinshucredit)/i;

/* ---------------- 落盘 ---------------- */

let fout = null;
let appDir = '/data/local/tmp';

function resolveAppDir() {
  try {
    const AT = Java.use('android.app.ActivityThread');
    const app = AT.currentApplication();
    return app.getFilesDir().getAbsolutePath();
  } catch (e) {
    return '/data/local/tmp';
  }
}

function writer() {
  if (fout !== null) return fout;
  try {
    const FOS = Java.use('java.io.FileOutputStream');
    fout = FOS.$new(appDir + '/fengniao_web.jsonl', true);
  } catch (e) {
    fout = false;
  }
  return fout;
}

function emit(rec) {
  const line = JSON.stringify(rec);
  console.log(TAG + ' ' + line.slice(0, 4000));
  try {
    const f = writer();
    if (f) {
      f.write(Java.array('byte', Array.from(Buffer.from(line + '\n', 'utf8'))));
      f.flush();
    }
  } catch (e) { /* 落盘失败不影响 logcat */ }
}

/* ---------------- 注入到页面的 JS ---------------- */

const PAGE_JS = `(function () {
  if (window.__FN_HOOKED__) return 'already';
  window.__FN_HOOKED__ = 1;
  var MAX = ${MAX_BODY};
  function clip(s) {
    if (s == null) return null;
    if (typeof s !== 'string') { try { s = JSON.stringify(s); } catch (e) { return null; } }
    return s.length > MAX ? s.slice(0, MAX) + '...[+' + (s.length - MAX) + ']' : s;
  }
  function post(rec) {
    rec.src = 'page';
    try { console.log('__FN__' + JSON.stringify(rec)); } catch (e) {}
  }
  function hdrToObj(h) {
    var o = {};
    if (!h) return o;
    try {
      if (typeof h.forEach === 'function' && !Array.isArray(h)) {
        h.forEach(function (v, k) { o[k] = v; });
      } else if (Array.isArray(h)) {
        for (var i = 0; i < h.length; i++) o[h[i][0]] = h[i][1];
      } else {
        for (var k in h) o[k] = h[k];
      }
    } catch (e) {}
    return o;
  }

  // ---- XMLHttpRequest ----
  var XO = XMLHttpRequest.prototype.open;
  var XS = XMLHttpRequest.prototype.send;
  var XH = XMLHttpRequest.prototype.setRequestHeader;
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
          else rec.response = '<' + rec.rt + ' ' + (self.response ? (self.response.byteLength || self.response.size || 0) : 0) + 'B>';
        } catch (e) { rec.response = '<unreadable>'; }
        try { rec.respHeaders = hdrToObj(self.getAllResponseHeaders ? self.getAllResponseHeaders().split(/\\r?\\n/).reduce(function (a, l) { var i = l.indexOf(':'); if (i > 0) a[l.slice(0, i).trim()] = l.slice(i + 1).trim(); return a; }, {}) : null); } catch (e) {}
        post(rec);
      });
    }
    return XS.apply(this, arguments);
  };

  // ---- fetch ----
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
          res.clone().text().then(function (t) { rec.response = clip(t); post(rec); }, function () { post(rec); });
        } catch (e) { post(rec); }
        return res;
      });
    };
  }

  // ---- uni.request 兜底（uni-app 若绕过 XHR 走 plus.net 时才有用）----
  try {
    if (window.uni && window.uni.request && !window.uni.__fnWrapped) {
      var OU = window.uni.request;
      window.uni.__fnWrapped = 1;
      window.uni.request = function (opt) {
        var t0 = Date.now();
        var rec = { method: ((opt && opt.method) || 'GET').toUpperCase(), url: (opt && opt.url) || '', headers: (opt && opt.header) || {}, body: clip(opt && opt.data) };
        var ok = opt && opt.success, fail = opt && opt.fail, done = opt && opt.complete;
        opt = Object.assign({}, opt, {
          success: function (r) { rec.status = r && r.statusCode; rec.response = clip(r && r.data); rec.ms = Date.now() - t0; post(rec); if (ok) ok(r); },
          fail: function (e) { rec.status = -1; rec.error = String(e && e.errMsg); rec.ms = Date.now() - t0; post(rec); if (fail) fail(e); },
          complete: function () { if (done) done(); }
        });
        return OU.call(this, opt);
      };
    }
  } catch (e) {}

  return 'ok';
})();`;

/* ---------------- Frida 侧 ---------------- */

function injectInto(view) {
  // evaluateJavascript 必须在有 Looper 的线程上调；attach 已加载的页面时尤其如此
  Java.scheduleOnMainThread(function () {
    try {
      view.evaluateJavascript(PAGE_JS, null);
    } catch (e) {
      emit({ kind: 'inject-failed', err: String(e) });
    }
  });
}

function handleConsole(msg, line, source) {
  if (!msg || msg.indexOf('__FN__') !== 0) return;
  try {
    const rec = JSON.parse(msg.slice(6));
    if (!HOST_FILTER.test(rec.url || '')) return;
    rec.kind = 'http';
    rec.source = source || '';
    emit(rec);
  } catch (e) { /* 非 JSON 忽略 */ }
}

Java.perform(function () {
  appDir = resolveAppDir();
  emit({ kind: 'start', appDir: appDir, pid: Process.id });

  // 1) 打开 DevTools 调试，CDP 那条路才有入口
  try {
    const WV = Java.use('android.webkit.WebView');
    Java.scheduleOnMainThread(function () {
      try { WV.setWebContentsDebuggingEnabled(true); emit({ kind: 'cdp-enabled' }); }
      catch (e) { emit({ kind: 'cdp-failed', err: String(e) }); }
    });

    // 2) 页面一加载完就注入；loadUrl 单独记一笔入口 URL
    WV.loadUrl.overload('java.lang.String').implementation = function (u) {
      emit({ kind: 'loadUrl', url: u });
      return this.loadUrl(u);
    };
    WV.loadUrl.overload('java.lang.String', 'java.util.Map').implementation = function (u, h) {
      emit({ kind: 'loadUrl', url: u, headers: h ? h.toString() : null });
      return this.loadUrl(u, h);
    };
    WV.evaluateJavascript.overload('java.lang.String', 'android.webkit.ValueCallback').implementation = function (js, cb) {
      if (js && js.indexOf('__FN_HOOKED__') < 0 && js.length > 40) {
        emit({ kind: 'eval-js', len: js.length, head: js.slice(0, 200) });
      }
      return this.evaluateJavascript(js, cb);
    };
  } catch (e) {
    emit({ kind: 'webview-hook-failed', err: String(e) });
  }

  // 3) onPageFinished 注入
  try {
    const WVC = Java.use('android.webkit.WebViewClient');
    WVC.onPageFinished.overload('android.webkit.WebView', 'java.lang.String').implementation = function (view, url) {
      emit({ kind: 'page-finished', url: url });
      injectInto(view);
      return this.onPageFinished(view, url);
    };
  } catch (e) {
    emit({ kind: 'client-hook-failed', err: String(e) });
  }

  // 4) 收页面回传
  try {
    const WCC = Java.use('android.webkit.WebChromeClient');
    WCC.onConsoleMessage.overload('java.lang.String', 'int', 'java.lang.String').implementation = function (m, l, s) {
      handleConsole(m, l, s);
      return this.onConsoleMessage(m, l, s);
    };
    WCC.onConsoleMessage.overload('android.webkit.ConsoleMessage').implementation = function (cm) {
      try {
        handleConsole(cm.message(), cm.lineNumber(), cm.sourceId());
      } catch (e) {}
      return this.onConsoleMessage(cm);
    };
  } catch (e) {
    emit({ kind: 'chrome-hook-failed', err: String(e) });
  }

  // 5) 子类重写了 WebViewClient 的情况：uni-app 常自定义 WebViewClient，
  //    上面那层 hook 只对直接实现生效，这里再扫一遍已加载的 WebView 实例补注入。
  try {
    const WV = Java.use('android.webkit.WebView');
    Java.choose('android.webkit.WebView', {
      onMatch: function (inst) { injectInto(inst); },
      onComplete: function () {}
    });
  } catch (e) {}
});
