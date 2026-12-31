import { icon, mountIcons } from './icons.js';
import { busy, category, changedEngine, html, localPath, maskMode, minViews, orderProjects, pathPart, presets, previewVersion,
  statusText, versionNo } from './project.js';
import { setupImport } from './import.js';
import { setupLightbox } from './lightbox.js';
import { setupLandscape } from './landscape.js';
import { setupPairing } from './pairing.js';
import { setupMaskEditor } from './mask-editor.js';

const $ = id => document.getElementById(id);
const media = matchMedia('(max-width: 920px)');
const dateFmt = new Intl.DateTimeFormat('zh-CN', {
  year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false
});
const formatTime = ms => Number.isFinite(ms) ? dateFmt.format(ms) : '';
const label = status => Object.hasOwn(statusText, status) ? statusText[status] : '未知状态';
const badge = status => `<span class="badge ${html(status)}">${label(status)}</span>`;
const thumb = img => html(localPath(img.thumb_url) || localPath(img.url));
const visible = (id, show) => { $(id).hidden = !show; };
const sameOriginLink = (url, text, glyph) => localPath(url)
  ? `<a href="${html(url)}" target="_blank" rel="noopener" class="text-link">${icon(glyph, 15)}${text}</a>` : '';

let data = null;
let selected = null;
let connected = false;
let query = '';
let oldest = false;
let submitting = false;
let revision = 0;
let timer, toastTimer;
let lastResponse, lastProject, lastLibrary;
let filmKey;
let pollController;
const view = {};
const current = () => data?.projects.find(p => p.id === selected);
const selectedModel = () => current() && previewVersion(current(), view.versionId);
const photos = () => current()?.images.filter(i => !view.details || i.role === 'detail') ?? [];
const selectedPhoto = () => photos().find(i => i.id === view.photoId) ?? photos()[0];

function toast(message) {
  $('toast').textContent = message;
  visible('toast', true);
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => visible('toast', false), 4500);
}

function toggleLibrary(open) {
  if (media.matches) document.body.classList.toggle('drawer', open);
  else document.body.classList.toggle('folded', !open);
  $('toggle-library').setAttribute('aria-expanded', String(open));
  $('library').inert = !open;
}

function resetView(project) {
  selected = project?.id ?? null;
  Object.assign(view, {
    tab: 'auto', versionId: null, photoId: null, details: false,
    pro: false, preset: project?.preset || 'standard', masking: maskMode(project?.mode, project?.mask_mode)
  });
  lastProject = null;
}

function selectProject(id) {
  const project = data?.projects.find(p => p.id === id);
  if (!project) return;
  if (selected !== id) resetView(project);
  history.replaceState(null, '', '#project=' + pathPart(id));
  if (media.matches) toggleLibrary(false);
  render();
}

function renderLibrary() {
  const projects = data.projects;
  const rows = orderProjects(projects, query, oldest);
  const key = JSON.stringify([query, oldest, selected, rows.map(p => [
    p.id, p.name, p.status, p.images.length, p.images[0]?.thumb_url, p.mode
  ])]);
  $('count').textContent = projects.length;
  if (lastLibrary === key) return;
  lastLibrary = key;
  const oldScroll = $('projects').scrollTop;
  $('projects').innerHTML = rows.map(p => `
    <button class="project ${p.id === selected ? 'selected' : ''}" data-project="${html(p.id)}"
      aria-current="${p.id === selected}" title="${html(p.name)}">
      <span class="project-thumb">${p.images.length
        ? `<img src="${thumb(p.images[0])}" alt="" loading="lazy">` : icon(p.mode)}</span>
      <span class="project-summary">
        <strong>${html(p.name)}</strong>
        <small>${icon(p.mode === 'space' ? 'space' : 'object', 14)}${p.images.length} 张 <b>·</b> ${badge(p.status)}</small>
      </span>
    </button>`).join('') || `<div class="nothing">${icon(query ? 'search' : 'library', 26)}
      <p>${query ? '没有匹配的作品' : '还没有作品'}</p>
      ${query ? '<button class="text-link" data-action="clear-search">清空搜索</button>' : '<small>导入后，作品会出现在这里</small>'}</div>`;
  $('projects').scrollTop = oldScroll;
}

