import { createHash, generateKeyPairSync, sign } from 'node:crypto';
import { once } from 'node:events';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { WebSocket } from 'ws';
import { createControlPlane } from './server.mjs';

test('enrollment, lease fencing, artifacts, idempotency and guest events', async t => {
  const dataDir = await mkdtemp(join(tmpdir(), 'blackbox-bridge-'));
  const { privateKey, publicKey } = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  const { server, shutdown } = createControlPlane({
    data_dir: dataDir,
    device_keys: { phone: publicKey.export({ format: 'pem', type: 'spki' }) },
    agent_tokens: { tester: 'agent-test-token', other: 'other-test-token' },
  });
  t.after(async () => {
    await shutdown();
    await rm(dataDir, { recursive: true, force: true });
  });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  const base = 'http://127.0.0.1:' + server.address().port;
  const request = (path, method, headers, body) => fetch(base + path, { method, headers, body });
  const post = (path, body, auth, headers = {}) => request(path, 'POST', {
    'Content-Type': 'application/json', ...(auth ? { Authorization: 'Bearer ' + auth } : {}), ...headers,
  }, JSON.stringify(body));
  const agent = 'agent-test-token';
  const agentHeaders = { Authorization: 'Bearer ' + agent };

  assert.equal((await request('/v1/devices', 'GET')).status, 401);
  const challenge = await (await post('/v1/device-auth/challenge', { device_id: 'phone' })).json();
  const proof = {
    device_id: 'phone',
    challenge_id: challenge.challenge_id,
    signature: sign('sha256', Buffer.from(challenge.nonce, 'base64url'), privateKey).toString('base64url'),
  };
  const tokenResponse = await post('/v1/device-auth/token', proof);
  assert.equal(tokenResponse.status, 200);
  const { access_token: deviceToken } = await tokenResponse.json();
  assert.equal((await post('/v1/device-auth/token', proof)).status, 401);
  const ws = new WebSocket(base.replace('http', 'ws') + '/v1/device-stream', 'newblackbox.test.v1', {
    headers: { Authorization: 'Bearer ' + deviceToken },
  });
  const rpc = (value) => ws.send(JSON.stringify({ jsonrpc: '2.0', ...value }));
  const content = Buffer.from('fixture APK bytes');
  const digest = createHash('sha256').update(content).digest('hex');
  let lease;
  let actualInstalls = 0;
  let actualWrites = 0;
  const memory = Buffer.from([1, 2, 3, 4]);
  const memoryCommands = ['memory_list', 'memory_dump', 'memory_read', 'memory_write'];
  const image = Buffer.from([0xff, 0xd8, 0xff, 0xd9]);
  const imageDigest = createHash('sha256').update(image).digest('hex');
  let twinEpoch;
  ws.on('message', async raw => {
    const msg = JSON.parse(raw);
    if (msg.id === 'hello') {
      twinEpoch = msg.result.connection_epoch;
      rpc({ method: 'device.heartbeat', params: { ready: true } });
    } else if (msg.method === 'lease.open') {
      lease = msg.params;
      rpc({ id: msg.id, result: { accepted: true } });
      rpc({ method: 'device.heartbeat', params: { ready: true, ...lease } });
    } else if (msg.method === 'device.execute') {
      const p = msg.params;
      assert.equal(p.connection_epoch, twinEpoch);
      if (p.command === 'get_guest_launch_trace') {
        assert.deepEqual(p.args, {});
        const stage = { stage: 'activity_first_pre_draw', elapsed_realtime_ms: 100 };
        const value = { processes: [{ pid: 123, stages: [stage] }] };
        rpc({ id: msg.id, result: { operation_id: p.operation_id, status: 'succeeded', value } });
        return;
      }
      if (p.command === 'list_guest_files' || p.command === 'read_guest_file') {
        assert.equal(p.args.scope, 'obb');
        const value = p.command === 'list_guest_files'
          ? { entries: [{ name: 'main.obb', type: 'file', size_bytes: 3 }], next_offset: null }
          : { path: p.args.path, offset: p.args.offset, length: 1, eof: false, data_base64: 'Ag==' };
        rpc({ id: msg.id, result: { operation_id: p.operation_id, status: 'succeeded', value } });
        return;
      }
      if (p.command === 'get_guest_meminfo') {
        const value = {
          active_package: p.args.package_name ?? 'test.existing',
          active_user_id: 0,
          total_pss_kb: 12345,
          device_memory: { total_kb: 4000000, avail_kb: 1500000, threshold_kb: 200000, low_memory: false },
          processes: [{ pid: p.args.pid ?? 4321, process_name: 'test.existing', package_name: 'test.existing', user_id: 0, role: 'guest', attached: true, total_pss_kb: 12345 }],
        };
        rpc({ id: msg.id, result: { operation_id: p.operation_id, status: 'succeeded', value } });
        return;
      }
      if (p.command === 'list_guest_proc') {
        const value = p.args.path
          ? { pid: p.args.pid ?? 4321, process_name: 'test.existing', path: p.args.path, entries: [{ name: '0', type: 'symlink', target: '/dev/null' }], truncated: false }
          : { path: '', processes: [{ pid: 4321, process_name: 'test.existing', package_name: 'test.existing', user_id: 0, role: 'guest', attached: true }], entries: [{ name: '4321', type: 'directory' }] };
        rpc({ id: msg.id, result: { operation_id: p.operation_id, status: 'succeeded', value } });
        return;
      }
      if (p.command === 'read_guest_proc') {
        const content = Buffer.from('Name:\ttest.existing\nVmRSS:\t1234 kB\n');
        const offset = p.args.offset ?? 0;
        const length = Math.min(p.args.length ?? 32768, Math.max(0, content.length - offset));
        const slice = content.subarray(offset, offset + length);
        const value = {
          pid: p.args.pid ?? 4321,
          process_name: 'test.existing',
          path: p.args.path,
          offset,
          length: slice.length,
          total_bytes: content.length,
          truncated: false,
          eof: offset + slice.length >= content.length,
          data_base64: slice.toString('base64'),
        };
        rpc({ id: msg.id, result: { operation_id: p.operation_id, status: 'succeeded', value } });
        return;
      }
      if (p.command === 'sample_guest_threads') {
        assert.deepEqual(p.args, { process_name: 'test.existing:renderer' });
        const value = { process_name: p.args.process_name, threads: [{ name: 'main', main: true }] };
        rpc({ id: msg.id, result: { operation_id: p.operation_id, status: 'succeeded', value } });
        return;
      }
      if (p.command === 'inspect_guest') {
        assert.deepEqual(p.args, {});
        const value = { package_name: 'test.existing', user_id: 0,
          packaged_native_abis: ['armeabi-v7a'], compatible_process_abis: ['arm64-v8a'],
          native_abi_match: false, window_status: 'no_active_window' };
        rpc({ id: msg.id, result: { operation_id: p.operation_id, status: 'succeeded', value } });
        return;
      }
      if (p.command === 'list_installed_apps' || p.command === 'attach_app') {
        const profile = { user_id: 0, package_name: 'test.existing' };
        if (p.command === 'attach_app') assert.deepEqual(p.args, profile);
        const value = p.command === 'list_installed_apps'
          ? { apps: [profile], next_offset: null }
          : { ...profile, guest_generation: 1, window_id: 'win-1' };
        rpc({ id: msg.id, result: { operation_id: p.operation_id, status: 'succeeded', value } });
        return;
      }
      if (memoryCommands.includes(p.command)) {
        const { region, window_id } = p.args;
        const value = { window_id };
        if (p.command === 'memory_list') {
          value.regions = [{ region: 'fixture', size_bytes: memory.length }];
        } else {
          const offset = p.args.offset ?? 0;
          const bytes = p.command === 'memory_write' ? Buffer.from(p.args.data_base64, 'base64') : null;
          const length = bytes?.length ?? p.args.length ?? memory.length;
          Object.assign(value, { region, offset, length });
          if (bytes) {
            actualWrites++;
            value.written = bytes.copy(memory, offset);
          } else {
            value.data_base64 = memory.subarray(offset, offset + length).toString('base64');
          }
        }
        rpc({ id: msg.id, result: { operation_id: p.operation_id, status: 'succeeded', value } });
        return;
      }
      if (p.command === 'screenshot') {
        const grantResponse = await post('/v1/device-artifact-grants', {
          ...lease, operation_id: p.operation_id, direction: 'upload',
          size: image.length, sha256: imageDigest, content_type: 'image/jpeg',
        }, deviceToken);
        assert.equal(grantResponse.status, 201);
        const grant = await grantResponse.json();
        assert.equal((await request(grant.path, 'PUT', { Authorization: 'Bearer ' + grant.grant }, image)).status, 201);
        assert.equal((await request(grant.path, 'GET', { Authorization: 'Bearer ' + grant.grant })).status, 401);
        rpc({ id: msg.id, result: {
          operation_id: p.operation_id, status: 'succeeded', value: { artifact_id: grant.artifact_id },
        } });
        return;
      }
      actualInstalls++;
      const grantResponse = await post('/v1/device-artifact-grants', {
        ...lease, operation_id: p.operation_id, direction: 'download', artifact_id: p.args.artifact_id,
      }, deviceToken);
      assert.equal(grantResponse.status, 201);
      const grant = await grantResponse.json();
      assert.equal(grant.sha256, digest);
      const download = await request(grant.path, 'GET', { Authorization: 'Bearer ' + grant.grant });
      assert.deepEqual(Buffer.from(await download.arrayBuffer()), content);
      rpc({ method: 'device.event', params: { ...lease, sequence: 1, type: 'guest.ready' } });
      rpc({ id: msg.id, result: {
        operation_id: p.operation_id, status: 'succeeded', value: { package_name: 'test.fixture', sha256: digest },
      } });
    } else if (msg.method === 'lease.close') {
      rpc({ id: msg.id, result: { cleaned: true } });
    }
  });
  await once(ws, 'open');
  rpc({ id: 'hello', method: 'device.hello', params: { capabilities: { commands: ['install_apk', 'screenshot', 'list_installed_apps', 'attach_app', 'inspect_guest', 'sample_guest_threads', 'get_guest_launch_trace', 'list_guest_files', 'read_guest_file', 'get_guest_meminfo', 'list_guest_proc', 'read_guest_proc', ...memoryCommands] } } });
  for (let i = 0; i < 20; i++) {
    const ready = await (await request('/v1/devices?ready=true', 'GET', agentHeaders)).json();
    if (ready.devices.length) break;
    await new Promise(resolve => setTimeout(resolve, 15));
  }

  const newLease = await post('/v1/leases', { device_id: 'phone', run_id: 'run-1', ttl_s: 60 }, agent);
  assert.equal(newLease.status, 201);
  const { lease_id } = await newLease.json();
  assert.equal((await post('/v1/leases', { device_id: 'phone', run_id: 'run-2', ttl_s: 60 }, agent)).status, 409);

  const apk = await request('/v1/runs/run-1/artifacts', 'POST', {
    ...agentHeaders, 'Content-Type': 'application/vnd.android.package-archive', 'X-Content-SHA256': digest,
  }, content);
  assert.equal(apk.status, 201);
  const { artifact_id } = await apk.json();
  assert.equal((await request('/v1/artifacts/' + artifact_id, 'GET', { Authorization: 'Bearer other-test-token' })).status, 404);
  const command = { command: 'install_apk', args: { artifact_id } };
  const url = '/v1/leases/' + lease_id + '/commands';
  const idem = { 'Idempotency-Key': 'one' };
  const submitted = await post(url, command, agent, idem);
  assert.equal(submitted.status, 202);
  const job = await submitted.json();
  assert.deepEqual(await (await post(url, command, agent, idem)).json(), job);
  assert.equal((await post(url, { ...command, args: { artifact_id: 'other' } }, agent, idem)).status, 409);
  const completed = await (await request(job.status_url + '?wait_ms=2500', 'GET', agentHeaders)).json();
  assert.equal(completed.status, 'succeeded');
  assert.equal(completed.result.sha256, digest);
  assert.equal(actualInstalls, 1);
  const screenshot = await post(url, { command: 'screenshot', args: { window_id: 'win-1' } },
    agent, { 'Idempotency-Key': 'screenshot' });
  assert.equal(screenshot.status, 202);
  const screenshotJob = await screenshot.json();
  const readyImage = await (await request(screenshotJob.status_url + '?wait_ms=2500', 'GET', agentHeaders)).json();
  assert.equal(readyImage.status, 'succeeded');
  const downloadedImage = await request('/v1/artifacts/' + readyImage.result.artifact_id, 'GET',
    { ...agentHeaders, Range: 'bytes=0-1' });
  assert.equal(downloadedImage.status, 206);
  assert.deepEqual(Buffer.from(await downloadedImage.arrayBuffer()), image.subarray(0, 2));

  const memoryCommand = (command, args, key = command) => post(url, {
    command, args: { window_id: 'win-1', ...args },
  }, agent, { 'Idempotency-Key': key });
  const resultFor = async response => {
    assert.equal(response.status, 202);
    const operation = await response.json();
    const completion = await (await request(operation.status_url + '?wait_ms=2500', 'GET', agentHeaders)).json();
    assert.equal(completion.status, 'succeeded');
    return completion.result;
  };

  const listResponse = await post(url, { command: 'list_installed_apps', args: {} },
    agent, { 'Idempotency-Key': 'list-apps' });
  assert.deepEqual((await resultFor(listResponse)).apps, [{ user_id: 0, package_name: 'test.existing' }]);
  assert.equal((await post(url, { command: 'attach_app', args: { user_id: -1, package_name: 'test.existing' } },
    agent, { 'Idempotency-Key': 'invalid-attach' })).status, 400);
  const attachResponse = await post(url, { command: 'attach_app', args: { user_id: 0, package_name: 'test.existing' } },
    agent, { 'Idempotency-Key': 'attach' });
  assert.equal((await resultFor(attachResponse)).window_id, 'win-1');
  const inspectResponse = await post(url, { command: 'inspect_guest', args: {} },
    agent, { 'Idempotency-Key': 'inspect-guest' });
  assert.equal((await resultFor(inspectResponse)).native_abi_match, false);
  assert.equal((await post(url, { command: 'inspect_guest', args: { path: '/data' } },
    agent, { 'Idempotency-Key': 'invalid-inspect' })).status, 400);
  const threadResponse = await post(url, { command: 'sample_guest_threads',
    args: { process_name: 'test.existing:renderer' } }, agent, { 'Idempotency-Key': 'sample-threads' });
  assert.equal((await resultFor(threadResponse)).threads[0].main, true);
  assert.equal((await post(url, { command: 'sample_guest_threads', args: { pid: 1 } },
    agent, { 'Idempotency-Key': 'invalid-thread-sample' })).status, 400);
  const launchTrace = await post(url, { command: 'get_guest_launch_trace', args: {} },
    agent, { 'Idempotency-Key': 'launch-trace' });
  assert.equal((await resultFor(launchTrace)).processes[0].stages[0].stage, 'activity_first_pre_draw');

  const files = await post(url, { command: 'list_guest_files', args: { scope: 'obb' } },
    agent, { 'Idempotency-Key': 'list-files' });
  assert.equal((await resultFor(files)).entries[0].name, 'main.obb');
  const file = await post(url, { command: 'read_guest_file', args: { scope: 'obb', path: 'main.obb', offset: 1, length: 1 } },
    agent, { 'Idempotency-Key': 'read-file' });
  assert.equal((await resultFor(file)).data_base64, 'Ag==');
  for (const [index, path] of ['../main.obb', '/data/other', 'sub/../main.obb', 'sub//main.obb', 'sub' + String.fromCharCode(92) + 'path', 'bad' + String.fromCharCode(0)].entries()) {
    assert.equal((await post(url, { command: 'read_guest_file', args: { scope: 'obb', path } },
      agent, { 'Idempotency-Key': 'invalid-file-' + index })).status, 400);
  }
  assert.equal((await post(url, { command: 'read_guest_file', args: { scope: 'obb', path: 'main.obb', length: 32769 } },
    agent, { 'Idempotency-Key': 'large-read' })).status, 400);

  const meminfoRes = await post(url, { command: 'get_guest_meminfo', args: { package_name: 'test.existing', include_host: false } },
    agent, { 'Idempotency-Key': 'meminfo-1' });
  assert.equal((await resultFor(meminfoRes)).total_pss_kb, 12345);
  assert.equal((await post(url, { command: 'get_guest_meminfo', args: { pid: 0 } },
    agent, { 'Idempotency-Key': 'invalid-meminfo-pid' })).status, 400);

  const procListRes = await post(url, { command: 'list_guest_proc', args: {} },
    agent, { 'Idempotency-Key': 'proc-list-root' });
  assert.equal((await resultFor(procListRes)).processes[0].pid, 4321);
  const procFdRes = await post(url, { command: 'list_guest_proc', args: { pid: 4321, path: 'fd' } },
    agent, { 'Idempotency-Key': 'proc-list-fd' });
  assert.equal((await resultFor(procFdRes)).entries[0].type, 'symlink');
  const procReadRes = await post(url, { command: 'read_guest_proc', args: { pid: 4321, path: 'status', offset: 0, length: 64 } },
    agent, { 'Idempotency-Key': 'proc-read-status' });
  const procReadVal = await resultFor(procReadRes);
  assert.equal(procReadVal.eof, true);
  assert.match(Buffer.from(procReadVal.data_base64, 'base64').toString(), /VmRSS:\s+1234 kB/);

  for (const [index, path] of ['../status', '/proc/1/status', 'mem', 'environ', 'pagemap', 'auxv', 'attr/current', 'task/abc/status', 'task/123/mem'].entries()) {
    assert.equal((await post(url, { command: 'read_guest_proc', args: { pid: 4321, path } },
      agent, { 'Idempotency-Key': 'invalid-proc-read-' + index })).status, 400);
  }
  assert.equal((await post(url, { command: 'read_guest_proc', args: { pid: 4321, path: 'status', length: 32769 } },
    agent, { 'Idempotency-Key': 'invalid-proc-length' })).status, 400);
  assert.equal((await post(url, { command: 'read_guest_proc', args: { pid: 4321, path: 'status', offset: 2 * 1024 * 1024 + 1 } },
    agent, { 'Idempotency-Key': 'invalid-proc-offset' })).status, 400);
  assert.equal((await post(url, { command: 'list_guest_proc', args: { pid: 4321, path: 'attr' } },
    agent, { 'Idempotency-Key': 'invalid-proc-list' })).status, 400);




  const discover = await resultFor(await memoryCommand('memory_list', {}));
  assert.deepEqual(discover.regions, [{ region: 'fixture', size_bytes: 4 }]);
  assert.equal((await memoryCommand('memory_write', { region: 'fixture', offset: 0, data_base64: 'Zg' })).status, 400);
  assert.equal((await memoryCommand('memory_read', { region: 'fixture', offset: 16383, length: 2 })).status, 400);
  assert.equal((await memoryCommand('memory_dump', { region: 'fixture', address: '0x1000' })).status, 400);
  const writeArgs = { region: 'fixture', offset: 1, data_base64: 'CQg=' };
  assert.equal((await resultFor(await memoryCommand('memory_write', writeArgs))).written, 2);
  assert.equal((await resultFor(await memoryCommand('memory_write', writeArgs))).written, 2);
  assert.equal(actualWrites, 1);
  const read = await resultFor(await memoryCommand('memory_read', { region: 'fixture', offset: 1, length: 2 }));
  assert.equal(read.data_base64, 'CQg=');
  const dump = await resultFor(await memoryCommand('memory_dump', { region: 'fixture' }));
  assert.deepEqual(Buffer.from(dump.data_base64, 'base64'), Buffer.from([1, 9, 8, 4]));

  const events = await request('/v1/leases/' + lease_id + '/events', 'GET', agentHeaders);
  const eventReader = events.body.getReader();
  let emitted = '';
  while (!emitted.includes('event: guest.ready')) {
    const part = await eventReader.read();
    assert.equal(part.done, false);
    emitted += Buffer.from(part.value).toString();
  }
  await eventReader.cancel();
  const closed = await request('/v1/leases/' + lease_id, 'DELETE', agentHeaders);
  assert.equal(closed.status, 204);
  const firstClosed = once(ws, 'close');
  const replacement = new WebSocket(base.replace('http', 'ws') + '/v1/device-stream', 'newblackbox.test.v1', {
    headers: { Authorization: 'Bearer ' + deviceToken },
  });
  await once(replacement, 'open');
  const hello = once(replacement, 'message');
  replacement.send(JSON.stringify({ jsonrpc: '2.0', id: 'replacement', method: 'device.hello',
    params: { capabilities: { commands: ['install_apk'] } },
  }));
  const [superseded] = await firstClosed;
  assert.equal(superseded, 4001);
  assert.equal(JSON.parse((await hello)[0]).result.connection_epoch, twinEpoch + 1);
  replacement.close();
});
