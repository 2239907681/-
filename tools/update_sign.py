#!/usr/bin/env python3
"""更新清單（update.signed）的簽名：ECDSA P-256 + SHA-256，使用純 Python 標準庫。

清單格式：第一行 "KMU1 " + 簽名（r、s 各 32 byte 的十六進位），換行之後全部是 JSON 原文。
簽的是 "KMU1\\n" + JSON 原文。

私鑰放在 .tools/release-key/（不進 Git、不上傳伺服器）：
  main.pem 平常使用，backup.pem 是備用；兩把的公鑰都寫在 APP 和 Windows 版。
  python3 tools/update_sign.py keys   第一次：產生公鑰金鑰對（已經有就不動），印出要嵌進程式的公鑰
  python3 tools/update_sign.py check  核對程式裡嵌的公鑰和私鑰是不是一對

也可以讀取 OpenSSL 產生的 SEC1（BEGIN EC PRIVATE KEY）或 PKCS#8（BEGIN PRIVATE KEY）私鑰。
"""
import base64
import hashlib
import os
import re
import secrets
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
KEYS = ROOT / ".tools/release-key"
SOURCES = (ROOT / "android-app/src/com/diy/keymapper/Update.java", ROOT / "windows-app/src/update.cpp")

# NIST P-256（prime256v1）
P = 0xFFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF
A = P - 3
B = 0x5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B
N = 0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551
G = (0x6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296,
     0x4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5)

OID_EC_PUBLIC_KEY = bytes.fromhex("06072A8648CE3D0201")
OID_PRIME256V1 = bytes.fromhex("06082A8648CE3D030107")


def _add(p, q):
    if p is None:
        return q
    if q is None:
        return p
    x1, y1 = p
    x2, y2 = q
    if x1 == x2 and (y1 + y2) % P == 0:
        return None
    if p == q:
        lam = (3 * x1 * x1 + A) * pow(2 * y1, -1, P) % P
    else:
        lam = (y2 - y1) * pow(x2 - x1, -1, P) % P
    x3 = (lam * lam - x1 - x2) % P
    return x3, (lam * (x1 - x3) - y1) % P


def _mul(k, p):
    out = None
    while k:
        if k & 1:
            out = _add(out, p)
        p = _add(p, p)
        k >>= 1
    return out