function render() {
  if (!data) return;
  if (!current()) resetView(data.projects[0]);
  const { engine } = data;
  const project = current();
  visible('unavailable', false);
  visible('welcome', !project);
  visible('studio', Boolean(project));
  renderLibrary();
  editor.refresh();
  const engineHtml = `<div class="row">${icon('chip', 19)}<strong>${html(engine.name || '本地引擎')}</strong></div>
    <div class="engine-info ${engine.available ? 'good' : 'caution'}">${engine.available ? '引擎就绪' : '仅可查看和导入'}</div>
    ${!engine.available && engine.reason ? `<small>${html(engine.reason)}</small>` : ''}`;
  if ($('engine').innerHTML !== engineHtml) $('engine').innerHTML = engineHtml;
  const title = project ? project.name + ' · 拾景' : '拾景 · 三维工作台';
  if (document.title !== title) document.title = title;
  if (!project) {
    $('model-view').replaceChildren();
    $('original-view').replaceChildren();
    $('filmstrip').replaceChildren();
    filmKey = null;
    lastProject = null;
    return;
  }
  const key = JSON.stringify([project, engine, connected, submitting, view.pro, view.preset, view.versionId, view.masking]);
  if (lastProject === key) return;
  lastProject = key;
  const disabled = busy(project) || submitting || !connected;
  $('project-heading').innerHTML = `
    <div class="category-icon">${icon(project.mode === 'space' ? 'space' : 'object', 22)}</div>
    <div class="project-info"><h1 title="${html(project.name)}">${html(project.name)}</h1>
    <small>${category(project.mode)} <b>·</b> ${formatTime(project.created_at)}</small></div>
    <div class="spacer"></div>
    <button data-action="append" ${disabled ? 'disabled' : ''}>${icon('add')}补拍<span>与特写</span></button>`;
  renderMedia();
  renderInspector(project);
}

function showPhoto(id) {
  view.photoId = id;
  view.tab = 'photos';
  renderMedia();
}

function movePhoto(delta) {
  const items = photos();
  const index = items.indexOf(selectedPhoto());
  if (items.length) showPhoto(items[(index + delta + items.length) % items.length].id);
}

function maskSource(p, item) {
  if (p.mode !== 'object' || !item) return;
  const matches = v => v && (!v.image_ids || v.image_ids.includes(item.id));
  const selected = selectedModel();
  return matches(selected) ? selected : p.versions.find(matches);
}

