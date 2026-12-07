package com.displayxr.xreallive;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.displayxr.xreallive.core.PoseState;

import java.util.List;
import java.util.Locale;

/** Start/stop the bridge, open the live view in the DisplayXR Browser, and show diagnostics. */
public final class MainActivity extends Activity {
    private static final String URL = "http://localhost:" + BridgeService.PORT + "/";
    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView status, diag;
    private CheckBox sim;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("XREAL Live View bridge");
        title.setTextSize(22);
        col.addView(title);

        TextView help = new TextView(this);
        help.setText("Plug the XREAL One into this device, tap Start, then Open live view. The page runs in the "
                + "DisplayXR Browser and shows the wearer's view in 3D on this screen. Press R in the page (or its "
                + "Recenter button) while the wearer faces the screen.");
        col.addView(help);

        sim = new CheckBox(this);
        sim.setText("Simulated head (no glasses)");
        col.addView(sim);

        LinearLayout row = new LinearLayout(this);
        Button start = new Button(this), stop = new Button(this), open = new Button(this);
        start.setText("Start");
        stop.setText("Stop");
        open.setText("Open live view");
        row.addView(start);
        row.addView(stop);
        row.addView(open);
        col.addView(row);

        // Some Android tablets' power managers freeze background apps after ~1 min even with a foreground
        // service, which stops the bridge: the app's own "Background running" must be Allowed.
        TextView bgNote = new TextView(this);
        bgNote.setText("If the view freezes after a minute: App info > Battery > Battery optimization > "
                + "Background running > Allowed (the tablet's power manager).");
        col.addView(bgNote);
        Button bg = new Button(this);
        bg.setText("Background settings");
        bg.setOnClickListener(v -> startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName()))));
        col.addView(bg);

        status = new TextView(this);
        status.setTextSize(16);
        status.setPadding(0, pad, 0, pad / 2);
        col.addView(status);

        diag = new TextView(this);
        diag.setTypeface(Typeface.MONOSPACE);
        diag.setTextSize(12);
        col.addView(diag);

        ScrollView sv = new ScrollView(this);
        sv.addView(col, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(sv);

        start.setOnClickListener(v -> startBridge());
        stop.setOnClickListener(v -> stopService(new Intent(this, BridgeService.class)));
        open.setOnClickListener(v -> openLiveView());

        // The bridge runs whenever the app is opened: after a reboot the service is gone, and a
        // page left open in the browser would otherwise wait on a bridge nobody restarted.
        if (BridgeService.instance == null) startBridge();
        if (isGlassesAttach(getIntent())) moveTaskToBack(true);

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {"android.permission.POST_NOTIFICATIONS"}, 1);
        }
    }

    /**
     * Glasses plugged in while the app is open (singleTask): restart the IMU reader so it retries
     * now, and step aside so the live view in the browser stays in front.
     */
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (isGlassesAttach(intent)) {
            BridgeService s = BridgeService.instance;
            if (s == null || s.state == null || !"simulated".equals(s.state.model)) startBridge();
            moveTaskToBack(true);
        }
    }

    private static boolean isGlassesAttach(Intent i) {
        return i != null && "android.hardware.usb.action.USB_DEVICE_ATTACHED".equals(i.getAction());
    }

    private void startBridge() {
        Intent i = new Intent(this, BridgeService.class).putExtra(BridgeService.EXTRA_SIM, sim.isChecked());
        startForegroundService(i);
    }

    /** Prefer an installed DisplayXR browser; otherwise let the user pick. */
    private void openLiveView() {
        if (BridgeService.instance == null) startBridge();
        Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(URL));
        List<ResolveInfo> handlers = getPackageManager().queryIntentActivities(view, PackageManager.MATCH_ALL);
        for (ResolveInfo r : handlers) {
            String pkg = r.activityInfo.packageName;
            if (pkg.toLowerCase(Locale.ROOT).contains("displayxr")) {
                view.setPackage(pkg);
                startActivity(view);
                return;
            }
        }
        Toast.makeText(this, "DisplayXR Browser not found; pick a browser (3D needs the DisplayXR Browser)", Toast.LENGTH_LONG).show();
        startActivity(Intent.createChooser(view, "Open live view"));
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            BridgeService s = BridgeService.instance;
            if (s == null || s.state == null) {
                status.setText("Stopped");
                diag.setText("");
            } else {
                PoseState st = s.state;
                StringBuilder sb = new StringBuilder();
                sb.append(st.model).append(": ").append(st.status).append(" · ").append(st.hz).append(" Hz");
                sb.append("\nPage: ").append(URL);
                if (s.server != null) sb.append(" · ").append(s.server.wsClients).append(" viewer(s)");
                if (s.error != null) sb.append("\n").append(s.error);
                status.setText(sb);
                diag.setText((s.net != null ? s.net.describe() : "") + "\n\n" + st.snapshot());
            }
            ui.postDelayed(this, 500);
        }
    };

    @Override protected void onResume() { super.onResume(); ui.post(tick); }
    @Override protected void onPause() { ui.removeCallbacks(tick); super.onPause(); }
}
