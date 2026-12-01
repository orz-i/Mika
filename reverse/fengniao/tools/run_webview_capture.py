#!/usr/bin/env python3
"""把风鸟的 WebView 请求打到 stdout —— AAU-Frida（zygisk gadget）版。

frida 17 的 Java bridge 不随运行时下发，脚本必须先用 frida-compile 打包：
    cd agent && npx frida-compile index.js -o ../tools/webview_capture.bundle.js

用法：
    python tools/run_webview_capture.py             # attach 现有进程，跑 40 秒
    python tools/run_webview_capture.py 90          # 跑 90 秒
    python tools/run_webview_capture.py --launch    # 先重启 App，首屏也能抓到
    python tools/run_webview_capture.py --server    # 走 frida-server（无 Java 桥，仅自检用）

前提：zygisk_gadget 模块已装且 App 已由 gadget 注入（监听 127.0.0.1:27042）。
"""
import json
import os
import subprocess
import sys
import time

import frida

PKG = 'com.xinshucredit.riskbird'
HERE = os.path.dirname(os.path.abspath(__file__))
BUNDLE = os.path.join(HERE, 'webview_capture.bundle.js')
LEGACY = os.path.join(HERE, 'webview_capture.js')
GADGET_ADDR = '127.0.0.1:27042'


def sh(*args, timeout=30):
    return subprocess.run(args, capture_output=True, text=True, timeout=timeout).stdout.strip()


def parse_args(argv):
    duration, launch, use_server = 40, False, False
    for a in argv:
        if a == '--launch':
            launch = True
        elif a == '--server':
            use_server = True
        elif a.isdigit():
            duration = int(a)
    return duration, launch, use_server


def connect_gadget():
    """gadget 只在设备本地监听，必须借 adb forward。"""
    sh('adb', 'forward', 'tcp:27042', 'tcp:27042')
    dev = frida.get_device_manager().add_remote_device(GADGET_ADDR)
    procs = dev.enumerate_processes()
    if not procs:
        raise RuntimeError('gadget 没有监听 —— 检查 zygisk_gadget 模块与 config 里的包名')
    return dev, procs[0]


def main():
    duration, launch, use_server = parse_args(sys.argv[1:])

    if use_server:
        dev = frida.get_usb_device(timeout=5)
        pid = dev.get_process(PKG).pid
        src_path = LEGACY
        print(f'server : pid={pid}（无 Java 桥，脚本会报 Java is not defined）', flush=True)
    else:
        if not os.path.exists(BUNDLE):
            sys.exit('缺少 bundle，先编译：cd agent && npx frida-compile index.js -o ../tools/webview_capture.bundle.js')
        if launch:
            sh('adb', 'shell', 'am', 'force-stop', PKG)
            time.sleep(1)
            sh('adb', 'shell', 'monkey', '-p', PKG, '-c', 'android.intent.category.LAUNCHER', '1')
            time.sleep(6)
        dev, proc = connect_gadget()
        pid = proc.pid
        src_path = BUNDLE
        print(f'gadget : pid={pid} name={proc.name}', flush=True)

    session = dev.attach(pid)

    # gadget 默认 on_load=wait：主线程会一直阻塞到 resume()。
    # 但也不能在 resume 前就 Java.perform —— 那时 ART 还没走完初始化，
    # frida-java-bridge 走 JVMTI 会 access violation 0x0。
    # 顺序必须是：attach -> resume -> 等 App 起来 -> load script。
    try:
        dev.resume(pid)
        print('resume : 主线程已放开', flush=True)
    except Exception as e:
        print(f'resume 跳过: {e}', flush=True)

    for _ in range(20):
        time.sleep(0.5)
        if sh('adb', 'shell', 'pidof', PKG):
            break
    time.sleep(4)

    src = open(src_path, encoding='utf-8').read()
    script = session.create_script(src)

    def on_message(msg, data):
        kind = msg.get('type')
        if kind == 'send':
            payload = msg.get('payload')
            # agent 用 send({__fn: json}) 上报，绕开 console.log 在 timer 里不转发的问题
            if isinstance(payload, dict) and '__fn' in payload:
                print('FN_WEB ' + payload['__fn'], flush=True)
            else:
                print(json.dumps(payload, ensure_ascii=False), flush=True)
        elif kind == 'log':
            line = str(msg.get('payload', ''))
            if line.startswith('FN_WEB'):
                print(line, flush=True)
        elif kind == 'error':
            print('[ERR]', msg.get('stack') or msg.get('description') or '', flush=True)

    script.on('message', on_message)
    script.load()

    print(f'hooked : 运行 {duration}s，期间操作 App 触发请求', flush=True)
    try:
        time.sleep(duration)
    except KeyboardInterrupt:
        pass

    # 先停定时器再 detach：回调打在已卸载脚本上会让进程 SIGSEGV
    try:
        script.exports_sync.stop()
        time.sleep(0.4)
    except Exception:
        pass
    print('done', flush=True)


if __name__ == '__main__':
    main()
