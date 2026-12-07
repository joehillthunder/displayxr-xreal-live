# XREAL Live View for DisplayXR

A live view, in glasses-free 3D on a Leia SR display, of where the person wearing **XREAL One** glasses is
looking. The glasses' own head tracking drives it.

- **Wearer's view:** the camera is the wearer's head. It turns, nods and tilts with the glasses, and the virtual
  screen stays anchored about 3 m ahead, the way the XREAL One pins its spatial screen. It uses a camera rig with
  fixed convergence on that screen.
- **Glasses:** a model of the glasses straddles the panel, facing you, and turns with the wearer's head like a
  mirror. It uses a display rig.

**Live page:** https://joehillthunder.github.io/displayxr-xreal-live/. It connects to a bridge on `localhost:8790`. With no bridge, it runs a simulated head sweep after 3 s (labelled as simulated; `?sim=0` turns that off).

It runs in the **DisplayXR Browser** (inline 3D, `@displayxr/inline3d` 1.60.1, vendored in `web/js/`). Any
other browser gets a flat 2D view.

## Run it (Windows, glasses on this PC)

1. Plug the XREAL One into the PC. Windows brings up a "UsbNcm Host Device" network adapter at `169.254.2.10`.
2. `start-live-view.bat` starts the bridge and opens `http://localhost:8790/` in the DisplayXR Browser.
   You can also run `python bridge/xreal_bridge.py` yourself.
3. Face the panel and press **R** to recenter. **1** and **2** switch views.

No glasses? `python bridge/xreal_bridge.py --sim` runs a scripted head sweep.

## Android

The page is the same on the **DisplayXR Browser for Android** (the `*-android-arm64.apk` release). The bridge
serves the page, so a phone or tablet on the same network opens the LAN address the bridge prints, for example
`http://192.168.1.20:8790/`. The glasses stay plugged into the PC. The page has to come from the bridge, not from
an `https://` site: an https page may not open `ws://` to a LAN address.

### Glasses plugged into a Leia SR Android device

`android/` is a small app, **XREAL Live View** (`com.displayxr.xreallive`). It does on the device what the Python
bridge does on Windows:

- it reads the One's IMU stream over the USB network link, with the same frame parser and Mahony fusion;
- it serves this repo's `web/` page, packed into the APK, plus the same `/ws` and `/status` on `http://localhost:8790/`.

The page needs no changes. **Open live view** opens it in the DisplayXR Browser, which weaves it on the device's SR
panel.

1. Install the DisplayXR Browser for Android and `android/build/xreal-live-view.apk`.
2. Plug the XREAL One into the device, open **XREAL Live View**, and tap **Start**, then **Open live view**.
3. The status screen shows what the device sees: XREAL on USB, its networks and interfaces, and which network the
   IMU socket went out on. **Simulated head** tests the page with no glasses.

Android keeps a routing table per network, so the app binds the IMU socket to the glasses' network. It picks the
one with an address or route in `169.254.2.0/24`, then any Ethernet or USB network, then the default route. It also
requests Ethernet and USB networks so the system keeps them up. three.js still comes from jsDelivr, so the device
needs internet access the first time.

Build it with the plain SDK tools (no Gradle). The script finds Unity's bundled Android SDK and JDK, or uses
`ANDROID_HOME` and `JAVA_HOME`:

```
pwsh android/build.ps1            # -> android/build/xreal-live-view.apk
pwsh android/build.ps1 -Install   # and adb install -r
```

`android/src/.../core/` is plain Java with no Android APIs. `android/desktop-test/DesktopMain.java` runs it on a PC
against real glasses (on port 8791, so it does not collide with the Python bridge):

```
javac -d out android/src/com/displayxr/xreallive/core/*.java android/desktop-test/DesktopMain.java
java -cp out DesktopMain --web web --seconds 10      # or --sim
```

**Verified on a Leia tablet** (Android 13). With the XREAL One in the tablet's USB-C port, Android
brings the glasses up as `eth0` (169.254.2.10, with DHCP from the glasses). The app binds to that network and streams at
1000 Hz, and the page is woven in the DisplayXR Browser.

