/* 打印 Activity 与 view 树真实结构，定位 WebView 挂在哪 */
import Java from 'frida-java-bridge';

function cls(o) { try { return o.getClass().getName(); } catch (e) { return '<err>'; } }

function walk(v, depth, out, maxDepth) {
  if (v === null || depth > maxDepth) return;
  try {
    const name = cls(v);
    out.push('  '.repeat(depth) + name);
    const vg = Java.cast(v, Java.use('android.view.ViewGroup'));
    const n = vg.getChildCount();
    for (let i = 0; i < n; i++) walk(vg.getChildAt(i), depth + 1, out, maxDepth);
  } catch (e) { /* 叶子节点 */ }
}

Java.perform(function () {
  try {
    const AT = Java.use('android.app.ActivityThread');
    const thread = AT.currentActivityThread();
    send({ s: 'thread', ok: thread !== null });

    const map = thread.mActivities.value;
    send({ s: 'map', cls: cls(map), size: map.size() });

    const it = map.values().iterator();
    let idx = 0;
    while (it.hasNext() && idx < 6) {
      const rec = it.next();
      idx++;
      let act = null;
      try { act = rec.activity.value; } catch (e) {
        send({ s: 'rec-no-activity', i: idx, err: String(e) });
        continue;
      }
      if (!act) { send({ s: 'rec-null', i: idx }); continue; }
      const lines = [];
      try {
        const decor = act.getWindow().getDecorView();
        walk(decor, 0, lines, 12);
      } catch (e) {
        lines.push('<decor-fail ' + String(e) + '>');
      }
      send({ s: 'activity', i: idx, cls: cls(act), views: lines.slice(0, 40) });
    }
  } catch (e) {
    send({ s: 'top-fail', err: String(e), stack: String(e.stack || '') });
  }
});
