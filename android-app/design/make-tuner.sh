#!/bin/sh
# 把 APP 背景圖嵌進參數調節網頁（瀏覽器不允許 WebGL 讀本機檔案，所以要內嵌）。換背景圖後重跑一次。
cd "$(dirname "$0")"
python3 - <<'PY'
import base64
w = base64.b64encode(open('../res/drawable-nodpi/wallpaper.jpg', 'rb').read()).decode()
s = open('glass-tuner.template.html', encoding='utf-8').read().replace('__WALLPAPER__', 'data:image/jpeg;base64,' + w)
open('glass-tuner.html', 'w', encoding='utf-8').write(s)
PY
echo "$(pwd)/glass-tuner.html"
