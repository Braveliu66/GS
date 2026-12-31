// Small, local, stroke-only icons. These paths never contain user data.
const paths = {
  brush: 'M10 14 19 3a2 2 0 0 1 3 3L11 16M10 14a4 4 0 0 0-6 3q0 2-2 3 10 3 10-4Z',
  hand: 'M6.5 12V6a1.5 1.5 0 0 1 3 0v5-7a1.5 1.5 0 0 1 3 0v7-6a1.5 1.5 0 0 1 3 0v6-3a1.5 1.5 0 0 1 3 0v6c0 10-10 9-12 5l-4-6a1.7 1.7 0 0 1 2.5-2l2 2',
  undo: 'M3 10h11q7 0 7 8M9 4l-6 6 6 6',
  redo: 'M21 10h-11q-7 0-7 8m12-14 6 6-6 6',
  add: 'M12 5v14M5 12h14',
  close: 'm6 6 12 12M18 6 6 18',
  check: 'm4 12 5 5L20 6',
  up: 'm6 15 6-6 6 6',
  down: 'm6 9 6 6 6-6',
  left: 'm15 6-6 6 6 6',
  right: 'm9 6 6 6-6 6',
  search: 'M18 10.5A7.5 7.5 0 1 1 3 10.5a7.5 7.5 0 0 1 15 0ZM16 16l5 5',
  sort: 'M3 6h11M3 11h8M3 16h5M17 5v15m-4-4 4 4 4-4',
  upload: 'M12 16V3m-5 5 5-5 5 5M4 14v5a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-5',
  download: 'M12 3v13m-5-5 5 5 5-5M4 15v4a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-4',
  folder: 'M2 18V6a2 2 0 0 1 2-2h5l2.5 3H20a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2ZM2 10h20',
  photo: 'M3 6a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2ZM3 16l5-5 6 6m-2-2 4-4 5 5M16 8a1.3 1.3 0 1 1-2.6 0A1.3 1.3 0 1 1 16 8Z',
  library: 'M4 4v16M9 4v16M14 5l5 15M12.8 9l4.6-1.5M15.7 17l4.5-1.5',
  chip: 'M5 5h14v14H5zM9 9h6v6H9zM9 2v3m6-3v3M9 19v3m6-3v3M2 9h3m-3 6h3m14-6h3m-3 6h3',
  lock: 'M5 10h14v11H5zM8 10V7a4 4 0 0 1 8 0v3m-4 4v3',
  phone: 'M6 5a2 2 0 0 1 2-2h8a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2zM11 17.5h2',
  menu: 'M3 5h18M3 12h18M3 19h18',
  panel: 'M3 6a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2zM9 4v16',
  object: 'M3.5 7 12 2l8.5 5v10L12 22l-8.5-5zM3.5 7l8.5 5 8.5-5M12 12v10',
  space: 'M3 7.5 12 3l9 4.5v12L12 16l-9 3.5zM12 3v13M8 10l-2 1v3l2-.9z',
  help: 'M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0Zm-11.8-2.6a2.8 2.8 0 0 1 5.6 0c0 2-2.8 2.2-2.8 4.2M12 17h.01',
  info: 'M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0ZM12 11v5m0-9v.2',
  warn: 'M11 4 2.5 19Q2 21 4 21h16q2 0 1.5-2L13 4q-1-1.5-2 0ZM12 10v4m0 3v.2',
  external: 'M10 5H5a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-5m-8-1L21 3m-7 0h7v7',
  expand: 'M3 9V3h6m6 0h6v6m0 6v6h-6m-6 0H3v-6',
  capture: 'M3 9V6a2 2 0 0 1 2-2h4m6 0h4a2 2 0 0 1 2 2v3m0 6v3a2 2 0 0 1-2 2h-4m-6 0H5a2 2 0 0 1-2-2v-3m13-3a4 4 0 1 1-8 0 4 4 0 1 1 8 0Z',
  refresh: 'M20 10a8 8 0 0 0-14-3l-2 3m0-6v6h6M4 14a8 8 0 0 0 14 3l2-3m0 6v-6h-6',
  sliders: 'M3 7h4m4 0h10M3 17h10m4 0h4M7 5h4v4H7zm6 10h4v4h-4z',
  history: 'M3 11a9 9 0 1 1 2 7M3 5v6h6m3-4v6l3 2',
  file: 'M5 3h10l4 4v14H5zM14 3v5h5M9 12h6m-6 4h6',
  zip: 'M5 3h10l4 4v14H5zM14 3v5h5M10 3v1m1 2v1m-1 2v1m1 2v1m-2 2h3v3H9z',
  stop: 'M6 6h12v12H6z',
  in: 'M17 10a7 7 0 1 1-14 0 7 7 0 0 1 14 0Zm-2 5 6 6M7 10h6m-3-3v6',
  out: 'M17 10a7 7 0 1 1-14 0 7 7 0 0 1 14 0Zm-2 5 6 6M7 10h6',
};

export function icon(name, size = 18) {
  return `<svg width="${size}" height="${size}" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-linecap="round" stroke-linejoin="round" stroke-width="1.8" aria-hidden="true"><path d="${paths[name] || ''}"/></svg>`;
}

export function mountIcons() {
  for (const node of document.querySelectorAll('[data-icon]')) {
    node.insertAdjacentHTML('afterbegin', icon(node.dataset.icon, node.dataset.size || 18));
  }
}
