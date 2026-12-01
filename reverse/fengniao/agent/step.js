/* 分步打点：定位 scheduleOnMainThread 与 WebView 调用到底哪一步死掉 */
import Java from 'frida-java-bridge';

function log(o) { send(o); }

Java.perform(function () {
  log({ s: '1-perform', tid: Process.getCurrentThreadId() });

  var WV = null;
  try {
    WV = Java.use('android.webkit.WebView');
    log({ s: '2-use-ok' });
  } catch (e) {
    log({ s: '2-use-fail', e: String(e) });
    return;
  }

  // A: 只调度一个空回调，验证调度通道本身
  try {
    Java.scheduleOnMainThread(function () {
      log({ s: '3A-main-empty', tid: Process.getCurrentThreadId() });
    });
    log({ s: '3A-scheduled' });
  } catch (e) {
    log({ s: '3A-fail', e: String(e) });
  }

  // B: 调度里用闭包持 WV 调静态方法
  try {
    Java.scheduleOnMainThread(function () {
      log({ s: '3B-main', tid: Process.getCurrentThreadId() });
      try {
        WV.setWebContentsDebuggingEnabled(true);
        log({ s: '3B-cdp-ok' });
      } catch (e) {
        log({ s: '3B-cdp-fail', e: String(e) });
      }
    });
    log({ s: '3B-scheduled' });
  } catch (e) {
    log({ s: '3B-fail', e: String(e) });
  }

  // C: 调度里重新 Java.use，不复用闭包
  try {
    Java.scheduleOnMainThread(function () {
      try {
        var WV2 = Java.use('android.webkit.WebView');
        WV2.setWebContentsDebuggingEnabled(true);
        log({ s: '3C-cdp-ok' });
      } catch (e) {
        log({ s: '3C-cdp-fail', e: String(e) });
      }
    });
    log({ s: '3C-scheduled' });
  } catch (e) {
    log({ s: '3C-fail', e: String(e) });
  }

  // D: 枚举 WebView 实例，并试着在调度里调 getUrl
  var views = [];
  try {
    Java.choose('android.webkit.WebView', {
      onMatch: function (v) { views.push(v); },
      onComplete: function () { log({ s: '4-views', n: views.length }); }
    });
  } catch (e) {
    log({ s: '4-choose-fail', e: String(e) });
  }

  if (views.length > 0) {
    Java.scheduleOnMainThread(function () {
      try {
        log({ s: '5-url', url: String(views[0].getUrl()) });
        log({ s: '5-title', t: String(views[0].getTitle()) });
      } catch (e) {
        log({ s: '5-fail', e: String(e) });
      }
    });
  }

  // E: 看 WebView 实例的实际类（判断是否被 uni-app 包了一层）
  if (views.length > 0) {
    try {
      log({ s: '6-class', cls: views[0].getClass().getName() });
      var p = views[0].getParent();
      log({ s: '6-parent', cls: p ? p.getClass().getName() : null });
    } catch (e) { log({ s: '6-fail', e: String(e) }); }
  }
});
