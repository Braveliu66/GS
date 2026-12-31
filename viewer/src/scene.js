import { Application, Asset, Color, Entity, Picker, Quat, Vec3 } from 'playcanvas';
import { allowedBlob } from './portable.js';

const clamp = (value, min, max) => Math.max(min, Math.min(max, value));
const quantile = (values, q) => values.sort((a, b) => a - b)[Math.floor((values.length - 1) * q)];
const median = (values) => quantile(values, .5);
const vector = (value) => Array.isArray(value) && value.length === 3 &&
  value.every(Number.isFinite) ? new Vec3(...value) : null;
const array = (v) => [v.x, v.y, v.z];

export function localUrl(value) {
  if (allowedBlob(value)) return value;
  const url = new URL(value, location.origin);
  if (url.origin !== location.origin || !url.pathname.startsWith('/api/')) {
    throw new Error('作品文件路径无效');
  }
  return url.href;
}

async function loadFile(app, source, format, progress) {
  const file = { url: localUrl(source), filename: 'model.' + format };
  const asset = new Asset(file.filename, 'gsplat', file);
  app.assets.add(asset);
  return new Promise((resolve, reject) => {
    asset.on('progress', (n, total) => progress(format, total ? n / total : 0));
    asset.once('load', () => resolve(asset));
    asset.once('error', (err) => {
      app.assets.remove(asset);
      asset.unload();
      reject(new Error(String(err)));
    });
    app.assets.load(asset);
  });
}

function prepareCameras(raw) {
  if (raw?.coordinate_system !== 'supersplat_y_up' || !Array.isArray(raw.cameras)) return [];
  return raw.cameras.map((c) => ({
    name: c.name, position: vector(c.position), forward: vector(c.forward),
    up: vector(c.up), target: vector(c.target), height: c.height, fy: c.fy
  })).filter((c) => c.position && c.forward && c.up);
}

// For a turntable, the camera rays generally span a hemisphere. Estimate its
// axis from the lower envelope. Keep the file convention for narrow arcs.
function turntableUp(views) {
  if (views.length < 10) return Vec3.UP;
  const dirs = views.filter((_, i) => i % Math.ceil(views.length / 96) === 0)
    .map((view) => view.forward.clone().mulScalar(-1));
  const score = (v) => {
    const heights = dirs.map((dir) => dir.dot(v));
    return quantile(heights, .08) + .08 * median(heights);
  };
  let best = Vec3.UP, value = score(best);
  for (let i = 0; i < 512; i++) {
    const y = (i + .5) / 256 - 1, radius = Math.sqrt(1 - y * y);
    const angle = i * 2.39996323;
    const axis = new Vec3(radius * Math.cos(angle), y, radius * Math.sin(angle));
    const n = score(axis);
    if (n > value) { value = n; best = axis; }
  }
  if (value > .35 || value < -.55 || value - score(Vec3.UP) < .25) return Vec3.UP;
  const frame = new Quat().setFromDirections(best, Vec3.UP);
  const angles = dirs.map((d) => frame.transformVector(d))
    .filter((d) => Math.abs(d.y) < .7).map((d) => Math.atan2(d.x, d.z)).sort((a, b) => a - b);
  if (angles.length < 5) return Vec3.UP;
  angles.push(angles[0] + 2 * Math.PI);
  return angles.some((angle, i) => i && angle - angles[i - 1] > Math.PI * .72) ? Vec3.UP : best;
}

function transformViews(views, rotation) {
  for (const view of views) {
    for (const key of ['position', 'target', 'forward', 'up']) {
      if (view[key]) view[key] = rotation.transformVector(view[key]);
    }
  }
}

function initialPose(views, bounds, rotation, mode) {
  const first = views[0];
  if (!first) {
    const radius = Math.max(.001, bounds.halfExtents.length());
    return { center: rotation.transformVector(bounds.center), distance: radius * 2.2, yaw: 0, pitch: .15 };
  }
  if (mode === 'space' || views.length < 4) {
    const distance = first.target?.distance(first.position) || Math.max(.001, bounds.halfExtents.length() * .2);
    const center = first.position.clone().addScaled(first.forward, distance);
    return poseFromEye(center, first.position);
  }
  // Iterated projection onto the optical rays estimates the orbit pivot.
  const center = new Vec3();
  for (const view of views) center.add(view.position);
  center.mulScalar(1 / views.length);
  for (let n = 0; n < 12; n++) {
    const sum = new Vec3();
    for (const view of views) {
      const length = center.clone().sub(view.position).dot(view.forward);
      sum.add(view.position).addScaled(view.forward, length);
    }
    center.copy(sum).mulScalar(1 / views.length);
  }
  const distances = views.map((v) => v.position.distance(center));
  const distance = Math.max(.001, median([...distances]));
  const front = views.find((v, i) => Math.abs(v.forward.y) < .2 && distances[i] >= distance * .95) || first;
  const initial = poseFromEye(center, front.position);
  initial.center.y -= distance * .055;
  initial.distance = distance * 1.32;
  initial.pitch = clamp(initial.pitch, .06, .33);
  return initial;
}

