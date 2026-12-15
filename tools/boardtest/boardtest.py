#!/usr/bin/env python3
# 批量檢測 S3-A + S3-B：流程和手機 APP 首頁的「訊號鏈」相同（UsbLink.describe／links），用這台 Mac 代替手機。
#   鍵鼠 → S3-A → S3-B → 電腦，從電腦往回看，第一個斷點就是問題所在。
# S3-B 走 USB 廠商介面（usbprobe，協定同 APP）；S3-A 的 COM 口接著電腦時，另外讀它的日誌，斷線時能分辨是哪一段。
# 網頁在 http://127.0.0.1:8791/ ；每次結果記在 檢測紀錄.jsonl。用法：雙擊 啟動板子檢測.command
import errno
import json
import os
import re
import subprocess
import sys
import threading
import time
import urllib.request
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import serial
import serial.tools.list_ports

HERE = os.path.dirname(os.path.abspath(__file__))
PORT = int(os.environ.get('BOARDTEST_PORT', 8791))
PROBE = os.environ.get('BOARDTEST_PROBE', os.path.join(HERE, 'usbprobe'))
RECORD = os.environ.get('BOARDTEST_RECORD', os.path.join(HERE, '檢測紀錄.jsonl'))
FLASH_RECORD = os.path.join(HERE, '..', 'autoflash', '紀錄.jsonl')
AUTOFLASH = os.environ.get('BOARDTEST_AUTOFLASH', 'http://127.0.0.1:8790/api/state')
SERIAL_VIDS = {0x1A86, 0x10C4, 0x0403}      # 只碰 USB 轉串口晶片

PID_ANDROID, PID_IOS, PID_ROM = 0x4010, 0x4015, 0x1001
F_LINK, F_KEYBOARD, F_MOUSE = 1, 2, 4       # applink.h 的 PING 旗標
NO_REPLY = 3.5                              # 和 APP 一樣：3.5 秒沒回應才算沒有回應
STABLE = 5.0                                # 全部正常要連續維持幾秒
LINK_LOST = 2.0                             # A 斷線超過這個時間 = 換了一塊 A（A 自己重開機約 1 秒就會回來）
MIN_ROUND = 3.0                             # 接不到這麼久就拔掉的不留紀錄

lock = threading.RLock()
config = {'keyboard': True, 'mouse': True}  # 這次要測哪些（合格條件）
boards = {}                                 # usbprobe 的裝置 id -> Board
ports = {}                                  # /dev/cu.* -> APort
history = []                                # 已結束或已合格的結果，舊的在前
flasher_busy = False
probe_ok = False
next_id = 1


def mac_of(port):
    """自動燒錄燒過這塊板的話，由 COM 口編號（每塊板不同）查出 MAC"""
    mac = ''
    try:
        with open(FLASH_RECORD, encoding='utf-8') as f:
            for line in f:
                if port in line:
                    mac = json.loads(line).get('mac') or mac
    except (OSError, ValueError):
        pass
    return mac.upper()


# ---------------------------------------------------------------- S3-A 的 COM 口日誌

