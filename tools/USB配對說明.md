# B 板 USB 配對

目前有原配對及 50 組測試配對。usb-models.csv 為對照表，保留 HYA 產品名。跨模式重複值 27C6:0112、27C6:01E1、06CB:3220 由 0x4E 確認模式。隨機模式從全部 51 組抽取，關閉後回到首列。單組時不輪換，也不顯示輪換開關。新增一組時請保留首列以便回退。
每列依序是已分配給本產品的 VID、Android PID、iOS PID，均為四位十六進位。相同 VID 只會更換 PID。上電採樣可能重複，同次供電的軟重啟沿用配對。

1. 修改 `tools/usb-pairs.json`，在主專案執行 `python3 tools/usb_pairs.py`。此步同步兩個 Android 工作樹、B 板頭檔及檢測網頁。
2. 執行 `python3 tools/usb_pairs.py --check`、`python3 tests/usb_pairs.py` 和 `sh tests/run.sh`。模擬資料只在暫存目錄中使用。
3. 更新版本號並重新建置。先更新支援 P4 的 Android APP，重啟 USB 檢測服務與批量工具，再更新 B 板。Windows 走 COM 和 ROM，識別碼未改。
4. 新增配對後，板端網頁「USB 識別」可開關輪換。APP 不認板時從熱點網頁關閉配對輪換，重啟恢復首列。不要清除 NVS。
5. 逐組測試插入授權、鍵位讀寫、HDMI、切換模式與燒錄前板號核對。未知或不符的回覆不可用於燒錄。舊版僅保留原配對、原產品名與 MAC 序號的相容路徑。0x4E 為板型辨識，沒有密碼學驗證能力。
