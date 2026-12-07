// XREAL Live View: the XREAL One wearer's head pose, live, in inline 3D on a DisplayXR display.
//
// Two modes:
//   view    a CAMERA rig: the app camera IS the wearer's head (pose from the bridge), so the panel
//           shows what the wearer is facing: a world around them with the virtual screen the
//           XREAL One anchors ~3 m ahead. Fixed convergence on that screen (comfort rule 4).
//   glasses a DISPLAY rig: a model of the glasses straddles the glass, facing the viewer, and
//           turns with the wearer's head, like a mirror.
//
// The pose arrives over a WebSocket from bridge/xreal_bridge.py (three.js frame, quaternion
// [x,y,z,w]). The page and the bridge share a host when the bridge serves the page, which is also
// how an Android device on the LAN reaches it (an https page may not open ws:// to a LAN address).

import * as THREE from 'three';
import { createInline3D, cameraRigComfortFactor, sceneBufferSize } from '@displayxr/inline3d';
import { EyeCamera, cameraRigFromCamera, displayRig } from '@displayxr/inline3d/three';

const $ = (id) => document.getElementById(id);
const canvas = $('stage');
const params = new URLSearchParams(location.search);

const S = {
  mode: params.get('mode') === 'glasses' ? 'glasses' : 'view',
  fov: 40,              // vertical, degrees
  eyeHeight: 1.6,
  screenDist: 3.0,      // the anchored virtual screen, and the convergence distance
  depth: 0.85,          // share of the comfort zone the scene fills
};

// ---- head pose from the bridge ---------------------------------------------------------------
const head = {
  raw: new THREE.Quaternion(),   // as reported (head -> world)
  zero: new THREE.Quaternion(),  // inverse yaw captured at recenter
  rel: new THREE.Quaternion(),   // zero * raw: what the scene uses
  have: false, needCenter: true, hz: 0, status: '', t: 0,
};
function recenter() {
  head.needCenter = true;
  // When the bridge serves the page, also recenter the runtime rig it feeds (bridge --nav).
  if (location.port === '8790') fetch('/recenter').catch(() => {});
}
function applyPose(q) {
  head.raw.set(q[0], q[1], q[2], q[3]);
  if (head.needCenter) {
    // yaw-only recenter: keep the horizon level, face the current heading forward (-z)
    const fwd = new THREE.Vector3(0, 0, -1).applyQuaternion(head.raw);
    const yaw = Math.atan2(-fwd.x, -fwd.z);
    head.zero.setFromAxisAngle(new THREE.Vector3(0, 1, 0), -yaw);
    head.needCenter = false;
  }
  head.rel.copy(head.zero).multiply(head.raw);
  head.have = true;
}

function bridgeUrl() {
  const p = params.get('bridge');
  if (p) return `ws://${p}`;
  if (location.protocol === 'http:' && location.host) return `ws://${location.host}/ws`;
  return 'ws://localhost:8790/ws';
}
let ws = null, wsUrl = bridgeUrl(), lastMsg = 0;
function connect() {
  try { ws = new WebSocket(wsUrl); } catch { setTimeout(connect, 1500); return; }
  ws.onmessage = (e) => {
    const m = JSON.parse(e.data);
    lastMsg = performance.now();
    head.hz = m.hz; head.status = m.status;
    if (simActive) { simActive = false; head.needCenter = true; }
    if (m.ready) applyPose(m.q);
  };
  ws.onclose = () => { ws = null; setTimeout(connect, 1500); };
  ws.onerror = () => {};
}
connect();
setInterval(() => {
  const el = $('conn');
  const fresh = performance.now() - lastMsg < 1000;
  if (!fresh) {
    el.className = simActive ? 'pill warn' : 'pill bad';
    el.textContent = simActive ? 'simulated head (no XREAL bridge)' : `bridge: not connected (${wsUrl.replace('ws://', '')})`;
    $('bridgeBar').hidden = false;
  } else if (($('bridgeBar').hidden = true) && (head.status === 'streaming' || head.status === 'simulated head')) {
    el.className = 'pill ok';
    el.textContent = `XREAL: ${head.status === 'streaming' ? 'live' : 'simulated'} · ${head.hz} Hz`;
  } else {
    el.className = 'pill warn';
    el.textContent = `XREAL: ${head.status}`;
  }
}, 500);
// No bridge (a visitor without glasses, e.g. from the HQ homepage): after 3 s, a slow
// simulated head sweep keeps the view alive, labelled as simulated. Bridge data takes over at once.
const SIM_START = performance.now();
let simActive = false;
setInterval(() => {
  const fresh = performance.now() - lastMsg < 1000;
  simActive = !fresh && performance.now() - SIM_START > 3000 && params.get('sim') !== '0';
  if (!simActive) return;
  const t = performance.now() / 1000;
  const yaw = 0.9 * Math.sin(t * 0.35), pitch = 0.18 * Math.sin(t * 0.27), roll = 0.06 * Math.sin(t * 0.5);
  const q = new THREE.Quaternion().setFromEuler(new THREE.Euler(pitch, yaw, roll, 'YXZ'));
  head.needCenter = false;
  head.zero.identity();
  applyPose([q.x, q.y, q.z, q.w]);
}, 16);