class APort:
    """一個 COM 口。接上後重新開機一次，從開機訊息認出是 A 還是 B，A 就繼續讀日誌。"""

    def __init__(self, dev, now):
        self.dev, self.mac = dev, mac_of(dev)
        self.kind = 'wait'                  # wait 辨認中、A、B、other、empty、download、silent、busy
        self.version = self.project = ''
        self.opened, self.gone = now, False
        self.reset_session()

    def reset_session(self):
        self.keyboard = self.mouse = False
        self.attached = None                # USB 口有沒有偵測到設備；None = 還不知道
        self.hz, self.hz_at = 0, 0
        self.errors, self.overcurrent = 0, False
        self.reboots, self.reason = 0, ''
        self.rows = []
        self.keys = []                      # 最近的按鍵變化時間，用來認出它接在哪塊 B 上
        self.boots = 0

    def feed(self, line, now):
        """處理一行日誌"""
        if re.search(r'ESP-ROM:', line):
            self.boots += 1
            if self.boots > 1:              # 第一次是我們自己按的重置
                self.reboots += 1
                self.keyboard = self.mouse = False
                self.attached = None
        m = re.search(r'rst:0x\w+ \((\w+)\)', line)
        if m and self.boots > 1:
            self.reason = m.group(1)
        if 'waiting for download' in line:
            self.kind = 'download'
        if 'invalid header' in line:
            self.kind = 'empty'
        m = re.search(r'Project name:\s+(\S+)', line)
        if m:
            self.project = m.group(1)
            self.kind = {'input_side': 'A', 'touch_side': 'B'}.get(self.project, 'other')
        m = re.search(r'App version:\s+(\S+)', line)
        if m:
            self.version = m.group(1)
        if ' input: ' not in line:
            return
        self.kind = 'A'
        text = re.sub(r'\x1b\[[\d;]*m', '', line.split(' input: ', 1)[1])
        self.rows = (self.rows + [text])[-30:]
        if '鍵盤 就緒' in text: self.keyboard = True
        elif '鼠標 就緒' in text: self.mouse = True
        elif text.startswith('鍵盤已拔出'): self.keyboard = False
        elif text.startswith('鼠標已拔出'): self.mouse = False
        elif text.startswith('修飾鍵'): self.keys = (self.keys + [now])[-20:]
        elif '傳輸錯誤' in text: self.errors += 1
        elif '過流已解除' in text: self.overcurrent = False
        elif '鍵鼠口過流' in text: self.overcurrent = True
        m = re.match(r'USB端口：.*已連接=(\d)', text)
        if m:
            self.attached = m.group(1) == '1'
        m = re.match(r'鼠標 (\d+) Hz', text)
        if m:
            self.hz, self.hz_at = int(m.group(1)), now

    def run(self):
        try:
            s = serial.Serial(baudrate=115200, timeout=.2)
            s.port, s.dtr, s.rts = self.dev, False, False
            s.open()
        except (OSError, serial.SerialException):
            self.kind = 'busy'
            return
        try:
            s.rts = True                    # 重新開機一次，開機訊息裡有韌體名稱和版本
            time.sleep(.1)
            s.reset_input_buffer()
            s.rts = False
            t0, buf, got = time.time(), b'', False
            while not self.gone and not flasher_busy:
                data = s.read(max(1, s.in_waiting))
                got |= bool(data)
                buf += data
                *full, buf = buf.split(b'\n')
                buf = buf[-4096:]
                with lock:
                    for raw in full:
                        self.feed(raw.decode('utf-8', 'replace').strip(), time.time())
                    if self.kind == 'wait' and time.time() - t0 > 5:
                        self.kind = 'other' if got else 'silent'
                    if self.kind == 'B':    # B 用 USB 口測；COM 口放掉，免得佔著
                        return
        except (OSError, serial.SerialException):
            if self.kind == 'wait':         # 拔掉了，或這個 COM 口卡住
                self.kind = 'busy'
        finally:
            try:
                s.close()
            except OSError:
                pass

    def view(self, now):
        return {'port': self.dev.replace('/dev/cu.', ''), 'mac': self.mac, 'kind': self.kind, 'version': self.version,
                'project': self.project, 'keyboard': self.keyboard, 'mouse': self.mouse, 'attached': self.attached,
                'hz': self.hz if now - self.hz_at < 1.5 else 0, 'errors': self.errors, 'reboots': self.reboots,
                'reason': self.reason, 'overcurrent': self.overcurrent, 'log': self.rows[-8:]}


# ---------------------------------------------------------------- S3-B 與合格判定

