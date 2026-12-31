import { build } from 'esbuild';
import { copyFile, mkdir } from 'node:fs/promises';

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
