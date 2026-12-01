import Java from 'frida-java-bridge';

function collect(v, out, d) {
  if (v === null || d > 40) return;
  let n = '';
  try { n = v.getClass().getName(); } catch (e) { return; }
  if (n.indexOf('WebView') >= 0) { try { out.push(Java.cast(v, Java.use('android.webkit.WebView'))); } catch (e) {} }
  let vg = null, c = 0;
  try { vg = Java.cast(v, Java.use('android.view.ViewGroup')); c = vg.getChildCount(); } catch (e) { return; }
  for (let i = 0; i < c; i++) { let ch = null; try { ch = vg.getChildAt(i); } catch (e) { continue; } collect(ch, out, d + 1); }
}

Java.perform(function () {
  Java.scheduleOnMainThread(function () {
    const list = Java.use('android.view.WindowManagerGlobal').getInstance().mViews.value;
    const found = [];
    for (let i = 0; i < list.size(); i++) collect(list.get(i), found, 0);
    send({ s: 'found', n: found.length });
    if (found.length === 0) return;
    const v = found[0];
    try { send({ s: 'before', title: String(v.getTitle()), url: String(v.getUrl()).slice(0, 60) }); } catch (e) { send({ s: 'read-fail', e: String(e) }); }
    try {
      v.evaluateJavascript("document.title='FNPROBE_' + (window.__FN_HOOKED__ || 'raw')", null);
      send({ s: 'eval-sent' });
    } catch (e) { send({ s: 'eval-fail', e: String(e) }); }
    setTimeout(function () {
      Java.scheduleOnMainThread(function () {
        try { send({ s: 'after', title: String(v.getTitle()) }); } catch (e) { send({ s: 'after-fail', e: String(e) }); }
      });
    }, 1200);
  });
});
