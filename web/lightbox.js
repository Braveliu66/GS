import { localPath } from './project.js';

export function setupLightbox() {
  const $ = id => document.getElementById(id);
  const dialog = $('lightbox');
  const frame = $('photo-frame');
  const photo = $('photo');
  let images = [], index = 0, scale = 1, x = 0, y = 0, drag;
  const clamp = (v, max) => Math.max(-max, Math.min(max, v));
  const fit = () => Math.min(frame.clientWidth / photo.naturalWidth, frame.clientHeight / photo.naturalHeight, 1);
  function draw() {
    if (!photo.naturalWidth || !dialog.open) return;
    const dx = Math.max(0, (photo.naturalWidth * scale - frame.clientWidth) / 2);
    const dy = Math.max(0, (photo.naturalHeight * scale - frame.clientHeight) / 2);
    x = clamp(x, dx);
    y = clamp(y, dy);
    frame.classList.toggle('zoomed', Boolean(dx || dy));
    photo.style.transform = `translate(${x}px, ${y}px) scale(${scale})`;
    $('zoom-text').textContent = Math.round(scale * 100) + '%';
  }
  function zoom(action, cx = 0, cy = 0) {
    if (!photo.naturalWidth) return;
    const next = action === 'fit' ? fit() : action === 'actual' ? 1 :
      Math.min(6, Math.max(fit(), scale * (action === 'in' ? 1.3 : 1 / 1.3)));
    x = cx - (cx - x) * next / scale;
    y = cy - (cy - y) * next / scale;
    scale = next;
    draw();
  }
  function display() {
    const item = images[index];
    x = y = 0;
    scale = 1;
    drag = null;
    photo.style.visibility = 'hidden';
    const resolution = item.width && item.height ? `　${item.width} × ${item.height}` : '';
    $('photo-title').textContent = `${index + 1} / ${images.length}　${item.name}${resolution}`;
    $('download-image').href = localPath(item.url);
    $('download-image').download = item.name;
    photo.alt = item.name;
    photo.src = localPath(item.url);
    $('zoom-text').textContent = '读取中';
  }
  function change(delta) {
    index = (index + images.length + delta) % images.length;
    display();
  }
  photo.onload = () => {
    zoom('fit');
    photo.style.visibility = 'visible';
  };
  photo.onerror = () => { $('zoom-text').textContent = '无法读取原片'; };
  dialog.addEventListener('click', e => {
    const button = e.target.closest('button');
    if (button?.dataset.zoom) zoom(button.dataset.zoom);
    if (button?.dataset.step) change(Number(button.dataset.step));
  });
  dialog.addEventListener('keydown', e => {
    if (e.key === 'ArrowLeft') change(-1);
    if (e.key === 'ArrowRight') change(1);
    if (e.key === '+' || e.key === '=') zoom('in');
    if (e.key === '-') zoom('out');
    if (e.key === '0') zoom('fit');
  });
  frame.addEventListener('wheel', e => {
    e.preventDefault();
    const rect = frame.getBoundingClientRect();
    zoom(e.deltaY < 0 ? 'in' : 'out', e.clientX - rect.left - rect.width / 2,
      e.clientY - rect.top - rect.height / 2);
  }, { passive: false });
  frame.addEventListener('dblclick', () => zoom(scale === fit() ? 'actual' : 'fit'));
  frame.addEventListener('pointerdown', e => {
    if (e.button !== 0) return;
    frame.setPointerCapture(e.pointerId);
    drag = { x: e.clientX - x, y: e.clientY - y };
  });
  frame.addEventListener('pointermove', e => {
    if (!drag) return;
    x = e.clientX - drag.x;
    y = e.clientY - drag.y;
    draw();
  });
  frame.addEventListener('lostpointercapture', () => { drag = null; });
  dialog.addEventListener('close', () => {
    if (dialog.open) return;
    photo.removeAttribute('src');
    images = [];
  });
  window.addEventListener('resize', () => { if (dialog.open) zoom('fit'); });
  return {
    open(items, item) {
      index = items.indexOf(item);
      if (index < 0) return;
      images = items;
      dialog.showModal();
      display();
    }
  };
}
