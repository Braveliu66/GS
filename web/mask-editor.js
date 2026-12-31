import { localPath, pathPart, versionNo } from './project.js';

const $ = id => document.getElementById(id);
const clamp = (v, low, high) => Math.max(low, Math.min(high, v));

function newCanvas() {
  return document.createElement('canvas');
}

async function imageAt(url, item) {
  if (!url) throw new Error('原片路径无效。');
  // Native HTMLImageElement decoding applies EXIF orientation. Do not rotate
  // again. Refuse a downsampled or differently oriented image.
  const image = new Image();
  image.src = url;
  await image.decode();
  if (image.naturalWidth !== item.width || image.naturalHeight !== item.height) {
    throw new Error('图片方向或像素尺寸与原片记录不符，已停止编辑。');
  }
  return image;
}

async function loadMask(path, item, signal) {
  const response = await fetch(path, { signal, cache: 'no-store' });
  if (response.status === 404) return null;
  if (!response.ok) throw new Error('无法读取该版本的背景掩码，请稍后重试。');
  const url = URL.createObjectURL(await response.blob());
  try { return await imageAt(url, item); }
  finally { URL.revokeObjectURL(url); }
}

async function sendMask(path, body) {
  const response = await fetch(path, {
    method: 'POST', body, headers: { 'Content-Type': 'image/png', 'X-Shijing': '1' }
  });
  const result = await response.json().catch(() => null);
  if (!response.ok) throw new Error(result?.error || '无法保存修正，请检查服务状态和图片尺寸。');
  return result;
}

// Strokes stay in oriented source coordinates throughout. History stores only
// those vectors, never one full-resolution bitmap per undo step.
function paint(ctx, w, h, original, strokes) {
  ctx.fillStyle = '#fff';
  ctx.fillRect(0, 0, w, h);
  if (original) ctx.drawImage(original, 0, 0, w, h);
  ctx.lineCap = ctx.lineJoin = 'round';
  for (const {size, color, points} of strokes) {
    ctx.strokeStyle = ctx.fillStyle = color;
    ctx.lineWidth = size;
    ctx.beginPath();
    const [first, ...rest] = points;
    if (rest.length) {
      ctx.moveTo(first.x, first.y);
      for (const pt of rest) ctx.lineTo(pt.x, pt.y);
      ctx.stroke();
    } else {
      ctx.arc(first.x, first.y, size / 2, 0, 2 * Math.PI);
      ctx.fill();
    }
  }
}

async function encode(item, mask, strokes) {
  const image = newCanvas();
  image.width = item.width;
  image.height = item.height;
  try {
    const ctx = image.getContext('2d', { alpha: false });
    if (!ctx) throw new Error('原片太大，无法创建编辑画布。');
    paint(ctx, image.width, image.height, mask, strokes);
    const blob = await new Promise(resolve => image.toBlob(resolve, 'image/png'));
    if (!blob) throw new Error('无法生成完整尺寸的 PNG，请关闭其他程序释放内存后重试。');
    return blob;
  } finally { image.width = image.height = 0; }
}