$('bridgeGo').onclick = () => {
  const v = $('bridgeAddr').value.trim();
  if (!v) return;
  wsUrl = `ws://${v.includes(':') ? v : v + ':8790'}/ws`;
  if (ws) ws.close(); else connect();
};

// ---- renderer --------------------------------------------------------------------------------
const renderer = new THREE.WebGLRenderer({ canvas, antialias: true });
renderer.setPixelRatio(1);   // getViewport() is backing-store px; see displayxr-web camera-rig
renderer.autoClear = false;

// ---- scene 1: the wearer's world ---------------------------------------------------------------
const world = new THREE.Scene();
world.background = new THREE.Color(0x6b7488);   // mid-tone: ghosts least
world.add(new THREE.HemisphereLight(0xdbe6ff, 0x3a3f4c, 1.1));
const sun = new THREE.DirectionalLight(0xffffff, 1.0);
sun.position.set(3, 6, 2);
world.add(sun);

function blobTexture(base, seed, n, size = 512) {
  const c = document.createElement('canvas');
  c.width = c.height = size;
  const g = c.getContext('2d');
  g.fillStyle = base; g.fillRect(0, 0, size, size);
  let s = seed;
  const rnd = () => ((s = (s * 16807) % 2147483647) / 2147483647);
  for (let i = 0; i < n; i++) {
    const v = Math.round(100 + rnd() * 80);
    g.fillStyle = `rgba(${v},${v + 6},${v + 18},0.5)`;
    g.beginPath(); g.arc(rnd() * size, rnd() * size, 6 + rnd() * 26, 0, 7); g.fill();
  }
  const t = new THREE.CanvasTexture(c);
  t.colorSpace = THREE.SRGBColorSpace;
  return t;
}
const floor = new THREE.Mesh(new THREE.CircleGeometry(14, 64),
  new THREE.MeshStandardMaterial({ map: blobTexture('#7f8899', 11, 1400), roughness: 0.95 }));
floor.rotation.x = -Math.PI / 2;
world.add(floor);

// The anchored virtual screen, ~3 m ahead, like the XREAL One's spatial screen. Its content is a
// canvas we redraw: bold shapes, no fine text (comfort rules 6 and 8).
const scrCanvas = document.createElement('canvas');
scrCanvas.width = 1024; scrCanvas.height = 576;
const scrTex = new THREE.CanvasTexture(scrCanvas);
scrTex.colorSpace = THREE.SRGBColorSpace;
const SCREEN_W = 2.4, SCREEN_H = SCREEN_W * 9 / 16;
const screen = new THREE.Mesh(new THREE.PlaneGeometry(SCREEN_W, SCREEN_H), new THREE.MeshBasicMaterial({ map: scrTex }));
screen.position.set(0, S.eyeHeight, -S.screenDist);
world.add(screen);
const bezel = new THREE.Mesh(new THREE.BoxGeometry(SCREEN_W + 0.08, SCREEN_H + 0.08, 0.04),
  new THREE.MeshStandardMaterial({ color: 0x2d3340, roughness: 0.6 }));
bezel.position.set(0, S.eyeHeight, -S.screenDist - 0.03);   // behind the picture: no coplanar faces
world.add(bezel);
function drawScreen(t) {
  const g = scrCanvas.getContext('2d');
  const W = scrCanvas.width, H = scrCanvas.height;
  const grd = g.createLinearGradient(0, 0, W, H);
  grd.addColorStop(0, '#3d5fb8'); grd.addColorStop(1, '#7b4fae');
  g.fillStyle = grd; g.fillRect(0, 0, W, H);
  for (let i = 0; i < 6; i++) {
    const x = (W / 2) + Math.cos(t * 0.6 + i) * W * 0.32;
    const y = (H / 2) + Math.sin(t * 0.9 + i * 1.7) * H * 0.28;
    g.fillStyle = `hsla(${(i * 60 + t * 20) % 360},80%,70%,0.85)`;
    g.beginPath(); g.arc(x, y, 46, 0, 7); g.fill();
  }
  g.fillStyle = '#ffffffee';
  g.font = 'bold 64px system-ui, sans-serif';
  g.textAlign = 'center';
  g.fillText('XREAL One', W / 2, H / 2 - 10);
  g.font = 'bold 44px system-ui, sans-serif';
  g.fillText(new Date().toLocaleTimeString(), W / 2, H / 2 + 56);
  scrTex.needsUpdate = true;
}

