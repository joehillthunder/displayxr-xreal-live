package com.displayxr.xreallive.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * HTTP + WebSocket on one port, the same surface as bridge/xreal_bridge.py:
 * GET / and the page's files, GET /status (one JSON snapshot), and a WebSocket on /ws that pushes
 * the snapshot at {@code rate} Hz. The page (web/app.js) connects to ws://<its own host>/ws, so it
 * works unchanged when this serves it.
 */
public final class PoseServer implements Runnable {
    /** Where the page's files come from (APK assets on Android, the repo's web/ on desktop). */
    public interface Assets {
        /** @param path relative, e.g. "index.html" or "js/inline3d.js"; null if missing. */
        byte[] read(String path) throws IOException;
    }

    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private final PoseState state;
    private final Assets assets;
    private final InetAddress bind;
    private final int port;
    private final double rate;
    private volatile ServerSocket server;
    private volatile boolean running = true;
    public volatile int wsClients = 0;

    public PoseServer(PoseState state, Assets assets, InetAddress bind, int port, double rate) {
        this.state = state; this.assets = assets; this.bind = bind; this.port = port; this.rate = rate;
    }

    /** Binds now, so a port clash is reported to the caller instead of inside the thread. */
    public void open() throws IOException {
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new java.net.InetSocketAddress(bind, port));
        server = ss;
    }

    public void stop() {
        running = false;
        ServerSocket ss = server;
        if (ss != null) try { ss.close(); } catch (IOException ignored) {}
    }

    @Override public void run() {
        try {
            if (server == null) open();
            while (running) {
                Socket c = server.accept();
                Thread t = new Thread(() -> handle(c), "xreal-http");
                t.setDaemon(true);
                t.start();
            }
        } catch (IOException e) {
            if (running) state.status = "server error: " + e.getMessage();
        }
    }

    private void handle(Socket c) {
        try (Socket s = c) {
            s.setSoTimeout(10000);
            s.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();
            String head = readHead(in);
            if (head == null) return;
            String[] lines = head.split("\r\n");
            String[] req = lines[0].split(" ");
            if (req.length < 2) return;
            Map<String, String> h = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int k = lines[i].indexOf(':');
                if (k > 0) h.put(lines[i].substring(0, k).trim().toLowerCase(Locale.ROOT), lines[i].substring(k + 1).trim());
            }
            if ("websocket".equalsIgnoreCase(h.getOrDefault("upgrade", ""))) {
                String key = h.getOrDefault("sec-websocket-key", "");
                String acc = Base64.getEncoder().encodeToString(
                        MessageDigest.getInstance("SHA-1").digest((key + GUID).getBytes(StandardCharsets.US_ASCII)));
                out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + acc + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();
                wsLoop(s, in, out);
                return;
            }
            String path = req[1];
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            byte[] body;
            String ctype, code = "200 OK";
            if (path.equals("/status")) {
                body = state.snapshot().getBytes(StandardCharsets.UTF_8);
                ctype = "application/json";
            } else {
                String rel = path.equals("/") || path.isEmpty() ? "index.html" : path.substring(1);
                byte[] data = rel.contains("..") ? null : assets.read(rel);
                if (data == null) {
                    body = "not found".getBytes(StandardCharsets.US_ASCII);
                    ctype = "text/plain";
                    code = "404 Not Found";
                } else {
                    body = data;
                    ctype = mime(rel);
                }
            }
            out.write(("HTTP/1.1 " + code + "\r\nContent-Type: " + ctype + "\r\nContent-Length: " + body.length
                    + "\r\nCache-Control: no-store\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
        } catch (Exception ignored) {
            // client went away
        }
    }

    private void wsLoop(Socket s, InputStream in, OutputStream out) throws IOException, InterruptedException {
        wsClients++;
        // A reader thread only notices the client going away (close frame or EOF).
        final boolean[] gone = {false};
        Thread r = new Thread(() -> {
            try {
                s.setSoTimeout(0);
                byte[] b = new byte[1024];
                while (true) {
                    int n = in.read(b);
                    if (n < 0) break;
                    if (n > 0 && (b[0] & 0x0f) == 0x8) break; // close frame
                }
            } catch (IOException ignored) {}
            gone[0] = true;
        }, "xreal-ws-read");
        r.setDaemon(true);
        r.start();
        long period = (long) (1e9 / rate);
        try {
            long next = System.nanoTime();
            while (running && !gone[0]) {
                out.write(frame(state.snapshot()));
                out.flush();
                next += period;
                long sleep = next - System.nanoTime();
                if (sleep > 0) Thread.sleep(sleep / 1_000_000L, (int) (sleep % 1_000_000L));
                else next = System.nanoTime();
            }
        } finally {
            wsClients--;
        }
    }

    static byte[] frame(String text) {
        byte[] d = text.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream o = new ByteArrayOutputStream(d.length + 4);
        o.write(0x81);
        if (d.length < 126) o.write(d.length);
        else { o.write(126); o.write(d.length >> 8); o.write(d.length & 0xff); }
        o.write(d, 0, d.length);
        return o.toByteArray();
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int m = 0, c;
        while ((c = in.read()) >= 0) {
            b.write(c);
            m = (c == '\r' && (m == 0 || m == 2)) ? m + 1 : (c == '\n' && (m == 1 || m == 3)) ? m + 1 : 0;
            if (m == 4) return b.toString("ISO-8859-1");
            if (b.size() > 16384) return null;
        }
        return null;
    }

    static String mime(String p) {
        String l = p.toLowerCase(Locale.ROOT);
        if (l.endsWith(".html")) return "text/html; charset=utf-8";
        if (l.endsWith(".js") || l.endsWith(".mjs")) return "text/javascript";
        if (l.endsWith(".css")) return "text/css";
        if (l.endsWith(".json")) return "application/json";
        if (l.endsWith(".wasm")) return "application/wasm";
        if (l.endsWith(".png")) return "image/png";
        if (l.endsWith(".jpg") || l.endsWith(".jpeg")) return "image/jpeg";
        if (l.endsWith(".svg")) return "image/svg+xml";
        if (l.endsWith(".glb")) return "model/gltf-binary";
        return "application/octet-stream";
    }
}
