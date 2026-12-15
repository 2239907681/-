#!/usr/bin/env python3
# 本機批量自動燒錄：選 A 或 B、按開始，之後每插上一塊板子（COM 口）就自動燒，燒完拔掉換下一塊。
# 網頁在 http://127.0.0.1:8790/ ；固件從 release/<日期>/ESP32-A|B/ 讀。
# 每塊板由 flash_one.py 用 ESP-IDF 自帶的 esptool 燒（只連線一次、失敗自動重來）；每次結果記在 紀錄.jsonl。
# 用法：啟動自動燒錄.command（雙擊），或 python3 autoflash.py [--no-browser]
import errno
import glob
import hashlib
import json
import os
import subprocess
import sys
import threading
import time
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import serial.tools.list_ports

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, '..', '..'))
RELEASE = os.path.join(ROOT, 'release')
PORT = 8790
RECORD = os.path.join(HERE, '紀錄.jsonl')
# 只碰 USB 轉串口晶片（WCH CH34x、Silabs CP210x、FTDI），不碰 S3 原生 USB 或其他裝置
SERIAL_VIDS = {0x1A86, 0x10C4, 0x0403}
PROJECT = {'A': 'input_side', 'B': 'touch_side'}


def app_desc(data, base=0):
    """從 app 映像讀 esp_app_desc_t：回傳 (版本, 專案名)，沒有就 (None, None)"""
    i = data.find(b'\x32\x54\xcd\xab', base, base + 0x100)
    if i < 0:
        return None, None
    s = lambda a, n: data[i + a:i + a + n].split(b'\0')[0].decode('utf-8', 'replace')
    return s(16, 32), s(48, 32)


def firmwares():
    """release 裡所有可用的固件，最新的在前"""
    out = []
    for d in sorted(glob.glob(os.path.join(RELEASE, '*')), reverse=True):
        for board in 'AB':
            bd = os.path.join(d, 'ESP32-' + board)
            full = (glob.glob(os.path.join(bd, '*full_0x0.bin')) + glob.glob(os.path.join(bd, '*完整_0x0.bin')))[:1]
            upd = (glob.glob(os.path.join(bd, '*update_0x10000.bin')) + glob.glob(os.path.join(bd, '*更新_0x10000.bin')))[:1]
            if not full and not upd:
                continue
            ver = None
            if full:
                with open(full[0], 'rb') as f:
                    ver = app_desc(f.read(0x10100), 0x10000)[0]
            elif upd:
                with open(upd[0], 'rb') as f:
                    ver = app_desc(f.read(0x100))[0]
            out.append({'id': os.path.basename(d) + '/' + board, 'board': board, 'date': os.path.basename(d),
                        'version': ver, 'full': full[0] if full else None, 'update': upd[0] if upd else None})
    return out


def sha256(path):
    h = hashlib.sha256()
    with open(path, 'rb') as f:
        for b in iter(lambda: f.read(1 << 20), b''):
            h.update(b)
    return h.hexdigest()


lock = threading.Lock()
state = {'running': False, 'board': 'A', 'mode': 'full', 'fw': None, 'allow_other': False}
jobs = []               # 每塊板子一筆，新的在後
busy = {}               # port -> job：還插著的板子（燒完也算，拔掉才移除）
ignored = set()         # 按開始時就接著的板子，拔掉前不燒
next_id = 1


def update(job, **kw):
    with lock:
        job.update(kw)


def note(job, line):
    with lock:
        job['log'] = (job['log'] + [line])[-40:]