// Landmarks all around so turning the head reads at once: each heading has its own shape/colour.
const mat = (c) => new THREE.MeshStandardMaterial({ color: c, roughness: 0.5, metalness: 0.05 });
function at(obj, deg, dist, y) {
  const a = THREE.MathUtils.degToRad(deg);
  obj.position.set(-Math.sin(a) * dist, y, -Math.cos(a) * dist);   // 0 = ahead, +deg = to the left
  world.add(obj);
  return obj;
}
const spinners = [];
// left (90°): a stack of cubes
for (let i = 0; i < 4; i++) {
  const b = at(new THREE.Mesh(new THREE.BoxGeometry(0.5, 0.5, 0.5), mat([0xe08a3c, 0xe6b04a, 0xd76a4a, 0xf0c070][i])), 90, 3.2, 0.25 + i * 0.55);
  b.rotation.y = i * 0.4;
}
// right (-90°): a planet with a ring
const planet = at(new THREE.Group(), -90, 3.2, 1.6);
planet.add(new THREE.Mesh(new THREE.SphereGeometry(0.55, 48, 32), mat(0x4fa3a8)));
const ring = new THREE.Mesh(new THREE.TorusGeometry(0.85, 0.05, 16, 96), mat(0xd8c89a));
ring.rotation.x = 1.2; planet.add(ring);
spinners.push(planet);
// behind (180°): an arch
const arch = at(new THREE.Mesh(new THREE.TorusGeometry(1.3, 0.16, 20, 64, Math.PI), mat(0x8c7ad8)), 180, 4.0, 0);
arch.rotation.y = 0;
// diagonals: pillars with floating gems
for (const [deg, col] of [[45, 0x5fbf74], [-45, 0xd8607a], [135, 0x5f8fd8], [-135, 0xd8b95f]]) {
  const p = at(new THREE.Group(), deg, 4.2, 0);
  const pillar = new THREE.Mesh(new THREE.CylinderGeometry(0.18, 0.22, 1.2, 24), mat(0x9aa3b4));
  pillar.position.y = 0.6; p.add(pillar);
  const gem = new THREE.Mesh(new THREE.OctahedronGeometry(0.3), mat(col));
  gem.position.y = 1.65; p.add(gem); spinners.push(gem);
}
// overhead: a slow ring of floating spheres
const halo = new THREE.Group(); halo.position.y = 3.4; world.add(halo);
for (let i = 0; i < 10; i++) {
  const s = new THREE.Mesh(new THREE.SphereGeometry(0.16, 24, 16), mat(new THREE.Color().setHSL(i / 10, 0.55, 0.62)));
  const a = (i / 10) * Math.PI * 2;
  s.position.set(Math.cos(a) * 2.2, 0, Math.sin(a) * 2.2);
  halo.add(s);
}

// The app camera = the wearer's head.
const appCam = new THREE.PerspectiveCamera(S.fov, 16 / 9, 0.1, 60);
appCam.position.set(0, S.eyeHeight, 0);
world.add(appCam);