function renderMedia() {
  const p = current();
  const model = selectedModel();
  const showModel = model && view.tab !== 'photos';
  const item = selectedPhoto();
  const list = photos();
  const count = p.images.filter(i => i.role === 'detail').length;
  const editable = maskSource(p, item);
  const viewerLink = model ? '/viewer/?id=' + pathPart(p.id) + '&amp;version=' + pathPart(model.id) : '';
  $('stage-controls').innerHTML = `
    <div class="tabs">
      <button aria-pressed="${Boolean(showModel)}" data-action="model" ${!model ? 'disabled title="生成三维作品后可查看"' : ''}>${icon('object', 16)}三维预览</button>
      <button aria-pressed="${!showModel}" data-action="photos-tab">${icon('photo', 16)}原片</button>
    </div>
    <div class="spacer"></div>
    ${!showModel && editable ? `<button data-action="mask" class="bare mask-edit" aria-label="修正物品背景"
       title="修正物品背景" ${submitting || !connected ? 'disabled' : ''}>${icon('brush', 16)}
       <span>${p.mask_overrides?.includes(item.id) ? '已修正背景' : '修正背景'}</span></button>` : ''}
    ${showModel ? `<span class="mono">${versionNo(p, model)}</span>
      <a class="icon bare" href="${viewerLink}" target="_blank" rel="noopener" title="在新窗口打开模型" aria-label="在新窗口打开模型">${icon('external')}</a>` :
      item ? `<small class="mono">${list.indexOf(item) + 1} / ${list.length}</small>
      <button class="icon bare" data-action="lightbox" aria-label="全屏查看原片" title="全屏查看原片">${icon('expand')}</button>` : ''}`;
  // Keep one WebGL context alive while inspecting originals and polling.
  // Release it when switching projects or model versions.
  const frame = $('model-view');
  if (frame.dataset.link !== viewerLink) {
    frame.replaceChildren();
    frame.dataset.link = viewerLink;
  }
  if (showModel && !frame.firstElementChild) {
    frame.innerHTML = `<iframe title="三维预览" allowfullscreen src="${viewerLink}"></iframe>`;
  }
  visible('model-view', showModel);
  visible('original-view', !showModel);
  const viewport = $('original-view');
  const key = JSON.stringify([p.id, item?.id, item?.url, list.length]);
  if (showModel) {
    viewport.replaceChildren();
  } else if (viewport.dataset.mediaKey !== key || !viewport.childElementCount) {
    viewport.dataset.mediaKey = key;
    if (item) {
      viewport.innerHTML = `<button class="stage-photo" data-action="lightbox" aria-label="放大原片">
        <img src="${html(localPath(item.url))}" alt="${html(item.name)}"></button>
        <div class="caption">${item.role === 'detail' ? icon('capture', 15) : ''}<span>${html(item.name)}</span></div>
        ${list.length > 1 ? `<button class="back" data-step="-1" aria-label="上一张">${icon('left')}</button>
          <button class="forward" data-step="1" aria-label="下一张">${icon('right')}</button>` : ''}`;
    } else {
      viewport.innerHTML = '<p class="muted">这组素材中暂无照片</p>';
    }
  }

  const strip = $('filmstrip');
  const stripKey = JSON.stringify([p.id, view.details, list.map(i => [i.id, i.thumb_url, i.role]), count]);
  if (filmKey !== stripKey) {
    filmKey = stripKey;
    strip.innerHTML = `
      <div class="filmtitle">
        <button data-action="all" aria-pressed="${!view.details}">全部原片 <span>${p.images.length}</span></button>
        <button data-action="detail-tab" aria-pressed="${view.details}" ${!count ? 'disabled' : ''}>${icon('capture', 15)}特写 <span>${count}</span></button>
        <div class="spacer"></div>
        <button class="icon bare" data-scroll="-1" aria-label="向前滚动">${icon('left', 16)}</button>
        <button class="icon bare" data-scroll="1" aria-label="向后滚动">${icon('right', 16)}</button>
      </div>
      <div class="film">${list.map(i => `<button data-image="${html(i.id)}" title="${html(i.name)}" aria-label="${html(i.name)}">
        <img loading="lazy" draggable="false" alt="" src="${thumb(i)}">
        ${i.role === 'detail' ? icon('capture', 15) : ''}</button>`).join('')}</div>`;
  }
  const previous = strip.querySelector('[aria-current=true]');
  const active = !showModel && item && [...strip.querySelectorAll('[data-image]')].find(b => b.dataset.image === item.id);
  if (previous !== active) {
    previous?.removeAttribute('aria-current');
    if (active) {
      active.setAttribute('aria-current', 'true');
      active.scrollIntoView({ behavior: 'instant', block: 'nearest', inline: 'nearest' });
    }
  }
}

function missedPhotos(p, v) {
  if (!v.unregistered?.length) return '';
  const byFile = new Map(p.images.map(i => [i.file_name, i]));
  return `<details class="missed"><summary>未定位原片 · ${v.unregistered.length}</summary>
    <p>查看是否有模糊或遮挡。若相邻画面重叠太少，可补拍中间视角。</p>
    <ul>${v.unregistered.map(file => {
      const item = byFile.get(file);
      return `<li>${item ? `<button data-original="${html(item.id)}" class="text-link">
        ${icon('photo', 14)}<span>${html(item.name)}</span></button>` : html(file)}</li>`;
    }).join('')}</ul></details>`;
}