function poseFromEye(center, eye) {
  const offset = eye.clone().sub(center);
  const distance = Math.max(.0001, offset.length());
  return { center, distance, yaw: Math.atan2(offset.x, offset.z), pitch: Math.asin(clamp(offset.y / distance, -1, 1)) };
}

export class Scene {
  constructor(canvas) {
    this.canvas = canvas;
    const app = this.app = new Application(canvas, {
      graphicsDeviceOptions: { antialias: false, alpha: false, preserveDrawingBuffer: true }
    });
    app.graphicsDevice.maxPixelRatio = Math.min(devicePixelRatio || 1, 1.75);
    app.scene.gsplat.enableIds = true;
    this.camera = new Entity('Camera');
    this.camera.addComponent('camera', { clearColor: new Color(.047, .051, .059), fov: 49 });
    app.root.addChild(this.camera);
    this.resize = new ResizeObserver(() => {
      app.graphicsDevice.resizeCanvas(canvas.clientWidth, canvas.clientHeight);
      this.fitViewport();
      app.graphicsDevice.updateClientRect();
      app.once('frameend', () => this.onMove?.());
      this.invalidate();
    });
    this.resize.observe(canvas);
    this.keys = new Set();
    this.walk = false;
    this.spinning = false;
    this.expires = 0;
    app.autoRender = false;
    app.start();
  }

  async load(version, raw, mode, progress) {
    this.views = prepareCameras(raw);
    this.format = version.sog_url ? 'sog' : 'ply';
    let asset;
    if (version.sog_url) {
      try { asset = await loadFile(this.app, version.sog_url, 'sog', progress); }
      catch (error) {
        console.warn('Cannot read SOG', error);
        if (!version.model_url) throw error;
        this.format = 'ply';
      }
    }
    if (!asset) asset = await loadFile(this.app, version.model_url, 'ply', progress);
    if (!asset.resource?.numSplats) throw new Error('模型中没有可显示的高斯点');
    this.count = asset.resource.numSplats;
    const model = new Entity('Capture');
    const rotation = new Quat().setFromEulerAngles(0, 0, 180);
    transformViews(this.views, rotation);
    if (mode === 'object') {
      const correction = new Quat().setFromDirections(turntableUp(this.views), Vec3.UP);
      transformViews(this.views, correction);
      rotation.mul2(correction, rotation.clone());
    }
    model.setLocalRotation(rotation);
    model.addComponent('gsplat', { asset, unified: true });
    this.app.root.addChild(model);
    this.home = initialPose(this.views, asset.resource.aabb, rotation, mode);
    this.objectMode = mode === 'object';
    this.scale = this.home.distance;
    this.camera.camera.nearClip = this.scale * .002;
    this.camera.camera.farClip = Math.max(this.scale * 100, asset.resource.aabb.halfExtents.length() * 4);
    this.reset();
    this.invalidate(3500);
    this.app.on('update', (dt) => this.tick(dt));
    this.installNavigation();
  }

  invalidate(ms = 500) {
    this.expires = Math.max(this.expires, performance.now() + ms);
    this.app.renderNextFrame = true;
  }

  fitViewport() {
    if (this.objectMode) {
      const aspect = this.canvas.clientWidth / Math.max(1, this.canvas.clientHeight);
      this.camera.camera.fov = 360 / Math.PI * Math.atan(Math.tan(49 * Math.PI / 360) * clamp(.66 / aspect, 1, 2));
    }
  }

  reset() {
    this.stop();
    this.pose = { ...this.home, center: this.home.center.clone() };
    this.fitViewport();
    this.update();
  }

  snapshot() {
    const p = this.pose;
    return { ...p, center: array(p.center) };
  }

  restore(p) {
    if (!p || ![p.yaw, p.pitch, p.distance].every(Number.isFinite) || !vector(p.center)) return;
    this.stop();
    this.pose = { ...p, center: vector(p.center) };
    this.update();
  }

  showLens(view) {
    this.stop();
    const distance = view.target?.distance(view.position) || this.scale;
    this.pose = poseFromEye(view.position.clone().addScaled(view.forward, distance), view.position);
    this.update();
  }

  setBackground(color) {
    this.camera.camera.clearColor = new Color().fromString(color);
    this.invalidate();
  }

  update() {
    const p = this.pose;
    p.pitch = clamp(p.pitch, -1.55, 1.55);
    p.distance = clamp(p.distance, this.scale * .02, this.scale * 32);
    const c = Math.cos(p.pitch);
    const dir = new Vec3(c * Math.sin(p.yaw), Math.sin(p.pitch), c * Math.cos(p.yaw));
    this.camera.setPosition(p.center.clone().addScaled(dir, p.distance));
    this.camera.lookAt(p.center);
    this.invalidate();
    this.onMove?.();
  }

