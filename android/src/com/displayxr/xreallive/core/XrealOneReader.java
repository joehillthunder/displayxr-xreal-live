package com.displayxr.xreallive.core;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Reads the XREAL One / One Pro IMU stream and feeds {@link PoseState}.
 *
 * Protocol (same as bridge/xreal_bridge.py and the glasses plug-in's imu_xreal_one.c): the glasses
 * bring up a USB NCM network link (glasses 169.254.2.1) and stream fixed 134-byte little-endian
 * frames on TCP 52998: magic 28 36, u64 ns timestamp @14, type @30 (0x0B IMU ~1 kHz, 0x04 mag),
 * IMU gyro xyz f32 rad/s @34, accel xyz f32 m/s^2 @46, temp f32 @70. Sensor frame X right, Y down,
 * Z forward; head frame = (x, -y, -z).
 */
public final class XrealOneReader implements Runnable {
    public static final String HOST = "169.254.2.1";
    public static final int PORT = 52998;
    static final int FRAME = 134;

    /** Opens the TCP connection to the glasses (Android binds it to the USB network). */
    public interface Opener {
        Socket open(String host, int port, int timeoutMs) throws IOException;
    }

    private final PoseState state;
    private final Opener opener;
    private volatile boolean running = true;
    private volatile Socket current;

    public XrealOneReader(PoseState state, Opener opener) {
        this.state = state;
        this.opener = opener;
    }

    public void stop() {
        running = false;
        Socket s = current;
        if (s != null) try { s.close(); } catch (IOException ignored) {}
    }

    @Override public void run() {
        while (running) {
            try {
                state.status = "connecting";
                Socket s = opener.open(HOST, PORT, 3000);
                current = s;
                s.setSoTimeout(2000);
                state.status = "streaming";
                stream(s.getInputStream());
            } catch (IOException e) {
                if (!running) break;
                state.status = "no glasses (" + e.getClass().getSimpleName()
                        + (e.getMessage() != null ? ": " + e.getMessage() : "") + ") - retrying";
                state.fusion = new Fusion();
                state.hz = 0;
                try { Thread.sleep(1000); } catch (InterruptedException ie) { return; }
            } finally {
                Socket s = current;
                current = null;
                if (s != null) try { s.close(); } catch (IOException ignored) {}
            }
        }
    }

    private void stream(InputStream in) throws IOException {
        byte[] buf = new byte[1 << 16];
        int len = 0;
        ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
        double[] g = new double[3], a = new double[3];
        int count = 0;
        long t0 = System.nanoTime();
        while (running) {
            if (len == buf.length) len = 0; // garbage with no magic; drop it
            int n = in.read(buf, len, buf.length - len);
            if (n < 0) throw new IOException("glasses closed the stream");
            len += n;
            int i = 0;
            while (true) {
                int j = findMagic(buf, i, len);
                if (j < 0) { i = len > 0 && buf[len - 1] == 0x28 ? len - 1 : len; break; }
                if (j + FRAME > len) { i = j; break; }
                i = j + FRAME;
                if ((buf[j + 30] & 0xff) != 0x0B) continue;
                long ts = bb.getLong(j + 14);
                float gx = bb.getFloat(j + 34), gy = bb.getFloat(j + 38), gz = bb.getFloat(j + 42);
                float ax = bb.getFloat(j + 46), ay = bb.getFloat(j + 50), az = bb.getFloat(j + 54);
                g[0] = gx; g[1] = -gy; g[2] = -gz;
                a[0] = ax; a[1] = -ay; a[2] = -az;
                state.fusion.update(ts, g, a);
                state.setRaw(a, bb.getFloat(j + 70));
                count++;
            }
            if (i > 0) {
                System.arraycopy(buf, i, buf, 0, len - i);
                len -= i;
            }
            long now = System.nanoTime();
            if (now - t0 >= 1_000_000_000L) {
                state.hz = (int) Math.round(count * 1e9 / (now - t0));
                count = 0;
                t0 = now;
            }
        }
    }

    static int findMagic(byte[] b, int from, int to) {
        for (int k = from; k + 1 < to; k++) if (b[k] == 0x28 && b[k + 1] == 0x36) return k;
        return -1;
    }
}
