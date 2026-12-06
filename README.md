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

**Glasses plugged into the Android device itself** needs code on the device that reads their IMU. The One brings up
the same USB network link there, so the reader in `bridge/` and the DisplayXR glasses plug-in's `xreal-one`
backend (plain sockets) both port over. It has not been built or tried on Android yet.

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
- `GET /status` returns one snapshot, and `--probe N` prints which axis is rotating, for checking axes on another unit.

The same protocol is in the DisplayXR XR-glasses plug-in as the `xreal-one` IMU backend
(`displayxr-glasses-plugin/src/drv_glasses/imu/imu_xreal_one.c`). There it world-locks DisplayXR apps shown on the
glasses themselves.

## Status (2026-12-06)

| | |
|---|---|
| XREAL One IMU over the network link | verified: 999 Hz, real unit 3318:0438 |
| Wearer's view, woven on Leia SR (Windows, 8K panel) | verified: `firstWoven`, runtime lease `weave: render`; a wearer confirmed all three rotation directions |
| Glasses view | renders, mirrored correctly (checked in 2D with the simulated head); not yet checked by a wearer |
| Android (DisplayXR Browser over LAN) | not tried: no Android device was attached |
| Glasses video | the glasses were on a data-only port (no DisplayPort alt mode), so Windows saw no XREAL monitor. To show anything *in* the glasses, use a USB-C port with DisplayPort (this PC's USB4 port) |
