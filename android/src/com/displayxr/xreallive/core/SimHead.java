package com.displayxr.xreallive.core;

/** Scripted head sweep (same curve as the Python bridge's --sim), for testing without glasses. */
public final class SimHead implements Runnable {
    private final PoseState state;
    private volatile boolean running = true;

    public SimHead(PoseState state) { this.state = state; }

    public void stop() { running = false; }

    @Override public void run() {
        state.status = "simulated head";
        Fusion f = new Fusion();
        state.fusion = f;
        long t0 = System.nanoTime();
        while (running) {
            double t = (System.nanoTime() - t0) * 1e-9;
            double yaw = 0.9 * Math.sin(t * 0.45), pitch = 0.25 * Math.sin(t * 0.31);
            double cy = Math.cos(yaw / 2), sy = Math.sin(yaw / 2), cp = Math.cos(pitch / 2), sp = Math.sin(pitch / 2);
            // qy(yaw about y) * qx(pitch about x)
            f.set(cy * cp, cy * sp, sy * cp, -sy * sp);
            state.hz = 1000;
            try { Thread.sleep(4); } catch (InterruptedException e) { return; }
        }
    }
}
