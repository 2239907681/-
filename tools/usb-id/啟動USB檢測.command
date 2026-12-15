#!/bin/bash
cd "$(dirname "$0")" || exit 1
/usr/bin/python3 server.py || { echo '啟動失敗，請檢查 Xcode 命令列工具與本機連接埠 8792。'; read -r; exit 1; }
