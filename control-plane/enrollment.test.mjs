import assert from 'node:assert/strict';
import { createHash, generateKeyPairSync, sign } from 'node:crypto';
import { once } from 'node:events';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { createControlPlane } from './server.mjs';

test('password enrollment persists a public key and MCP requires the agent token', async t => {
  const directory = await mkdtemp(join(tmpdir(), 'blackbox-enrollment-'));
  const password = 'test-device-enrollment';
  const token = 'test-agent-token';
  const config = {
    data_dir: directory,
    enrollment_password_sha256: createHash('sha256').update(password).digest('hex'),
    agent_tokens: { test: token },
  };
  let plane;
  async function start() {
    plane = createControlPlane(config);
    plane.server.listen(0, '127.0.0.1');
    await once(plane.server, 'listening');
    return 'http://127.0.0.1:' + plane.server.address().port;
  }
  t.after(async () => {
    await plane?.shutdown();
    await rm(directory, { recursive: true, force: true });
  });
  let origin = await start();
  const post = (path, body, headers = {}) => fetch(origin + path, {
    method: 'POST', headers: { 'Content-Type': 'application/json', ...headers }, body: JSON.stringify(body),
  });
  const { privateKey, publicKey } = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  const enrollment = { password, public_key: publicKey.export({ type: 'spki', format: 'pem' }) };
  const tailnetPath = '/v1/device-auth/enroll-tailnet';
  const automatic = { public_key: enrollment.public_key };
  assert.equal((await post(tailnetPath, enrollment)).status, 401);
  assert.equal((await post('/v1/device-auth/enroll', automatic, { 'X-NewBlackbox-Tailnet': '1' })).status, 401);
  assert.equal((await post('/v1/device-auth/enroll', { ...enrollment, password: token })).status, 401);
  assert.equal((await post('/v1/device-auth/enroll', { ...enrollment, public_key: 'invalid' })).status, 400);
  const enrolled = await post('/v1/device-auth/enroll', enrollment);
  assert.equal(enrolled.status, 200);
  const { device_id } = await enrolled.json();
  assert.match(device_id, /^android-[a-f0-9]{32}$/);
  assert.deepEqual(await (await post('/v1/device-auth/enroll', enrollment)).json(), { device_id });
  assert.deepEqual(await (await post(tailnetPath, automatic, { 'X-NewBlackbox-Tailnet': '1' })).json(), { device_id });

  await plane.shutdown();
  origin = await start();
  const challenge = await (await post('/v1/device-auth/challenge', { device_id })).json();
  const signature = sign('sha256', Buffer.from(challenge.nonce, 'base64url'), privateKey).toString('base64url');
  assert.equal((await post('/v1/device-auth/token', { device_id, challenge_id: challenge.challenge_id, signature })).status, 200);

  const rpcHeaders = { Accept: 'application/json, text/event-stream', Authorization: 'Bearer ' + token };
  const rpc = (method, params = {}, headers = rpcHeaders) =>
    post('/mcp', { jsonrpc: '2.0', id: 1, method, params }, headers);
  assert.equal((await rpc('tools/list', {}, { Authorization: 'Bearer ' + password })).status, 401);
  assert.equal((await rpc('tools/list', {}, { ...rpcHeaders, Origin: 'https://other.invalid' })).status, 403);
  const init = await rpc('initialize', { protocolVersion: '2025-03-26', capabilities: {},
    clientInfo: { name: 'enrollment-test', version: '1' } });
  assert.equal(init.status, 200);
  assert.equal((await init.json()).result.serverInfo.name, 'blackbox');
  const list = await (await rpc('tools/list')).json();
  assert(list.result.tools.some(tool => tool.name === 'run_command'));
  const result = await (await rpc('tools/call', { name: 'list_devices', arguments: {} })).json();
  assert.equal(JSON.parse(result.result.content[0].text).devices[0].device_id, device_id);
});
