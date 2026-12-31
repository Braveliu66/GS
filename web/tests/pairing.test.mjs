import test from 'node:test';
import assert from 'node:assert/strict';
import { privateIPv4, phase } from '../pairing.js';

test('receiver offers only private IPv4 addresses', () => {
  for (const ip of ['192.168.0.1', '172.16.255.1', '172.31.2.3', '10.2.3.4']) {
    assert.equal(privateIPv4(ip), true);
  }
  for (const ip of [null, '0.0.0.0', '127.0.0.1', '::1', '172.32.0.1', '172.15.0.1',
    '10.1.1', '10.01.0.1', '10.0.0.256', '192.168.0.x', '192.168.0.1:80']) {
    assert.equal(privateIPv4(ip), false);
  }
});

test('a complete upload waits for server import before reporting success', () => {
  const s = { enabled: true, expires_at: 300000, received: 0, total: 0 };
  assert.equal(phase(s, 0), '等待扫码');
  assert.equal(phase(s, 300000), '二维码已过期');
  s.paired = true;
  assert.equal(phase(s, 300001), '已配对');
  s.total = 128;
  assert.equal(phase(s), '接收中');
  s.received = s.total;
  assert.equal(phase(s), '正在导入');
  assert.equal(phase({ ...s, error: '校验失败' }), '接收异常');
  assert.equal(phase({ ...s, project_id: 'p' }), '已接收');
  assert.equal(phase({ enabled: false }), '未开启');
});