class Board:
    """一塊接在電腦 USB 口的 S3-B。一輪檢測 = 這塊 B 加上當時接著的 A；換 A 或拔掉 B 就是新的一輪。"""

    def __init__(self, e, now):
        self.id, self.pid, self.loc = e['id'], e['pid'], e.get('loc', '')
        self.mode = e.get('mode', {PID_ANDROID:0, PID_IOS:1, PID_ROM:2}.get(self.pid, -1))
        self.check = e.get('check', -1)
        self.usb_ids = "%04X:%04X" % (e.get('vid', 0x303A), self.pid)
        self.tag = e.get('tag', '')[:8]
        s = e.get('serial', '')
        self.mac = ':'.join(s[i:i + 2] for i in range(0, 12, 2)) if re.fullmatch(r'[0-9A-Fa-f]{12}', s) else s
        self.name, self.plugged = e.get('name', ''), now
        self.opened, self.openfail, self.switch = False, '', None
        self.flags = self.proto = 0
        self.last_reply = 0
        self.down_at = None                 # A 斷線的時間
        self.start_round(now)

    def start_round(self, now, first=True):
        global next_id
        self.n, next_id = next_id, next_id + 1
        self.started, self.first = now, first
        self.state, self.finished = 'testing', None
        self.a = None
        self.linked_at = None               # 這一輪第一次收到 A 的時間
        self.key_ok = self.button_ok = False
        self.last_key = None
        self.drops = self.a_reboots = 0
        self.stable_from = None
        self.level, self.text = 'wait', ''
        self.trouble_at = None
        self.linked_msg = ('wait', '')      # 最後一次收得到 A 時的狀況，結束時寫進紀錄

    # 以下兩個和 UsbLink.java 的 replying()、links() 相同
    def replying(self, now): return self.opened and now - self.last_reply < NO_REPLY
    def links(self, now):
        return 0 if not self.replying(now) else 1 if not self.flags & F_LINK else 2 if not self.flags & (F_KEYBOARD | F_MOUSE) else 3

    def on_status(self, flags, proto, gap, now):
        was, self.flags, self.proto = self.flags, flags, proto
        self.last_reply = now
        if flags & F_LINK:
            if self.linked_at is None:
                self.linked_at = now
            self.down_at = None
        elif was & F_LINK:
            self.down_at = now
            # 剛接上 COM 口時我們會讓 A 重新開機一次，那次斷線不算
            self.drops += self.state == 'testing' and not any(now - p.opened < 4 for p in ports.values())
        if gap > 500:
            self.stable_from = None         # 中途有半秒以上沒回應

    def on_key(self, code, down, now):
        if not down:
            return
        self.last_key = code
        if code < 0xF0: self.key_ok = True
        elif code <= 0xF4: self.button_ok = True
        if self.a is None:                  # 哪個 COM 口的 A 同一瞬間也看到按鍵，就是接在這塊 B 上的那塊
            free = [p for p in ports.values() if p.kind == 'A' and not any(b.a is p for b in boards.values())]
            hit = [p for p in free if any(abs(now - t) < .2 for t in p.keys)]
            if len(hit) == 1:
                self.a = hit[0]

    def pair(self):
        """只有一塊 A、一塊 B 時直接視為一組"""
        if self.a is not None and self.a.dev not in ports:
            self.a = None
        if self.a is None and self.state == 'testing':
            a = [p for p in ports.values() if p.kind == 'A']
            b = [x for x in boards.values() if x.mode == 0 and x.check >= 0]
            if len(a) == 1 and len(b) == 1:
                self.a = a[0]

    def judge(self, now):
        """回傳 (狀態, 說明)。bad = 有問題，do = 等使用者動作，wait = 等待中。順序和文字照 APP 的 describe()"""
        a = self.a
        if self.check < 0:
            return 'bad', '未通過 B 板身分核對，未送出切換或測試指令。請確認板型後重新插入。'
        if self.mode == 1:
            return ('bad', 'S3-B 是 iPhone 模式，韌體太舊不能自動切換。請重新燒錄。') if self.switch is False else \
                   ('wait', 'S3-B 原本是 iPhone 模式，正在切回 Android 模式…')
        if self.mode == 2:
            return 'bad', '這塊板沒有 S3-B 韌體，或停在下載模式。按一下 RST；還是一樣就重新燒錄 B。'
        if self.openfail:
            return 'bad', '找到 S3-B，但打不開通訊通道。拔掉重插；可能有其他程式佔用。'
        if not self.opened or (not self.last_reply and now - self.plugged < NO_REPLY):
            return 'wait', '找到 S3-B，正在建立連線…'
        if not self.replying(now):
            return 'bad', 'S3-B 沒有回應。重新插拔 USB 線。'
        if not self.flags & F_LINK:
            if a and a.reboots > 1:
                return 'bad', f'S3-A 一直重開機（{a.reason or "原因不明"}）。先拔掉鍵鼠再試；不接鍵鼠就正常，多半是鍵鼠或轉接器耗電太大。'
            if a:
                return 'bad', 'S3-A 有在運作，但 S3-B 收不到。檢查兩條線：A 的 17 → B 的 18、GND ↔ GND。'
            return 'bad', 'S3-B 正常，收不到 S3-A。檢查 S3-A 的供電和兩板連線（A 的 17 → B 的 18、GND ↔ GND）。'
        need = [(config['keyboard'], F_KEYBOARD, '鍵盤'), (config['mouse'], F_MOUSE, '鼠標')]
        missing = [n for want, f, n in need if want and not self.flags & f]
        if missing:
            if a and a.overcurrent:
                return 'bad', 'S3-A 的 USB 口過流。拔掉耗電大的設備。'
            if not self.flags & (F_KEYBOARD | F_MOUSE):
                if a and a.attached is False:
                    return 'bad', '兩塊板正常，但 S3-A 的 USB 口沒有偵測到任何設備。檢查轉接器，以及這塊 A 的 USB-OTG 焊盤有沒有短接（沒短接就沒有 5V 給鍵鼠）。'
                if a and a.attached:
                    return 'bad', '兩塊板正常，S3-A 偵測到設備，但認不出鍵盤和鼠標。換一個轉接器或換一組鍵鼠試試。'
                return 'bad', '兩塊板正常，沒偵測到鍵盤和鼠標。檢查 S3-A 的 USB 口。'
            other = '鼠標' if missing == ['鍵盤'] else '鍵盤'
            return 'bad', f'沒偵測到{missing[0]}，{other}正常。檢查{missing[0]}和轉接器。' if len(missing) == 1 else '沒偵測到鍵盤和鼠標。'
        todo = []
        if config['keyboard'] and not self.key_ok: todo.append('按一下鍵盤任意鍵')
        if config['mouse'] and not self.button_ok: todo.append('點一下鼠標左鍵')
        if todo:
            return 'do', '全部連線正常。現在' + '，再'.join(todo) + '。'
        return 'ok', '全部連線正常，觀察穩定度…'

    def tick(self, now):
        self.pair()
        if self.a and self.a.reboots > self.a_reboots:
            self.a_reboots = self.a.reboots
            self.stable_from = None
        # A 斷線很久 = 換了一塊 A（或線鬆了）：結束這一輪，等下一塊
        if self.linked_at and self.down_at and now - self.down_at > LINK_LOST:
            self.finish('測試中和 S3-A 斷線（換板，或線鬆了）', now, lived=self.down_at - self.linked_at)
            self.start_round(now, first=False)
            self.down_at = None
        if self.state == 'pass':
            return
        self.level, self.text = self.judge(now)
        if self.flags & F_LINK and self.replying(now):
            self.linked_msg = self.level, self.text
        healthy = self.level in ('do', 'ok')
        self.stable_from = (self.stable_from or now) if healthy else None
        if self.level == 'bad':
            self.trouble_at = self.trouble_at or now
        else:
            self.trouble_at = None
        if self.level == 'ok' and now - self.stable_from >= STABLE:
            self.level, self.text = 'ok', '全部連線正常'
            self.close('pass', self.text, now)

    def finish(self, why, now, lived):
        """這一輪結束：已合格的早就記過了，沒合格的留一筆。沒接過 A 的後續輪次（固定一塊 B 測多塊 A）不算失敗"""
        if self.state != 'testing' or lived < MIN_ROUND or self.mode == 1:
            return
        if self.linked_at is None and not self.first:
            return
        level, text = self.linked_msg if self.linked_at else (self.level, self.text)
        if level == 'do':
            text = '沒有測到：' + text.split('現在', 1)[-1]
        elif level != 'bad':
            text = why
        self.close('fail', text, now)

    def close(self, state, text, now):
        self.state, self.finished = state, now
        a = self.a
        row = {'time': time.strftime('%Y-%m-%d %H:%M:%S', time.localtime(now)), 'result': state, 'msg': text, 'b': self.mac,
               'a': (a.mac or a.dev.replace('/dev/cu.', '')) if a else '', 'a_version': a.version if a else '',
               'seconds': round(now - self.started), 'drops': self.drops,
               'a_errors': a.errors if a else 0, 'a_reboots': a.reboots if a else 0,
               'tested': [n for k, n in (('keyboard', '鍵盤'), ('mouse', '鼠標')) if config[k]], 'n': self.n}
        history.append(row)
        save(row)

    def view(self, now):
        left = max(0, STABLE - (now - self.stable_from)) if self.stable_from else STABLE
        return {'id': self.id, 'n': self.n, 'mac': self.mac, 'pid': self.pid, 'ids': self.usb_ids, 'tag': self.tag, 'loc': self.loc, 'state': self.state, 'level': self.level,
                'text': self.text, 'links': self.links(now), 'flags': self.flags if self.replying(now) else 0, 'proto': self.proto,
                'key_ok': self.key_ok, 'button_ok': self.button_ok, 'last_key': self.last_key, 'drops': self.drops,
                'stable': round(STABLE - left, 1), 'trouble': bool(self.trouble_at and now - self.trouble_at > 6),
                'a': (self.a.mac or self.a.dev.replace('/dev/cu.', '')) if self.a else '',
                'hz': self.a.view(now)['hz'] if self.a else 0}