function historyRow(p, v) {
  const model = previewVersion(p, view.versionId);
  const canPreview = Boolean(localPath(v.model_url));
  const active = v.id === p.active_version;
  const viewed = v.id === model?.id && view.tab !== 'photos';
  const masking = {
    off: '保留背景', unavailable: '组件不可用，保留背景',
    fallback: '已退回完整场景', ready: '掩码已生成', applied: '已应用去背景'
  };
  const maskLabel = v.mask_mode === 'off' ? masking.off
    : Object.hasOwn(masking, v.mask_status) ? masking[v.mask_status] : '自动去背景';
  const duration = v.finished_at && v.created_at && v.finished_at > v.created_at ?
    Math.max(1, Math.round((v.finished_at - v.created_at) / 1000)) + ' 秒' : '';
  return `<article class="version ${viewed ? 'viewing' : ''}" data-version="${html(v.id)}">
    <div class="row">
      <span class="mono">${versionNo(p, v)}</span>
      <strong>${html(presets[v.preset] || v.preset)}</strong>
      ${active ? '<span class="current-tag">当前</span>' : ''}
      <div class="spacer"></div>${badge(v.status)}
    </div>
    <small>${formatTime(v.created_at)}${duration ? ' · ' + duration : ''}</small>
    <small>${html(v.engine)}${Number.isInteger(v.registered) ? ' · 已定位 ' + v.registered
      + (v.image_ids?.length ? ' / ' + v.image_ids.length : '') + ' 张' : ''}</small>
    ${p.mode === 'object' && v.mask_mode ? `<small>${maskLabel}${v.mask_count ? ' · ' + v.mask_count + ' 张掩码' : ''}</small>` : ''}
    ${v.error ? `<details class="failure"><summary>查看失败原因</summary><p>${html(v.error)}</p></details>` : ''}
    ${v.warnings?.length ? `<details class="notes"><summary>处理提示 · ${v.warnings.length}</summary>
      ${v.warnings.map(w => `<p>${html(w)}</p>`).join('')}</details>` : ''}
    ${missedPhotos(p, v)}
    <div class="row version-actions">
      ${canPreview ? `<button class="text-link" data-preview="${html(v.id)}" ${viewed ? 'disabled' : ''}>${viewed ? '预览中' : '预览'}</button>
        ${!active ? `<button class="text-link" data-activate="${html(v.id)}" ${busy(p) || submitting || !connected ? 'disabled' : ''}>设为当前</button>` : ''}` : ''}
      <div class="spacer"></div>
      ${sameOriginLink(v.report_url, '报告', 'file')}
      ${sameOriginLink(v.log_url, '日志', 'file')}
    </div>
  </article>`;
}

function modelDownloads(p, model) {
  if (!model) return '';
  const n = versionNo(p, model);
  const file = (url, type) => localPath(url)
    ? `<a class="secondary" href="${html(url)}" download="${html(p.name)}-${n}.${type.toLowerCase()}"
        title="下载 ${n} 模型 · ${type}" aria-label="下载 ${n} 模型 · ${type}">${icon('download', 15)}${type} · ${n}</a>`
    : '';
  return `<div class="export">${file(model.model_url, 'PLY')}${file(model.sog_url, 'SOG')}</div>`;
}

