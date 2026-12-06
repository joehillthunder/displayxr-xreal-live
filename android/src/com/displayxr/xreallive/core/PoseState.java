package com.displayxr.xreallive.core;

import java.util.Locale;

/** Shared state between the IMU reader and the server; snapshot() is the bridge's JSON. */
public final class PoseState {
    public volatile Fusion fusion = new Fusion();
    public volatile String status = "starting";
    public volatile int hz = 0;
    public final String model;
    private volatile float[] accel; // last accel, head frame
    private volatile float temp = Float.NaN;

    public PoseState(String model) { this.model = model; }

    void setRaw(double[] a, float t) {
        accel = new float[] {(float) a[0], (float) a[1], (float) a[2]};
        temp = t;
    }

    /** Same fields as xreal_bridge.py's snapshot(): q is [x, y, z, w] in the three.js frame. */
    public String snapshot() {
        Fusion f = fusion;
        float[] a = accel;
        StringBuilder sb = new StringBuilder(200);
        sb.append(String.format(Locale.ROOT, "{\"q\":[%.6f,%.6f,%.6f,%.6f],\"ready\":%b,",
                f.qx, f.qy, f.qz, f.qw, f.ready));
        sb.append("\"status\":\"").append(status.replace("\\", "\\\\").replace("\"", "\\\"")).append("\",");
        sb.append("\"hz\":").append(hz).append(',');
        sb.append("\"temp\":").append(Float.isNaN(temp) ? "null" : String.format(Locale.ROOT, "%.1f", temp)).append(',');
        if (a == null) sb.append("\"accel\":null,");
        else sb.append(String.format(Locale.ROOT, "\"accel\":[%.2f,%.2f,%.2f],", a[0], a[1], a[2]));
        sb.append("\"model\":\"").append(model).append("\",");
        sb.append(String.format(Locale.ROOT, "\"t\":%.3f}", System.currentTimeMillis() / 1000.0));
        return sb.toString();
    }
}
