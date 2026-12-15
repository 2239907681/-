#!/usr/bin/env python3
# 燒一塊 S3：全程只連線一次（讀 MAC 和原本的固件 → 確認沒選錯板子 → 寫入 → 校驗 → 重開機），失敗自動換方法重來。
# 由 autoflash.py 呼叫；每個事件印一行「@@{json}」，其餘是 esptool 的輸出。
# 以前是跑兩次 esptool（先讀再燒），等於每塊板要連兩次；2026-12-13 的 56 次裡有 8 次是第二次連線才失敗。
import argparse
import contextlib
import hashlib
import io
import json
import os
import re
import sys
import time

import esptool
from esptool.reset import ClassicReset, CustomReset, UnixTightReset
from esptool.targets import ESP32S3ROM

NAME = {'input_side': 'A', 'touch_side': 'B'}
ROUNDS = 6
FAST, SLOW = 460800, 115200
OUT = sys.stdout


def emit(**kw):
    OUT.write('@@' + json.dumps(kw, ensure_ascii=False) + '\n')
    OUT.flush()


class Tee(io.TextIOBase):
    """esptool 的輸出：\\r 的進度也算一行，轉成進度事件"""
    buf = ''

    def write(self, s):
        self.buf += s
        *lines, self.buf = re.split(r'[\r\n]+', self.buf)
        for line in lines:
            m = re.search(r'Writing at .*\((\d+) ?%\)', line)
            if m:
                emit(event='progress', value=int(m.group(1)))
            elif line.strip():
                OUT.write(line + '\n')
                OUT.flush()
        return len(s)

    def flush(self):
        OUT.write('')


def app_desc(data):
    i = data.find(b'\x32\x54\xcd\xab')
    if i < 0:
        return None, None
    s = lambda a, n: data[i + a:i + a + n].split(b'\0')[0].decode('utf-8', 'replace')
    return s(16, 32), s(48, 32)


def resets(port, n):
    """每一輪換一種進下載模式的方法；第 2 輪和網頁燒錄器（esptool-js）相同"""
    return [
        (UnixTightReset(port, .05), UnixTightReset(port, .55)),
        (ClassicReset(port, .05), ClassicReset(port, .55)),
        (CustomReset(port, 'D0|R1|W0.4|D1|R0|W0.3|D0'), UnixTightReset(port, .2)),      # 復位拉長：給電容大、起得慢的板子
    ][n % 3]


class ConnectFail(Exception):
    pass


def attempt(a, n, baud, stub, known):
    """做一輪；成功回傳 'done' 或 'skipped'。known 記住已經讀到的板子資訊，重來時不用再判斷"""
    rom = ESP32S3ROM(a.port, SLOW)
    try:
        rom._construct_reset_strategy_sequence = lambda mode: resets(rom._port, n)
        try:
            rom.connect('default_reset', attempts=4, warnings=False)
        except Exception as e:
            raise ConnectFail(str(e).split('\n')[0])
        known['mac'] = ':'.join('%02x' % b for b in rom.read_mac())
        emit(event='info', mac=known['mac'])
        esp = rom.run_stub() if stub else rom
        if not stub:
            esp.flash_spi_attach(0)
        if 'old' not in known:
            if stub:
                ver, proj = app_desc(esp.read_flash(0x10000, 0x100))
            else:                                   # 內建下載程式不能讀，只能比對專案名稱的 MD5
                ver, got = '', esp.flash_md5sum(0x10050, 32)
                proj = next((p for p in NAME if hashlib.md5(p.encode().ljust(32, b'\0')).hexdigest() == got), None)
            known['old'] = NAME.get(proj)
            emit(event='info', old=f'{NAME[proj]} {ver}'.strip() if proj in NAME else proj or '空板或其他固件')
        if known['old'] and known['old'] != a.board and not a.allow_other:
            esp.hard_reset()
            emit(event='skipped', old=known['old'])
            return
        if a.check_only:
            esp.hard_reset()
            emit(event='done')
            return
        emit(event='flashing', baud=baud)
        argv = ['--chip', 'esp32s3', '-p', a.port, '-b', str(baud), '--after', 'hard_reset'] + ([] if stub else ['--no-stub'])
        if stub:
            esp.sync_stub_detected = True           # stub 已經在跑，esptool 不用再上傳一次
        out = Tee()
        with contextlib.redirect_stdout(out):
            esptool.main(argv + ['write_flash', a.addr, a.file], esp=esp)     # 寫完會核對 MD5，不符就丟例外
        emit(event='done')
    finally:
        with contextlib.suppress(Exception):
            rom._port.close()


def main():
    p = argparse.ArgumentParser()
    p.add_argument('port')
    p.add_argument('addr')
    p.add_argument('file')
    p.add_argument('--board', choices='AB', required=True)
    p.add_argument('--allow-other', action='store_true')
    p.add_argument('--slow', action='store_true', help='一開始就用 115200')
    p.add_argument('--check-only', action='store_true', help='只連線讀資訊，不寫入')
    a = p.parse_args()
    baud, stub, broken, known = SLOW if a.slow else FAST, True, 0, {}
    for n in range(ROUNDS):
        emit(event='try', n=n + 1, of=ROUNDS, baud=baud, stub=stub)
        try:
            with contextlib.redirect_stdout(Tee()):
                attempt(a, n, baud, stub, known)
            return 0
        except Exception as e:  # noqa: BLE001
            connect = isinstance(e, ConnectFail)
            emit(event='error', n=n + 1, kind='connect' if connect else 'data', text=str(e).split('\n')[0] or repr(e))
            if not os.path.exists(a.port):
                emit(event='gone')
                return 1
            if not connect:                         # 連得上但資料壞掉：先降速，再不行改用晶片內建的下載程式
                broken += 1
                baud = SLOW
                stub = broken < 3
        time.sleep(.5 + .3 * n)
    emit(event='failed', kind='data' if broken else 'connect')
    return 1


if __name__ == '__main__':
    sys.exit(main())
