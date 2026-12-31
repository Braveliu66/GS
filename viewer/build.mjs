import { build } from 'esbuild';
import { copyFile, mkdir, readFile, writeFile } from 'node:fs/promises';

await mkdir('dist', { recursive: true });
await build({
  entryPoints: ['src/viewer.js'],
  outfile: 'dist/viewer.js',
  format: 'esm',
  platform: 'browser',
  target: 'es2022',
  bundle: true,
  minify: true,
  legalComments: 'eof'
});
await Promise.all([
  copyFile('src/index.html', 'dist/index.html'),
  copyFile('src/viewer.css', 'dist/viewer.css'),
  copyFile('node_modules/playcanvas/LICENSE', 'dist/PLAYCANVAS-LICENSE.txt')
]);

// Mobile and exported works use one fully local viewer. No CDN or service worker.
const [html, css, js, license] = await Promise.all(['index.html', 'viewer.css', 'viewer.js', 'PLAYCANVAS-LICENSE.txt']
  .map(name => readFile('dist/' + name, 'utf8')));
const inline = html
  .replace('<link rel="stylesheet" href="./viewer.css">', () => '<style>' + css + '</style>')
  .replace('<script type="module" src="./viewer.js"></script>', () =>
    '<!-- ' + license.replaceAll('--', '—') + ' -->\n<!--SHIJING_DATA-->\n<script type="module">' +
    js.replace(/<\/script/gi, '<\\/script') + '</script>');
await writeFile('dist/mobile.html', inline);
