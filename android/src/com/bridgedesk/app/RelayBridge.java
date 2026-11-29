package com.bridgedesk.app;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLEncoder;
import java.security.SecureRandom;
import java.util.Base64;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Reach the paired PC from anywhere through the user's Cloudflare relay (see /relay), with no
 * fixed IP or port forwarding.
 *
 * A tiny proxy listens on 127.0.0.1 (loopback only). Each connection to it becomes one relay
 * WebSocket to the PC's hub. Aria's existing pinned-TLS code then connects to 127.0.0.1:port as if
 * it were the PC, so the TLS session, certificate pin and access key run end to end through
 * Cloudflare and the relay only sees ciphertext. {@link #host}/{@link #port} pick the route:
 * straight to the PC when it answers on the network, otherwise the relay.
 */
public final class RelayBridge {
    private RelayBridge() {}

    private static ServerSocket server;
    private static volatile String relay, hubId, join;

    // route cache: "is the PC reachable directly?"
    private static volatile long checkedAt;
    private static volatile boolean directOk;
    private static volatile String checkedFor = "";
    private static final long CHECK_MS = 20_000;

    /** Host to connect to for the paired PC (blocks briefly for a reachability probe; call off the UI thread). */
    public static String host(Store st) { return viaRelay(st) ? "127.0.0.1" : st.host(); }
    public static int port(Store st) {
        if (!viaRelay(st)) return st.port();
        try { return ensure(st); } catch (IOException e) { return st.port(); }
    }

    /** True when this turn should go through the relay. */
    public static boolean viaRelay(Store st) {
        if (!st.hasRelay()) return false;
        String h = st.host();
        if (h.isEmpty() || "relay".equals(h)) return true;
        String key = h + ":" + st.port();
        long now = System.currentTimeMillis();
        if (key.equals(checkedFor) && now - checkedAt < CHECK_MS) return !directOk;
        boolean ok = false;
        try (Socket s = new Socket()) { s.connect(new InetSocketAddress(h, st.port()), 1500); ok = true; } catch (Exception ignored) {}
        directOk = ok; checkedAt = now; checkedFor = key;
        return !ok;
    }

    /** Forget the cached route (e.g. after a network change or a failed connect). */
    public static void recheck() { checkedAt = 0; }

    /** Last decided route, without probing (safe on the UI thread). */
    public static boolean lastWasRelay(Store st) {
        if (!st.hasRelay()) return false;
        String h = st.host();
        return h.isEmpty() || "relay".equals(h) || (checkedAt > 0 && !directOk);
    }

    private static synchronized int ensure(Store st) throws IOException {
        relay = st.relayHost(); hubId = st.relayId(); join = st.relayJoin();
        if (server != null && !server.isClosed()) return server.getLocalPort();
        server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        final ServerSocket ss = server;
        Thread t = new Thread(() -> {
            while (!ss.isClosed()) {
                try {
                    Socket local = ss.accept();
                    new Thread(() -> serve(local), "relay-conn").start();
                } catch (IOException e) { if (ss.isClosed()) return; }
            }
        }, "relay-bridge");
        t.setDaemon(true);
        t.start();
        return server.getLocalPort();
    }

    public static synchronized void stop() {
        if (server != null) { try { server.close(); } catch (IOException ignored) {} server = null; }
    }

    private static void serve(Socket local) {
        SSLSocket ws = null;
        try {
            local.setTcpNoDelay(true);
            ws = openWs(relay, "/v1/connect/" + hubId + "?t=" + URLEncoder.encode(join, "UTF-8"));
            final SSLSocket w = ws;
            final InputStream wsIn = new BufferedInputStream(w.getInputStream(), 65536);
            final OutputStream wsOut = w.getOutputStream();
            final OutputStream localOut = local.getOutputStream();
            Thread down = new Thread(() -> {
                try { readFrames(wsIn, wsOut, localOut); } catch (IOException ignored) {}
                try { local.close(); } catch (IOException ignored) {}
                try { w.close(); } catch (IOException ignored) {}
            }, "relay-down");
            down.start();
            InputStream localIn = local.getInputStream();
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = localIn.read(buf)) > 0) writeFrame(wsOut, 0x2, buf, n);
            writeFrame(wsOut, 0x8, new byte[]{0x03, (byte) 0xE8}, 2); // close 1000
        } catch (IOException e) {
            recheck();
        } finally {
            try { local.close(); } catch (IOException ignored) {}
            if (ws != null) { try { ws.close(); } catch (IOException ignored) {} }
        }
    }

    // ---------- minimal RFC 6455 client over normal (CA-verified) TLS ----------

    private static SSLSocket openWs(String host, String path) throws IOException {
        SSLSocket s = (SSLSocket) SSLSocketFactory.getDefault().createSocket();
        s.connect(new InetSocketAddress(host, 443), 15000);
        javax.net.ssl.SSLParameters p = s.getSSLParameters();
        p.setEndpointIdentificationAlgorithm("HTTPS"); // verify the relay's real certificate + hostname
        s.setSSLParameters(p);
        s.startHandshake();
        s.setTcpNoDelay(true);
        byte[] nonce = new byte[16];
        new SecureRandom().nextBytes(nonce);
        String req = "GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + Base64.getEncoder().encodeToString(nonce) + "\r\nSec-WebSocket-Version: 13\r\n\r\n";
        OutputStream out = s.getOutputStream();
        out.write(req.getBytes("UTF-8"));
        out.flush();
        InputStream in = s.getInputStream();
        String status = line(in);
        if (status == null || !status.contains(" 101")) {
            s.close();
            if (status != null && status.contains(" 503")) throw new IOException("PC is offline (not connected to the relay)");
            throw new IOException("relay refused: " + status);
        }
        while (true) { String l = line(in); if (l == null || l.isEmpty()) break; }
        return s;
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') return sb.toString().replace("\r", "");
            sb.append((char) c);
            if (sb.length() > 8192) throw new IOException("header too long");
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** Write one masked frame (client → server frames must be masked). */
    private static void writeFrame(OutputStream out, int opcode, byte[] data, int len) throws IOException {
        byte[] mask = new byte[4];
        new SecureRandom().nextBytes(mask);
        int hl = len < 126 ? 2 : len < 65536 ? 4 : 10;
        byte[] f = new byte[hl + 4 + len];
        f[0] = (byte) (0x80 | opcode);
        if (len < 126) f[1] = (byte) (0x80 | len);
        else if (len < 65536) { f[1] = (byte) (0x80 | 126); f[2] = (byte) (len >> 8); f[3] = (byte) len; }
        else { f[1] = (byte) (0x80 | 127); for (int i = 0; i < 8; i++) f[2 + i] = (byte) (((long) len) >> (56 - 8 * i)); }
        System.arraycopy(mask, 0, f, hl, 4);
        for (int i = 0; i < len; i++) f[hl + 4 + i] = (byte) (data[i] ^ mask[i & 3]);
        synchronized (out) { out.write(f); out.flush(); }
    }

    /** Copy binary frames from the relay to the local socket; answer pings; stop on close. */
    private static void readFrames(InputStream in, OutputStream wsOut, OutputStream localOut) throws IOException {
        byte[] hdr = new byte[8];
        while (true) {
            int b0 = in.read(), b1 = in.read();
            if (b0 < 0 || b1 < 0) return;
            int op = b0 & 0x0F;
            long len = b1 & 0x7F;
            if (len == 126) { readFully(in, hdr, 2); len = ((hdr[0] & 0xFF) << 8) | (hdr[1] & 0xFF); }
            else if (len == 127) { readFully(in, hdr, 8); len = 0; for (int i = 0; i < 8; i++) len = (len << 8) | (hdr[i] & 0xFF); }
            byte[] mask = null;
            if ((b1 & 0x80) != 0) { mask = new byte[4]; readFully(in, mask, 4); }
            if (len > (16 << 20)) throw new IOException("frame too large");
            byte[] payload = new byte[(int) len];
            readFully(in, payload, (int) len);
            if (mask != null) for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
            switch (op) {
                case 0x0: case 0x2: localOut.write(payload); localOut.flush(); break;
                case 0x8: return;
                case 0x9: writeFrame(wsOut, 0xA, payload, payload.length); break;
                default: break; // text / pong: ignore
            }
        }
    }

    private static void readFully(InputStream in, byte[] b, int n) throws IOException {
        int off = 0;
        while (off < n) { int r = in.read(b, off, n - off); if (r < 0) throw new IOException("eof"); off += r; }
    }
}
