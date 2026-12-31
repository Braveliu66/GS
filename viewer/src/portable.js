// Export a self-contained document. The runtime is bundled at build time, while
// model bytes, camera poses and explicitly selected photos are added by the browser.
const tag = document.getElementById('embedded-work');
export const embedded = tag ? JSON.parse(tag.textContent) : null;
export const mobile = !embedded && location.pathname === '/player/index.html';
const blobs = new Set();
export const allowedBlob = url => blobs.has(url);

function unpack(base64, type) {
  const binary = atob(base64);
  const data = Uint8Array.from(binary, c => c.charCodeAt(0));
  const url = URL.createObjectURL(new Blob([data], { type }));
  blobs.add(url);
  return url;
}

export function singleWork(params) {
  const format = embedded?.format || 'sog';
  const model = embedded ? unpack(embedded.data, 'application/octet-stream') : '/api/model.sog';
  const images = (embedded?.photos || []).map((p, i) => ({
    id: String(i), name: '细节 ' + (i + 1), role: 'detail', file_name: p.file_name,
    url: unpack(p.jpeg, 'image/jpeg')
  }));
  const version = { id: embedded?.key || 'mobile', [format + '_url']: model,
    cameras_url: mobile ? '/api/cameras.json' : null, image_ids: images.map(i => i.id) };
  const mode = embedded?.mode || (params.get('mode') === 'space' ? 'space' : 'object');
  return { project: { id: version.id, name: '三维作品', mode, images }, version };
}

function encode(blob) {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onerror = () => reject(reader.error);
    reader.onload = () => resolve(reader.result.split(',')[1]);
    reader.readAsDataURL(blob);
  });
}
async function read(url) {
  const response = await fetch(url);
  if (!response.ok) throw new Error('作品资源缺失，请重新生成或检查安装目录');
  return response;
}

// Re-encode to discard EXIF, embedded thumbnails, GPS and camera metadata.
async function detail(url) {
  const image = new Image();
  image.src = url;
  await image.decode();
  const scale = Math.min(1, 4096 / Math.max(image.naturalWidth, image.naturalHeight));
  const canvas = document.createElement('canvas');
  canvas.width = Math.round(image.naturalWidth * scale);
  canvas.height = Math.round(image.naturalHeight * scale);
  canvas.getContext('2d').drawImage(image, 0, 0, canvas.width, canvas.height);
  const jpeg = await new Promise(resolve => canvas.toBlob(resolve, 'image/jpeg', .95));
  if (!jpeg) throw new Error('无法处理这张特写');
  return encode(jpeg);
}

export async function portable({project, version, raw, format, entries, images, checkedUrl}) {
  const html = await (await read('./mobile.html')).text();
  const marker = '<!--SHIJING_DATA-->';
  const at = html.indexOf(marker);
  if (at === -1) throw new Error('请重新构建查看器');
  const model = await (await read(checkedUrl(version[format + '_url']))).blob();
  if (model.size > 180 * 1024 * 1024) throw new Error('交互文档建议使用 180 MiB 以内的模型');
  const photos = [];
  for (const image of images) photos.push({ file_name: image.file_name, jpeg: await detail(checkedUrl(image.url)) });
  const payload = { key: crypto.randomUUID(), mode: project.mode, format, raw, photos, entries, data: await encode(model) };
  // Ensure that a title can never close the JSON element or introduce script tags.
  const data = JSON.stringify(payload).replaceAll('<', '\\u003c');
  return new Blob([html.slice(0, at), '<script id="embedded-work" type="application/json">',
    data, '</script>', html.slice(at + marker.length)], { type: 'text/html;charset=utf-8' });
}
