package com.displayxr.xreallive;

import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;

import com.displayxr.xreallive.core.XrealOneReader;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Finds the XREAL One's USB network link on Android and opens the IMU socket on it.
 *
 * On Windows the One's USB NCM function becomes a network adapter (PC 169.254.2.10, glasses
 * 169.254.2.1). Android keeps a routing table per network, so a plain socket to 169.254.2.1 goes out
 * the default network (Wi-Fi) and fails: the socket has to be bound to the glasses' network. This
 * class picks that network (an address or route in 169.254.2.0/24, else any wired/USB network),
 * requests Ethernet/USB networks so the system keeps them up, and tries every candidate.
 */
final class GlassesNet implements XrealOneReader.Opener {
    static final int XREAL_VID = 0x3318;
    private static final int TRANSPORT_USB = 8; // NetworkCapabilities.TRANSPORT_USB, API 31

    private final ConnectivityManager cm;
    private final UsbManager usb;
    private final List<ConnectivityManager.NetworkCallback> callbacks = new ArrayList<>();
    volatile String lastPath = "-";

    GlassesNet(Context ctx) {
        cm = ctx.getSystemService(ConnectivityManager.class);
        usb = ctx.getSystemService(UsbManager.class);
    }

    /** Ask the system to bring up / keep wired and USB networks, which may hold the glasses' link. */
    void requestWired() {
        int[] transports = {NetworkCapabilities.TRANSPORT_ETHERNET, TRANSPORT_USB};
        for (int tr : transports) {
            try {
                NetworkRequest req = new NetworkRequest.Builder()
                        .addTransportType(tr)
                        .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build();
                ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback();
                cm.requestNetwork(req, cb);
                callbacks.add(cb);
            } catch (RuntimeException ignored) {
                // transport unknown on this OS version, or not permitted
            }
        }
    }

    void release() {
        for (ConnectivityManager.NetworkCallback cb : callbacks) {
            try { cm.unregisterNetworkCallback(cb); } catch (RuntimeException ignored) {}
        }
        callbacks.clear();
    }

    @Override public Socket open(String host, int port, int timeoutMs) throws IOException {
        InetSocketAddress dst = new InetSocketAddress(host, port);
        IOException last = null;
        for (Network n : candidates()) {
            Socket s = new Socket();
            try {
                n.bindSocket(s);
                s.connect(dst, timeoutMs);
                lastPath = "network " + n + " (" + ifaceOf(n) + ")";
                return s;
            } catch (IOException e) {
                last = e;
                try { s.close(); } catch (IOException ignored) {}
            }
        }
        // Last resort: the default route (works if the OS put 169.254.2.0/24 in the main table).
        Socket s = new Socket();
        try {
            s.connect(dst, timeoutMs);
            lastPath = "default route";
            return s;
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) {}
            if (last == null) last = e;
        }
        lastPath = "-";
        throw new IOException(glassesOnUsb() ? "glasses on USB but no network link to " + host : "no XREAL on USB", last);
    }

    /** Networks most likely to hold the glasses first. */
    List<Network> candidates() {
        List<Network> best = new ArrayList<>(), wired = new ArrayList<>();
        for (Network n : cm.getAllNetworks()) {
            LinkProperties lp = cm.getLinkProperties(n);
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            if (lp == null) continue;
            if (inGlassesSubnet(lp)) { best.add(n); continue; }
            boolean isWired = nc != null && (nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) || nc.hasTransport(TRANSPORT_USB));
            String ifc = lp.getInterfaceName();
            if (isWired || (ifc != null && (ifc.startsWith("usb") || ifc.startsWith("eth") || ifc.startsWith("ncm")))) wired.add(n);
        }
        best.addAll(wired);
        return best;
    }

    private static boolean inGlassesSubnet(LinkProperties lp) {
        for (LinkAddress la : lp.getLinkAddresses()) {
            if (la.getAddress() instanceof Inet4Address && la.getAddress().getHostAddress().startsWith("169.254.2.")) return true;
        }
        try {
            InetAddress g = InetAddress.getByName(XrealOneReader.HOST);
            for (RouteInfo r : lp.getRoutes()) {
                if (r.getDestination() != null && r.getDestination().getPrefixLength() > 0 && r.matches(g)) return true;
            }
        } catch (IOException ignored) {}
        return false;
    }

    private String ifaceOf(Network n) {
        LinkProperties lp = cm.getLinkProperties(n);
        return lp != null ? String.valueOf(lp.getInterfaceName()) : "?";
    }

    boolean glassesOnUsb() {
        try {
            for (UsbDevice d : usb.getDeviceList().values()) if (d.getVendorId() == XREAL_VID) return true;
        } catch (RuntimeException ignored) {}
        return false;
    }

    /** Human-readable diagnostics for the status screen. */
    String describe() {
        StringBuilder sb = new StringBuilder();
        sb.append("USB: ");
        boolean any = false;
        try {
            for (UsbDevice d : usb.getDeviceList().values()) {
                any = true;
                sb.append(String.format("%04x:%04x %s; ", d.getVendorId(), d.getProductId(),
                        d.getVendorId() == XREAL_VID ? "(XREAL)" : String.valueOf(d.getProductName())));
            }
        } catch (RuntimeException e) { sb.append(e.getMessage()); }
        if (!any) sb.append("no devices (or the USB port is not in host mode)");
        sb.append("\nNetworks:");
        for (Network n : cm.getAllNetworks()) {
            LinkProperties lp = cm.getLinkProperties(n);
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            sb.append("\n  ").append(lp != null ? lp.getInterfaceName() : "?");
            if (nc != null) {
                if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) sb.append(" wifi");
                if (nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) sb.append(" cell");
                if (nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) sb.append(" ethernet");
                if (nc.hasTransport(TRANSPORT_USB)) sb.append(" usb");
            }
            if (lp != null) for (LinkAddress la : lp.getLinkAddresses()) sb.append(' ').append(la);
            if (lp != null && inGlassesSubnet(lp)) sb.append("  <- glasses");
        }
        sb.append("\nInterfaces:");
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (ni.isLoopback()) continue;
                sb.append("\n  ").append(ni.getName()).append(ni.isUp() ? " up" : " down");
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address) sb.append(' ').append(a.getHostAddress());
                }
            }
        } catch (Exception e) { sb.append(' ').append(e.getClass().getSimpleName()); }
        sb.append("\nIMU socket path: ").append(lastPath);
        return sb.toString();
    }
}
