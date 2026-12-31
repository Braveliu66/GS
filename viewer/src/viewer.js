import { Scene, localUrl, vector } from './scene.js';
import { embedded, mobile, singleWork, portable } from './portable.js';

const $ = (selector) => document.querySelector(selector);
const icons = {
  reset: 'M2.8 10a9.3 9.3 0 1 1 1.7 7 M2.8 4v6h6 M12 8v4l3 2',
  spin: 'M3 11c0-3 4-5 9-5s9 2 9 5-4 5-9 5H5m3-3-3 3 3 3 M12 10v2',
  controls: 'M3 6h3m4 0h11M3 12h11m4 0h3M3 18h6m4 0h8M6 4h4v4H6zM14 10h4v4h-4zM9 16h4v4H9z',
  export: 'M12 4v12m-4-4 4 4 4-4M4 15v5h16v-5',
  fullscreen: 'M4 10V4h6m4 0h6v6m0 4v6h-6m-4 0H4v-6',
  photo: 'M4 5h16a1 1 0 0 1 1 1v12a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V6a1 1 0 0 1 1-1ZM3 16l6-6 7 7m-3-3 3-3 5 5M16 8h.1',
  close: 'M6 6l12 12M18 6 6 18',
  walk: 'M15 5a1.5 1.5 0 1 1 0-3 1.5 1.5 0 1 1 0 3ZM5 13l2-4 6-2 3 5h4M13 7l-2 7 5 3 2 5M11 14l-2 5-5 2',
  bookmark: 'M6 3h12v18l-6-4-6 4z',
  note: 'M12 21c5-5 8-8 8-12a8 8 0 1 0-16 0c0 4 3 7 8 12ZM9 9h6m-3-3v6',
  film: 'M2 5h14v14H2zM16 10l6-4v12l-6-4z',
  list: 'M9 6h11M9 12h11M9 18h11M4 6h.5M4 12h.5M4 18h.5',
  lens: 'M12 3v3m0 12v3M3 12h3m12 0h3M20 12a8 8 0 1 1-16 0 8 8 0 1 1 16 0ZM13 12a1 1 0 1 1-2 0 1 1 0 1 1 2 0Z'
};
function icon(name) {
  // Only local path constants are interpolated.
  return '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="' + icons[name] + '"/></svg>';
}
for (const element of document.querySelectorAll('[data-icon]')) {
  element.insertAdjacentHTML('afterbegin', icon(element.dataset.icon));
}

const canvas = $('#scene'), panel = $('#panel'), main = $('main');
let scene, project, version, key, details, pins = [], entries = [], toastTimer;
let draft = null;
let raw, viewsUrl, saveQueue = Promise.resolve();
const label = (node, text) => node.textContent = text;
const pressed = (node, active) => node.setAttribute('aria-pressed', String(active));
function toast(text) {
  clearTimeout(toastTimer);
  label($('#toast'), text);
  $('#toast').hidden = false;
  toastTimer = setTimeout(() => { $('#toast').hidden = true; }, 3200);
}
function button(title, glyph, action) {
  const node = document.createElement('button');
  node.title = title;
  node.setAttribute('aria-label', title);
  if (glyph) node.innerHTML = icon(glyph);
  node.onclick = action;
  return node;
}
async function json(url) {
  const response = await fetch(localUrl(url), { cache: 'no-store' });
  if (!response.ok) throw new Error('无法加载作品，请检查本机工作台和作品文件');
  return response.json();
}
function setPanel(section, title = '') {
  panel.hidden = !section;
  label($('h2'), title);
  for (const id of ['options', 'exports', 'list']) $('#' + id).hidden = section !== id;
  for (const [id, target] of [['tools', 'options'], ['export', 'exports'], ['details', 'details']]) {
    const expanded = section === target || (section === 'list' && target === 'details' && title === '高清细节');
    $('#' + id).setAttribute('aria-expanded', String(expanded));
  }
  label($('#count'), String(entries.length));
}
function togglePanel(control, section, title) {
  setPanel(control.getAttribute('aria-expanded') === 'true' ? null : section, title);
}
function modeChanged() {
  pressed($('#spin'), scene.spinning);
  pressed($('#walk'), scene.walk);
  const count = new Intl.NumberFormat('zh-CN').format(scene.count);
  label($('#metadata'), scene.walk ? '自由漫游 · WASD 移动' : scene.format.toUpperCase() + '  ·  ' + count + ' 高斯');
}

