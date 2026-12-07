#!/usr/bin/env python3
"""XREAL One head-tracking bridge for the DisplayXR live view.

Standard library only. It reads the glasses' IMU over their USB network link, fuses gyro +
accelerometer into a head orientation, and serves that orientation over a WebSocket plus the web
page itself over HTTP, on one port.

    python xreal_bridge.py                 # glasses on this PC, page at http://localhost:8790/
    python xreal_bridge.py --sim           # no glasses: a scripted head sweep
    python xreal_bridge.py --probe 20      # print the dominant gyro axis per 0.25 s (axis check)
    python xreal_bridge.py --nav           # also drive the DisplayXR runtime's navigation pose

XREAL One / One Pro protocol (read off the wire, 2026-12-06): once plugged in, the glasses bring
up a USB NCM network adapter (host 169.254.2.10, glasses 169.254.2.1) and stream fixed 134-byte
little-endian frames on TCP 52998:
    [0:2]   magic 28 36
    [14:22] u64 timestamp, ns
    [30]    frame type: 0x0B = IMU (~1 kHz), 0x04 = magnetometer (~400 Hz)
    IMU:    [34:46] gyro xyz rad/s, [46:58] accel xyz m/s^2, [58:70] mag (unset, -3200), [70:74] temp C

Output frame (sent to the page): three.js convention, x right, y up, z toward the wearer's back;
the wearer looks down -z. `--axes` maps sensor axes onto it (default x,-y,-z: the IMU is x right,
y down, z forward, and its accelerometer reads +g upward at rest).
"""
import argparse, asyncio, base64, hashlib, json, math, mimetypes, os, select, socket, struct, sys, threading, time

FRAME = 134
MAGIC = b"\x28\x36"
HERE = os.path.dirname(os.path.abspath(__file__))
WEB = os.path.normpath(os.path.join(HERE, "..", "web"))


# ---- quaternion helpers (w, x, y, z) -------------------------------------------------------------
def qmul(a, b):
    aw, ax, ay, az = a; bw, bx, by, bz = b
    return (aw*bw - ax*bx - ay*by - az*bz, aw*bx + ax*bw + ay*bz - az*by,
            aw*by - ax*bz + ay*bw + az*bx, aw*bz + ax*by - ay*bx + az*bw)

def qnorm(q):
    n = math.sqrt(sum(c*c for c in q)) or 1.0
    return tuple(c/n for c in q)

def qrot(q, v):  # rotate vector v by q
    w, x, y, z = q
    p = qmul(qmul(q, (0.0, *v)), (w, -x, -y, -z))
    return p[1:]

def q_from_two(u, v):  # shortest rotation taking unit u to unit v
    d = sum(a*b for a, b in zip(u, v))
    c = (u[1]*v[2]-u[2]*v[1], u[2]*v[0]-u[0]*v[2], u[0]*v[1]-u[1]*v[0])
    if d < -0.999999:
        return (0.0, 1.0, 0.0, 0.0) if abs(u[0]) < 0.9 else (0.0, 0.0, 1.0, 0.0)
    return qnorm((1.0 + d, *c))


class Fusion:
    """Mahony complementary filter: gyro integration, tilt corrected toward the accelerometer's
    gravity. Yaw is gyro-only (the One's in-frame magnetometer is unset), so the bias matters: it is
    measured while still at start and re-learned slowly whenever the head is still."""
    KP, KI = 1.2, 0.0

    def __init__(self):
        self.q = (1.0, 0.0, 0.0, 0.0)   # head -> world
        self.bias = [0.0, 0.0, 0.0]
        self.calib = []                 # samples for the start-up bias
        self.ready = False
        self.last_t = None
        self.still_since = None

    def update(self, t, g, a):
        if not self.ready:
            self.calib.append((g, a))
            if len(self.calib) >= 600:    # ~0.6 s
                gs = [c[0] for c in self.calib]
                mean = [sum(v[i] for v in gs)/len(gs) for i in range(3)]
                spread = max(max(abs(v[i]-mean[i]) for v in gs) for i in range(3))
                if spread < 0.05:          # still enough to trust as bias
                    self.bias = mean
                am = [sum(c[1][i] for c in self.calib)/len(self.calib) for i in range(3)]
                n = math.sqrt(sum(c*c for c in am)) or 1
                # start level: world up (0,1,0) == measured up
                self.q = q_from_two(tuple(c/n for c in am), (0.0, 1.0, 0.0))
                self.ready = True
                self.last_t = t
            return
        dt = (t - self.last_t) * 1e-9
        self.last_t = t
        if not (0 < dt < 0.05):
            return
        gx, gy, gz = (g[i] - self.bias[i] for i in range(3))
        an = math.sqrt(sum(c*c for c in a))
        if 7.0 < an < 12.5:   # only trust the accelerometer near 1 g
            ax, ay, az = (c/an for c in a)
            # world up expressed in the head frame
            w, x, y, z = self.q
            ux, uy, uz = qrot((w, -x, -y, -z), (0.0, 1.0, 0.0))
            ex, ey, ez = ay*uz - az*uy, az*ux - ax*uz, ax*uy - ay*ux
            gx += self.KP*ex; gy += self.KP*ey; gz += self.KP*ez
        # slow bias learning while still
        mag = math.sqrt(sum(c*c for c in g))
        if mag < 0.03 and 9.3 < an < 10.3:
            self.still_since = self.still_since or t
            if t - self.still_since > 1.5e9:
                for i in range(3):
                    self.bias[i] += (g[i] - self.bias[i]) * 0.002
        else:
            self.still_since = None
        h = 0.5*dt
        dq = (1.0, gx*h, gy*h, gz*h)
        self.q = qnorm(qmul(self.q, dq))


