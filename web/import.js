import { html, initialName, isArchive, minViews, Selection, selectionInfo } from './project.js';
import { icon } from './icons.js';

const $ = id => document.getElementById(id);
const pageSize = 8;
const size = bytes => bytes < 1024 ** 2 ? Math.ceil(bytes / 1024) + ' KB'
  : bytes < 1024 ** 3 ? (bytes / 1024 ** 2).toFixed(1) + ' MB'
    : (bytes / 1024 ** 3).toFixed(2) + ' GB';

function upload(path, body) {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    const caption = $('transfer').querySelector('label');
    const bar = $('transfer-bar');
    caption.textContent = '准备导入';
    bar.removeAttribute('value');
    xhr.upload.onprogress = event => {
      if (!event.lengthComputable) return;
      if (event.loaded < event.total) {
        bar.value = Math.floor(100 * event.loaded / event.total);
        caption.textContent = '传入本地工作台 · ' + bar.value + '%';
      } else {
        bar.removeAttribute('value');
        caption.textContent = '正在校验素材，请保持窗口打开';
      }
    };
    xhr.open('POST', path);
    xhr.responseType = 'json';
    xhr.setRequestHeader('X-Shijing', '1');
    xhr.onload = () => {
      if (xhr.status >= 200 && xhr.status < 300) resolve(xhr.response);
      else reject(new Error(xhr.response?.error || (xhr.status === 413
        ? '本次素材超过工作台接收上限，请分批导入。' : '导入失败，请检查素材。')));
    };
    xhr.onerror = () => reject(new Error('连接中断，请先确认作品库中有没有新增作品，再尝试导入。'));
    xhr.send(body);
  });
}