def save(row):
    try:
        with open(RECORD, 'a', encoding='utf-8') as f:
            f.write(json.dumps(row, ensure_ascii=False) + '\n')
    except OSError:
        pass


def load_history():
    try:
        with open(RECORD, encoding='utf-8') as f:
            for line in f:
                r = json.loads(line)
                if 'clear' in r: history.clear()
                else: history.append(r)
    except (OSError, ValueError):
        pass


# ---------------------------------------------------------------- 背景工作

def on_event(e, now):
    k, b = e['ev'], boards.get(e.get('id'))
    if k == 'on':
        boards[e['id']] = Board(e, now)
    elif b is None:
        return
    elif k == 'off':
        b.tick(now)
        b.finish('測試完成前就拔掉了', now, lived=now - b.started)
        del boards[b.id]
    elif k == 'open': b.opened = True
    elif k == 'openfail': b.openfail = e['err']
    elif k == 'switch': b.switch = e['ok']
    elif k == 'st': b.on_status(e['flags'], e['proto'], e['gap'], now)
    elif k == 'key': b.on_key(e['code'], e['down'], now)


def probe_loop():
    global probe_ok
    while True:
        try:
            cmd = [sys.executable, PROBE] if PROBE.endswith('.py') else [PROBE]
            p = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE)
            for raw in p.stdout:
                probe_ok = True
                with lock:
                    on_event(json.loads(raw), time.time())
            p.wait()
        except (OSError, ValueError) as e:
            print('usbprobe：', e)
        probe_ok = False
        with lock:
            boards.clear()
        time.sleep(1)