def parse_axes(spec):
    out = []
    for tok in spec.split(","):
        tok = tok.strip().lower()
        sign = -1.0 if tok.startswith("-") else 1.0
        out.append(("xyz".index(tok[-1]), sign))
    if sorted(i for i, _ in out) != [0, 1, 2]:
        raise SystemExit("--axes must be a signed permutation of x,y,z, e.g. x,-y,-z")
    return out


class Source(threading.Thread):
    def __init__(self, args, state):
        super().__init__(daemon=True)
        self.args, self.state = args, state
        self.axes = parse_axes(args.axes)

    def map(self, v):
        return tuple(v[i]*s for i, s in self.axes)

    def run(self):
        if self.args.sim:
            return self.run_sim()
        while True:
            try:
                self.state["status"] = "connecting"
                with socket.create_connection((self.args.host, self.args.port), timeout=3) as s:
                    s.settimeout(2)
                    self.state["status"] = "streaming"
                    self.stream(s)
            except OSError as e:
                self.state["status"] = f"no glasses ({e.__class__.__name__}) - retrying"
                self.state["fusion"] = Fusion()
                time.sleep(1.0)

    def stream(self, s):
        buf = b""
        count, t0 = 0, time.time()
        while True:
            d = s.recv(65536)
            if not d:
                raise ConnectionResetError
            buf += d
            i = 0
            while True:
                j = buf.find(MAGIC, i)
                if j < 0 or j + FRAME > len(buf):
                    buf = buf[j:] if j >= 0 else b""
                    break
                f = buf[j:j+FRAME]
                i = j + FRAME
                if f[30] != 0x0B:
                    continue
                ts = struct.unpack_from("<Q", f, 14)[0]
                v = struct.unpack_from("<6f", f, 34)
                temp = struct.unpack_from("<f", f, 70)[0]
                g, a = self.map(v[0:3]), self.map(v[3:6])
                self.state["fusion"].update(ts, g, a)
                self.state["raw"] = (g, a, temp)
                count += 1
                if self.args.probe:
                    self.probe(ts, g)
            now = time.time()
            if now - t0 >= 1.0:
                self.state["hz"] = round(count/(now - t0))
                count, t0 = 0, now

    def probe(self, ts, g):
        p = self.state.setdefault("probe", {"t": ts, "acc": [0.0, 0.0, 0.0]})
        for k in range(3):
            p["acc"][k] += g[k] * 1e-3
        if ts - p["t"] > 2.5e8:
            acc = p["acc"]
            k = max(range(3), key=lambda k: abs(acc[k]))
            if abs(acc[k]) > 0.05:
                print(f"{time.strftime('%H:%M:%S')} rot about head {'+' if acc[k] > 0 else '-'}{'xyz'[k]}  "
                      f"[{acc[0]:+.2f} {acc[1]:+.2f} {acc[2]:+.2f}] rad", flush=True)
            p["t"], p["acc"] = ts, [0.0, 0.0, 0.0]

    def run_sim(self):
        self.state["status"] = "simulated head"
        f = Fusion(); f.ready = True
        self.state["fusion"] = f
        t0 = time.time()
        while True:
            t = time.time() - t0
            yaw = 0.9*math.sin(t*0.45); pitch = 0.25*math.sin(t*0.31)
            qy = (math.cos(yaw/2), 0.0, math.sin(yaw/2), 0.0)
            qx = (math.cos(pitch/2), math.sin(pitch/2), 0.0, 0.0)
            f.q = qmul(qy, qx)
            self.state["hz"] = 1000
            time.sleep(0.004)