function openImage(image) {
  if (parent !== window && !document.fullscreenElement) {
    parent.postMessage({ type: 'shijing:photo', id: image.id }, location.origin);
    return;
  }
  const img = $('#photo img');
  img.src = localUrl(image.url);
  img.alt = image.name;
  img.classList.remove('zoom');
  $('#photo').showModal();
}
function renderList(items, photos) {
  const list = $('#list');
  list.replaceChildren();
  if (!items.length) {
    const p = document.createElement('p');
    label(p, '从工具中保存视角，或在模型上添加标注。');
    list.append(p);
  }
  for (const item of items) {
    const row = document.createElement('div');
    row.className = 'entry';
    if (photos) {
      const { image, view } = item;
      const open = button(image.name, null, () => openImage(image));
      const thumbnail = new Image();
      thumbnail.alt = '';
      thumbnail.loading = 'lazy';
      thumbnail.src = localUrl(image.thumb_url || image.url);
      const name = document.createElement('div');
      label(name, image.name);
      const hint = document.createElement('small');
      label(hint, view?.target ? '已关联空间位置' : view ? '已定位相机' : '仅原片');
      name.append(hint);
      open.append(thumbnail, name);
      row.append(open);
      if (view) row.append(button('转到拍摄位置', 'lens', () => { scene.showLens(view); setPanel(null); }));
    } else {
      const open = button(item.title, item.point ? 'note' : 'bookmark', () => focusEntry(item));
      open.append(document.createTextNode(item.title));
      row.append(open, button('移除记录', 'close', () => {
        entries = entries.filter((entry) => entry !== item);
        storeEntries();
        renderList(entries, false);
      }));
    }
    list.append(row);
  }
}
function focusEntry(item) {
  scene.restore(item.pose);
  toast(item.title);
  setPanel(null);
}
function storeEntries() {
  const body = JSON.stringify(entries);
  try {
    localStorage.setItem(key, body);
    if (!viewsUrl) toast('已保存在此浏览器');
  } catch { toast('浏览器存储不可用，本次记录仅在当前页面保留'); }
  if (viewsUrl) saveQueue = saveQueue.then(async () => {
    const response = await fetch(localUrl(viewsUrl), {
      method: 'POST', headers: { 'Content-Type': 'application/json', 'X-Shijing': '1' }, body, keepalive: body.length < 16000
    });
    if (!response.ok) throw new Error();
    toast('已保存到作品');
  }).catch(() => toast('未能同步到作品，请检查工作台连接'));
  makePins();
}
function editEntry(point) {
  draft = { point, pose: scene.snapshot() };
  label($('#editor label'), point ? '添加空间标注' : '保存当前视角');
  $('#title').value = point ? '' : '视角 ' + (entries.length + 1);
  $('#editor').showModal();
  $('#title').focus();
  $('#title').select();
}
function makePins() {
  $('#markers').replaceChildren();
  pins = [];
  function add(point, title, kind, action, view) {
    const node = button(title, kind, action);
    node.className = 'pin ' + kind;
    node.hidden = true;
    $('#markers').append(node);
    pins.push({ node, point, view });
  }
  for (const entry of entries) {
    const point = vector(entry.point);
    if (point) add(point, entry.title, 'note', () => focusEntry(entry));
  }
  for (const item of details) {
    if (item.view?.target) add(item.view.target, item.image.name, 'photo', () => openImage(item.image), item.view);
  }
  placePins();
}
function placePins() {
  const occupied = [];
  for (const { node, point, view } of pins) {
    const p = scene.project(point);
    const visible = p && p.x > 16 && p.x < innerWidth - 16 && p.y > 16 && p.y < innerHeight - 66 &&
      (!view || p.direction.dot(view.forward) > .3) &&
      !occupied.some(({ x, y }) => Math.hypot(p.x - x, p.y - y) < 34);
    node.hidden = !visible;
    if (visible) {
      occupied.push(p);
      node.style.transform = 'translate(' + (p.x - 12) + 'px,' + (p.y - 12) + 'px)';
    }
  }
}