def tick_loop():
    while True:
        with lock:
            for b in list(boards.values()):
                b.tick(time.time())
        time.sleep(.1)


def port_loop():
    """跟著 COM 口插拔。自動燒錄正在燒的時候不碰 COM 口，免得打架。"""
    global flasher_busy
    opener, checked = urllib.request.build_opener(urllib.request.ProxyHandler({})), 0
    while True:
        if time.time() - checked > 1:
            checked = time.time()
            try:
                s = json.load(opener.open(AUTOFLASH, timeout=1))
                flasher_busy = s['running'] or any(j['state'] in ('waiting', 'checking', 'flashing') for j in s['jobs'] if not j['unplugged'])
            except Exception:  # noqa: BLE001  沒開自動燒錄
                flasher_busy = False
        try:
            now = {p.device for p in serial.tools.list_ports.comports() if p.vid in SERIAL_VIDS}
        except Exception:  # noqa: BLE001
            now = set()
        with lock:
            for dev in list(ports):
                if dev not in now or flasher_busy:
                    ports.pop(dev).gone = True
            if not flasher_busy:
                for dev in now - set(ports):
                    ports[dev] = p = APort(dev, time.time())
                    threading.Thread(target=p.run, daemon=True).start()
        time.sleep(.4)


# ---------------------------------------------------------------- 網頁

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
            with open(os.path.join(HERE, 'index.html'), 'rb') as f:
                return self.send(200, f.read(), 'text/html; charset=utf-8')
        if self.path == '/api/state':
            now = time.time()
            with lock:
                ok = [r for r in history if r['result'] == 'pass']
                return self.send(200, {
                    'probe': probe_ok, 'flasher': flasher_busy, 'config': config,
                    'boards': [b.view(now) for b in boards.values()], 'ports': [p.view(now) for p in ports.values()],
                    'history': history[-100:], 'pass_a': len({r['a'] for r in ok if r['a']}), 'pass_b': len({r['b'] for r in ok}),
                    'fails': sum(r['result'] == 'fail' for r in history)})
        self.send(404, {'error': 'not found'})

    def do_POST(self):
        n = int(self.headers.get('Content-Length') or 0)
        try:
            body = json.loads(self.rfile.read(n) or b'{}')
        except ValueError:
            body = {}
        with lock:
            if self.path == '/api/config':
                new = {k: bool(body.get(k, config[k])) for k in config}
                if not any(new.values()):
                    return self.send(400, {'error': '鍵盤和鼠標至少要測一個'})
                config.update(new)
                return self.send(200, config)
            if self.path == '/api/again':       # 同一塊板重測一次
                b = boards.get(body.get('id'))
                if not b:
                    return self.send(400, {'error': '這塊板已經拔掉了'})
                b.start_round(time.time())
                if b.flags & F_LINK:
                    b.linked_at = time.time()
                return self.send(200, {'ok': True})
            if self.path == '/api/clear':
                history.clear()
                save({'clear': time.strftime('%Y-%m-%d %H:%M:%S')})
                return self.send(200, {'ok': True})
        self.send(404, {'error': 'not found'})


def main():
    url = f'http://127.0.0.1:{PORT}/'
    try:
        srv = ThreadingHTTPServer(('127.0.0.1', PORT), Handler)
    except OSError as e:
        if e.errno != errno.EADDRINUSE:
            raise
        print(f'板子檢測已經開著了，直接打開網頁：{url}（這個視窗可以關掉；要重新啟動，先關掉原本那個終端機視窗）')
        if '--no-browser' not in sys.argv:
            webbrowser.open(url)
        return
    load_history()
    for f in (probe_loop, tick_loop, port_loop):
        threading.Thread(target=f, daemon=True).start()
    print(f'板子檢測已啟動：{url}（關掉這個視窗就停止）')
    if '--no-browser' not in sys.argv:
        webbrowser.open(url)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == '__main__':
    main()
