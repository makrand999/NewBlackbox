import assert from 'node:assert/strict';
import { createHash, generateKeyPairSync, sign } from 'node:crypto';
import { once } from 'node:events';
import { mkdtemp, rm, symlink, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { WebSocket } from 'ws';
import { createControlPlane } from './server.mjs';
import { validateCommand } from './protocol.mjs';

async function connectDevice(base, deviceId, privateKey, capabilities, handler) {
  const post = (path, body, auth) => fetch(base + path, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', ...(auth ? { Authorization: 'Bearer ' + auth } : {}) },
    body: JSON.stringify(body),
  });
  const challenge = await (await post('/v1/device-auth/challenge', { device_id: deviceId })).json();
  const sig = sign('sha256', Buffer.from(challenge.nonce, 'base64url'), privateKey).toString('base64url');
  const { access_token: deviceToken } = await (await post('/v1/device-auth/token', {
    device_id: deviceId, challenge_id: challenge.challenge_id, signature: sig,
  })).json();
  const ws = new WebSocket(base.replace('http', 'ws') + '/v1/device-stream', 'newblackbox.test.v1', {
    headers: { Authorization: 'Bearer ' + deviceToken },
  });
  const rpc = msg => ws.send(JSON.stringify({ jsonrpc: '2.0', ...msg }));
  let lease = null;
  let epoch = 0;

  ws.on('message', async raw => {
    const msg = JSON.parse(raw);
    if (msg.id === 'hello') {
      epoch = msg.result.connection_epoch;
      await handler.onHello?.({ msg, rpc, deviceToken });
    } else if (msg.method === 'lease.open') {
      lease = msg.params;
      rpc({ id: msg.id, result: { accepted: true } });
      rpc({ method: 'device.heartbeat', params: { ready: true, unready_reasons: [], ...lease } });
    } else if (msg.method === 'lease.renew') {
      lease = { ...lease, ...msg.params };
      await handler.onRenew?.({ msg, rpc, lease });
      rpc({ id: msg.id, result: { accepted: true } });
    } else if (msg.method === 'lease.close') {
      lease = null;
      rpc({ id: msg.id, result: { cleaned: true } });
      rpc({ method: 'device.heartbeat', params: { ready: true, unready_reasons: [] } });
    } else if (msg.method === 'device.recover') {
      const res = (await handler.onRecover?.()) ?? { recovered: true, quarantined: false };
      rpc({ id: msg.id, result: res });
      rpc({ method: 'device.heartbeat', params: { ready: true, unready_reasons: [], quarantined: false } });
    } else if (msg.method === 'device.execute') {
      assert.equal(msg.params.connection_epoch, epoch);
      await handler.onExecute({ p: msg.params, msgId: msg.id, rpc, deviceToken, lease });
    }
  });

  await once(ws, 'open');
  rpc({
    id: 'hello',
    method: 'device.hello',
    params: {
      ready: handler.initialReady ?? true,
      unready_reasons: handler.initialUnreadyReasons ?? [],
      quarantined: handler.initialQuarantined ?? false,
      can_launch_background: handler.canLaunchBackground ?? true,
      runner_visible: true,
      capabilities,
    },
  });
  return { ws, rpc, deviceToken };
}