**Tablet power manager:** the tablet's power manager freezes background apps about a minute after they leave the screen, even with a
foreground service, and that freezes the live view. Set *App info > Battery > Battery optimization > Background
running* to **Allowed** once. The app's **Background settings** button opens that page. Opening the app starts the
bridge, and so does plugging in the glasses (USB_DEVICE_ATTACHED). The tablet has one USB-C port, so read
diagnostics afterwards with `adb logcat -s XrealLive`.

## How the head tracking works

The XREAL One does not use the Air family's HID protocol. When plugged in it brings up a USB NCM network adapter
(glasses at `169.254.2.1`) and streams fixed **134-byte** frames on **TCP 52998**: magic `28 36`, a nanosecond
timestamp at byte 14, a frame type at byte 30 (`0x0B` IMU ≈1 kHz, `0x04` magnetometer), then float32 gyro (rad/s)
and accelerometer (m/s²) and temperature. The sensor frame is X right, Y down, Z forward. `--axes x,-y,-z` (the
default) maps it to three.js head space. A wearer checked turn, nod and tilt on the panel.

`bridge/xreal_bridge.py` uses only the Python standard library:
- it measures gyro bias while the glasses are still at start, and keeps re-learning it whenever they are still;
- it fuses with a Mahony filter (tilt corrected to gravity; yaw is gyro-only, because the in-frame magnetometer is unset);
- it sends `{q:[x,y,z,w], hz, status, …}` over a WebSocket at 120 Hz and serves `web/` on the same port (8790);
- `GET /status` returns one snapshot, and `--probe N` prints which axis is rotating, for checking axes on another unit;
- with `--nav` it also feeds the head pose to the DisplayXR runtime as its **navigation pose** (see below).

## Spectator view for any hosted app (`--nav`)

`python bridge/xreal_bridge.py --nav` streams the wearer's head orientation to the runtime's `net_input` provider
(loopback TCP 9427, wire protocol v1, `NAV` messages at 120 Hz). The runtime uses it as the navigation pose, so the
SR panel's camera follows the wearer in every **hosted** OpenXR app, with no change to the app. The pose is rotation
only (position sent as zero with the position bit set). **R** on the page also recenters the runtime rig.

It needs DisplayXR runtime **2.75.0 or later** (NAV support, runtime PR #2971) and the provider's navigation setting
on: `displayxr-cli input set net-input NAVIGATION 1`, or `DXR_INPUT_NET_INPUT_NAVIGATION=1` in the hosting
process. Web pages and apps that set their own camera through `XR_DXR_view_rig` do not follow the navigation pose yet
(an opt-in flag for that is being designed); this page keeps doing its own head tracking over the WebSocket.

The same protocol is in the DisplayXR XR-glasses plug-in as the `xreal-one` IMU backend
(`displayxr-glasses-plugin/src/drv_glasses/imu/imu_xreal_one.c`). There it world-locks DisplayXR apps shown on the
glasses themselves.

## Status (2026-12-07)

| | |
|---|---|
| XREAL One IMU over the network link | verified: 999 Hz, real unit 3318:0438 |
| Wearer's view, woven on Leia SR (Windows, 8K panel) | verified: `firstWoven`, runtime lease `weave: render`; a wearer confirmed all three rotation directions |
| Glasses view | renders, mirrored correctly (checked in 2D with the simulated head); not yet checked by a wearer |
| Android (DisplayXR Browser over LAN) | not tried: no Android device was attached |
| Android app, glasses on the device (`android/`) | verified on a Leia tablet (Android 13): glasses on `eth0`, IMU at 1000 Hz, page woven. Needs *Background running: Allowed* |
| Spectator nav feed (`--nav`) | run against runtime 2.75.0 (built from source) with an XREAL One: the feeder connects to `net_input` (proto v1) and the rig role moves to `Network navigation` in a hosted app. Not yet checked by watching the panel. |
| Glasses video | the glasses were on a data-only port (no DisplayPort alt mode), so Windows saw no XREAL monitor. To show anything *in* the glasses, use a USB-C port with DisplayPort (this PC's USB4 port) |
