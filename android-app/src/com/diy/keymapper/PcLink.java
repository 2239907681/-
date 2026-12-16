package com.diy.keymapper;

import android.content.Context;

import org.json.JSONObject;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.Set;

/** 手机和电脑之间新增的键位同步通道。现有 USB/COM 协议不变。 */
final class PcLink {
    static final int DISCOVERY_PORT = 47820;
    static final int TCP_PORT = 47821;
    static final String DISCOVERY_TEXT = "KMSCREEN1";
    static final int DISCOVERY_PROTO = 1;

    static final int HELLO = 1, PROFILE = 2, SHOT = 3, UPDATE = 4, RESULT = 5,
            ACCEPT = 6, REJECT = 7, PING = 8, PONG = 9, BYE = 10;
    private static final int MAX_FRAME = 128 * 1024 * 1024;

    static final class Peer {
        InetAddress address;
        int port = TCP_PORT;
        String name = "";
    }

    static final class Frame {
        int type;
        byte[] data;
    }

    private PcLink() {}

/** 在同一局域网广播，寻找打开了电脑端「手机键位编辑」页的电脑。 */
    static Peer discover() throws IOException {
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket();
            sock.setBroadcast(true);
            sock.setSoTimeout(450);
            byte[] query = DISCOVERY_TEXT.getBytes(StandardCharsets.US_ASCII);
            Set<InetAddress> to = new LinkedHashSet<>();
            try {
                Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
                while (all != null && all.hasMoreElements()) {
                    NetworkInterface ni = all.nextElement();
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                        InetAddress b = ia.getBroadcast();
                        if (b != null) to.add(b);
                    }
                }
            } catch (Exception ignored) { }
            to.add(InetAddress.getByName("255.255.255.255"));
            for (InetAddress a : to) sock.send(new DatagramPacket(query, query.length, a, DISCOVERY_PORT));
            long deadline = System.currentTimeMillis() + 3500;
            while (System.currentTimeMillis() < deadline) {
                byte[] buf = new byte[512];
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(p);
                } catch (SocketTimeoutException e) {
                    continue;
                }
                try {
                    String s = new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.UTF_8);
                    JSONObject o = new JSONObject(s);
                    if (o.optInt("proto", 0) != DISCOVERY_PROTO) continue;
                    Peer peer = new Peer();
                    peer.address = p.getAddress();
                    peer.port = o.optInt("port", TCP_PORT);
                    peer.name = o.optString("name", "");
                    if (peer.address != null && peer.port > 0) return peer;
                } catch (Exception ignored) { }
            }
            return null;
        } finally {
            if (sock != null) sock.close();
        }
    }

    static void writeFrame(OutputStream out, int type, byte[] data) throws IOException {
        data = data == null ? new byte[0] : data;
        byte[] head = new byte[5];
        head[0] = (byte) (data.length & 0xFF);
        head[1] = (byte) ((data.length >> 8) & 0xFF);
        head[2] = (byte) ((data.length >> 16) & 0xFF);
        head[3] = (byte) ((data.length >> 24) & 0xFF);
        head[4] = (byte) type;
        out.write(head);
        if (data.length > 0) out.write(data);
        out.flush();
    }

    /** 回传 null 表示对方正常关闭；其它错误丢 IOException。 */
    static Frame readFrame(InputStream in) throws IOException {
        int b0 = in.read();
        if (b0 < 0) return null;
        int b1 = need(in), b2 = need(in), b3 = need(in), type = need(in);
        long len = (b0 & 0xFFL) | ((b1 & 0xFFL) << 8) | ((b2 & 0xFFL) << 16) | ((b3 & 0xFFL) << 24);
        if (len > MAX_FRAME) throw new IOException("电脑发来的数据太大");
        byte[] data = new byte[(int) len];
        int off = 0;
        while (off < data.length) {
            int n = in.read(data, off, data.length - off);
            if (n < 0) throw new EOFException();
            off += n;
        }
        Frame f = new Frame();
        f.type = type; f.data = data;
        return f;
    }

    private static int need(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) throw new EOFException();
        return b;
    }

    static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder(d.length * 2);
            for (byte x : d) b.append(String.format("%02x", x & 0xFF));
            return b.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String appVersion(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    static JSONObject json(byte[] b) throws Exception {
        return new JSONObject(new String(b, StandardCharsets.UTF_8));
    }

    static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static String connectName(InetSocketAddress a) {
        return a == null || a.getAddress() == null ? "?" : String.valueOf(a.getAddress().getHostAddress());
    }
}
