// Decorative contour drawing for the empty library. It never stands in for a scan.
export function setupLandscape(canvas) {
  const ctx = canvas.getContext('2d');
  if (!ctx) return;
  function paint() {
    const w = canvas.clientWidth, h = canvas.clientHeight;
    if (!w || !h) return;
    const ratio = Math.min(2, devicePixelRatio || 1);
    canvas.width = w * ratio;
    canvas.height = h * ratio;
    ctx.scale(ratio, ratio);
    const gradient = ctx.createLinearGradient(0, 0, w, 0);
    for (const [offset, color] of [[0, '#fd965f'], [.22, '#f7b178'], [.51, '#d27f4f'],
      [.76, '#fed594'], [1, '#f58751']]) gradient.addColorStop(offset, color);
    ctx.strokeStyle = gradient;
    ctx.lineWidth = .82;
    // Layered ridgelines, drawn back to front to hide the far slopes.
    for (let row = 0; row < 68; row++) {
      const t = row / 67;
      const points = [];
      for (let x = -2; x <= w + 4; x += 2) {
        const u = x / w;
        const peak = (c, r) => Math.exp(-Math.pow((u - c) / r, 2));
        const ridge = 0.46 * peak(.89 + t * .19, .125) + .16 * peak(.72 - t * .12, .13)
          + .41 * peak(.05 + t * .16, .135) + .12 * peak(.22 - t * .09, .16);
        const ripple = .041 * Math.sin(14 * u + 6 * t) + .028 * Math.sin(29 * u - 4 * t)
          + .010 * Math.sin(53 * u + 8 * t);
        points.push([x, h * (.63 + .6 * t - ridge * (1 - t * .43) + ripple)]);
      }
      ctx.globalAlpha = 1;
      ctx.beginPath();
      ctx.moveTo(-2, h);
      for (const [x, y] of points) ctx.lineTo(x, y);
      ctx.lineTo(w + 4, h);
      ctx.fillStyle = '#191919';
      ctx.fill();
      ctx.globalAlpha = .34 + .34 * Math.sin(Math.PI * t);
      ctx.stroke();
    }
    ctx.globalAlpha = 1;
  }
  new ResizeObserver(paint).observe(canvas);
}
