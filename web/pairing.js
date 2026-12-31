// Only desk control requests go here. The server prepares the short-lived QR
// and receives the phone's transfer. The browser never contacts a LAN address.
const $ = id => document.getElementById(id);
const bytes = n => n < 1024 ? n + ' B' : n < 1024 ** 2 ? (n / 1024).toFixed(1) + ' KiB'
  : n < 1024 ** 3 ? (n / 1024 ** 2).toFixed(1) + ' MiB' : (n / 1024 ** 3).toFixed(2) + ' GiB';

export function privateIPv4(address) {
  if (typeof address !== 'string') return false;
  const parts = address.split('.');
  if (parts.length !== 4 || parts.some(t => !/^(0|[1-9]\d{0,2})$/.test(t) || Number(t) > 255)) return false;
  const [a, b] = parts.map(Number);
  return a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168);
}

export function phase(state, now = Date.now()) {
  if (state.project_id) return '已接收';
  if (state.error) return '接收异常';
  if (!state.enabled) return '未开启';
  if (!state.paired) return state.expires_at && state.expires_at <= now ? '二维码已过期' : '等待扫码';
  if (state.total > 0 && state.received >= state.total) return '正在导入';
  if (state.total > 0 || state.received > 0) return '接收中';
  return '已配对';
}

export function setupPairing({ toast, openProject }) {
  const dialog = $('phone-guide');
  const trigger = $('pair-button');
  const address = $('pair-address');
  let state = null;
  let pending, timer;
  let writing = false;
  let networkError = '', actionError = '';
  let lastProjectId = null;

  function render() {
    const s = state ?? {};
    const active = Boolean(s.enabled);
    const complete = Boolean(s.project_id);
    const name = networkError ? '状态未知' : state ? phase(s) : '正在读取状态';
    const title = active ? name : '手机导入';
    trigger.classList.toggle('receiving', active);
    trigger.classList.toggle('uncertain', active && Boolean(networkError || s.error));
    trigger.querySelector('span').textContent = title;
    trigger.setAttribute('aria-label', active ? '手机导入 · ' + name : '从手机导入');
    trigger.title = trigger.getAttribute('aria-label');
    if (!dialog.open) return;

    $('pair-status').textContent = name;
    $('pair-status').classList.toggle('active', active && !networkError && !s.error);
    const addresses = [...new Set((s.addresses ?? []).filter(privateIPv4))];
    if (address.dataset.list !== addresses.join(',')) {
      const previous = address.value;
      address.replaceChildren(...addresses.map(ip => new Option(ip, ip)));
      if (addresses.includes(previous)) address.value = previous;
      address.dataset.list = addresses.join(',');
    }
    $('pair-setup').hidden = active || !addresses.length || !!networkError;
    $('pair-empty').hidden = !state || active || !!addresses.length || !!networkError;
    address.disabled = $('pair-open').disabled = writing || !addresses.length;

    const waiting = active && !s.paired && !complete && !networkError;
    const left = Math.max(0, Math.ceil((s.expires_at - Date.now()) / 1000));
    const valid = /^data:image\/svg\+xml;base64,[a-zA-Z0-9+/=]+$/.test(s.qr);
    const showCode = waiting && valid && left > 0;
    $('pair-code').hidden = !showCode;
    if (showCode) {
      if ($('qr').getAttribute('src') !== s.qr) $('qr').src = s.qr;
      const pad = n => String(n).padStart(2, '0');
      $('pair-time').textContent = '剩余 ' + pad(Math.floor(left / 60)) + ':' + pad(left % 60);
    } else $('qr').removeAttribute('src');

    $('pair-transfer').hidden = !complete && !(active && s.paired);
    const received = Math.max(0, s.received || 0);
    const total = Math.max(0, s.total || 0);
    const progress = $('pair-progress');
    progress.hidden = $('pair-bytes').hidden = complete || !(total || received);
    if (total) progress.value = Math.min(100, Math.floor(100 * received / total));
    else progress.removeAttribute('value');
    $('pair-bytes').textContent = bytes(received) + (total ? ' / ' + bytes(total) + ' · ' + progress.value + '%' : '');
    $('pair-message').textContent = complete ? '素材已导入本机，打开作品可查看重建状态。'
      : networkError || s.error ? '请检查手机和电脑的连接。'
        : !total && !received ? '手机已连接，请在手机上发送素材包。'
          : total && received >= total ? '正在校验素材，请保持工作台运行。' : '正在接收手机素材包，请保持手机连接。';

    const hint = waiting && !showCode ? (left <= 0 ? '二维码已过期，请停止接收后重新开启。'
      : '二维码不可用，请停止接收后重新开启。') : '';
    const error = networkError || actionError || s.error || hint;
    $('pair-error').hidden = !error;
    $('pair-error').textContent = error;
    $('pair-note').hidden = !active;
    $('pair-note').textContent = (s.address ? s.address + ' · ' : '')
      + '收起面板不影响接收。停止接收会撤销手机配对和下载权限。';
    $('pair-actions').hidden = !active && !complete;
    $('pair-close').hidden = !active;
    $('pair-close').disabled = writing;
    $('pair-close').textContent = s.paired ? '停止接收并解绑' : '停止接收';
    $('pair-view').hidden = !complete;
    $('pair-view').disabled = writing;
  }

  // A POST cancels an older poll. Never let that poll resurrect a revoked code.
  async function request(command) {
    if (writing || (!command && pending)) return;
    clearTimeout(timer);
    if (command) {
      pending?.abort();
      writing = true;
      actionError = '';
      render();
    }
    const control = new AbortController();
    pending = control;
    const options = { cache: 'no-store', signal: AbortSignal.any([control.signal, AbortSignal.timeout(8000)]) };
    if (command) Object.assign(options, {
      method: 'POST', headers: { 'X-Shijing': '1', 'Content-Type': 'application/json' },
      body: JSON.stringify(command === 'open' ? {address: address.value} : {})
    });
    try {
      const response = await fetch(command === 'close' ? '/api/pair/close' : '/api/pair', options);
      const result = await response.json().catch(() => null);
      if (pending !== control) return;
      if (command && !response.ok) {
        actionError = result?.error || '操作失败，请检查接收状态。';
        return;
      }
      if (!response.ok || typeof result?.enabled !== 'boolean') throw new Error();
      if (result.project_id && lastProjectId !== result.project_id && state && !dialog.open) {
        toast('手机素材已导入，点击顶部手机按钮打开作品。');
      }
      lastProjectId = result.project_id;
      state = result;
      networkError = '';
    } catch {
      if (pending === control) networkError = '暂时无法读取接收状态，将自动重试。也可通过 USB 导入。';
    } finally {
      if (pending === control) {
        pending = null;
        writing = false;
        render();
        if (dialog.open || state?.enabled || (command && networkError)) {
          timer = setTimeout(() => request(), 2000);
        }
      }
    }
  }

  trigger.addEventListener('click', () => {
    dialog.showModal();
    render();
    request();
  });
  dialog.addEventListener('close', () => {
    if (!dialog.open) $('qr').removeAttribute('src');
  });
  $('pair-open').addEventListener('click', () => {
    if (privateIPv4(address.value) && !state?.enabled) request('open');
  });
  $('pair-close').addEventListener('click', () => request('close'));
  $('pair-view').addEventListener('click', async () => {
    if (!state?.project_id) return;
    if (await openProject(state.project_id)) dialog.close();
    else {
      actionError = '作品列表正在更新，请稍后再试。';
      render();
    }
  });
  window.addEventListener('focus', () => request());
  request();
}