function download(blob, extension) {
  if (!blob?.size) { toast('没有可保存的画面'); return; }
  const link = document.createElement('a');
  link.download = project.name + '.' + extension;
  link.href = URL.createObjectURL(blob);
  link.click();
  setTimeout(() => URL.revokeObjectURL(link.href), 30000);
}
function endSpecialMode() {
  main.hidden = false;
  $('#markers').hidden = false;
  $('#cancel').hidden = true;
  canvas.className = '';
  scene.annotation = false;
  scene.film = null;
}
function startSpecialMode() {
  scene.stop();
  setPanel(null);
  main.hidden = true;
  $('#markers').hidden = true;
  $('#cancel').hidden = false;
}
function record(route = false) {
  const stops = entries.filter(e => !e.point).map(e => e.pose).reverse();
  if (route && stops.length < 2) { toast('请先依次保存两个或以上视角'); return; }
  if (route && stops.length > 60) { toast('导览最多使用 60 个书签'); return; }
  if (!window.MediaRecorder || !canvas.captureStream) { toast('浏览器不支持录制画面'); return; }
  const mimeType = ['video/webm;codecs=vp9', 'video/webm;codecs=vp8', 'video/webm'].find((type) => MediaRecorder.isTypeSupported(type));
  if (!mimeType) { toast('当前浏览器不能编码 WebM'); return; }
  const track = canvas.captureStream(30);
  let recorder;
  const cleanup = () => track.getTracks().forEach((stream) => stream.stop());
  try {
    recorder = new MediaRecorder(track, { mimeType, videoBitsPerSecond: 6500000 });
    recorder.start(1000);
  } catch { cleanup(); toast('未能启动录制'); return; }
  const chunks = [], initial = scene.snapshot(), start = performance.now();
  let canceled = false;
  startSpecialMode();
  canvas.className = 'record';
  const finish = (cancel) => {
    canceled = cancel;
    scene.film = null;
    if (recorder.state !== 'inactive') recorder.stop();
    scene.restore(initial);
    endSpecialMode();
  };
  recorder.ondataavailable = (event) => { if (event.data.size) chunks.push(event.data); };
  recorder.onstop = () => {
    cleanup();
    if (!canceled) download(new Blob(chunks, { type: mimeType }), 'webm');
  };
  recorder.onerror = () => { finish(true); toast('录制失败，请检查浏览器的编码支持'); };
  $('#cancel').onclick = () => finish(true);
  scene.film = () => {
    const t = Math.min(1, (performance.now() - start) / (route ? (stops.length - 1) * 3500 : 10000));
    label($('#cancel'), '正在录制 ' + Math.round(100 * t) + '% · 取消');
    if (route) {
      const pos = t * (stops.length - 1);
      const n = Math.min(Math.floor(pos), stops.length - 2);
      const a = stops[n], b = stops[n + 1];
      const x = pos - n, u = x*x*(3 - 2*x);
      const mix = (from, to) => from + (to - from) * u;
      const yawDelta = b.yaw - a.yaw;
      scene.pose.yaw = a.yaw + u * Math.atan2(Math.sin(yawDelta), Math.cos(yawDelta));
      scene.pose.pitch = mix(a.pitch, b.pitch);
      scene.pose.distance = mix(a.distance, b.distance);
      scene.pose.center.set(...a.center.map((v, i) => mix(v, b.center[i])));
    } else scene.pose.yaw = initial.yaw + 2 * Math.PI * t;
    scene.update();
    if (t >= 1) finish(false);
  };
}