  stop() {
    this.spinning = false;
    this.walk = false;
    this.keys.clear();
    this.onMode?.();
  }

  tick(dt) {
    if (this.film) this.film();
    else if (this.spinning) { this.pose.yaw += .32 * dt; this.update(); }
    else if (this.keys.size) {
      const bit = (key) => Number(this.keys.has(key));
      const speed = Math.min(dt, .06) * this.scale * (bit('ShiftLeft') ? 1.8 : .65);
      this.pose.center.addScaled(this.camera.forward, speed * (bit('KeyW') - bit('KeyS')))
        .addScaled(this.camera.right, speed * (bit('KeyD') - bit('KeyA')))
        .addScaled(Vec3.UP, speed * (bit('KeyE') - bit('KeyQ')));
      this.pose.yaw += dt * (bit('ArrowLeft') - bit('ArrowRight'));
      this.pose.pitch += dt * (bit('ArrowUp') - bit('ArrowDown'));
      this.update();
    }
    if (this.expires > performance.now()) this.app.renderNextFrame = true;
  }

  pan(x, y) {
    const pixels = this.pose.distance / Math.max(1, this.canvas.clientHeight);
    this.pose.center.addScaled(this.camera.right, -x * pixels).addScaled(this.camera.up, y * pixels);
  }

  zoom(logarithm) {
    if (this.walk) this.pose.center.addScaled(this.camera.forward, -logarithm * this.scale);
    else this.pose.distance *= Math.exp(clamp(logarithm, -.8, .8));
  }

  installNavigation() {
    const canvas = this.canvas;
    const pointers = new Map();
    const orient = (dx, dy) => {
      const eye = this.camera.getPosition().clone();
      const sign = this.walk ? -1 : 1;
      this.pose.yaw -= sign * dx * .007;
      this.pose.pitch += sign * dy * .007;
      if (this.walk) {
        this.update();
        this.pose.center.add(eye.sub(this.camera.getPosition()));
      }
    };
    canvas.addEventListener('contextmenu', (e) => e.preventDefault());
    canvas.addEventListener('pointerdown', (e) => {
      if (this.film || this.annotation) return;
      this.spinning = false;
      this.onMode?.();
      canvas.focus({ preventScroll: true });
      canvas.setPointerCapture(e.pointerId);
      pointers.set(e.pointerId, e);
    });
    canvas.addEventListener('pointermove', (e) => {
      const old = pointers.get(e.pointerId);
      if (!old || this.film) return;
      const dx = e.clientX - old.clientX, dy = e.clientY - old.clientY;
      const other = [...pointers.values()].find((p) => p.pointerId !== e.pointerId);
      if (other) {
        const separation = (p) => Math.max(1, Math.hypot(p.clientX - other.clientX, p.clientY - other.clientY));
        this.zoom(Math.log(separation(old) / separation(e)));
        this.pan(dx / 2, dy / 2);
      } else if (e.buttons & 6 || e.shiftKey) this.pan(dx, dy);
      else orient(dx, dy);
      pointers.set(e.pointerId, e);
      this.update();
    });
    const end = (e) => pointers.delete(e.pointerId);
    for (const event of ['pointerup', 'pointercancel', 'lostpointercapture']) canvas.addEventListener(event, end);
    canvas.addEventListener('wheel', (e) => {
      e.preventDefault();
      if (this.film) return;
      this.zoom(e.deltaY * (e.deltaMode ? .04 : .0013));
      this.update();
    }, { passive: false });
    canvas.addEventListener('keydown', (e) => {
      if (this.film || e.ctrlKey || e.metaKey || e.altKey) return;
      if (e.code === 'KeyR') this.reset();
      if (/^(Key[WASDQE]|Arrow(Up|Down|Right|Left)|ShiftLeft)$/.test(e.code)) {
        e.preventDefault();
        this.keys.add(e.code);
      }
    });
    window.addEventListener('keyup', (e) => this.keys.delete(e.code));
    canvas.addEventListener('blur', () => this.keys.clear());
  }

  project(point) {
    const delta = point.clone().sub(this.camera.getPosition());
    if (delta.dot(this.camera.forward) <= 0) return null;
    const screen = this.camera.camera.worldToScreen(point);
    return { x: screen.x, y: screen.y, direction: delta.normalize() };
  }

  async pick(x, y) {
    const factor = Math.min(1, 768 / Math.max(this.canvas.clientWidth, this.canvas.clientHeight));
    const picker = new Picker(this.app, Math.ceil(this.canvas.clientWidth * factor), Math.ceil(this.canvas.clientHeight * factor), true);
    try {
      picker.prepare(this.camera.camera, this.app.scene);
      const point = await picker.getWorldPointAsync(x * factor, y * factor);
      if (!point || point.distance(this.camera.getPosition()) > this.scale * 30) return null;
      return array(point);
    } finally {
      picker.destroy();
      this.invalidate();
    }
  }

  destroy() {
    this.resize.disconnect();
    this.app.destroy();
  }
}

export { vector };