export function setupImport({ current, mutate, presetOptions, toast, available, preset, maskOptions, masking }) {
  const modal = $('upload');
  const form = $('import-form');
  const section = $('selected-files');
  const button = $('submit-import');
  const error = $('import-error');
  let selection, target, page = 0;
  let previewUrls = [];
  let working = false;
  let suggested = '';

  function releasePreviews() {
    previewUrls.forEach(url => URL.revokeObjectURL(url));
    previewUrls = [];
  }

  function setError(message) {
    error.textContent = message;
    error.hidden = !message;
    if (message) error.scrollIntoView({block: 'nearest'});
  }

  function renderSelection() {
    releasePreviews();
    const files = selection.files;
    if (!target && (!$('name').value || $('name').value === suggested)) {
      suggested = initialName(files[0]?.file);
      $('name').value = suggested;
    }
    const { hasArchive, bytes, few, error: limit } = selectionInfo(files, target ? current().images.length : 0);
    button.disabled = !files.length || !!limit;
    button.textContent = available() && (!files.length || !few)
      ? (target ? '加入并重建' : '导入并重建') : '保存到作品库';
    if (!files.length) {
      section.replaceChildren();
      return;
    }
    const details = files.filter(x => x.role === 'detail').length;
    const zipHint = target
      ? '可重新导入同一组拍摄的完整素材包，工作台会跳过重复原片。'
      : '手机素材包内的拍摄类型优先。保留自动填写的文件名将使用包内作品名。多个素材包的拍摄类型须相同。';
    const pages = Math.ceil(files.length / pageSize);
    page = Math.max(0, Math.min(page, pages - 1));
    const start = page * pageSize;
    const items = files.slice(start, start + pageSize).map(({ file, role }, i) => {
      const zip = isArchive(file);
      const detail = role === 'detail';
      const url = zip ? '' : URL.createObjectURL(file);
      if (url) previewUrls.push(url);
      return `<li>
        ${zip ? icon('zip', 26) : `<img src="${html(url)}" alt="">`}
        <span class="filename" title="${html(file.name)}">${html(file.name)}</span>
        <small>${size(file.size)}</small>
        ${zip ? '<span class="mono">ZIP</span>' : `<button type="button" data-role="${i + start}"
          class="role" aria-pressed="${detail}" title="切换普通照片与高清特写">${detail ? '特写' : '普通'}</button>`}
        <button class="bare icon" type="button" data-remove="${i + start}" aria-label="移除 ${html(file.name)}">${icon('close', 14)}</button>
      </li>`;
    }).join('');
    section.innerHTML = `<div class="row selection-summary">
      <strong>已选 ${files.length} 个文件</strong><small>${size(bytes)}${details ? ` · 特写 ${details} 张` : ''}</small>
      <div class="spacer"></div>
      <button type="button" data-clear class="text-link">清空</button>
    </div>
    ${hasArchive ? `<p class="selection-hint">${zipHint}</p>` : ''}
    ${few ? `<p class="selection-hint">可先保存原片。补齐至少 ${minViews} 张不同视角的照片后再开始重建。</p>` : ''}
    ${limit ? `<p class="inline-error" role="alert">${limit}</p>` : ''}
    <ul class="file-list">${items}</ul>
    ${pages > 1 ? `<div class="pagination">
      <button class="icon bare" type="button" data-page="-1" ${page <= 0 ? 'disabled' : ''} aria-label="上一页">${icon('left')}</button>
      <span class="mono">${page + 1} / ${pages}</span>
      <button class="icon bare" type="button" data-page="1" ${page === pages - 1 ? 'disabled' : ''} aria-label="下一页">${icon('right')}</button>
    </div>` : ''}`;
  }

  function start(project) {
    if (working) return;
    selection = new Selection();
    page = 0;
    target = project?.id ?? null;
    suggested = '';
    form.reset();
    $('project-fields').hidden = !!project;
    $('name').required = !project;
    $('append-hint').hidden = !project;
    $('append-hint').textContent = project
      ? `将素材加入「${project.name}」。建议在全景与特写之间补几张过渡照片。` : '';
    $('upload-title').textContent = project ? '补拍与加特写' : '新建作品';
    $('import-settings').innerHTML = available()
      ? `<label class="toggle">专业模式 <input id="import-pro" type="checkbox" ${project && preset() !== 'standard' ? 'checked' : ''}></label>
        <div id="import-presets">${presetOptions(project ? preset() : 'standard', 'import-preset')}</div>
        <div id="import-masking">${maskOptions(project ? masking() : 'auto', 'import-mask-mode')}</div>`
      : `<p class="warning">${icon('info', 16)}本机暂时无法重建。可先保存原片，待引擎就绪后再开始。</p>`;
    if ($('import-presets')) $('import-presets').hidden = !$('import-pro').checked;
    if ($('import-masking')) $('import-masking').hidden = project?.mode === 'space';
    setError('');
    renderSelection();
    if (!modal.open) modal.showModal();
  }

  function add(files, source = 'photos') {
    if (!files.length || working) return;
    if (!modal.open) start();
    const skipped = selection.add(files, source === 'details' ? 'detail' : 'normal');
    page = Math.floor((selection.files.length - 1) / pageSize);
    renderSelection();
    setError(skipped ? `已跳过 ${skipped} 个重复、空白或不支持的文件。` : '');
  }

  for (const id of ['photos', 'folder', 'details']) {
    $(id).addEventListener('change', e => {
      add([...e.target.files], id);
      e.target.value = '';
    });
  }

  document.addEventListener('click', e => {
    const picker = e.target.closest('button')?.dataset.action;
    if (!working && ['photos', 'folder', 'details'].includes(picker)) {
      if ($('phone-guide').open) $('phone-guide').close();
      $(picker).click();
    }
  });

  section.addEventListener('click', e => {
    const d = e.target.closest('button')?.dataset;
    if (!d || working) return;
    if (d.role !== undefined) selection.toggle(Number(d.role));
    if (d.remove !== undefined) selection.remove(Number(d.remove));
    if (d.clear !== undefined) selection = new Selection();
    if (d.page) page += Number(d.page);
    renderSelection();
    setError('');
  });

  form.addEventListener('change', e => {
    if (e.target.id === 'import-pro') $('import-presets').hidden = !e.target.checked;
    if (e.target.id === 'import-mask-mode') {
      $('import-masking').innerHTML = maskOptions(e.target.checked ? 'auto' : 'off', 'import-mask-mode');
      $('import-mask-mode').focus();
    }
    if (e.target.name === 'mode' && $('import-masking')) $('import-masking').hidden = e.target.value === 'space';
  });
  form.addEventListener('submit', async e => {
    e.preventDefault();
    if (working || button.disabled || !selection.files.length) return;
    const name = $('name').value.trim();
    if (!target && !name) return setError('请填写作品名称。');
    if (target && current()?.id !== target) return setError('原作品已变更，请关闭窗口后重试。');
    const settings = $('import-pro')?.checked ? $('import-preset').value : 'standard';
    const mode = target ? current().mode : form.elements.mode.value;
    const maskChoice = $('import-mask-mode')?.checked === false ? 'off' : 'auto';
    const data = selection.formData(target ? null : name, mode, settings, maskChoice);
    setError('');
    working = true;
    const controls = [...form.elements].filter(c => !c.disabled);
    controls.forEach(c => c.disabled = true);
    $('transfer').hidden = false;
    $('transfer').scrollIntoView({block: 'nearest'});
    try {
      const result = await mutate('append', target, data, upload);
      modal.close();
      toast(['queued', 'running'].includes(result.status)
        ? '素材已导入，请在重建任务中查看进度。' : '素材已保存到本地');
    } catch (err) {
      setError(err.message);
    } finally {
      working = false;
      controls.forEach(c => c.disabled = false);
      $('transfer').hidden = true;
    }
  });

  modal.addEventListener('cancel', e => {
    if (working) e.preventDefault();
  });
  modal.addEventListener('close', () => {
    if (modal.open) return;
    releasePreviews();
    selection = null;
    section.replaceChildren();
  });

  const indicate = active => {
    $('drag-hint').hidden = !active || modal.open;
    modal.classList.toggle('dragging', active);
  };
  document.addEventListener('dragover', e => {
    if (!e.dataTransfer.types.includes('Files')) return;
    e.preventDefault();
    if (!working && !document.querySelector('dialog[open]:not(#upload)')) indicate(true);
  });
  document.addEventListener('dragleave', e => {
    if (!e.relatedTarget) indicate(false);
  });
  document.addEventListener('drop', e => {
    e.preventDefault();
    indicate(false);
    if (working || document.querySelector('dialog[open]:not(#upload)')) return;
    if ([...e.dataTransfer.items].some(item => item.webkitGetAsEntry?.()?.isDirectory)) {
      if (modal.open) setError('导入整个文件夹时，请点“选文件夹”。');
      else toast('导入整个文件夹时，请点“选择文件夹”。');
      return;
    }
    add([...e.dataTransfer.files]);
  });
  return { start };
}
