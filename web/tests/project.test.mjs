import test from 'node:test';
import assert from 'node:assert/strict';
import {
  Selection, busy, changedEngine, html, initialName, localPath, orderProjects,
  previewVersion, selectionInfo, versionNo
} from '../project.js';

const file = (name, content = 'content') => new File([content], name, { lastModified: 1 });

test('selection sends unmodified files with independent roles and append omits project metadata', async () => {
  const files = new Selection();
  const first = file('frame.jpg', 'abc');
  const second = file('frame.jpg', 'xyz');
  const zip = file('拾景.ZIP');
  assert.equal(files.add([first, first, second, zip, file('a.mp4'), file('empty.png', '')]), 3);
  assert.equal(files.add([zip, file('近景.PNG')], 'detail'), 1);
  files.toggle(0);
  files.toggle(2);
  const body = files.formData('藏品', 'object', 'quality');
  assert.equal(body.get('name'), '藏品');
  assert.equal(body.get('mode'), 'object');
  assert.equal(body.get('preset'), 'quality');
  assert.equal(body.get('mask_mode'), 'auto');
  assert.deepEqual(body.getAll('files').map(f => f.name), ['frame.jpg', '拾景.ZIP']);
  assert.deepEqual(body.getAll('detail_files').map(f => f.name), ['frame.jpg', '近景.PNG']);
  assert.equal(await body.get('files').text(), 'xyz');
  assert.equal(await body.get('detail_files').text(), 'abc');
  files.remove(0);
  assert.equal(files.add([first]), 0);
  const append = files.formData(null, 'space', 'quick');
  assert.equal(append.has('mode') || append.has('name'), false);
  assert.equal(append.get('preset'), 'quick');
  assert.equal(append.get('mask_mode'), 'off');
  assert.equal(files.formData(null, 'object', 'standard', 'off').get('mask_mode'), 'off');
  assert.equal(files.formData(null, 'space', 'quality', 'auto').get('mask_mode'), 'off');
});

test('import uses the ZIP stem or folder name and avoids guessing the archive photo count', () => {
  assert.equal(initialName({ name: '外景.01.zip' }), '外景.01');
  assert.equal(initialName({ webkitRelativePath: '静物/照片/1.jpg' }), '静物');
  const batch = [{ file: file('image.jpeg') }];
  assert.equal(selectionInfo(batch).few, true);
  assert.equal(selectionInfo(batch, 3).few, false);
  assert.equal(selectionInfo([{ file: file('素材.zip') }]).few, false);
  assert.ok(selectionInfo([{ file: { name: 'image.jpg', size: 64 * 1024 ** 2 + 1 } }]).error);
  assert.ok(selectionInfo(Array(1501).fill(batch[0])).error);
});

test('selected preview does not activate a version and failures do not hide usable models', () => {
  const versions = [
    { id: 'c', status: 'failed', model_url: null },
    { id: 'b', status: 'partial', model_url: '/v/b/model.ply', engine_sha256: 'aa' },
    { id: 'a', status: 'ready', model_url: '/v/a/model.ply', engine_sha256: 'bb' }
  ];
  const p = { versions, active_version: 'a' };
  assert.equal(previewVersion(p)?.id, 'a');
  assert.equal(previewVersion(p, 'c')?.id, 'a');
  assert.equal(previewVersion(p, 'b')?.id, 'b');
  assert.equal(versionNo(p, versions[1]), 'V2');
  assert.equal(p.active_version, 'a');
  assert.equal(changedEngine(p, { available: true, sha256: 'AA' }), false);
  assert.equal(changedEngine(p, { available: true, sha256: 'cc' }), true);
  assert.equal(changedEngine(p, { available: false, sha256: 'cc' }), false);
  assert.equal(changedEngine(p, { available: true }), false);
});

test('project list filters and sorts without rearranging backend state', () => {
  const projects = [
    { name: 'A', created_at: 1, mode: 'object' },
    { name: 'B', created_at: 2, mode: 'space' }
  ];
  assert.equal(orderProjects(projects, '', false)[0], projects[1]);
  assert.equal(orderProjects(projects, ' 空间 ', true)[0], projects[1]);
  assert.equal(orderProjects(projects, 'a', true)[0], projects[0]);
  assert.equal(projects[0].name, 'A');
  for (const status of ['queued', 'running']) assert.ok(busy({ status }));
  assert.equal(busy({ status: 'cancelled' }), false);
});

test('archive metadata stays text and linked resources stay local', () => {
  assert.equal(html('<a href="&">'), '&lt;a href=&quot;&amp;&quot;&gt;');
  assert.equal(localPath('/api/a.jpg'), '/api/a.jpg');
  for (const url of ['//example.org/x', 'http://example.org', '/\\server/a', '/\n/x', 'data:text/html,x', null]) {
    assert.equal(localPath(url), '');
  }
});