export function setupMaskEditor({ current, mutate, toast, usable, supported }) {
  const dialog = $('mask-editor');
  const canvas = $('mask-surface');
  const layer = newCanvas();
  const ctx = canvas.getContext('2d', { alpha: false });
  const face = layer.getContext('2d', { alpha: false });
  const brush = $('mask-width');
  const ring = $('brush-ring');
  const compare = $('mask-original');
  let ref, photo, mask, load, frame, drag;
  let tool = 'remove', space = false, saving = false;
  let strokes = [], undone = [];
  let zoom = 1, dx = 0, dy = 0;

  function message(id, content) {
    $(id).textContent = content;
    $(id).hidden = !content;
  }

  const valid = () => current()?.id === ref?.projectId && current()?.mode === 'object';
  const manual = () => valid() && current().mask_overrides?.includes(ref.item.id);
  const movable = () => tool === 'pan' || space || compare.checked || !usable();

  function refresh() {
    if (!dialog.open) return;
    const locked = !valid() || !usable() || saving;
    $('mask-save').disabled = locked || !photo || !strokes.length;
    $('mask-reset').hidden = !manual();
    $('mask-reset').disabled = locked;
    $('mask-cancel').disabled = saving;
    $('mask-undo').disabled = saving || !strokes.length;
    $('mask-redo').disabled = saving || !undone.length;
    $('mask-size').textContent = brush.value + ' px';
    canvas.classList.toggle('movable', movable());
    if (movable()) ring.hidden = true;
    message('mask-warning', !valid() ? '作品已变更，请关闭后重新打开。'
      : saving ? '正在保存修正…' : !usable() ? '请在本机服务连接且作品空闲时编辑。'
        : !supported() ? '请先安装自动去背景组件，再用修正后的原片重建。' : '');
  }

  function geometry() {
    const w = canvas.clientWidth, h = canvas.clientHeight;
    const scale = Math.min(w / ref.item.width, h / ref.item.height) * zoom;
    const mx = Math.max(0, (ref.item.width * scale - w) / 2);
    const my = Math.max(0, (ref.item.height * scale - h) / 2);
    dx = clamp(dx, -mx, mx);
    dy = clamp(dy, -my, my);
    return { w, h, scale, x: (w - ref.item.width * scale) / 2 + dx, y: (h - ref.item.height * scale) / 2 + dy };
  }

  function draw() {
    frame = null;
    if (!photo || !dialog.open) return;
    const { w, h, x, y, scale } = geometry();
    const { width, height } = ref.item;
    const r = Math.min(2, window.devicePixelRatio || 1);
    for (const c of [canvas, layer]) {
      if (c.width !== Math.round(w * r)) c.width = Math.round(w * r);
      if (c.height !== Math.round(h * r)) c.height = Math.round(h * r);
    }
    $('mask-fit').textContent = Math.round(scale * 100) + '%';
    ctx.save();
    ctx.fillStyle = '#0c0d0f';
    ctx.fillRect(0, 0, canvas.width, canvas.height);
    ctx.drawImage(photo, x * r, y * r, width * scale * r, height * scale * r);
    if (!compare.checked) {
      // Tint only the rejected pixels. Work at viewport resolution, never
      // sample the displayed JPEG or write a mask derived from its colors.
      ctx.beginPath();
      ctx.rect(x * r, y * r, width * scale * r, height * scale * r);
      ctx.clip();
      face.save();
      face.setTransform(scale * r, 0, 0, scale * r, x * r, y * r);
      paint(face, width, height, mask, strokes);
      face.restore();
      ctx.globalCompositeOperation = 'multiply';
      ctx.globalAlpha = 0.58;
      ctx.drawImage(layer, 0, 0);
      face.save();
      face.globalCompositeOperation = 'difference';
      face.fillStyle = '#fff';
      face.fillRect(0, 0, layer.width, layer.height);
      face.globalCompositeOperation = 'multiply';
      face.fillStyle = '#f74d3b';
      face.fillRect(0, 0, layer.width, layer.height);
      face.restore();
      ctx.globalCompositeOperation = 'lighter';
      ctx.drawImage(layer, 0, 0);
    }
    ctx.restore();
  }
  function invalidate() {
    if (!frame) frame = requestAnimationFrame(draw);
  }
  function point(event) {
    const rect = canvas.getBoundingClientRect();
    return { x: event.clientX - rect.left, y: event.clientY - rect.top };
  }
  function toPhoto(pt) {
    const {x, y, scale} = geometry();
    return { x: (pt.x - x) / scale, y: (pt.y - y) / scale };
  }
  function showRing(pt) {
    if (!photo || movable()) return;
    const size = Math.max(2, brush.valueAsNumber * geometry().scale);
    Object.assign(ring.style, { width: size + 'px', height: size + 'px', left: pt.x + 'px', top: pt.y + 'px' });
    ring.hidden = false;
  }
  function enlarge(factor, pt) {
    if (!photo || drag) return;
    const old = zoom;
    zoom = clamp(zoom * factor, 1, 64);
    const ox = pt ? pt.x - canvas.clientWidth / 2 : 0;
    const oy = pt ? pt.y - canvas.clientHeight / 2 : 0;
    dx = ox - (ox - dx) * zoom / old;
    dy = oy - (oy - dy) * zoom / old;
    if (pt) showRing(pt);
    invalidate();
  }
  function select(mode) {
    tool = mode;
    for (const button of dialog.querySelectorAll('[data-tool]')) {
      button.setAttribute('aria-pressed', String(button.dataset.tool === mode));
    }
    compare.checked = false;
    refresh();
    invalidate();
  }
  function transfer(from, to) {
    if (drag || saving || !from.length) return;
    to.push(from.pop());
    compare.checked = false;
    refresh();
    invalidate();
  }

  canvas.addEventListener('pointerdown', e => {
    if (!e.isPrimary || !photo || saving || (e.button !== 0 && e.button !== 1)) return;
    const pt = point(e);
    if (movable() || e.button === 1) {
      drag = { start: pt, dx, dy };
    } else {
      const xy = toPhoto(pt);
      if (xy.x < 0 || xy.y < 0 || xy.x > ref.item.width || xy.y > ref.item.height) return;
      drag = { size: brush.valueAsNumber, color: tool === 'remove' ? '#000' : '#fff', points: [xy] };
      strokes.push(drag);
      undone = [];
      refresh();
      invalidate();
    }
    canvas.setPointerCapture(e.pointerId);
  });
  canvas.addEventListener('pointermove', e => {
    if (!e.isPrimary) return;
    const pt = point(e);
    showRing(pt);
    if (!drag) return;
    if (drag.start) {
      dx = drag.dx + pt.x - drag.start.x;
      dy = drag.dy + pt.y - drag.start.y;
    } else drag.points.push(toPhoto(pt));
    invalidate();
  });
  canvas.addEventListener('lostpointercapture', () => { drag = null; });
  canvas.addEventListener('pointerleave', () => { ring.hidden = true; });
  canvas.addEventListener('wheel', e => {
    e.preventDefault();
    enlarge(e.deltaY < 0 ? 1.25 : 0.8, point(e));
  }, { passive: false });
  $('mask-plus').onclick = () => enlarge(1.25);
  $('mask-minus').onclick = () => enlarge(0.8);
  $('mask-fit').onclick = () => { zoom = 1; dx = dy = 0; invalidate(); };
  $('mask-undo').onclick = () => transfer(strokes, undone);
  $('mask-redo').onclick = () => transfer(undone, strokes);
  compare.onchange = () => { refresh(); invalidate(); };
  brush.oninput = refresh;
  for (const button of dialog.querySelectorAll('[data-tool]')) button.onclick = () => select(button.dataset.tool);
  dialog.addEventListener('keydown', e => {
    if (e.code === 'Space' && !e.repeat) {
      e.preventDefault();
      space = true;
      refresh();
    } else if (e.ctrlKey && e.key.toLowerCase() === 'z') {
      e.preventDefault();
      if (e.shiftKey) transfer(undone, strokes);
      else transfer(strokes, undone);
    }
  });
  const releaseSpace = () => { space = false; refresh(); };
  dialog.addEventListener('keyup', e => { if (e.code === 'Space') releaseSpace(); });
  window.addEventListener('blur', releaseSpace);
  new ResizeObserver(invalidate).observe(canvas);

  async function read() {
    load?.abort();
    const pending = new AbortController();
    load = pending;
    photo = mask = null;
    strokes = [];
    undone = [];
    zoom = 1;
    dx = dy = 0;
    brush.max = Math.round(Math.max(ref.item.width, ref.item.height) / 3) || 1;
    brush.value = Math.max(1, Math.round(brush.max / 9));
    select('remove');
    canvas.width = layer.width = 0;
    message('mask-status', '正在读取原片和背景掩码…');
    message('mask-error', '');
    try {
      const images = await Promise.all([
        imageAt(localPath(ref.item.url), ref.item),
        loadMask(ref.path, ref.item, pending.signal)
      ]);
      if (pending.signal.aborted) return;
      [photo, mask] = images;
      message('mask-status', mask ? (manual() ? '已载入手动修正' : '已载入 ' + ref.number + ' 的自动掩码')
        : '当前照片没有掩码，已从全部保留开始。');
      invalidate();
    } catch (err) {
      if (pending.signal.aborted) return;
      message('mask-status', '暂时无法编辑这张原片。');
      message('mask-error', err.name === 'EncodingError' ? '图片解码失败，请检查原片和掩码。' : err.message);
    } finally { refresh(); }
  }
  async function save(reset) {
    if (saving || !usable() || !valid() || (!reset && (!photo || !strokes.length))) return;
    if (reset && !window.confirm('移除这张原片已保存的手动修正？下次重建将使用自动结果。')) return;
    saving = true;
    refresh();
    message('mask-error', '');
    try {
      const body = reset ? null : await encode(ref.item, mask, strokes);
      await mutate(ref.operation + (reset ? '?reset=true' : ''), ref.projectId, body, sendMask);
      if (reset) await read();
      else {
        dialog.close();
        toast('修正已保存。请开启去除物品背景，再重建新版本。');
      }
    } catch (err) {
      message('mask-error', err.message);
    } finally { saving = false; refresh(); }
  }
  function close() {
    if (saving || (strokes.length && !window.confirm('放弃此照片尚未保存的背景修正？'))) return;
    dialog.close();
  }
  $('mask-save').onclick = () => save(false);
  $('mask-reset').onclick = () => save(true);
  $('mask-cancel').onclick = close;
  dialog.addEventListener('cancel', e => { e.preventDefault(); close(); });
  dialog.addEventListener('close', () => {
    if (dialog.open) return;
    load?.abort();
    ref = photo = mask = drag = null;
    space = false;
    ring.hidden = true;
    strokes = [];
    undone = [];
    canvas.width = layer.width = 0;
  });
  return {
    refresh,
    open(project, item, version) {
      if (project.mode !== 'object') return;
      const operation = 'masks/' + pathPart(version.id) + '/' + pathPart(item.id) + '.png';
      ref = { projectId: project.id, item, operation, number: versionNo(project, version),
        path: '/api/projects/' + pathPart(project.id) + '/' + operation };
      $('mask-name').textContent = `${item.name} · ${item.width} × ${item.height} · ${ref.number}`;
      dialog.showModal();
      read();
    }
  };
}