test('protocol validators support autonomous commands and reject invalid payloads', () => {
  const validPayloads = [
    { command: 'tap', args: { selector: { resource_id: 'id/login', text_contains: 'Sign', index: 0 } } },
    { command: 'tap', args: { node_id: 'root#v12' } },
    { command: 'tap', args: { x_norm: 0.5, y_norm: 0.25 } },
    { command: 'long_press', args: { selector: { text: 'Hold' }, duration_ms: 900 } },
    { command: 'swipe', args: { from_norm: [0.5, 0.8], to_norm: [0.5, 0.2], duration_ms: 300 } },
    { command: 'set_text', args: { selector: { resource_id: 'id/email' }, text: 'qa@example.com', replace: true } },
    { command: 'scroll_to', args: { selector: { text_contains: 'Footer' }, direction: 'down', max_swipes: 8, container_node_id: 'list#v1' } },
    { command: 'wait_for', args: { text_contains: 'Dashboard', activity_name: 'HomeActivity', timeout_ms: 5000, poll_ms: 200 } },
    { command: 'wait_for', args: { idle_ms: 500 } },
    { command: 'run_steps', args: { steps: [
      { command: 'wait_for', args: { text: 'Ready' } },
      { command: 'tap', args: { selector: { text: 'Ready' } } },
      { command: 'sleep', args: { ms: 100 } },
      { command: 'assert_visible', args: { text_contains: 'Done' } },
      { command: 'assert_not_visible', args: { text: 'Error' } },
    ] } },
    { command: 'install_apk', args: { artifact_id: 'base-1', split_artifact_ids: ['split-1', 'split-2'], replace: true } },
    { command: 'launch', args: { action: 'android.intent.action.VIEW', data_uri: 'myapp://home', extras: { tab: 'feed', debug: true, count: 2 } } },
    { command: 'send_broadcast', args: { action: 'com.example.SYNC', extras: { force: true } } },
    { command: 'list_host_apps', args: { query: 'demo', offset: 0, include_system: false } },
    { command: 'clone_host_app', args: { package_name: 'com.example.demo' } },
    { command: 'write_guest_file', args: { scope: 'shared_prefs', path: 'prefs.xml', data_base64: Buffer.from('<map/>').toString('base64'), append: false } },
    { command: 'delete_guest_file', args: { scope: 'databases', path: 'test.db' } },
    { command: 'create_snapshot', args: { name: 'logged-in', persistent: true } },
    { command: 'list_snapshots', args: { package_name: 'com.example.demo' } },
    { command: 'delete_snapshot', args: { snapshot_id: 'snap-1' } },
    { command: 'reset_state', args: { mode: 'snapshot', snapshot_name: 'logged-in', allow_version_mismatch: true } },
    { command: 'get_logs', args: { min_level: 'D', tag_filter: 'Auth', limit: 100 } },
    { command: 'get_ui_tree', args: { include_layout_wrappers: true } },
    { command: 'get_notifications', args: { active_only: true, clear: false } },
    { command: 'get_network_logs', args: { after_id: 0, limit: 50, clear: false } },
    { command: 'get_failure_bundle', args: {} },
    { command: 'configure_plugins', args: {
      mock_location: { latitude: 37.42, longitude: -122.08, accuracy: 5 },
      permissions: { mode: 'auto_grant', deny: ['android.permission.CAMERA'] },
      network: { capture: true, offline: false, rules: [{ id: 'r1', host: 'api.test', url_contains: '/v1/me', method: 'GET', status_code: 200, headers: { 'Content-Type': 'application/json' }, body: '{}', delay_ms: 10 }] },
      biometric: { mode: 'succeed' },
    } },
  ];
  for (const payload of validPayloads) {
    assert.doesNotThrow(() => validateCommand(payload), `Expected valid payload for ${payload.command}`);
  }

  const invalidPayloads = [
    { command: 'tap', args: {} },
    { command: 'tap', args: { x_norm: 1.5, y_norm: 0.5 } },
    { command: 'tap', args: { selector: {} } },
    { command: 'wait_for', args: { timeout_ms: 1000 } },
    { command: 'run_steps', args: { steps: [{ command: 'install_apk', args: { artifact_id: 'x' } }] } },
    { command: 'write_guest_file', args: { scope: 'shared_prefs', path: '../escape.xml', data_base64: Buffer.from('a').toString('base64') } },
    { command: 'configure_plugins', args: { biometric: { mode: 'bogus' } } },
    { command: 'configure_plugins', args: { unknown_plugin: {} } },
  ];
  for (const payload of invalidPayloads) {
    assert.throws(() => validateCommand(payload), `Expected invalid payload rejection for ${payload.command}`);
  }
});