def run_one(job, plan, slow):
    """跑一次 flash_one.py。回傳結果 done／skipped／failed-connect／failed-data／gone；卡住沒輸出時回傳 stalled"""
    cmd = [sys.executable, '-u', os.path.join(HERE, 'flash_one.py'), job['port'],
           '0x0' if plan['mode'] == 'full' else '0x10000', plan['file'], '--board', plan['board']]
    cmd += ['--allow-other'] * plan['allow_other'] + ['--slow'] * slow
    p = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    last, stalled, done = [time.time()], [False], threading.Event()

    def watchdog():                         # 有些 USB 轉串口會卡死，整個行程結束掉才救得回來
        while not done.wait(.3):
            if job['unplugged']:            # 拔掉了：馬上結束，同一個埠再插上時才不會打架
                p.kill()
                return
            if time.time() - last[0] > 30:
                stalled[0] = True
                p.kill()
                return
    threading.Thread(target=watchdog, daemon=True).start()
    result = 'failed-data'
    for raw in p.stdout:
        last[0] = time.time()
        line = raw.decode('utf-8', 'replace').rstrip()
        if not line.startswith('@@'):
            if line.strip():
                note(job, line)
            continue
        e = json.loads(line[2:])
        k = e['event']
        if k == 'try':
            job['tries'] += 1
            again = f"（第 {job['tries']} 次嘗試）" if job['tries'] > 1 else ''
            update(job, state='checking', msg='正在連線…' + again, progress=0)
            note(job, f"── 第 {job['tries']} 次：{e['baud']}{'' if e['stub'] else '，晶片內建下載程式'}")
        elif k == 'info':
            update(job, **{a: e[a] for a in ('mac', 'old') if a in e})
        elif k == 'flashing':
            update(job, state='flashing', msg='燒錄中…' + (f"（第 {job['tries']} 次嘗試）" if job['tries'] > 1 else ''))
        elif k == 'progress':
            update(job, progress=e['value'])
        elif k == 'error':
            note(job, ('連線失敗：' if e['kind'] == 'connect' else '傳輸出錯：') + e['text'])
        elif k == 'failed':
            result = 'failed-' + e['kind']
        elif k in ('done', 'skipped', 'gone'):
            result = k
            if k == 'skipped':
                job['other'] = e['old']
    p.wait()
    done.set()
    if job['unplugged']:
        return 'gone'
    if stalled[0]:
        note(job, '30 秒沒有回應，重新開始')
        return 'stalled'
    return result


def flash(job, plan):
    time.sleep(0.8)                         # 等 USB 轉串口穩定
    try:
        r = run_one(job, plan, False)
        if r == 'stalled' and busy.get(job['port']) is job:
            r = run_one(job, plan, True)
        if r == 'done':
            tries = f"（試了 {job['tries']} 次）" if job['tries'] > 1 else ''
            update(job, state='done', progress=100, msg='完成，校驗通過，可以拔掉' + tries)
        elif r == 'skipped':
            update(job, state='skipped', msg=f"板上是 {job['other']} 的固件，已跳過（要覆蓋請勾選「允許覆蓋另一種板子」）")
        elif r == 'gone':
            update(job, state='failed', msg='還沒燒完就斷線了（拔掉，或 USB 接觸不良）')
        elif r == 'failed-connect':
            update(job, state='failed', msg='連不上：按住板子的 BOOT 再按「重試」，開始連線後放開')
        else:
            update(job, state='failed', msg='資料傳輸一直出錯：換一條線或換一個 USB 孔，再按「重試」')
    except Exception as e:  # noqa: BLE001
        update(job, state='failed', msg=f'錯誤：{e}')
    finally:
        update(job, finished=time.time())
        record(job)


def record(job):
    """每塊板的結果留檔：失敗多半集中在某個 USB 位置還是某塊板，看這份就知道"""
    try:
        keep = ('started', 'finished', 'state', 'msg', 'tries', 'port', 'where', 'mac', 'old', 'target')
        row = {k: job[k] for k in keep} | {'time': time.strftime('%Y-%m-%d %H:%M:%S')}
        row['errors'] = [x for x in job['log'] if x.startswith(('連線失敗', '傳輸出錯', '30 秒'))]
        with lock, open(RECORD, 'a', encoding='utf-8') as f:
            f.write(json.dumps(row, ensure_ascii=False) + '\n')
    except OSError:
        pass


def make_plan():
    fw = next((f for f in firmwares() if f['id'] == state['fw']), None)
    file = fw and fw[state['mode']]
    return file and {'board': fw['board'], 'mode': state['mode'], 'file': file, 'allow_other': state['allow_other'],
                     'label': f"{fw['board']} {fw['date']}（{'完整' if state['mode'] == 'full' else '只更新程式'}）"}


def launch(dev, where, plan):
    """開始燒這塊板（呼叫時要拿著 lock）"""
    global next_id
    job = {'id': next_id, 'port': dev, 'where': where, 'state': 'waiting', 'msg': '偵測到板子', 'progress': 0,
           'mac': '', 'old': '', 'target': plan['label'], 'started': time.time(), 'finished': None,
           'unplugged': False, 'tries': 0, 'log': []}
    next_id += 1
    jobs.append(job)
    busy[dev] = job
    threading.Thread(target=flash, args=(job, plan), daemon=True).start()