// ---- scene 2: the glasses model --------------------------------------------------------------
const stage2 = new THREE.Scene();
stage2.background = new THREE.Color(0x6b7488);
stage2.add(new THREE.HemisphereLight(0xe4ecff, 0x40465a, 1.2));
const key2 = new THREE.DirectionalLight(0xffffff, 1.2); key2.position.set(0.3, 0.6, 0.8); stage2.add(key2);
const glasses = new THREE.Group();   // built in HEAD space: lenses toward -z (forward), temples to +z
{
  const frameM = new THREE.MeshStandardMaterial({ color: 0x2b2e36, roughness: 0.35, metalness: 0.3 });
  const lensM = new THREE.MeshStandardMaterial({ color: 0x5a6c8c, roughness: 0.1, metalness: 0.6 });
  const bar = new THREE.Mesh(new THREE.BoxGeometry(0.152, 0.012, 0.012), frameM);
  bar.position.set(0, 0.018, -0.006); glasses.add(bar);
  for (const sx of [-1, 1]) {
    const rim = new THREE.Mesh(new THREE.BoxGeometry(0.062, 0.042, 0.014), frameM);
    rim.position.set(sx * 0.036, 0, -0.006); glasses.add(rim);
    const lens = new THREE.Mesh(new THREE.BoxGeometry(0.054, 0.034, 0.004), lensM);
    lens.position.set(sx * 0.036, 0, -0.0145); glasses.add(lens);
    const temple = new THREE.Mesh(new THREE.BoxGeometry(0.008, 0.012, 0.135), frameM);
    temple.position.set(sx * 0.074, 0.012, 0.062); glasses.add(temple);
    const tip = new THREE.Mesh(new THREE.BoxGeometry(0.008, 0.03, 0.02), frameM);
    tip.position.set(sx * 0.074, -0.004, 0.128); tip.rotation.x = -0.5; glasses.add(tip);
  }
  const nose = new THREE.Mesh(new THREE.BoxGeometry(0.012, 0.014, 0.01), frameM);
  nose.position.set(0, -0.016, -0.004); glasses.add(nose);
}
const glassesPivot = new THREE.Group();   // rotated by the head pose, mirrored to face the viewer
glassesPivot.add(glasses);
glasses.position.z = -0.03;   // pivot near the middle of the frame so it turns in place
stage2.add(glassesPivot);
const FACE_VIEWER = new THREE.Quaternion().setFromAxisAngle(new THREE.Vector3(0, 1, 0), Math.PI);

// ---- rig + draw --------------------------------------------------------------------------------
const eyes = [new EyeCamera(THREE), new EyeCamera(THREE)];
function setAttach(on) {
  for (const e of eyes) {
    if (on && e.camera.parent !== appCam) appCam.add(e.camera);
    else if (!on && e.camera.parent) e.camera.parent.remove(e.camera);
  }
}
const metrics = { tileHeightM: 0, viewerM: 0.6 };
function readMetrics() {
  if (!handle) return;
  handle.displayMetrics().then((m) => { metrics.tileHeightM = m.canvasSizeM[1]; metrics.viewerM = m.nominalViewerM; }).catch(() => {});
}
function ipdFactor() {
  if (!(metrics.tileHeightM > 0)) return 1;
  const k = cameraRigComfortFactor({
    zNear: 2.0, zFar: 8.0, convergence: S.screenDist,
    verticalFov: THREE.MathUtils.degToRad(S.fov), aspect: appCam.aspect,
    tileHeightM: metrics.tileHeightM, viewerM: metrics.viewerM, ipdFactor: 1, metersToVirtual: 1,
  });
  return Number.isFinite(k) && k > 0 ? S.depth * k : 1;
}
const camScratch = {}, dispScratch = {};
function currentRig() {
  if (S.mode === 'view') {
    const ipd = ipdFactor();
    return cameraRigFromCamera(THREE, appCam, {
      convergence: S.screenDist, metersToVirtual: 1, ipdFactor: ipd, parallaxFactor: ipd, attach: true, out: camScratch,
    });
  }
  return displayRig({ virtualDisplayHeight: 0.2, out: dispScratch });
}

let handle = null, last = null, sbsMode = false, viewInfo = null;
function pushRig() {
  if (!handle) return;
  setAttach(S.mode === 'view');
  handle.setViewRig(currentRig());
}

function updatePose(t) {
  appCam.quaternion.copy(head.rel);
  appCam.updateMatrixWorld(true);
  glassesPivot.quaternion.copy(FACE_VIEWER).multiply(head.rel);
  drawScreen(t);
  for (const s of spinners) s.rotation.y = t * 0.5;
  halo.rotation.y = t * 0.08;
  // heading readout (HTML, not in-scene text)
  const e = new THREE.Euler().setFromQuaternion(head.rel, 'YXZ');
  const d = (r) => Math.round(THREE.MathUtils.radToDeg(r));
  $('heading').textContent = head.have ? `yaw ${d(e.y)}° · pitch ${d(e.x)}° · roll ${d(e.z)}°` : 'no pose yet';
}