test('device recovery, pool auto-select, wait_ms sync commands, stage_apk, split grants, record/replay, and MCP tools', async t => {
  const dataDir = await mkdtemp(join(tmpdir(), 'blackbox-autonomy-data-'));
  const stageDir = await mkdtemp(join(tmpdir(), 'blackbox-autonomy-stage-'));
  const outsideDir = await mkdtemp(join(tmpdir(), 'blackbox-autonomy-outside-'));

  const dev32 = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  const dev64 = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });

  const { server, shutdown } = createControlPlane({
    data_dir: dataDir,
    allowed_stage_dirs: [stageDir],
    allowed_stage_urls: ['https://artifacts.example.com/builds/'],
    device_keys: {
      'dev-32': dev32.publicKey.export({ format: 'pem', type: 'spki' }),
      'dev-64': dev64.publicKey.export({ format: 'pem', type: 'spki' }),
    },
    agent_tokens: { qa: 'qa-token' },
  });

  t.after(async () => {
    await shutdown();
    await rm(dataDir, { recursive: true, force: true });
    await rm(stageDir, { recursive: true, force: true });
    await rm(outsideDir, { recursive: true, force: true });
  });

  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  const base = 'http://127.0.0.1:' + server.address().port;
  const agentHeaders = { Authorization: 'Bearer qa-token' };
  const post = (path, body, headers = {}) => fetch(base + path, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', ...agentHeaders, ...headers },
    body: JSON.stringify(body),
  });
  const get = (path, headers = {}) => fetch(base + path, { headers: { ...agentHeaders, ...headers } });

  const commandsAll = [
    'install_apk', 'launch', 'stop', 'reset_state', 'get_ui_tree', 'tap', 'long_press',
    'swipe', 'type', 'set_text', 'key', 'scroll_to', 'wait_for', 'run_steps', 'screenshot',
    'get_logs', 'get_failure_bundle', 'get_notifications', 'get_network_logs',
    'create_snapshot', 'list_snapshots', 'delete_snapshot', 'configure_plugins',
  ];

  const baseApkBytes = Buffer.from('base-apk-content');
  const baseApkSha = createHash('sha256').update(baseApkBytes).digest('hex');
  const splitApkBytes = Buffer.from('split-arm64-content');
  const splitApkSha = createHash('sha256').update(splitApkBytes).digest('hex');
  const stagedPath = join(stageDir, 'app-universal.apk');
  const splitPath = join(stageDir, 'split_arm64.apk');
  const outsideFile = join(outsideDir, 'secret.apk');
  const symlinkEscape = join(stageDir, 'escape.apk');
  await writeFile(stagedPath, baseApkBytes);
  await writeFile(splitPath, splitApkBytes);
  await writeFile(outsideFile, Buffer.from('outside'));
  await symlink(outsideFile, symlinkEscape);

  const imageBytes = Buffer.from([0xff, 0xd8, 0xff, 0xd9]);
  const imageSha = createHash('sha256').update(imageBytes).digest('hex');
  let failReplayTap = false;
  const grantedDownloads = [];

  const c32 = await connectDevice(base, 'dev-32', dev32.privateKey, {
    android_api: 29, abis: ['armeabi-v7a'], commands: commandsAll,
  }, {
    initialReady: false,
    initialUnreadyReasons: ['quarantined'],
    initialQuarantined: true,
    onExecute: async () => {},
  });
  t.after(() => c32.ws.close());

  const c64 = await connectDevice(base, 'dev-64', dev64.privateKey, {
    android_api: 34, abis: ['arm64-v8a'], commands: commandsAll,
  }, {
    initialReady: true,
    onExecute: async ({ p, msgId, rpc, deviceToken, lease }) => {
      if (p.command === 'install_apk') {
        for (const aid of [p.args.artifact_id, ...(p.args.split_artifact_ids ?? [])]) {
          const gRes = await fetch(base + '/v1/device-artifact-grants', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + deviceToken },
            body: JSON.stringify({ ...lease, operation_id: p.operation_id, direction: 'download', artifact_id: aid }),
          });
          assert.equal(gRes.status, 201);
          const grant = await gRes.json();
          grantedDownloads.push(aid);
          const dl = await fetch(base + grant.path, { headers: { Authorization: 'Bearer ' + grant.grant } });
          assert.equal(dl.status, 200);
        }
        rpc({ id: msgId, result: { operation_id: p.operation_id, status: 'succeeded', value: { package_name: 'com.test.app', sha256: baseApkSha, split_count: 1 } } });
        return;
      }
      if (p.command === 'screenshot') {
        const gRes = await fetch(base + '/v1/device-artifact-grants', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + deviceToken },
          body: JSON.stringify({ ...lease, operation_id: p.operation_id, direction: 'upload', size: imageBytes.length, sha256: imageSha, content_type: 'image/jpeg' }),
        });
        const grant = await gRes.json();
        await fetch(base + grant.path, { method: 'PUT', headers: { Authorization: 'Bearer ' + grant.grant }, body: imageBytes });
        rpc({ id: msgId, result: { operation_id: p.operation_id, status: 'succeeded', value: { artifact_id: grant.artifact_id, width_px: 720, height_px: 1280, window_width_px: 1080, window_height_px: 1920, scale: 720 / 1080 } } });
        return;
      }
      if (p.command === 'get_ui_tree') {
        rpc({ id: msgId, result: { operation_id: p.operation_id, status: 'succeeded', value: { window_id: 'win-1', revision: 7, nodes: [{ id: 'n1', text: 'Login' }] } } });
        return;
      }
      if (p.command === 'wait_for' && p.args.idle_ms === 120) {
        await new Promise(r => setTimeout(r, 150));
        rpc({ id: msgId, result: { operation_id: p.operation_id, status: 'succeeded', value: { matched: true, elapsed_ms: 150 } } });
        return;
      }
      if (p.command === 'tap' && failReplayTap) {
        rpc({ id: msgId, error: { code: -32015, message: 'element_not_found', data: { reason: 'element_not_found', retryable: false } } });
        return;
      }
      if (p.command === 'get_failure_bundle') {
        rpc({ id: msgId, result: { operation_id: p.operation_id, status: 'succeeded', value: { available: true, reason: 'element_not_found', logcat: 'E/App: missing' } } });
        return;
      }
      rpc({ id: msgId, result: { operation_id: p.operation_id, status: 'succeeded', value: { ok: true, command: p.command, args: p.args } } });
    },
  });
  t.after(() => c64.ws.close());

  // Wait until both devices finish hello
  for (let i = 0; i < 30; i++) {
    const devs = await (await get('/v1/devices')).json();
    if (devs.devices.every(d => d.online)) break;
    await new Promise(r => setTimeout(r, 20));
  }

  // Unready telemetry + recover_device
  const devicesBefore = await (await get('/v1/devices')).json();
  const d32Info = devicesBefore.devices.find(d => d.device_id === 'dev-32');
  assert.equal(d32Info.ready, false);
  assert.deepEqual(d32Info.unready_reasons, ['quarantined']);
  assert.equal(d32Info.quarantined, true);

  const recovered = await post('/v1/devices/dev-32/recover', {});
  assert.equal(recovered.status, 200);
  assert.deepEqual(await recovered.json(), { recovered: true, quarantined: false });

  // Pool auto-selection by abi + min_api picks dev-64
  const leaseRes = await post('/v1/leases', { run_id: 'run-auto', abi: 'arm64-v8a', min_api: 33, ttl_s: 60 });
  assert.equal(leaseRes.status, 201);
  const lease1 = await leaseRes.json();
  assert.equal(lease1.device_id, 'dev-64');

  // Pool wait_ms queues until lease1 closes
  const pendingLeasePromise = post('/v1/leases', { run_id: 'run-wait', abi: 'arm64-v8a', min_api: 33, ttl_s: 60, wait_ms: 2000 });
  await new Promise(r => setTimeout(r, 120));
  assert.equal((await fetch(base + `/v1/leases/${lease1.lease_id}`, { method: 'DELETE', headers: agentHeaders })).status, 204);
  const lease2Res = await pendingLeasePromise;
  assert.equal(lease2Res.status, 201);
  const lease2 = await lease2Res.json();
  assert.equal(lease2.device_id, 'dev-64');

  // Stage APK security checks & split grants
  assert.equal((await post('/v1/runs/run-wait/artifacts/stage', { path: outsideFile })).status, 403);
  assert.equal((await post('/v1/runs/run-wait/artifacts/stage', { path: symlinkEscape })).status, 403);
  assert.equal((await post('/v1/runs/run-wait/artifacts/stage', { url: 'http://artifacts.example.com/builds/a.apk' })).status, 403);
  assert.equal((await post('/v1/runs/run-wait/artifacts/stage', { url: 'https://evil.invalid/a.apk' })).status, 403);
  assert.equal((await post('/v1/runs/run-wait/artifacts/stage', { path: stagedPath, sha256: '0'.repeat(64) })).status, 400);

  const stagedBase = await (await post('/v1/runs/run-wait/artifacts/stage', { path: stagedPath, sha256: baseApkSha })).json();
  const stagedSplit = await (await post('/v1/runs/run-wait/artifacts/stage', { path: splitPath })).json();
  assert.equal(stagedSplit.sha256, splitApkSha);

  // Sync ?wait_ms=2000 returns 200 directly for install_apk with split_artifact_ids
  const installOp = await post(`/v1/leases/${lease2.lease_id}/commands?wait_ms=3000`, {
    command: 'install_apk',
    args: { artifact_id: stagedBase.artifact_id, split_artifact_ids: [stagedSplit.artifact_id], replace: true },
  }, { 'Idempotency-Key': 'sync-install' });
  assert.equal(installOp.status, 200);
  const installJson = await installOp.json();
  assert.equal(installJson.status, 'succeeded');
  assert.deepEqual(grantedDownloads, [stagedBase.artifact_id, stagedSplit.artifact_id]);

  // Slow command with short wait_ms returns 202 then resolves on GET /operations
  const slowOp = await post(`/v1/leases/${lease2.lease_id}/commands?wait_ms=30`, {
    command: 'wait_for', args: { idle_ms: 120 },
  }, { 'Idempotency-Key': 'slow-wait' });
  assert.equal(slowOp.status, 202);
  const slowJob = await slowOp.json();
  const slowDone = await (await get(slowJob.status_url + '?wait_ms=2000')).json();
  assert.equal(slowDone.status, 'succeeded');

  // Execute UI actions + read-only poll then export recording
  await post(`/v1/leases/${lease2.lease_id}/commands?wait_ms=2000`, {
    command: 'launch', args: { action: 'android.intent.action.MAIN' },
  }, { 'Idempotency-Key': 'rec-launch' });
  await post(`/v1/leases/${lease2.lease_id}/commands?wait_ms=2000`, {
    command: 'get_ui_tree', args: {},
  }, { 'Idempotency-Key': 'rec-tree' });
  await post(`/v1/leases/${lease2.lease_id}/commands?wait_ms=2000`, {
    command: 'tap', args: { window_id: 'win-1', revision: 7, selector: { text: 'Login' } },
  }, { 'Idempotency-Key': 'rec-tap' });
  await post(`/v1/leases/${lease2.lease_id}/commands?wait_ms=2000`, {
    command: 'set_text', args: { window_id: 'win-1', revision: 7, selector: { resource_id: 'id/user' }, text: 'alice' },
  }, { 'Idempotency-Key': 'rec-text' });

  const recording = await (await get(`/v1/leases/${lease2.lease_id}/recording`)).json();
  assert.equal(recording.steps.some(s => s.command === 'get_ui_tree'), false);
  const recordedTap = recording.steps.find(s => s.command === 'tap');
  assert.equal(recordedTap.args.window_id, undefined);
  assert.equal(recordedTap.args.revision, undefined);
  assert.deepEqual(recordedTap.args.selector, { text: 'Login' });

  // Replay pass & replay fail with failure bundle
  const replayPass = await (await post(`/v1/leases/${lease2.lease_id}/replay`, { steps: [recordedTap] })).json();
  assert.equal(replayPass.passed, true);
  assert.equal(replayPass.completed_steps, 1);

  failReplayTap = true;
  const replayFail = await (await post(`/v1/leases/${lease2.lease_id}/replay`, { steps: [recordedTap] })).json();
  assert.equal(replayFail.passed, false);
  assert.equal(replayFail.failed_step_index, 0);
  assert.equal(replayFail.failure_bundle.reason, 'element_not_found');
  failReplayTap = false;

  // MCP tools check: observe, screenshot, tap, set_text, run_steps, stage_apk, export_recording, replay_recording
  const mcpCall = async (method, params = {}) => {
    const r = await fetch(base + '/mcp', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'application/json, text/event-stream',
        Authorization: 'Bearer qa-token',
      },
      body: JSON.stringify({ jsonrpc: '2.0', id: 1, method, params }),
    });
    assert.equal(r.status, 200);
    return r.json();
  };

  const toolsList = await mcpCall('tools/list');
  const toolNames = toolsList.result.tools.map(tool => tool.name);
  for (const name of ['recover_device', 'execute_command', 'stage_apk', 'observe', 'screenshot',
    'tap', 'long_press', 'set_text', 'swipe', 'scroll_to', 'wait_for', 'run_steps',
    'export_recording', 'replay_recording']) {
    assert(toolNames.includes(name), `Missing MCP tool ${name}`);
  }

  const obs = await mcpCall('tools/call', {
    name: 'observe',
    arguments: { lease_id: lease2.lease_id, include_screenshot: true, include_logs: true, include_notifications: true },
  });
  assert.equal(obs.result.content[0].type, 'text');
  assert.equal(obs.result.content[1].type, 'image');
  assert.equal(obs.result.content[1].mimeType, 'image/jpeg');
  const obsData = JSON.parse(obs.result.content[0].text);
  assert.equal(obsData.ui_tree.result.window_id, 'win-1');

  const shotMcp = await mcpCall('tools/call', { name: 'screenshot', arguments: { lease_id: lease2.lease_id } });
  assert.equal(shotMcp.result.content[1].type, 'image');

  const tapMcp = await mcpCall('tools/call', {
    name: 'tap',
    arguments: { lease_id: lease2.lease_id, selector: { text: 'Login' } },
  });
  assert.equal(JSON.parse(tapMcp.result.content[0].text).status, 'succeeded');

  const stageMcp = await mcpCall('tools/call', {
    name: 'stage_apk',
    arguments: { run_id: 'run-wait', path: stagedPath },
  });
  assert.equal(JSON.parse(stageMcp.result.content[0].text).sha256, baseApkSha);

  const exportMcp = await mcpCall('tools/call', {
    name: 'export_recording',
    arguments: { lease_id: lease2.lease_id },
  });
  assert(JSON.parse(exportMcp.result.content[0].text).steps.length >= 3);
});