function renderInspector(p) {
  const activeJob = busy(p);
  const blocked = !connected || submitting || !data.engine.available || p.images.length < minViews;
  const model = selectedModel();
  const currentJob = p.versions[0];
  const upgrade = changedEngine(p, data.engine);
  const warnings = [...new Set([...(p.warnings || []), ...(currentJob?.warnings || [])])];
  const canActivateNew = model && currentJob?.id !== p.active_version && localPath(currentJob?.model_url);
  const panel = $('inspector');
  const sameProject = panel.dataset.project === p.id;
  const scroll = sameProject ? panel.scrollTop : 0;
  const expanded = sameProject ? [...panel.querySelectorAll('details[open]')]
    .map(d => [d.closest('article').dataset.version, d.className]) : [];
  panel.dataset.project = p.id;
  const disabled = !connected || submitting;
  panel.innerHTML = `<div class="task">
      <div class="row"><h2>重建任务</h2><div class="spacer"></div>${badge(p.status)}</div>
      ${p.stage ? `<p class="stage-text" role="status">${activeJob ? '<span class="spinner"></span>' : ''}${html(p.stage)}</p>` : ''}
      ${activeJob ? '<progress aria-label="任务处理中"></progress>' : ''}
      ${p.error ? `<div class="warning error">${icon('warn', 16)}<span>${html(p.error)}</span></div>` : ''}
      ${warnings.map(w => `<div class="warning">${icon('info', 16)}<span>${html(w)}</span></div>`).join('')}
      ${!data.engine.available ? `<div class="warning">${icon('info', 16)}<span>引擎暂不可用。可查看已导入的素材，恢复后再重建。</span></div>` : ''}
      ${canActivateNew && !activeJob ? `<div class="warning">${icon('info', 16)}<span>
        ${versionNo(p, currentJob)} 已生成，预览后可设为当前版本。</span></div>` : ''}
      ${upgrade && !activeJob ? `<div class="warning">${icon('chip', 16)}<span>
        本机引擎已变更。升级重建会用原片生成新版本，保留当前作品。</span></div>` : ''}
      ${activeJob ? `<button class="full" data-action="cancel" ${disabled ? 'disabled' : ''}>${icon('stop', 16)}取消任务</button>` :
        `<label class="toggle">专业模式 <input type="checkbox" id="pro" ${view.pro ? 'checked' : ''}></label>
        ${view.pro ? presetOptions(view.preset, 'rebuild-preset') : ''}
        ${p.mode === 'object' ? maskOptions(view.masking, 'mask-mode', p.mask_overrides?.length) : ''}
        <button class="primary full" data-action="rebuild" ${blocked ? 'disabled' : ''}>${icon('refresh', 17)}
          ${upgrade ? '升级重建' : p.status === 'imported' ? '开始重建' : p.status === 'failed' ? '重试重建' : '一键重建'}</button>`}
      ${modelDownloads(p, model)}
    </div>
    <section class="versions"><h2>版本记录 <span class="pill">${p.versions.length}</span></h2>
    ${p.versions.map(v => historyRow(p, v)).join('') || '<p class="muted">首次重建后显示版本记录</p>'}</section>`;
  if (expanded.length) {
    panel.querySelectorAll('details').forEach(d => {
      d.open = expanded.some(([id, type]) => id === d.closest('article').dataset.version && type === d.className);
    });
  }
  panel.scrollTop = scroll;
}

function maskOptions(value, id, count = 0) {
  const hint = value === 'off' ? '重建时保留背景，已保存的修正会保留。'
    : data?.engine.masks === false ? '请先安装自动去背景组件。'
      : count ? `已手动修正 ${count} 张，将在下次重建时使用。` : '重建时尝试分离主体。原片保持不变。';
  return `<div class="mask-choice"><label class="toggle">去除物品背景
    <input type="checkbox" id="${id}" ${value === 'auto' ? 'checked' : ''}></label>
    <small>${hint}</small></div>`;
}

function presetOptions(value, id) {
  return `<label class="field preset">处理档位<select id="${id}">
    ${Object.entries(presets).map(([key, name]) =>
      `<option value="${key}" ${key === value ? 'selected' : ''}>${name}</option>`).join('')}
    </select></label>`;
}

function setConnected(value) {
  connected = value;
  $('connection').textContent = connected ? '本地工作台' : '连接中断';
  $('connection').className = connected ? 'connection good' : 'connection caution';
  visible('offline', !connected && !!data);
  if (!connected) {
    $('offline').querySelector('span').textContent = '本地服务连接中断，当前显示上次读取的作品。';
    if (!data) {
      $('unavailable').innerHTML = `${icon('warn', 28)}<h2>无法连接本地工作台</h2>
        <p>请确认电脑上的拾景服务正在运行。</p><button data-action="retry">重新连接</button>`;
    }
  }
}

function schedule() {
  clearTimeout(timer);
  timer = setTimeout(refresh, 2000);
}

async function refresh() {
  clearTimeout(timer);
  if (submitting) return;
  pollController?.abort();
  const aborter = new AbortController();
  pollController = aborter;
  const rev = revision;
  let json;
  try {
    const response = await fetch('/api/state', {
      cache: 'no-store', signal: AbortSignal.any([aborter.signal, AbortSignal.timeout(7000)])
    });
    if (!response.ok) throw new Error();
    json = await response.json();
    if (!Array.isArray(json?.projects) || !json.engine) throw new Error();
  } catch {
    if (aborter.signal.aborted || revision !== rev) return;
    setConnected(false);
    render();
    schedule();
    return;
  }
  if (aborter.signal.aborted || revision !== rev) return;
  schedule();
  const key = JSON.stringify(json);
  if (connected && lastResponse === key) return;
  if (!data) {
    const fromUrl = new URLSearchParams(location.hash.slice(1)).get('project');
    resetView(json.projects.find(p => p.id === fromUrl) ?? json.projects[0]);
  }
  data = json;
  lastResponse = key;
  setConnected(true);
  render();
}

// Pause state polling during writes so old requests cannot overwrite a new version.
async function mutate(operation, target, values, send) {
  if (submitting) throw new Error('正在提交上一项操作，请稍候。');
  if (!connected) throw new Error('请等待本地工作台恢复连接。');
  submitting = true;
  revision++;
  pollController?.abort();
  clearTimeout(timer);
  render();
  const path = '/api/projects' + (target ? '/' + pathPart(target) + '/' + operation : '');
  try {
    let project;
    if (send) {
      project = await send(path, values);
    } else {
      const response = await fetch(path, {
        method: 'POST', headers: { 'X-Shijing': '1', 'Content-Type': 'application/json' },
        body: JSON.stringify(values), signal: AbortSignal.timeout(30000)
      });
      const result = await response.json().catch(() => null);
      if (!response.ok) throw new Error(result?.error || '操作失败，请检查任务状态。');
      project = result;
    }
    if (!project?.id) throw new Error('未收到结果，请先刷新作品库。');
    const i = data.projects.findIndex(p => p.id === project.id);
    if (i === -1) data.projects.unshift(project);
    else data.projects[i] = project;
    lastResponse = null;
    if (send && operation === 'append') {
      $('search').value = query = '';
      resetView(project);
      selectProject(project.id);
    } else if (selected === project.id && operation === 'activate') {
      view.versionId = null;
      view.tab = 'model';
    }
    return project;
  } finally {
    submitting = false;
    render();
    refresh();
  }
}

function action(kind, args = {}) {
  const p = current();
  if (p) mutate(kind, p.id, args).then(() =>
    toast({rebuild: '已提交重建任务', cancel: '已提交取消请求', activate: '已切换当前版本'}[kind]))
    .catch(err => toast(err.message));
}

mountIcons();
setupLandscape($('landscape'));
const importer = setupImport({ current, mutate, presetOptions, toast,
  available: () => data?.engine.available, preset: () => view.pro ? view.preset : 'standard',
  maskOptions, masking: () => view.masking });