function onXRFrame(views, layer) {
  const vps = views && views.length >= 2 && layer ? views.map((v) => layer.getViewport(v)) : null;
  if (vps && vps.every((vp) => vp && vp.width > 0 && vp.height > 0)) {
    last = views.slice(0, 2).map((v, i) => ({
      proj: Array.from(v.projectionMatrix), pose: Array.from(v.transform.matrix),
      vp: { x: vps[i].x, y: vps[i].y, width: vps[i].width, height: vps[i].height },
    }));
  }
  updatePose(performance.now() / 1000);
  pushRig();
  drawEyes();
}
function drawEyes() {
  if (!last) return;
  renderer.clear();
  renderer.setScissorTest(true);
  const scene = S.mode === 'view' ? world : stage2;
  for (let i = 0; i < 2; i++) {
    const { vp, proj, pose } = last[i];
    renderer.setViewport(vp.x, vp.y, vp.width, vp.height);
    renderer.setScissor(vp.x, vp.y, vp.width, vp.height);
    if (S.mode === 'view') eyes[i].setLocalFromMatrices(proj, pose);
    else eyes[i].setFromMatrices(proj, pose);
    renderer.render(scene, eyes[i].camera);
  }
  renderer.setScissorTest(false);
}
function sizeToCanvas(cssW = canvas.clientWidth || 640, cssH = canvas.clientHeight || 360) {
  const s = sceneBufferSize(canvas, { sbs: sbsMode, viewScale: sbsMode ? viewInfo : null, cssWidth: cssW, cssHeight: cssH });
  renderer.setSize(s.width, s.height, false);
  appCam.aspect = s.eyeWidth / s.eyeHeight;
  appCam.updateProjectionMatrix();
}
function onResize({ width, height }) {
  sizeToCanvas(width, height);
  readMetrics();
  if (!last) return;
  const w = canvas.width / 2;
  last.forEach((e, i) => { e.vp = { x: i * w, y: 0, width: w, height: canvas.height }; });
  drawEyes();
}

// ---- 2D fallback: one mono view ------------------------------------------------------------------
const monoCam = new THREE.PerspectiveCamera(30, 16 / 9, 0.01, 20);
monoCam.position.set(0, 0, 0.45);
let monoRunning = false;
function goFlat() {
  handle = null; sbsMode = false; sizeToCanvas();
  if (monoRunning) return;
  monoRunning = true;
  new ResizeObserver(() => sizeToCanvas()).observe(canvas);
  const loop = () => {
    requestAnimationFrame(loop);
    updatePose(performance.now() / 1000);
    const size = new THREE.Vector2(); renderer.getSize(size);
    renderer.clear(); renderer.setViewport(0, 0, size.x, size.y);
    if (S.mode === 'view') renderer.render(world, appCam);
    else { monoCam.aspect = size.x / size.y; monoCam.updateProjectionMatrix(); renderer.render(stage2, monoCam); }
  };
  requestAnimationFrame(loop);
}

// ---- UI ------------------------------------------------------------------------------------------
function setMode(m) {
  S.mode = m;
  $('mView').classList.toggle('on', m === 'view');
  $('mGlasses').classList.toggle('on', m === 'glasses');
  pushRig();
}
$('mView').onclick = () => setMode('view');
$('mGlasses').onclick = () => setMode('glasses');
$('recenter').onclick = recenter;
addEventListener('keydown', (e) => {
  if (e.key === 'r' || e.key === 'R') recenter();
  if (e.key === '1') setMode('view');
  if (e.key === '2') setMode('glasses');
});
setMode(S.mode);

// ---- boot ----------------------------------------------------------------------------------------
const dropCover = () => { const c = $('cover'); if (c) c.remove(); };
(async () => {
  const wall = await createInline3D({ lazy: false }).catch((err) => ({ supported: false, error: err }));
  if (!wall.supported) {
    $('weave').className = 'pill warn';
    $('weave').textContent = '2D fallback: open in the DisplayXR Browser for 3D';
    dropCover(); goFlat(); return;
  }
  sbsMode = true;
  viewInfo = wall.displayInfo;
  sizeToCanvas();
  handle = wall.addScene(canvas, onXRFrame, {
    viewRig: currentRig(),
    onResize,
    onLayerLost: () => { $('weave').className = 'pill warn'; $('weave').textContent = '3D layer lost: 2D'; goFlat(); },
  });
  readMetrics();
  handle.getDisplayInfo().then((info) => { viewInfo = info; onResize({ width: canvas.clientWidth, height: canvas.clientHeight }); }).catch(() => {});
  Promise.race([handle.firstWoven, new Promise((r) => setTimeout(r, 4000))]).then(dropCover, dropCover);
  handle.firstWoven.then((w) => {
    console.log('[xreal-live] firstWoven', JSON.stringify(w));
    if (!w || w.woven !== false) { $('weave').className = 'pill ok'; $('weave').textContent = '3D: woven'; }
    else { $('weave').className = 'pill warn'; $('weave').textContent = '3D: not woven yet'; }
  }).catch(() => {});
  wall.session.updateRenderState({ depthNear: 0.01, depthFar: 60 });
  setAttach(S.mode === 'view');
  $('weave').className = 'pill ok';
  $('weave').textContent = '3D: inline session';
})().catch((err) => { console.warn('[xreal-live] startup failed, 2D', err); dropCover(); goFlat(); });