test('auto_renew extends active leases up to max_duration_s', async t => {
  const dataDir = await mkdtemp(join(tmpdir(), 'blackbox-autorenew-'));
  const dev = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  const { server, shutdown } = createControlPlane({
    data_dir: dataDir,
    device_keys: { 'dev-renew': dev.publicKey.export({ format: 'pem', type: 'spki' }) },
    agent_tokens: { qa: 'qa-token' },
  });
  t.after(async () => {
    await shutdown();
    await rm(dataDir, { recursive: true, force: true });
  });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  const base = 'http://127.0.0.1:' + server.address().port;

  let renews = 0;
  const conn = await connectDevice(base, 'dev-renew', dev.privateKey, {
    android_api: 34, abis: ['arm64-v8a'], commands: ['launch'],
  }, {
    onRenew: async () => { renews++; },
    onExecute: async ({ p, msgId, rpc }) => {
      rpc({ id: msgId, result: { operation_id: p.operation_id, status: 'succeeded', value: { ok: true } } });
    },
  });
  t.after(() => conn.ws.close());

  for (let i = 0; i < 20; i++) {
    const ready = await (await fetch(base + '/v1/devices?ready=true', { headers: { Authorization: 'Bearer qa-token' } })).json();
    if (ready.devices.length) break;
    await new Promise(r => setTimeout(r, 20));
  }

  const res = await fetch(base + '/v1/leases', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: 'Bearer qa-token' },
    body: JSON.stringify({ device_id: 'dev-renew', run_id: 'run-renew', ttl_s: 15, auto_renew: true, max_duration_s: 20 }),
  });
  assert.equal(res.status, 201);
  const lease = await res.json();
  assert.equal(lease.auto_renew, true);

  // Wait up to 11s for the 2s timer to fire once remaining <= 7.5s
  for (let i = 0; i < 55 && renews === 0; i++) {
    await new Promise(r => setTimeout(r, 200));
  }
  assert(renews >= 1, 'Expected auto_renew to trigger lease.renew RPC before expiry');
});