# ---- DisplayXR runtime navigation feed (--nav) ---------------------------------------------------
# The runtime's net_input provider (runtime PR #2971, with its NAVIGATION setting = 1) takes a rig
# pose from a local process over loopback TCP. Feeding it the wearer's head orientation makes the
# panel's camera follow the wearer in every hosted app: a spectator view, with no new DLL.
# Wire format v1, as specified by displayxr-runtime scripts/net_input_feeder.py / net_input_proto.h.
NAV_MAGIC, NAV_VERSION, MSG_NAV = 0x49525844, 1, 3          # "DXRI"
NAV_HELLO = struct.Struct("<II")
NAV_MSG = struct.Struct("<IB3xq13fI")
assert NAV_MSG.size == 72
NAV_POSITION_VALID, NAV_ORIENTATION_VALID = 1 << 0, 1 << 1


class NavFeeder(threading.Thread):
    """Streams the fused head pose to net_input as NAV messages. Frame F (+Y up, -Z forward,
    gravity-aligned) is the bridge's output frame, so the quaternion goes across unchanged. The
    XREAL One gives rotation only: position is sent as zeros with the position bit set, as the
    protocol asks of a rotation-only source. Reconnects if the runtime is not running yet."""

    def __init__(self, args, state):
        super().__init__(daemon=True)
        self.args, self.state = args, state

    def run(self):
        state = self.state
        while True:
            try:
                state["nav"] = "connecting"
                with socket.create_connection(("127.0.0.1", self.args.nav_port), timeout=3) as s:
                    s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                    s.sendall(NAV_HELLO.pack(NAV_MAGIC, NAV_VERSION))
                    hello = b""
                    while len(hello) < NAV_HELLO.size:
                        d = s.recv(NAV_HELLO.size - len(hello))
                        if not d:
                            raise ConnectionResetError
                        hello += d
                    magic, version = NAV_HELLO.unpack(hello)
                    if magic != NAV_MAGIC or version != NAV_VERSION:
                        state["nav"] = f"handshake mismatch (0x{magic:08x} v{version})"
                        time.sleep(5.0)
                        continue
                    state["nav"] = "feeding"
                    s.settimeout(2)
                    self.feed(s)
            except OSError as e:
                state["nav"] = f"no runtime on 127.0.0.1:{self.args.nav_port} ({e.__class__.__name__}) - retrying"
                time.sleep(1.0)

    def feed(self, s):
        period = 1.0 / self.args.nav_rate
        prev_q, prev_t = None, None
        while True:
            while select.select([s], [], [], 0)[0]:   # provider may send HAPTIC frames back: drain
                if s.recv(4096) == b"":
                    raise ConnectionResetError
            f = self.state["fusion"]
            now = time.monotonic_ns()
            if f.ready:
                w, x, y, z = f.q
                av = (0.0, 0.0, 0.0)
                if prev_q is not None and now > prev_t:   # world-frame angular velocity from dq
                    pw, px, py, pz = prev_q
                    dw, dx, dy, dz = qmul((w, x, y, z), (pw, -px, -py, -pz))
                    if dw < 0:
                        dw, dx, dy, dz = -dw, -dx, -dy, -dz
                    k = 2.0 / ((now - prev_t) * 1e-9)
                    av = (dx*k, dy*k, dz*k)
                prev_q, prev_t = (w, x, y, z), now
                pkt = NAV_MSG.pack(MSG_NAV, NAV_POSITION_VALID | NAV_ORIENTATION_VALID, now,
                                   0.0, 0.0, 0.0, x, y, z, w, 0.0, 0.0, 0.0, *av,
                                   self.state["recenter"] & 0xFFFFFFFF)
                s.sendall(pkt)
                self.state["nav_sent"] = self.state.get("nav_sent", 0) + 1
            time.sleep(period)


# ---- HTTP + WebSocket on one port ----------------------------------------------------------------
GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

def ws_frame(text):
    data = text.encode()
    n = len(data)
    hdr = bytes([0x81, n]) if n < 126 else bytes([0x81, 126]) + struct.pack(">H", n)
    return hdr + data


async def handle(reader, writer, state, args):
    try:
        head = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), 10)
    except Exception:
        writer.close(); return
    lines = head.decode("latin-1").split("\r\n")
    try:
        method, path, _ = lines[0].split(" ", 2)
    except ValueError:
        writer.close(); return
    hdrs = {k.strip().lower(): v.strip() for k, v in (l.split(":", 1) for l in lines[1:] if ":" in l)}
    if hdrs.get("upgrade", "").lower() == "websocket":
        key = hdrs.get("sec-websocket-key", "")
        acc = base64.b64encode(hashlib.sha1((key + GUID).encode()).digest()).decode()
        writer.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                      f"Sec-WebSocket-Accept: {acc}\r\n\r\n").encode())
        await writer.drain()
        await ws_loop(reader, writer, state, args)
        return
    path = path.split("?", 1)[0]
    if path == "/status":
        body, ctype, code = json.dumps(snapshot(state)).encode(), "application/json", "200 OK"
    elif path == "/recenter":   # the page's R key: also recenters the runtime rig under --nav
        state["recenter"] += 1
        body, ctype, code = json.dumps({"recenter": state["recenter"]}).encode(), "application/json", "200 OK"
    else:
        rel = "index.html" if path in ("/", "") else path.lstrip("/")
        full = os.path.normpath(os.path.join(WEB, rel))
        if not full.startswith(WEB) or not os.path.isfile(full):
            body, ctype, code = b"not found", "text/plain", "404 Not Found"
        else:
            with open(full, "rb") as fh:
                body = fh.read()
            ctype = mimetypes.guess_type(full)[0] or "application/octet-stream"
            if full.endswith(".js"):
                ctype = "text/javascript"
            code = "200 OK"
    writer.write((f"HTTP/1.1 {code}\r\nContent-Type: {ctype}\r\nContent-Length: {len(body)}\r\n"
                  "Cache-Control: no-store\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n").encode() + body)
    await writer.drain()
    writer.close()


def snapshot(state):
    f = state["fusion"]
    w, x, y, z = f.q
    raw = state.get("raw")
    return {"q": [round(x, 6), round(y, 6), round(z, 6), round(w, 6)], "ready": f.ready,
            "status": state["status"], "hz": state.get("hz", 0),
            "temp": round(raw[2], 1) if raw else None,
            "accel": [round(c, 2) for c in raw[1]] if raw else None,
            "model": state["model"], "nav": state.get("nav"), "nav_sent": state.get("nav_sent", 0),
            "t": time.time()}


async def ws_loop(reader, writer, state, args):
    async def reader_task():
        # we only need to notice the client going away (and honour ping/close minimally)
        while True:
            b = await reader.read(1024)
            if not b:
                return
    rt = asyncio.ensure_future(reader_task())
    period = 1.0 / args.rate
    try:
        while not rt.done():
            writer.write(ws_frame(json.dumps(snapshot(state))))
            await writer.drain()
            await asyncio.sleep(period)
    except (ConnectionError, OSError):
        pass
    finally:
        rt.cancel()
        writer.close()


def lan_ips():
    ips = set()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith(("127.", "169.254.")):
                ips.add(ip)
    except OSError:
        pass
    return sorted(ips)


async def main_async(args):
    state = {"fusion": Fusion(), "status": "starting", "model": "simulated" if args.sim else "XREAL One",
             "recenter": 0}
    Source(args, state).start()
    if args.nav:
        NavFeeder(args, state).start()
    if args.probe:
        await asyncio.sleep(args.probe)
        return
    server = await asyncio.start_server(lambda r, w: handle(r, w, state, args), args.bind, args.http_port)
    print(f"XREAL live-view bridge: http://localhost:{args.http_port}/", flush=True)
    for ip in lan_ips():
        print(f"  from another device (Android): http://{ip}:{args.http_port}/", flush=True)
    async with server:
        while True:
            await asyncio.sleep(5)
            s = snapshot(state)
            nav = f", runtime nav: {s['nav']} ({s['nav_sent']} sent)" if args.nav else ""
            print(f"  {s['status']}, {s['hz']} Hz, ready={s['ready']}{nav}", flush=True)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--host", default="169.254.2.1", help="glasses address on the USB network link")
    ap.add_argument("--port", type=int, default=52998, help="glasses IMU port")
    ap.add_argument("--http-port", type=int, default=8790)
    ap.add_argument("--bind", default="0.0.0.0", help="0.0.0.0 lets an Android device on the LAN connect")
    ap.add_argument("--rate", type=float, default=120, help="WebSocket updates per second")
    ap.add_argument("--axes", default="x,-y,-z", help="sensor -> head axis map (signed permutation)")
    ap.add_argument("--sim", action="store_true", help="no glasses: scripted head motion")
    ap.add_argument("--probe", type=float, default=0, help="seconds: print gyro axis activity, no server")
    ap.add_argument("--nav", action="store_true",
                    help="also feed the head pose to the DisplayXR runtime's net_input as its navigation "
                         "pose (spectator view for hosted apps; needs net_input NAVIGATION=1)")
    ap.add_argument("--nav-port", type=int, default=9427, help="net_input loopback port")
    ap.add_argument("--nav-rate", type=float, default=120, help="NAV messages per second")
    args = ap.parse_args()
    try:
        asyncio.run(main_async(args))
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