const lightbox = setupLightbox();
const editor = setupMaskEditor({
  current, mutate, toast,
  usable: () => connected && !submitting && !busy(current()),
  supported: () => data?.engine.masks !== false
});
function openOriginal(id) {
  const images = current()?.images ?? [];
  const item = images.find(image => image.id === id);
  if (item) lightbox.open(images.filter(image => image.role === item.role), item);
}
window.addEventListener('message', event => {
  const frame = $('viewport').querySelector('iframe');
  if (!frame || $('model-view').hidden || event.origin !== location.origin || event.source !== frame.contentWindow ||
      event.data?.type !== 'shijing:photo') return;
  openOriginal(event.data.id);
});
const actions = {
  new: () => importer.start(),
  append: () => importer.start(current()),
  rebuild: () => action('rebuild', {
    preset: view.pro ? view.preset : 'standard', mask_mode: maskMode(current().mode, view.masking)
  }),
  mask: () => {
    const p = current(), item = selectedPhoto();
    const source = maskSource(p, item);
    if (source) editor.open(p, item, source);
  },
  cancel: () => action('cancel'),
  retry: refresh,
  'clear-search': () => { $('search').value = query = ''; renderLibrary(); },
  model: () => { view.tab = 'model'; renderMedia(); renderInspector(current()); },
  'photos-tab': () => { showPhoto(selectedPhoto()?.id); renderInspector(current()); },
  all: () => { view.details = false; actions['photos-tab'](); },
  'detail-tab': () => { view.details = true; actions['photos-tab'](); },
  lightbox: () => lightbox.open(photos(), selectedPhoto()),
};

document.addEventListener('click', e => {
  const button = e.target.closest('button');
  if (!button || button.disabled) return;
  const d = button.dataset;
  if (d.open) $(d.open).showModal();
  if (d.close !== undefined) button.closest('dialog').close();
  if (d.project) selectProject(d.project);
  if (d.image) { showPhoto(d.image); renderInspector(current()); }
  if (d.original) openOriginal(d.original);
  if (d.preview) { view.versionId = d.preview; actions.model(); }
  if (d.activate) action('activate', { version: d.activate });
  if (d.step && !$('lightbox').open) movePhoto(Number(d.step));
  if (d.scroll) {
    const film = $('filmstrip').querySelector('.film');
    film.scrollBy({left: Number(d.scroll) * film.clientWidth * 0.75, behavior: 'smooth'});
  }
  if (Object.hasOwn(actions, d.action)) actions[d.action]();
});

$('inspector').addEventListener('change', e => {
  if (e.target.id === 'pro') {
    view.pro = e.target.checked;
    renderInspector(current());
    $('pro')?.focus();
  }
  if (e.target.id === 'rebuild-preset') view.preset = e.target.value;
  if (e.target.id === 'mask-mode') {
    view.masking = e.target.checked ? 'auto' : 'off';
    renderInspector(current());
    $('mask-mode')?.focus();
  }
});
setupPairing({
  toast,
  async openProject(id) {
    if (!data?.projects.some(p => p.id === id)) await refresh();
    if (!data?.projects.some(p => p.id === id)) return false;
    $('search').value = query = '';
    selectProject(id);
    return true;
  }
});
$('search').addEventListener('input', e => {
  query = e.target.value;
  if (data) renderLibrary();
});
$('sort').addEventListener('click', e => {
  oldest = !oldest;
  e.currentTarget.classList.toggle('oldest', oldest);
  e.currentTarget.title = oldest ? '最早创建在前，点击倒序' : '最新创建在前，点击倒序';
  if (data) renderLibrary();
});
$('toggle-library').addEventListener('click', () => toggleLibrary($('library').inert));
$('dismiss-library').addEventListener('click', () => toggleLibrary(false));
document.addEventListener('keydown', e => {
  if (e.key === 'Escape' && media.matches && !$('library').inert) toggleLibrary(false);
  if (!current() || document.querySelector('dialog[open]') || e.target.matches('input,select,textarea,button')) return;
  if (e.key === 'ArrowLeft' || e.key === 'ArrowRight') {
    if (view.tab !== 'photos' && selectedModel()) return;
    e.preventDefault();
    movePhoto(e.key === 'ArrowRight' ? 1 : -1);
  }
});
media.addEventListener('change', () => toggleLibrary(!media.matches));
toggleLibrary(!media.matches);
refresh();
