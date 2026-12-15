"""Loopback-only, read-only USB inspector. Never opens a serial port."""
import json
import os
import subprocess
import tempfile
import threading
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

HERE = Path(__file__).resolve().parent
HOST = "127.0.0.1:8792"
URL = "http://" + HOST + "/"
lock = threading.Lock()
current = None
retry_at = 0
probe_version = None

def ensure_probe():
    global probe_version, current
    sources = (HERE/"probe.m", HERE.parents[1]/"touch-side/main/usb_pairs.h")
    version = tuple(p.stat().st_mtime_ns for p in sources)
    if version == probe_version and os.path.isfile(probe):
        return
    subprocess.run(["/usr/bin/clang", "-O2", "-fobjc-arc", "-framework", "IOKit",
                    "-framework", "Foundation", str(sources[0]), "-o", probe+".new"],
                   check=True, timeout=30)
    os.replace(probe+".new", probe)
    probe_version = version
    current = None

def snapshot(force):
    global current, retry_at
    with lock:
        ensure_probe()
        now = time.monotonic()
        skip = current and not force and now < retry_at
        result = subprocess.check_output([probe, current["key"] if skip else ""], timeout=6)
        data = json.loads(result)
        boards = data["boards"]
        if len(boards) != 1:
            current = None
        elif skip and boards[0]["key"] == current["key"]:
            boards[0] = current
        else:
            current = boards[0]
            # Enumeration may finish before the firmware can answer EP0.
            retry_at = float("inf") if current.get("info") and current.get("serial") and current.get("interfaces") else now + 8
        return json.dumps(data).encode()

class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.headers.get("Host") != HOST:
            return self.send_error(403)
        if self.path == "/":
            body, mime = (HERE/"index.html").read_bytes(), "text/html"
        elif self.path in ("/scan", "/refresh"):
            if self.headers.get("X-Board-Read") != "1":
                return self.send_error(403)
            try:
                body, mime = snapshot(self.path == "/refresh"), "application/json"
            except (subprocess.SubprocessError, OSError, ValueError):
                return self.send_error(503)
        elif self.path == "/check":
            body, mime = b"chy-usb-id-v1", "text/plain"
        else:
            return self.send_error(404)
        self.send_response(200)
        self.send_header("Content-Type", mime+"; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Cross-Origin-Resource-Policy", "same-origin")
        self.send_header("Content-Security-Policy", "default-src 'none'; connect-src 'self'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; frame-ancestors 'none'; base-uri 'none'")
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass

def launch():
    if not os.getenv("USB_ID_NO_OPEN"):
        subprocess.run(["/usr/bin/open", URL], check=False)

if __name__ == "__main__":
    try:
        server = ThreadingHTTPServer(("127.0.0.1",8792), Handler)
    except OSError:
        with urllib.request.urlopen(URL+"check", timeout=2) as res:
            if res.read(32) != b"chy-usb-id-v1":
                raise
        launch()
        raise SystemExit
    with server, tempfile.TemporaryDirectory(prefix="chy-usb-") as tmp:
        probe = str(Path(tmp)/"read")
        ensure_probe()
        print("USB 識別檢測  " + URL + "\n按 Control+C 或關閉視窗停止。", flush=True)
        launch()
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass
