/* 诊断用：确认 Java 桥、主线程调度、WebView 实例三者状态 */
import Java from 'frida-java-bridge';

Java.perform(function () {
  send({ stage: 'perform-ok', tid: Process.getCurrentThreadId() });

  var ran = false;
  try {
    Java.scheduleOnMainThread(function () {
      ran = true;
      send({ stage: 'main-thread-ran', tid: Process.getCurrentThreadId() });
    });
    send({ stage: 'scheduled' });
  } catch (e) {
    send({ stage: 'schedule-fail', err: String(e) });
  }

  setTimeout(function () {
    send({ stage: 'after-2s', ran: ran });
  }, 2000);

  var n = 0;
  var urls = [];
  try {
    Java.choose('android.webkit.WebView', {
      onMatch: function (v) {
        n++;
        try { urls.push(String(v.getUrl())); } catch (e) { urls.push('<err>'); }
      },
      onComplete: function () { send({ stage: 'webview', n: n, urls: urls.slice(0, 5) }); }
    });
  } catch (e) {
    send({ stage: 'choose-fail', err: String(e) });
  }

  // 谁在实际处理页面回调：看已加载的 WebViewClient / WebChromeClient 子类
  var clients = [];
  try {
    Java.choose('android.webkit.WebViewClient', {
      onMatch: function (o) { clients.push('client:' + o.class().getName()); },
      onComplete: function () {}
    });
    Java.choose('android.webkit.WebChromeClient', {
      onMatch: function (o) { clients.push('chrome:' + o.class().getName()); },
      onComplete: function () {}
    });
    send({ stage: 'clients', list: clients });
  } catch (e) {
    send({ stage: 'clients-fail', err: String(e) });
  }

  try {
    var AT = Java.use('android.app.ActivityThread');
    var app = AT.currentApplication();
    send({ stage: 'app', pkg: app.getPackageName() });
    var looper = Java.use('android.os.Looper').getMainLooper();
    send({ stage: 'looper', main: looper !== null });
  } catch (e) {
    send({ stage: 'app-fail', err: String(e) });
  }
});
