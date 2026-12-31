// Pure helpers shared by the desktop UI and its offline tests.
export const presets = { quick: '快速预览', standard: '标准重建', quality: '高质量' };
export const statusText = {
  imported: '已导入', queued: '排队中', running: '处理中', ready: '已完成',
  failed: '处理失败', cancelled: '已取消', partial: '部分完成'
};
export const busy = item => ['queued', 'running'].includes(item?.status);
export const category = mode => mode === 'space' ? '空间记录' : '商品与收藏品';
export const maskMode = (mode, requested) => mode === 'object' && requested !== 'off' ? 'auto' : 'off';
export const html = value => String(value ?? '').replace(/[&<>"']/g, c =>
  ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
export const pathPart = id => encodeURIComponent(id);

// Projects reference files served by this workbench. Keep the client offline,
// including when displaying paths that may originate in an imported archive.
export function localPath(path) {
  return typeof path === 'string' && /^\/(?!\/)/.test(path) && !/[\\\u0000-\u001f]/.test(path)
    ? path : '';
}

export function orderProjects(items, search, oldest) {
  const term = search.trim().toLocaleLowerCase();
  return items.filter(p => (p.name + ' ' + category(p.mode)).toLocaleLowerCase().includes(term))
    .sort((a, b) => (oldest ? 1 : -1) * (a.created_at - b.created_at));
}

export function previewVersion(project, chosenId) {
  const models = project.versions.filter(v => localPath(v.model_url));
  return models.find(v => v.id === chosenId) ??
    models.find(v => v.id === project.active_version) ?? models[0];
}

// A different engine fingerprint signals change, not a quality guarantee.
// Compare with the latest usable result, including one still under review.
export function changedEngine(project, engine) {
  if (!engine.available || !engine.sha256) return false;
  const previous = project.versions.find(v => localPath(v.model_url))?.engine_sha256;
  return Boolean(previous && previous.toLowerCase() !== engine.sha256.toLowerCase());
}

export function versionNo(project, version) {
  return 'V' + (project.versions.length - project.versions.findIndex(v => v.id === version.id));
}

export const isArchive = file => /\.zip$/i.test(file.name);
const isPhoto = file => /\.(jpe?g|png)$/i.test(file.name);
export const minViews = 4;
const mib = 1024 * 1024;

// Show obvious size errors before transferring a large batch. Only the server
// can validate the ZIP manifest, expanded sizes and true content duplicates.
export function selectionInfo(files, existing = 0) {
  const hasArchive = files.some(x => isArchive(x.file));
  const bytes = files.reduce((n, item) => n + item.file.size, 0);
  const few = !hasArchive && existing + files.length < minViews;
  let error = '';
  if (files.length > 1500) error = '一次最多选择 1500 个文件。';
  else if (bytes >= 2048 * mib) error = '本次素材达到 2 GiB，请分批导入。';
  else if (files.some(x => !isArchive(x.file) && x.file.size > 64 * mib)) {
    error = '单张照片不能超过 64 MiB，请移除过大的文件。';
  }
  return { hasArchive, bytes, few, error };
}

export function initialName(first) {
  if (!first) return '';
  const folder = first.webkitRelativePath?.split('/')[0];
  return (folder || first.name.replace(/\.[^.]+$/, '')).trim().slice(0, 100);
}

export class Selection {
  files = [];
  #seen = new Set();

  add(files, role = 'normal') {
    let skipped = 0;
    for (const file of files) {
      // Distinct photos from different cameras can share all file metadata.
      // Leave deduplication across file picks to the server's content hashes.
      if ((!isPhoto(file) && (role === 'detail' || !isArchive(file))) ||
          file.size === 0 || this.#seen.has(file)) {
        skipped++;
        continue;
      }
      this.#seen.add(file);
      this.files.push({ file, role });
    }
    return skipped;
  }

  remove(index) {
    const [item] = this.files.splice(index, 1);
    if (item) this.#seen.delete(item.file);
  }

  toggle(index) {
    const item = this.files[index];
    if (item && isPhoto(item.file)) item.role = item.role === 'detail' ? 'normal' : 'detail';
  }

  formData(name, mode, preset, masking) {
    const data = new FormData();
    if (name !== null) {
      data.append('name', name);
      data.append('mode', mode);
    }
    data.append('preset', preset);
    data.append('mask_mode', maskMode(mode, masking));
    for (const { file, role } of this.files) {
      data.append(role === 'detail' ? 'detail_files' : 'files', file, file.name);
    }
    return data;
  }
}
