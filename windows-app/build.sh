#!/bin/bash
# 在 Mac／Linux 上用專案內的 zig（.tools/zig）交叉編譯 Windows 版。產物：build/keymapper-pc.exe
set -e
cd "$(dirname "$0")"
ROOT=..
ZIG="$ROOT/.tools/zig/zig"
T="-target x86_64-windows-gnu"
DEFS="-DUNICODE -D_UNICODE -U_WIN32_WINNT -D_WIN32_WINNT=0x0A00 -DWINVER=0x0A00 -DNTDDI_VERSION=0x0A000006"
mkdir -p build
"$ZIG" cc $T -O2 -c "$ROOT/common/kmlink/kmlink.c" -I"$ROOT/common/kmlink" -o build/kmlink.o
"$ZIG" rc /:output-format coff /i src src/icon.rc build/icon.o
"$ZIG" c++ $T -O2 -std=c++17 $DEFS -I"$ROOT/common/kmlink" -Wall -Wno-unused-parameter -Wno-missing-braces \
  src/main.cpp src/io.cpp src/gfx.cpp src/widgets.cpp src/flash.cpp src/net.cpp src/update.cpp src/keyedit.cpp build/kmlink.o build/icon.o \
  -ld3d11 -ldxgi -ld2d1 -ldwrite -ldwmapi -lsetupapi -lwinmm -lws2_32 -lole32 -luuid -luser32 -lgdi32 -ladvapi32 -lshell32 -lwinhttp -lbcrypt -lwindowscodecs \
  -Wl,--subsystem,windows -o build/keymapper-pc.exe
ls -l build/keymapper-pc.exe