function installUI() {
  scene.onMode = modeChanged;
  scene.onMove = placePins;
  modeChanged();
  $('#details').hidden = !details.length;
  label($('#details span'), '细节 ' + details.length);
  $('#details').onclick = () => { togglePanel($('#details'), 'list', '高清细节'); renderList(details, true); };
  $('#close').onclick = () => setPanel(null);
  $('#tools').onclick = () => togglePanel($('#tools'), 'options', '模型工具');
  $('#export').onclick = () => togglePanel($('#export'), 'exports', '导出画面');
  $('#reset').onclick = () => { scene.reset(); setPanel(null); };
  $('#spin').onclick = () => {
    scene.walk = false;
    scene.spinning = !scene.spinning;
    modeChanged();
    setPanel(null);
  };
  $('#walk').onclick = () => {
    scene.spinning = false;
    scene.walk = !scene.walk;
    modeChanged();
    setPanel(null);
    canvas.focus();
    toast(scene.walk ? '拖动转向，滚轮前进或后退' : '已切换到环绕视角');
  };
  $('#fullscreen').hidden = !document.fullscreenEnabled;
  $('#fullscreen').onclick = async () => {
    try {
      if (document.fullscreenElement) await document.exitFullscreen();
      else await document.documentElement.requestFullscreen();
    } catch { toast('当前页面无法进入全屏'); }
  };
  document.addEventListener('fullscreenchange', () => {
    const title = document.fullscreenElement ? '退出全屏' : '全屏';
    $('#fullscreen').title = title;
    $('#fullscreen').setAttribute('aria-label', title);
  });
  $('#photo img').onclick = (e) => e.target.classList.toggle('zoom');
  $('#photo button').onclick = () => $('#photo').close();
  $('#save').onclick = () => { scene.stop(); setPanel(null); editEntry(null); };
  $('#note').onclick = () => {
    startSpecialMode();
    scene.annotation = true;
    canvas.className = 'pick';
    label($('#cancel'), '点击模型选择位置 · 取消');
    $('#cancel').onclick = endSpecialMode;
  };
  canvas.addEventListener('pointerdown', () => setPanel(null));
  canvas.addEventListener('click', async (e) => {
    if (!scene.annotation) return;
    let point;
    try { point = await scene.pick(e.clientX, e.clientY); }
    catch (err) { console.warn('Depth picking failed', err); }
    if (!scene.annotation) return;
    if (!point) { toast('未命中可见模型，请重选位置'); return; }
    endSpecialMode();
    editEntry(point);
  });
  $('#discard').onclick = () => $('#editor').close();
  $('form').onsubmit = (e) => {
    e.preventDefault();
    const title = $('#title').value.trim();
    if (!title) return;
    entries.unshift({ ...draft, title });
    storeEntries();
    $('#editor').close();
  };
  $('#library').onclick = () => {
    setPanel('list', '书签与标注');
    renderList(entries, false);
  };
  $('#cover').onclick = () => {
    setPanel(null);
    scene.app.once('frameend', () => canvas.toBlob((blob) => download(blob, 'png'), 'image/png'));
    scene.invalidate();
  };
  $('#clip').onclick = () => record();
  $('#tour').onclick = () => record(true);
  $('#standalone').hidden = $('#privacy').hidden = Boolean(embedded || mobile);
  if (mobile) $('#export').hidden = true;
  if (!embedded && !mobile) {
    function option(name) {
      const line = document.createElement('label'), check = document.createElement('input');
      check.type = 'checkbox';
      line.append(check, document.createTextNode(name));
      $('#include').append(line);
      return check;
    }
    const includeViews = option('附带书签与标注');
    const selected = details.map(({image}) => ({image, check: option('附带特写 · ' + image.name)}));
    $('#standalone').onclick = async function () {
      this.disabled = true;
      try {
        const blob = await portable({project, version, raw, format:scene.format,
          entries: includeViews.checked ? entries : [], checkedUrl: localUrl,
          images: selected.filter(f => f.check.checked).map(f => f.image)});
        download(blob, 'html');
      } catch (e) { toast(e.message); }
      finally { this.disabled = false; }
    };
  }
  const colors = document.querySelectorAll('[data-color]');
  for (const node of colors) {
    node.style.backgroundColor = node.dataset.color;
    pressed(node, node === colors[0]);
    node.onclick = () => {
      scene.setBackground(node.dataset.color);
      for (const other of colors) pressed(other, node === other);
    };
  }
  window.addEventListener('resize', () => requestAnimationFrame(placePins));
  window.addEventListener('keydown', (e) => {
    if (e.key !== 'Escape' || document.querySelector('dialog[open]')) return;
    if (!$('#cancel').hidden) $('#cancel').click();
    else setPanel(null);
  });
  document.addEventListener('visibilitychange', () => {
    if (document.hidden && scene.film) $('#cancel').click();
  });
}

