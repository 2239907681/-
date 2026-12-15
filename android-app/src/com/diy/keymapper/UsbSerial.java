package com.diy.keymapper;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.io.IOException;

/**
 * CDC-ACM 的 USB 串口：ESP32-S3 下載模式的 USB-Serial-JTAG（303A:1001），以及開發板 COM 口的 CH343（1A86:55D3）。
 * 只做燒錄要用的：鮑率、DTR／RTS、收發。
 */
final class UsbSerial implements EspRom.Port {
    static final int ESP_VID = 0x303A, ESP_ROM_PID = 0x1001;

    private final UsbDeviceConnection conn;
    private final UsbInterface control, data;
    private final UsbEndpoint in, out;

    private UsbSerial(UsbDeviceConnection conn, UsbInterface control, UsbInterface data, UsbEndpoint in, UsbEndpoint out) {
        this.conn = conn; this.control = control; this.data = data; this.in = in; this.out = out;
    }

    /** 有 CDC 資料介面（類別 0x0A）且有兩個 bulk 端點的裝置。 */
    static boolean isSerial(UsbDevice d) { return dataInterface(d) != null; }

    static boolean isEspRom(UsbDevice d) { return d.getVendorId() == ESP_VID && d.getProductId() == ESP_ROM_PID; }

    private static UsbInterface dataInterface(UsbDevice d) {
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface f = d.getInterface(i);
            if (f.getInterfaceClass() != UsbConstants.USB_CLASS_CDC_DATA) continue;
            int bulk = 0;
            for (int k = 0; k < f.getEndpointCount(); k++) if (f.getEndpoint(k).getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) bulk++;
            if (bulk >= 2) return f;
        }
        return null;
    }

    static UsbSerial open(UsbManager usb, UsbDevice d) throws IOException {
        UsbInterface data = dataInterface(d), control = null;
        if (data == null) throw new IOException("這個 USB 裝置不是 CDC 串口");
        for (int i = 0; i < d.getInterfaceCount(); i++)
            if (d.getInterface(i).getInterfaceClass() == UsbConstants.USB_CLASS_COMM) { control = d.getInterface(i); break; }
        UsbEndpoint in = null, out = null;
        for (int k = 0; k < data.getEndpointCount(); k++) {
            UsbEndpoint e = data.getEndpoint(k);
            if (e.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
            if (e.getDirection() == UsbConstants.USB_DIR_IN) in = e; else out = e;
        }
        UsbDeviceConnection c = usb.openDevice(d);
        if (c == null) throw new IOException("打不開 USB 裝置（沒有權限？）");
        if (control != null) c.claimInterface(control, true);
        if (!c.claimInterface(data, true)) { c.close(); throw new IOException("USB 介面被占用"); }
        return new UsbSerial(c, control, data, in, out);
    }

    private int ctrlIndex() { return control != null ? control.getId() : 0; }

    void baud(int rate) throws IOException {
        byte[] coding = {(byte) rate, (byte) (rate >> 8), (byte) (rate >> 16), (byte) (rate >> 24), 0, 0, 8};
        if (conn.controlTransfer(0x21, 0x20, 0, ctrlIndex(), coding, coding.length, 1000) < 0) throw new IOException("設定鮑率失敗");
    }

    @Override public void lines(boolean dtr, boolean rts) throws IOException {
        if (conn.controlTransfer(0x21, 0x22, (dtr ? 1 : 0) | (rts ? 2 : 0), ctrlIndex(), null, 0, 1000) < 0) throw new IOException("設定 DTR／RTS 失敗");
    }

    @Override public void write(byte[] b) throws IOException {
        int off = 0;
        while (off < b.length) {
            int n = Math.min(16384, b.length - off);
            byte[] chunk = off == 0 && n == b.length ? b : java.util.Arrays.copyOfRange(b, off, off + n);
            int w = conn.bulkTransfer(out, chunk, n, 3000);
            if (w <= 0) throw new IOException("USB 寫入失敗（線被拔掉？）");
            off += w;
        }
    }

    @Override public int read(byte[] b, int timeoutMs) {
        int n = conn.bulkTransfer(in, b, b.length, Math.max(1, timeoutMs));
        return Math.max(0, n);
    }

    void close() {
        try {
            if (data != null) conn.releaseInterface(data);
            if (control != null) conn.releaseInterface(control);
        } catch (RuntimeException ignored) {
        }
        conn.close();
    }
}
