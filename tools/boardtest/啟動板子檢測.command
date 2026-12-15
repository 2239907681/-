#!/bin/bash
# 雙擊啟動本機板子檢測網頁（http://127.0.0.1:8791/）。關掉這個終端機視窗就停止。
cd "$(dirname "$0")" || exit 1
PY="$(cd ../.. && pwd)/.tools/espressif/python_env/idf5.5_py3.9_env/bin/python"
[ -x "$PY" ] || { echo "找不到 ESP-IDF 的 Python：$PY"; read -r; exit 1; }
if [ ! -x usbprobe ] || [ usbprobe.c -nt usbprobe ] || [ ../../touch-side/main/usb_pairs.h -nt usbprobe ]; then
  clang -O2 -framework IOKit -framework CoreFoundation usbprobe.c -o usbprobe || { echo "編譯 usbprobe 失敗"; read -r; exit 1; }
fi
exec "$PY" boardtest.py