def _der_len(n):
    if n < 0x80:
        return bytes([n])
    b = n.to_bytes((n.bit_length() + 7) // 8, "big")
    return bytes([0x80 | len(b)]) + b


def _tlv(tag, body):
    return bytes([tag]) + _der_len(len(body)) + body


def _der_int(n):
    b = n.to_bytes(max(1, (n.bit_length() + 7) // 8), "big")
    if b[0] & 0x80:
        b = b"\x00" + b
    return _tlv(0x02, b)


def _private_pem(d):
    x, y = _mul(d, G)
    pub = b"\x04" + x.to_bytes(32, "big") + y.to_bytes(32, "big")
    sec1 = _tlv(0x30, _der_int(1) + _tlv(0x04, d.to_bytes(32, "big"))
                + _tlv(0xA0, OID_PRIME256V1) + _tlv(0xA1, _tlv(0x03, b"\x00" + pub)))
    alg = _tlv(0x30, OID_EC_PUBLIC_KEY + OID_PRIME256V1)
    p8 = _tlv(0x30, _der_int(0) + alg + _tlv(0x04, sec1))
    body = base64.encodebytes(p8).decode("ascii")
    return "-----BEGIN PRIVATE KEY-----\n" + body + "-----END PRIVATE KEY-----\n"


def _read_tlv(data, i):
    tag = data[i]
    i += 1
    n = data[i]
    i += 1
    if n & 0x80:
        k = n & 0x7F
        n = int.from_bytes(data[i:i + k], "big")
        i += k
    return tag, data[i:i + n], i + n


def _children(body):
    out = []
    i = 0
    while i < len(body):
        tag, value, i = _read_tlv(body, i)
        out.append((tag, value))
    return out


def _load_d(path):
    """從 SEC1 或 PKCS#8 PEM 取出私鑰 d。"""
    text = Path(path).read_text("ascii")
    m = re.search(r"-----BEGIN (EC )?PRIVATE KEY-----(.*?)-----END (?:EC )?PRIVATE KEY-----", text, re.S)
    if not m:
        raise ValueError(f"{path} 不是 EC 私鑰 PEM")
    der = base64.b64decode("".join(m.group(2).split()))
    tag, outer, _ = _read_tlv(der, 0)
    if tag != 0x30:
        raise ValueError(f"{path} 不是 DER SEQUENCE")
    kids = _children(outer)
    if m.group(1):                                  # SEC1: version, privateKey, ...
        d = kids[1][1]
    else:                                           # PKCS#8: version, algorithm, privateKey(SEC1)
        sec1 = kids[2][1]
        tag, body, _ = _read_tlv(sec1, 0)
        skids = _children(body)
        d = skids[1][1]
    value = int.from_bytes(d, "big")
    if not 1 <= value < N:
        raise ValueError(f"{path} 的私鑰不在 P-256 範圍")
    return value


def new_key(path):
    path = Path(path)
    if path.exists():
        return
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w", encoding="ascii") as f:
        f.write(_private_pem(secrets.randbelow(N - 1) + 1))


def public(path):
    """公鑰的 X、Y，十六進位 128 字元。"""
    return _public_from_d(_load_d(path))


def _public_from_d(d):
    x, y = _mul(d, G)
    return x.to_bytes(32, "big").hex() + y.to_bytes(32, "big").hex()


def _verify(key_hex, message, sig):
    r = int.from_bytes(sig[:32], "big")
    s = int.from_bytes(sig[32:], "big")
    if not (1 <= r < N and 1 <= s < N):
        return False
    q = (int(key_hex[:64], 16), int(key_hex[64:], 16))
    z = int.from_bytes(hashlib.sha256(message).digest(), "big")
    w = pow(s, -1, N)
    pt = _add(_mul(z * w % N, G), _mul(r * w % N, q))
    return pt is not None and pt[0] % N == r


def seal(raw, path):
    """簽 JSON 原文，回傳 KMU1 清單位元組。"""
    d = _load_d(path)
    message = b"KMU1\n" + raw
    z = int.from_bytes(hashlib.sha256(message).digest(), "big")
    while True:
        k = secrets.randbelow(N - 1) + 1
        r = _mul(k, G)[0] % N
        if r == 0:
            continue
        s = pow(k, -1, N) * (z + r * d) % N
        if s:
            sig = r.to_bytes(32, "big") + s.to_bytes(32, "big")
            if not _verify(_public_from_d(d), message, sig):    # 簽壞了就停，不要產生沒人能驗的清單
                raise ValueError("ECDSA 簽名自我檢查失敗")
            return b"KMU1 " + sig.hex().encode() + b"\n" + raw


def unseal(sealed, keys):
    """驗簽成功就回傳 JSON 原文，不該就丟 ValueError。"""
    head, sep, raw = sealed.partition(b"\n")
    m = re.fullmatch(rb"KMU1 ([0-9a-f]{128})", head)
    if not m or not sep:
        raise ValueError("不是簽過名的更新清單")
    sig = bytes.fromhex(m.group(1).decode())
    body = b"KMU1\n" + raw
    for key in keys:
        if _verify(key, body, sig):
            return raw
    raise ValueError("更新清單的簽名不對")


def built_in(src):
    """程式裡嵌的公鑰。"""
    return re.findall(r'"([0-9a-f]{128})"', Path(src).read_text("utf-8"))


def check():
    want = [public(KEYS / "main.pem")]
    want.append(public(KEYS / "backup.pem") if (KEYS / "backup.pem").exists() else built_in(SOURCES[0])[1])
    for s in SOURCES:
        if built_in(s) != want:
            sys.exit(f"{Path(s).name} 嵌的公鑰和 .tools/release-key 的私鑰不是一對，已中止")
    return want


if __name__ == "__main__":
    what = sys.argv[1] if len(sys.argv) > 1 else ""
    if what == "keys":
        for n in ("main", "backup"):
            p = KEYS / f"{n}.pem"
            new_key(p)
            print(n, public(p))
    elif what == "check":
        check()
        print("公鑰和私鑰是一對")
    else:
        sys.exit(__doc__)