async function start() {
  const params = new URLSearchParams(location.search);
  if (embedded || mobile) {
    ({ project, version } = singleWork(params));
  } else {
    const state = await json('/api/state');
    project = state.projects.find((p) => p.id === params.get('id'));
    version = project?.versions.find((v) => v.id === params.get('version'));
  }
  if (!project || !version) throw new Error('无法找到这个作品版本');
  if (!version.model_url && !version.sog_url) throw new Error('这个版本还没有可用的模型');
  document.title = project.name + ' · 拾景';
  key = 'shijing.views.v1:' + project.id + ':' + version.id + (mobile ? (params.get('work') || '') : '');
  if (!embedded && !mobile) viewsUrl = '/api/projects/' + project.id + '/versions/' + version.id + '/views.json';
  entries = embedded?.entries || [];
  try {
    const local = JSON.parse(localStorage.getItem(key) || 'null');
    if (Array.isArray(local)) entries = local.filter((e) => e && typeof e.title === 'string' && e.pose);
  } catch { /* The viewer remains usable when storage is disabled. */ }
  if (viewsUrl) {
    try { entries = await json(viewsUrl); } catch { /* Preserve the browser copy for older servers. */ }
  }
  try { scene = new Scene(canvas); }
  catch (err) { console.error(err); throw new Error('无法初始化 WebGL 2，请检查浏览器硬件加速设置'); }
  raw = embedded?.raw;
  if (version.cameras_url) {
    try { raw = await json(version.cameras_url); }
    catch { toast('相机数据不可用，仍可浏览模型'); }
  }
  await scene.load(version, raw, project.mode, (format, ratio) => {
    label($('#message'), ratio === 1 ? '正在准备三维画面' : '正在加载 ' + format.toUpperCase() + ' 模型');
    if (ratio) $('progress').value = ratio;
  });
  const cameras = new Map(scene.views.map((c) => [c.name, c]));
  const included = new Set(version.image_ids);
  details = project.images.filter((image) => image.role === 'detail' && included.has(image.id))
    .map((image) => ({ image, view: cameras.get(image.file_name) }));
  installUI();
  makePins();
  main.hidden = false;
  $('#loading').hidden = true;
  document.documentElement.dataset.ready = scene.format;
  window.addEventListener('pagehide', (e) => { if (!e.persisted) scene.destroy(); });
}

$('#reload').onclick = () => location.reload();
start().catch((err) => {
  console.error(err);
  $('progress').hidden = true;
  $('#reload').hidden = false;
  label($('#message'), err.message);
});
