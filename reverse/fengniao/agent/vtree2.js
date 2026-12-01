/* 从 WindowManagerGlobal.mViews 直接拿根 View，绕开 ActivityClientRecord */
import Java from 'frida-java-bridge';

function cls(o) { try { return o.getClass().getName(); } catch (e) { return '<err>'; } }

function walk(v, depth, out, maxDepth) {
  if (v === null || depth > maxDepth) return;
  try {
    out.push('  '.repeat(depth) + cls(v));
    const vg = Java.cast(v, Java.use('android.view.ViewGroup'));
    const n = vg.getChildCount();
    for (let i = 0; i < n; i++) walk(vg.getChildAt(i), depth + 1, out, maxDepth);
  } catch (e) {}
}

Java.perform(function () {
  try {
    const WMG = Java.use('android.view.WindowManagerGlobal');
    const inst = WMG.getInstance();
    const list = inst.mViews.value;
    send({ s: 'mViews', cls: cls(list), size: list.size() });
    const n = list.size();
    for (let i = 0; i < n; i++) {
      const root = list.get(i);
      const lines = [];
      walk(root, 0, lines, 14);
      send({ s: 'root', i: i, cls: cls(root), views: lines.slice(0, 45) });
    }
  } catch (e) {
    send({ s: 'fail', err: String(e) });
  }

  // 备选：ActivityThread 里按字段逐个试
  try {
    const AT = Java.use('android.app.ActivityThread');
    const thread = AT.currentActivityThread();
    const map = thread.mActivities.value;
    const it = map.values().iterator();
    while (it.hasNext()) {
      const rec = it.next();
      const fields = Object.keys(rec);
      send({ s: 'rec-fields', fields: fields.slice(0, 20) });
      break;
    }
  } catch (e) {
    send({ s: 'fields-fail', err: String(e) });
  }
});
