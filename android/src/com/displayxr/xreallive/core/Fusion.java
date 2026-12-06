package com.displayxr.xreallive.core;

/**
 * Mahony complementary filter, a straight port of {@code bridge/xreal_bridge.py}'s Fusion.
 * Gyro integration with tilt corrected toward the accelerometer's gravity. Yaw is gyro-only (the
 * One's in-frame magnetometer is unset), so the gyro bias is measured while still at start and
 * re-learned slowly whenever the head is still.
 *
 * Frames: inputs are already in the head frame (x right, y up, z toward the wearer's back).
 * {@link #q} is head -> world as (w, x, y, z).
 */
public final class Fusion {
    static final double KP = 1.2;
    static final int CALIB_SAMPLES = 600; // ~0.6 s at 1 kHz

    public volatile double qw = 1, qx = 0, qy = 0, qz = 0;
    public volatile boolean ready = false;

    private final double[] bias = new double[3];
    private int calibN = 0;
    private final double[] gSum = new double[3], aSum = new double[3];
    private final double[] gMin = {1e9, 1e9, 1e9}, gMax = {-1e9, -1e9, -1e9};
    private long lastT = 0, stillSince = -1;

    /** @param t timestamp, ns; g gyro rad/s; a accel m/s^2 (both head frame). */
    public synchronized void update(long t, double[] g, double[] a) {
        if (!ready) {
            for (int i = 0; i < 3; i++) {
                gSum[i] += g[i]; aSum[i] += a[i];
                gMin[i] = Math.min(gMin[i], g[i]); gMax[i] = Math.max(gMax[i], g[i]);
            }
            if (++calibN >= CALIB_SAMPLES) {
                double spread = 0;
                for (int i = 0; i < 3; i++) {
                    double mean = gSum[i] / calibN;
                    spread = Math.max(spread, Math.max(gMax[i] - mean, mean - gMin[i]));
                }
                if (spread < 0.05) for (int i = 0; i < 3; i++) bias[i] = gSum[i] / calibN;
                double n = Math.sqrt(aSum[0] * aSum[0] + aSum[1] * aSum[1] + aSum[2] * aSum[2]);
                if (n == 0) n = 1;
                setFromTwo(aSum[0] / n, aSum[1] / n, aSum[2] / n, 0, 1, 0); // measured up -> world up
                ready = true;
                lastT = t;
            }
            return;
        }
        double dt = (t - lastT) * 1e-9;
        lastT = t;
        if (!(dt > 0 && dt < 0.05)) return;
        double gx = g[0] - bias[0], gy = g[1] - bias[1], gz = g[2] - bias[2];
        double an = Math.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]);
        double w = qw, x = qx, y = qy, z = qz;
        if (an > 7.0 && an < 12.5) {
            double ax = a[0] / an, ay = a[1] / an, az = a[2] / an;
            // world up (0,1,0) rotated into the head frame by the conjugate of q
            double[] u = rotate(w, -x, -y, -z, 0, 1, 0);
            double ex = ay * u[2] - az * u[1], ey = az * u[0] - ax * u[2], ez = ax * u[1] - ay * u[0];
            gx += KP * ex; gy += KP * ey; gz += KP * ez;
        }
        double mag = Math.sqrt(g[0] * g[0] + g[1] * g[1] + g[2] * g[2]);
        if (mag < 0.03 && an > 9.3 && an < 10.3) {
            if (stillSince < 0) stillSince = t;
            if (t - stillSince > 1_500_000_000L)
                for (int i = 0; i < 3; i++) bias[i] += (g[i] - bias[i]) * 0.002;
        } else {
            stillSince = -1;
        }
        double h = 0.5 * dt;
        // q * (1, gx*h, gy*h, gz*h)
        double bw = 1, bx = gx * h, by = gy * h, bz = gz * h;
        double nw = w * bw - x * bx - y * by - z * bz;
        double nx = w * bx + x * bw + y * bz - z * by;
        double ny = w * by - x * bz + y * bw + z * bx;
        double nz = w * bz + x * by - y * bx + z * bw;
        double nn = Math.sqrt(nw * nw + nx * nx + ny * ny + nz * nz);
        qw = nw / nn; qx = nx / nn; qy = ny / nn; qz = nz / nn;
    }

    /** Sets q directly (simulated head). */
    public synchronized void set(double w, double x, double y, double z) {
        qw = w; qx = x; qy = y; qz = z; ready = true;
    }

    private void setFromTwo(double ux, double uy, double uz, double vx, double vy, double vz) {
        double d = ux * vx + uy * vy + uz * vz;
        double cx = uy * vz - uz * vy, cy = uz * vx - ux * vz, cz = ux * vy - uy * vx;
        double w, x, y, z;
        if (d < -0.999999) {
            if (Math.abs(ux) < 0.9) { w = 0; x = 1; y = 0; z = 0; } else { w = 0; x = 0; y = 1; z = 0; }
        } else {
            w = 1 + d; x = cx; y = cy; z = cz;
        }
        double n = Math.sqrt(w * w + x * x + y * y + z * z);
        qw = w / n; qx = x / n; qy = y / n; qz = z / n;
    }

    static double[] rotate(double w, double x, double y, double z, double vx, double vy, double vz) {
        // v' = v + 2w(r x v) + 2 r x (r x v), r = (x,y,z), q unit
        double tx = 2 * (y * vz - z * vy), ty = 2 * (z * vx - x * vz), tz = 2 * (x * vy - y * vx);
        return new double[] {
            vx + w * tx + (y * tz - z * ty),
            vy + w * ty + (z * tx - x * tz),
            vz + w * tz + (x * ty - y * tx)
        };
    }
}
