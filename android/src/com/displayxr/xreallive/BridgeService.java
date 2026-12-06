package com.displayxr.xreallive;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.AssetManager;
import android.os.Build;
import android.os.IBinder;

import com.displayxr.xreallive.core.PoseServer;
import com.displayxr.xreallive.core.PoseState;
import com.displayxr.xreallive.core.SimHead;
import com.displayxr.xreallive.core.XrealOneReader;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;

/**
 * Foreground service: reads the XREAL One's IMU on this device and serves the live-view page plus
 * the pose WebSocket on http://localhost:8790/, the same surface as bridge/xreal_bridge.py on
 * Windows. The DisplayXR Browser for Android opens that page and weaves it on the device's SR panel.
 */
public final class BridgeService extends Service {
    static final int PORT = 8790;
    static final String EXTRA_SIM = "sim";
    private static final String CHANNEL = "bridge";

    /** Single process; the activity reads these to show status. */
    static volatile BridgeService instance;
    volatile PoseState state;
    volatile PoseServer server;
    volatile GlassesNet net;
    volatile String error;
    private Runnable source;

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        boolean sim = intent != null && intent.getBooleanExtra(EXTRA_SIM, false);
        goForeground(sim);
        stopWorkers();
        instance = this;
        error = null;
        state = new PoseState(sim ? "simulated" : "XREAL One");
        net = new GlassesNet(this);
        if (sim) {
            source = new SimHead(state);
        } else {
            net.requestWired();
            source = new XrealOneReader(state, net);
        }
        startThread(source, "xreal-source");
        AssetManager am = getAssets();
        server = new PoseServer(state, rel -> readAsset(am, "web/" + rel), InetAddress.getLoopbackAddress(), PORT, 120);
        try {
            server.open();
            startThread(server, "xreal-server");
        } catch (IOException e) {
            error = "port " + PORT + " is busy: " + e.getMessage();
        }
        return START_STICKY;
    }

    private static byte[] readAsset(AssetManager am, String path) {
        try (InputStream in = am.open(path)) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[16384];
            int n;
            while ((n = in.read(b)) > 0) o.write(b, 0, n);
            return o.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    private static void startThread(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    private void goForeground(boolean sim) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "XREAL bridge", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("XREAL live view")
                .setContentText(sim ? "Simulated head on localhost:" + PORT : "Head tracking on localhost:" + PORT)
                .setContentIntent(open)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(1, n);
        }
    }

    private void stopWorkers() {
        if (source instanceof XrealOneReader) ((XrealOneReader) source).stop();
        if (source instanceof SimHead) ((SimHead) source).stop();
        source = null;
        if (server != null) server.stop();
        server = null;
        if (net != null) net.release();
    }

    @Override public void onDestroy() {
        stopWorkers();
        instance = null;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