def monitor():
    while True:
        try:
            now = {p.device: p for p in serial.tools.list_ports.comports() if p.vid in SERIAL_VIDS}
        except Exception:  # noqa: BLE001
            now = {}
        with lock:
            for dev in list(busy):
                if dev not in now:            # 拔掉了
                    job = busy.pop(dev)
                    if job['state'] in ('checking', 'flashing', 'waiting'):
                        job.update(state='failed', msg='還沒燒完就拔掉了', finished=time.time())
                    job['unplugged'] = True
            ignored.intersection_update(now)
            new = [d for d in now if d not in busy and d not in ignored]
            plan = make_plan() if state['running'] and new else None
            if plan:
                for dev in new:
                    launch(dev, now[dev].location or '', plan)
        time.sleep(0.4)


PAGE = os.path.join(HERE, 'index.html')


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def send(self, code, body, ctype='application/json; charset=utf-8'):
        b = body if isinstance(body, bytes) else json.dumps(body, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header('Content-Type', ctype)
        self.send_header('Cache-Control', 'no-store')
        self.send_header('Content-Length', str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def do_GET(self):
        if self.path in ('/', '/index.html'):
            with open(PAGE, 'rb') as f:
                return self.send(200, f.read(), 'text/html; charset=utf-8')
        if self.path == '/api/state':
            fws = firmwares()
            try:
                ports = [{'device': p.device, 'desc': p.description, 'ok': p.vid in SERIAL_VIDS}
                         for p in serial.tools.list_ports.comports() if p.vid]
            except Exception:  # noqa: BLE001
                ports = []
            with lock:
                return self.send(200, {
                    'running': state['running'], 'board': state['board'], 'mode': state['mode'], 'fw': state['fw'],
                    'allow_other': state['allow_other'],
                    'firmwares': [{k: f[k] for k in ('id', 'board', 'date', 'version')} | {'full': bool(f['full']), 'update': bool(f['update'])} for f in fws],
                    'ports': [p | {'ignored': p['device'] in ignored} for p in ports],
                    'jobs': jobs[-60:],
                })
        self.send(404, {'error': 'not found'})

    def do_POST(self):
        n = int(self.headers.get('Content-Length') or 0)
        try:
            body = json.loads(self.rfile.read(n) or b'{}')
        except ValueError:
            body = {}
        if self.path == '/api/start':
            fws = {f['id']: f for f in firmwares()}
            fw = fws.get(body.get('fw'))
            mode = 'update' if body.get('mode') == 'update' else 'full'
            if not fw or not fw[mode]:
                return self.send(400, {'error': '找不到這個固件檔'})
            with lock:
                state.update(running=True, board=fw['board'], mode=mode, fw=fw['id'], allow_other=bool(body.get('allow_other')))
                ignored.clear()
                ignored.update(p.device for p in serial.tools.list_ports.comports() if p.vid in SERIAL_VIDS and p.device not in busy)
            return self.send(200, {'ok': True, 'sha256': sha256(fw[mode])})
        if self.path == '/api/stop':
            with lock:
                state['running'] = False
            return self.send(200, {'ok': True})
        if self.path == '/api/retry':
            with lock:
                job = next((j for j in busy.values() if j['id'] == body.get('id') and j['state'] in ('failed', 'skipped')), None)
                plan = job and state['running'] and make_plan()
                if not plan:
                    return self.send(400, {'error': '要先按「開始」，而且板子還接著才能重試'})
                job['unplugged'] = True         # 舊的那筆移到紀錄
                launch(job['port'], job['where'], plan)
            return self.send(200, {'ok': True})
        if self.path == '/api/clear':
            with lock:
                jobs[:] = [j for j in jobs if j['port'] in busy and busy[j['port']] is j]
            return self.send(200, {'ok': True})
        self.send(404, {'error': 'not found'})


def main():
    url = f'http://127.0.0.1:{PORT}/'
    try:
        srv = ThreadingHTTPServer(('127.0.0.1', PORT), Handler)
    except OSError as e:
        if e.errno != errno.EADDRINUSE:
            raise
        print(f'自動燒錄已經開著了，直接打開網頁：{url}（這個視窗可以關掉；要重新啟動，先關掉原本那個終端機視窗）')
        if '--no-browser' not in sys.argv:
            webbrowser.open(url)
        return
    threading.Thread(target=monitor, daemon=True).start()
    print(f'自動燒錄已啟動：{url}（關掉這個視窗就停止）')
    if '--no-browser' not in sys.argv:
        webbrowser.open(url)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == '__main__':
    main()
