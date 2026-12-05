import { createServer as createHttpServer } from 'node:http';
import { createServer as createHttpsServer } from 'node:https';
import { createHash, createPublicKey, randomBytes, randomUUID, timingSafeEqual, verify } from 'node:crypto';
import { createReadStream, createWriteStream, readFileSync } from 'node:fs';
import { realpath, rename, rm, stat } from 'node:fs/promises';
import { isAbsolute, join, resolve, sep } from 'node:path';
import { pathToFileURL } from 'node:url';
import { Readable, Transform } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import { WebSocket, WebSocketServer } from 'ws';
import {
  apkLimit, canonicalJson, frameLimit, heartbeatSeconds, isHash, isId, isInteger, isMutation,
  isObject, offlineMillis, requireValid, RequestError, screenshotLimit, subprotocol, validateCommand,
} from './protocol.mjs';
import { Store } from './store.mjs';
import { serveMcp } from './mcp.mjs';

const secret = () => randomBytes(32).toString('base64url');
const bearer = req => /^Bearer ([^\s]+)$/i.exec(req.headers.authorization ?? '')?.[1];
const hash = value => createHash('sha256').update(value).digest();
const minTtl = 15;
const maxTtl = 600;
const maxQueue = 16;
const artifactLifetime = 24 * 60 * 60 * 1000;
const resultLifetime = 7 * artifactLifetime;
const recordingSkippedReads = new Set([
  'get_ui_tree', 'screenshot', 'get_logs', 'get_failure_bundle', 'get_notifications',
  'get_network_logs', 'inspect_guest', 'sample_guest_threads', 'get_guest_launch_trace', 'list_test_hooks',
  'list_guest_files', 'read_guest_file', 'get_guest_meminfo', 'list_guest_proc',
  'read_guest_proc', 'list_installed_apps', 'list_host_apps',
  'list_snapshots', 'memory_list', 'memory_dump', 'memory_read',
]);
const uiActionCommands = new Set([
  'tap', 'long_press', 'swipe', 'type', 'set_text', 'key', 'scroll_to',
]);

function send(res, status, body) {
  if (res.destroyed) return;
  res.writeHead(status, body === undefined ? {} : { 'Content-Type': 'application/json' });
  res.end(body === undefined ? undefined : JSON.stringify(body));
}

async function json(req, maxBytes = frameLimit) {
  let size = 0;
  const chunks = [];
  for await (const chunk of req) {
    size += chunk.length;
    requireValid(size <= maxBytes, 413, 'request_too_large');
    chunks.push(chunk);
  }
  try {
    const result = JSON.parse(Buffer.concat(chunks));
    requireValid(isObject(result));
    return result;
  } catch {
    throw new RequestError(400, 'invalid_json');
  }
}

function rpc(socket, method, params) {
  return new Promise((resolve, reject) => {
    if (socket.ws.readyState !== WebSocket.OPEN) {
      reject(new Error('disconnected'));
      return;
    }
    const id = randomUUID();
    const timeout = setTimeout(() => {
      socket.pending.delete(id);
      reject(new Error('timeout'));
    }, (params.timeout_ms ?? 10_000) + 1000);
    socket.pending.set(id, { resolve, reject, timeout });
    socket.ws.send(JSON.stringify({ jsonrpc: '2.0', id, method, params }), error => {
      if (!error) return;
      clearTimeout(timeout);
      socket.pending.delete(id);
      reject(error);
    });
  });
}

export function createControlPlane(config) {
  const store = new Store(config.data_dir ?? './data');
  const enrolled = new Map(Object.entries(config.device_keys ?? {}).map(([id, pem]) => [id, createPublicKey(pem)]));
  for (const row of store.all('SELECT id, public_key FROM device_enrollments')) {
    if (!enrolled.has(row.id)) enrolled.set(row.id, createPublicKey(row.public_key));
  }
  const enrollmentHash = isHash(config.enrollment_password_sha256)
    ? Buffer.from(config.enrollment_password_sha256, 'hex') : undefined;
  const agents = Object.entries(config.agent_tokens ?? {}).map(([principal, token]) => [principal, hash(token)]);
  const devices = new Map();
  const challenges = new Map();
  const tokens = new Map();
  const grants = new Map();
  const subscribers = new Map();
  const reservation = new Set();
  const operationWaiters = new Map();
  const leaseWaiters = new Set();
  const renewingLeases = new Set();
  let timerRunning = false;

  for (const id of enrolled.keys()) store.run('INSERT OR IGNORE INTO devices(id) VALUES (?)', id);

  function notifyLeaseWaiters() {
    for (const waiter of [...leaseWaiters]) waiter();
  }

  function authenticateAgent(req) {
    const token = bearer(req);
    const match = token && agents.find(([, expected]) => timingSafeEqual(hash(token), expected));
    requireValid(match, 401, 'unauthorized');
    return match[0];
  }

  function authenticateDevice(req) {
    const token = tokens.get(bearer(req));
    requireValid(token && token.expires > Date.now(), 401, 'unauthorized');
    return token.id;
  }

  function publish(leaseId, type, payload) {
    const now = Date.now();
    const id = store.run('INSERT INTO events(lease_id,type,payload,created_at) VALUES (?,?,?,?)',
      leaseId, type, JSON.stringify(payload), now).lastInsertRowid;
    const line = `id: ${id}\nevent: ${type}\ndata: ${JSON.stringify(payload)}\n\n`;
    for (const stream of subscribers.get(leaseId) ?? []) {
      if (!stream.write(line)) stream.end();
    }
  }

  function leaseArgs(lease) {
    return {
      lease_id: lease.id,
      lease_generation: lease.generation,
      ttl_s: Math.min(maxTtl, Math.max(0, Math.ceil((lease.expires_at - Date.now()) / 1000))),
    };
  }

  function finish(row, status, value) {
    if (store.run("UPDATE operations SET status=?,result=? WHERE id=? AND status IN ('queued','running')",
      status, JSON.stringify(value ?? null), row.id).changes) {
      publish(row.lease_id, 'operation.completed', { operation_id: row.id, status });
      const waiters = operationWaiters.get(row.id);
      if (waiters) {
        operationWaiters.delete(row.id);
        for (const resolveWaiter of waiters) resolveWaiter();
      }
    }
  }

  async function waitForOperation(operationId, readFn, waitMs, res) {
    const current = readFn();
    if (!current || !['queued', 'running'].includes(current.status) || waitMs <= 0 || res?.destroyed) {
      return current;
    }
    return await new Promise(resolve => {
      let settled = false;
      const done = () => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        const set = operationWaiters.get(operationId);
        set?.delete(done);
        if (set?.size === 0) operationWaiters.delete(operationId);
        res?.off('close', done);
        resolve(readFn() ?? current);
      };
      const timer = setTimeout(done, waitMs);
      let set = operationWaiters.get(operationId);
      if (!set) {
        set = new Set();
        operationWaiters.set(operationId, set);
      }
      set.add(done);
      res?.on('close', done);
      const latest = readFn();
      if (!latest || !['queued', 'running'].includes(latest.status)) {
        done();
      }
    });
  }

  async function closeLease(lease) {
    const device = devices.get(lease.device_id);
    if (store.get('SELECT status FROM leases WHERE id=?', lease.id)?.status === 'closed') return true;
    store.run("UPDATE leases SET status='closing' WHERE id=? AND status != 'closed'", lease.id);
    const queued = store.all("SELECT * FROM operations WHERE lease_id=? AND status='queued'", lease.id);
    for (const row of queued) finish(row, 'failed', { reason: 'lease_lost', retryable: false });
    if (!device?.hello || device.closing || device.running) return false;
    device.closing = true;
    try {
      const result = await rpc(device, 'lease.close', leaseArgs(lease));
      if (!result?.cleaned) return false;
      store.run("UPDATE leases SET status='closed' WHERE id=?", lease.id);
      publish(lease.id, 'lease.closed', {});
      notifyLeaseWaiters();
      return true;
    } catch {
      return false;
    } finally {
      device.closing = false;
    }
  }

  async function maybeAutoRenew(lease, device) {
    if (!lease || lease.auto_renew !== 1 || lease.status !== 'active' || !device ||
        device.confirmedLease !== lease.id || renewingLeases.has(lease.id)) {
      return false;
    }
    const now = Date.now();
    if (now >= lease.max_expires_at) return false;
    const ttlMs = (lease.ttl_s || 120) * 1000;
    const threshold = Math.min(20_000, Math.max(4_000, Math.floor(ttlMs / 2)));
    if (lease.expires_at - now > threshold) return false;
    renewingLeases.add(lease.id);
    try {
      const extendS = Math.min(lease.ttl_s || 120, Math.max(1, Math.ceil((lease.max_expires_at - now) / 1000)));
      const proposed = Math.min(lease.max_expires_at, now + extendS * 1000);
      if (proposed <= lease.expires_at) return false;
      const result = await rpc(device, 'lease.renew', { ...leaseArgs(lease), ttl_s: extendS });
      if (result?.accepted && store.run(
        "UPDATE leases SET expires_at=? WHERE id=? AND status='active' AND expires_at=? AND expires_at>?",
        proposed, lease.id, lease.expires_at, Date.now()).changes) {
        return true;
      }
      return false;
    } catch {
      return false;
    } finally {
      renewingLeases.delete(lease.id);
    }
  }

  async function drain(device) {
    if (device.running || device.closing || devices.get(device.id) !== device) return;
    const lease = store.activeLease(device.id);
    if (!lease || lease.status !== 'active' || lease.expires_at <= Date.now() ||
        device.confirmedLease !== lease.id) return;
    const row = store.get("SELECT * FROM operations WHERE lease_id=? AND status='queued' ORDER BY rowid LIMIT 1", lease.id);
    if (!row) return;
    const body = JSON.parse(row.request);
    device.running = true;
    store.run("UPDATE operations SET status='running' WHERE id=?", row.id);
    try {
      const result = await rpc(device, 'device.execute', {
        ...body, operation_id: row.id, lease_id: lease.id, lease_generation: lease.generation,
        connection_epoch: device.epoch,
      });
      if (device !== devices.get(device.id) || result?.operation_id !== row.id ||
          result?.status !== 'succeeded') throw new Error('result_not_confirmed');
      finish(row, 'succeeded', result.value);
    } catch (error) {
      if (error.remote && error.remote.reason !== 'outcome_unknown') {
        const remote = error.remote;
        if (remote.reason === 'environment_rejected' &&
            (body.command !== 'launch' || !remote.evidence ||
             remote.evidence.message !== body.args?.environment_rejection_text)) {
          finish(row, 'failed', { reason: 'unsupported', retryable: false });
        } else {
          finish(row, 'failed', remote);
        }
      } else {
        const uncertain = isMutation(body.command);
        finish(row, uncertain ? 'unknown' : 'failed', {
          reason: uncertain ? 'outcome_unknown' : 'deadline_exceeded', retryable: !uncertain,
        });
      }
    } finally {
      device.running = false;
      queueMicrotask(() => drain(device));
    }
  }

  function reconcile(device, message) {
    const lease = store.activeLease(device.id);
    device.confirmedLease = lease && message.lease_id === lease.id &&
      message.lease_generation === lease.generation ? lease.id : undefined;
    if (lease?.status === 'active' && !device.confirmedLease && !device.opening) {
      void closeLease(lease);
    } else if (lease?.status === 'closing' || (lease && lease.expires_at <= Date.now())) {
      void closeLease(lease);
    } else {
      void drain(device);
    }
  }

  function addSocket(ws, id) {
    devices.get(id)?.ws.close(4001, 'superseded');
    const { connection_epoch: epoch } = store.get(
      'UPDATE devices SET connection_epoch=connection_epoch+1 WHERE id=? RETURNING connection_epoch', id);
    const device = {
      ws, id, epoch, pending: new Map(), lastSeen: Date.now(), ready: false,
      unreadyReasons: [], quarantined: false, canLaunchBackground: false, runnerVisible: false,
    };
    devices.set(id, device);
    ws.on('error', () => ws.terminate());
    ws.on('close', () => {
      if (devices.get(id) === device) devices.delete(id);
      for (const pending of device.pending.values()) {
        clearTimeout(pending.timeout);
        pending.reject(new Error('disconnected'));
      }
      device.pending.clear();
    });
    ws.on('message', (data, binary) => {
      if (devices.get(id) !== device) return;
      try {
        requireValid(!binary);
        const message = JSON.parse(data);
        requireValid(message?.jsonrpc === '2.0');
        if (message.method === 'device.hello') {
          requireValid(!device.hello && isId(message.id) && isObject(message.params));
          const limits = message.params.capabilities;
          requireValid(isObject(limits) && Array.isArray(limits.commands));
          device.hello = limits;
          device.lastSeen = Date.now();
          if (typeof message.params.boot_id === 'string') device.bootId = message.params.boot_id;
          if (typeof message.params.ready === 'boolean') device.ready = message.params.ready;
          if (Array.isArray(message.params.unready_reasons)) device.unreadyReasons = message.params.unready_reasons;
          device.quarantined = message.params.quarantined === true;
          device.canLaunchBackground = message.params.can_launch_background === true;
          device.runnerVisible = message.params.runner_visible === true;
          ws.send(JSON.stringify({ jsonrpc: '2.0', id: message.id, result: {
            connection_epoch: epoch, heartbeat_interval_s: heartbeatSeconds,
            lease: store.activeLease(id) ? leaseArgs(store.activeLease(id)) : null,
          } }));
          reconcile(device, message.params);
          if (device.ready && !store.activeLease(id)) notifyLeaseWaiters();
        } else if (message.method === 'device.heartbeat' && device.hello) {
          requireValid(isObject(message.params));
          device.lastSeen = Date.now();
          device.ready = message.params.ready === true;
          device.unreadyReasons = Array.isArray(message.params.unready_reasons) ? message.params.unready_reasons : [];
          device.quarantined = message.params.quarantined === true;
          device.canLaunchBackground = message.params.can_launch_background === true;
          device.runnerVisible = message.params.runner_visible === true;
          reconcile(device, message.params);
          if (device.ready && !store.activeLease(id)) notifyLeaseWaiters();
        } else if (message.method === 'device.event' && device.hello) {
          const lease = store.activeLease(id);
          const params = message.params;
          const eventTypes = ['guest.exited', 'guest.hung', 'guest.ready', 'device.readiness'];
          if (lease && params?.lease_id === lease.id && params.lease_generation === lease.generation &&
              eventTypes.includes(params.type)) publish(lease.id, params.type, params);
        } else {
          const pending = device.pending.get(message.id);
          if (!pending || message.method) return;
          device.pending.delete(message.id);
          clearTimeout(pending.timeout);
          if (message.error) {
            const error = new Error('remote_error');
            error.remote = {
              reason: typeof message.error.data?.reason === 'string' ?
                message.error.data.reason : 'unsupported',
              retryable: message.error.data?.retryable === true,
            };
            const details = message.error.data?.details;
            const reason = error.remote.reason;
            if (reason === 'environment_rejected' && typeof details?.message === 'string' &&
                details.message.length > 0 && details.message.length <= 512 &&
                typeof details.activity_name === 'string' && details.activity_name.length <= 512 &&
                isId(details.window_id)) {
              error.remote.evidence = {
                message: details.message, activity_name: details.activity_name, window_id: details.window_id,
              };
            }
            if ((reason === 'launch_dispatch_failed' || reason === 'headless_launch_failed') &&
                Number.isInteger(details?.start_result)) {
              error.remote.start_result = details.start_result;
            }
            if (isObject(details)) {
              const serialized = JSON.stringify(details);
              if (serialized.length <= 2048) error.remote.details = details;
            }
            pending.reject(error);
          } else {
            pending.resolve(message.result);
          }
        }
      } catch {
        ws.close(1008, 'invalid message');
      }
    });
  }

  async function saveStreamArtifact(readable, descriptor) {
    const target = join(store.artifacts, descriptor.id);
    const temporary = target + '.' + randomUUID() + '.tmp';
    let size = 0;
    const digest = createHash('sha256');
    const limit = descriptor.maxSize ?? descriptor.size;
    const validator = new Transform({
      transform(chunk, encoding, callback) {
        size += chunk.length;
        if (size > limit) {
          callback(new RequestError(413, 'artifact_too_large'));
          return;
        }
        digest.update(chunk);
        callback(null, chunk);
      },
    });
    try {
      await pipeline(readable, validator, createWriteStream(temporary, { flags: 'wx', mode: 0o600 }));
      const computedSha = digest.digest('hex');
      requireValid(size > 0 &&
        (descriptor.size === undefined || size === descriptor.size) &&
        (descriptor.sha256 === undefined || computedSha === descriptor.sha256), 400, 'artifact_rejected');
      await rename(temporary, target);
      store.run('INSERT INTO artifacts VALUES (?,?,?,?,?,?,?,?)', descriptor.id, descriptor.principal,
        descriptor.run_id, descriptor.kind, size, computedSha, descriptor.content_type,
        Date.now() + artifactLifetime);
      return { artifact_id: descriptor.id, sha256: computedSha, size };
    } finally {
      await rm(temporary, { force: true });
    }
  }

  async function saveArtifact(req, descriptor) {
    return saveStreamArtifact(req, descriptor);
  }

  async function readArtifact(req, res, artifact) {
    const range = req.headers.range;
    let start = 0;
    let end = artifact.size - 1;
    if (range !== undefined) {
      const match = /^bytes=(\d+)-(\d*)$/i.exec(range);
      requireValid(match, 416, 'invalid_range');
      start = Number(match[1]);
      end = match[2] === '' ? end : Number(match[2]);
      requireValid(isInteger(start, 0, end) && isInteger(end, start, artifact.size - 1), 416, 'invalid_range');
    }
    const headers = {
      'Content-Type': artifact.content_type, 'Content-Length': end - start + 1,
      'X-Content-SHA256': artifact.sha256, 'ETag': '"' + artifact.sha256 + '"',
      'Accept-Ranges': 'bytes', 'Cache-Control': 'private, no-store',
    };
    if (range) headers['Content-Range'] = `bytes ${start}-${end}/${artifact.size}`;
    res.writeHead(range ? 206 : 200, headers);
    await pipeline(createReadStream(join(store.artifacts, artifact.id), { start, end }), res);
  }

  function matchesDeviceConstraints(device, { abi, minApi, requiredCommands }) {
    const caps = device?.hello;
    if (!caps) return false;
    if (abi !== undefined && !(Array.isArray(caps.abis) && caps.abis.includes(abi))) return false;
    if (minApi !== undefined && !(Number.isInteger(caps.android_api) && caps.android_api >= minApi)) return false;
    if (requiredCommands !== undefined && !requiredCommands.every(cmd =>
      Array.isArray(caps.commands) && caps.commands.includes(cmd))) return false;
    return true;
  }

  function pickCandidate(deviceId, constraints) {
    if (deviceId !== undefined) {
      const device = devices.get(deviceId);
      return device?.ready && !store.activeLease(deviceId) && matchesDeviceConstraints(device, constraints)
        ? device : null;
    }
    for (const id of enrolled.keys()) {
      const device = devices.get(id);
      if (device?.ready && !store.activeLease(id) && matchesDeviceConstraints(device, constraints)) {
        return device;
      }
    }
    return null;
  }

  function deviceSummaries() {
    return [...enrolled.keys()].map(deviceId => {
      const device = devices.get(deviceId);
      const active = store.activeLease(deviceId);
      return {
        device_id: deviceId,
        online: Boolean(device?.hello),
        ready: device?.ready ?? false,
        busy: Boolean(active),
        active_lease_id: active?.id ?? null,
        active_run_id: active?.run_id ?? null,
        last_seen_ms: device?.lastSeen ?? null,
        boot_id: device?.bootId ?? null,
        unready_reasons: device?.unreadyReasons ?? (device?.hello ? [] : ['offline']),
        quarantined: device?.quarantined ?? false,
        can_launch_background: device?.canLaunchBackground ?? false,
        runner_visible: device?.runnerVisible ?? false,
        capabilities: device?.hello ?? null,
      };
    });
  }

  function enqueueOperation(lease, device, body, idem) {
    const serialized = canonicalJson(body);
    const existing = store.get('SELECT * FROM operations WHERE lease_id=? AND idem_key=?', lease.id, idem);
    let operationId = existing?.id;
    if (existing) {
      requireValid(existing.request === serialized, 409, 'operation_conflict');
    } else {
      requireValid(device?.confirmedLease === lease.id, 409, 'device_not_ready', {
        device_id: lease.device_id,
        online: Boolean(device?.hello),
        unready_reasons: device?.unreadyReasons ?? (device?.hello ? [] : ['offline']),
      });
      requireValid(device.hello.commands.includes(body.command), 422, 'unsupported', {
        command: body.command,
        device_id: lease.device_id,
        hint: 'Command is not in the connected device capabilities.commands list',
      });
      const { count } = store.get("SELECT COUNT(*) AS count FROM operations WHERE lease_id=? AND status IN ('queued','running')", lease.id);
      requireValid(count < maxQueue, 429, 'queue_full');
      operationId = randomUUID();
      store.run("INSERT INTO operations VALUES (?,?,?,?,'queued',NULL,?)",
        operationId, lease.id, idem, serialized, Date.now());
      void drain(device);
      void maybeAutoRenew(lease, device);
    }
    return operationId;
  }

  function formatOperation(operation) {
    const result = { operation_id: operation.id, status: operation.status };
    if (operation.result) result[operation.status === 'succeeded' ? 'result' : 'error'] = JSON.parse(operation.result);
    return result;
  }

  async function route(req, res) {
    const url = new URL(req.url, 'http://localhost');
    if (url.pathname === '/mcp') {
      res.setHeader('Cache-Control', 'no-store');
      if (!bearer(req) || !agents.some(([, expected]) => timingSafeEqual(hash(bearer(req)), expected))) {
        res.setHeader('WWW-Authenticate', 'Bearer');
        throw new RequestError(401, 'unauthorized');
      }
      requireValid(!req.headers.origin || (config.mcp_origins ?? []).includes(req.headers.origin),
        403, 'origin_not_allowed');
      const body = req.method === 'POST' ? await json(req, 1024 * 1024) : undefined;
      const address = server.address();
      const host = address.family === 'IPv6' ? '[::1]' : '127.0.0.1';
      // Calls use the same authenticated HTTP handlers as ordinary agent requests.
      const scheme = config.tls ? 'https' : 'http';
      const base = config.mcp_bridge_origin ?? `${scheme}://${host}:${address.port}`;
      return serveMcp(req, res, body, async (path, method = 'GET', payload, headers = {}, image = false, timeoutMs = 25_000) => {
        const binary = Buffer.isBuffer(payload);
        const boundedTimeout = Math.min(135_000, Math.max(5_000, Number(timeoutMs) || 25_000));
        const result = await fetch(new URL(path, base), {
          method, headers: { Authorization: req.headers.authorization,
            ...(payload !== undefined && !binary ? { 'Content-Type': 'application/json' } : {}), ...headers },
          body: payload === undefined || binary ? payload : JSON.stringify(payload),
          redirect: 'error', signal: AbortSignal.timeout(boundedTimeout),
        });
        if (!result.ok) {
          const error = await result.json().catch(() => ({}));
          throw new RequestError(result.status, error.error ?? 'bridge_request_failed', error.details);
        }
        if (image) {
          const mimeType = result.headers.get('content-type');
          if (!['image/jpeg', 'image/webp'].includes(mimeType)) {
            await result.body?.cancel();
            throw new RequestError(400, 'artifact_is_not_a_screenshot');
          }
          return { content: [{ type: 'image', mimeType, data: Buffer.from(await result.arrayBuffer()).toString('base64') }] };
        }
        return result.status === 204 ? { closed: true } :
          result.status === 202 && !result.headers.get('content-type') ? { closing: true } : result.json();
      });
    }
    const path = url.pathname.split('/').filter(Boolean);
    requireValid(path[0] === 'v1', 404, 'not_found');
    const [, resource, id, action, subaction] = path;
    const method = req.method;
    if (resource === 'device-auth' && method === 'POST') {
      const body = await json(req);
      if (id === 'enroll' || id === 'enroll-tailnet') {
        res.setHeader('Cache-Control', 'no-store');
        const tailnet = id === 'enroll-tailnet' && req.headers['x-newblackbox-tailnet'] === '1' &&
          ['127.0.0.1', '::1', '::ffff:127.0.0.1'].includes(req.socket.remoteAddress);
        const password = id === 'enroll' && enrollmentHash && typeof body.password === 'string' &&
          body.password.length <= 256 && timingSafeEqual(hash(body.password), enrollmentHash);
        requireValid(tailnet || password, 401, 'unauthorized');
        requireValid(typeof body.public_key === 'string' && body.public_key.length <= 512,
          400, 'invalid_public_key');
        let publicKey;
        try {
          publicKey = createPublicKey(body.public_key);
        } catch {
          throw new RequestError(400, 'invalid_public_key');
        }
        requireValid(publicKey.asymmetricKeyType === 'ec' &&
          publicKey.asymmetricKeyDetails.namedCurve === 'prime256v1', 400, 'invalid_public_key');
        const keyDigest = hash(publicKey.export({ type: 'spki', format: 'der' })).toString('hex');
        const deviceId = 'android-' + keyDigest.slice(0, 32);
        if (!enrolled.has(deviceId)) {
          requireValid(enrolled.size < 64, 409, 'device_limit');
          store.transaction(() => {
            store.run('INSERT OR IGNORE INTO devices(id) VALUES (?)', deviceId);
            store.run('INSERT INTO device_enrollments VALUES (?,?,?)',
              deviceId, publicKey.export({ type: 'spki', format: 'pem' }), Date.now());
          });
          enrolled.set(deviceId, publicKey);
        }
        return send(res, 200, { device_id: deviceId });
      }
      const key = enrolled.get(body.device_id);
      requireValid(key, 401, 'unauthorized');
      if (id === 'challenge') {
        requireValid(challenges.size < 1024, 429, 'rate_limited');
        const challengeId = randomUUID();
        const nonce = secret();
        challenges.set(challengeId, { nonce, device: body.device_id, expires: Date.now() + 60_000 });
        return send(res, 200, { challenge_id: challengeId, nonce });
      }
      if (id === 'token') {
        const challenge = challenges.get(body.challenge_id);
        requireValid(challenge?.device === body.device_id && challenge.expires > Date.now() &&
          typeof body.signature === 'string' && body.signature.length <= 1024, 401, 'unauthorized');
        challenges.delete(body.challenge_id);
        requireValid(verify('sha256', Buffer.from(challenge.nonce, 'base64url'), key,
          Buffer.from(body.signature, 'base64url')), 401, 'unauthorized');
        requireValid(tokens.size < 4096, 429, 'rate_limited');
        const accessToken = secret();
        tokens.set(accessToken, { id: body.device_id, expires: Date.now() + 900_000 });
        return send(res, 200, { access_token: accessToken, expires_in_s: 900 });
      }
    }
    if (resource === 'device-artifact-grants' && method === 'POST') {
      const deviceId = authenticateDevice(req);
      const body = await json(req);
      const lease = store.activeLease(deviceId);
      requireValid(lease?.status === 'active' && lease.id === body.lease_id &&
        lease.generation === body.lease_generation && lease.expires_at > Date.now(), 409, 'lease_lost');
      const operation = store.get("SELECT * FROM operations WHERE id=? AND lease_id=? AND status='running'",
        body.operation_id ?? '', lease.id);
      requireValid(operation, 409, 'operation_inactive');
      const command = JSON.parse(operation.request);
      let descriptor;
      if (body.direction === 'download') {
        const splitIds = Array.isArray(command.args.split_artifact_ids) ? command.args.split_artifact_ids : [];
        const isApkCmd = (command.command === 'install_apk' || command.command === 'install_gms_apk') &&
          (command.args.artifact_id === body.artifact_id || splitIds.includes(body.artifact_id));
        const isDexCmd = (command.command === 'upsert_script' || command.command === 'install_hook_dex') &&
          command.args.dex_artifact_id === body.artifact_id;
        requireValid(isApkCmd || isDexCmd, 403, 'forbidden');
        descriptor = store.get(
          "SELECT * FROM artifacts WHERE id=? AND principal=? AND run_id=? AND kind IN ('apk','dex') AND expires_at>?",
          body.artifact_id, lease.principal, lease.run_id, Date.now());
        requireValid(descriptor, 404, 'artifact_not_found');
      } else if (body.direction === 'upload') {
        requireValid(command.command === 'screenshot' && ['image/jpeg', 'image/webp'].includes(body.content_type) &&
          isHash(body.sha256) && isInteger(body.size, 1, screenshotLimit));
        descriptor = { id: randomUUID(), principal: lease.principal, run_id: lease.run_id, kind: 'screenshot',
          size: body.size, sha256: body.sha256, content_type: body.content_type };
      } else {
        throw new RequestError(400, 'invalid_direction');
      }
      requireValid(grants.size < 4096, 429, 'rate_limited');
      const grant = secret();
      grants.set(grant, { descriptor, deviceId, leaseId: lease.id, method: body.direction === 'download' ? 'GET' : 'PUT',
        expires: Math.min(Date.now() + 120_000, lease.expires_at) });
      return send(res, 201, { grant, artifact_id: descriptor.id, path: '/v1/device-artifacts/' + descriptor.id,
        size: descriptor.size, sha256: descriptor.sha256, content_type: descriptor.content_type });
    }
    if (resource === 'device-artifacts') {
      const grant = grants.get(bearer(req));
      requireValid(grant?.descriptor.id === id && grant.method === method && grant.expires > Date.now() &&
        store.activeLease(grant.deviceId)?.id === grant.leaseId &&
        store.activeLease(grant.deviceId)?.status === 'active', 401, 'unauthorized');
      if (method === 'GET') return readArtifact(req, res, grant.descriptor);
      const existing = store.get('SELECT * FROM artifacts WHERE id=?', id);
      if (!existing) {
        requireValid(!reservation.has(id), 409, 'artifact_in_progress');
        reservation.add(id);
        try { await saveArtifact(req, grant.descriptor); } finally { reservation.delete(id); }
      }
      return send(res, 201, { artifact_id: id, sha256: grant.descriptor.sha256 });
    }

    const principal = authenticateAgent(req);
    if (resource === 'devices' && method === 'GET' && !id) {
      const result = deviceSummaries();
      return send(res, 200, { devices: url.searchParams.get('ready') === 'true' ?
        result.filter(device => device.ready && !device.busy) : result });
    }
    if (resource === 'leases' && method === 'GET' && !id) {
      const rows = store.all(
        "SELECT id, device_id, run_id, generation, expires_at, status, auto_renew, ttl_s, max_expires_at FROM leases WHERE principal=? AND status IN ('opening','active') AND expires_at>? ORDER BY rowid DESC",
        principal, Date.now());
      return send(res, 200, { leases: rows.map(row => ({ ...row, auto_renew: Boolean(row.auto_renew) })) });
    }
    if (resource === 'devices' && method === 'POST' && id && action === 'recover') {
      requireValid(enrolled.has(id), 404, 'device_not_found');
      const device = devices.get(id);
      requireValid(device?.hello && !store.activeLease(id), 409, 'device_busy_or_unavailable');
      const result = await rpc(device, 'device.recover', {});
      return send(res, 200, result);
    }
    if (resource === 'leases' && method === 'POST' && !id) {
      const body = await json(req);
      const ttlS = body.ttl_s ?? 120;
      const waitMs = body.wait_ms ?? 0;
      const autoRenew = body.auto_renew ?? false;
      const maxDurationS = body.max_duration_s ?? Math.max(ttlS, 3600);
      requireValid(
        (body.device_id === undefined || isId(body.device_id)) &&
        isId(body.run_id) &&
        isInteger(ttlS, minTtl, maxTtl) &&
        isInteger(waitMs, 0, 30_000) &&
        typeof autoRenew === 'boolean' &&
        isInteger(maxDurationS, ttlS, 14_400) &&
        (body.abi === undefined || (typeof body.abi === 'string' && body.abi.length > 0 && body.abi.length <= 32)) &&
        (body.min_api === undefined || isInteger(body.min_api, 1, 100)) &&
        (body.required_commands === undefined || (Array.isArray(body.required_commands) &&
          body.required_commands.length <= 64 && body.required_commands.every(isId)))
      );
      const constraints = { abi: body.abi, minApi: body.min_api, requiredCommands: body.required_commands };
      const deadline = Date.now() + waitMs;
      while (true) {
        const device = pickCandidate(body.device_id, constraints);
        if (!device) {
          if (Date.now() >= deadline || res.destroyed) {
            throw new RequestError(409, 'device_busy_or_unavailable', {
              requested_device_id: body.device_id ?? null,
              devices: deviceSummaries().map(d => ({
                device_id: d.device_id, online: d.online, ready: d.ready, busy: d.busy,
                unready_reasons: d.unready_reasons, quarantined: d.quarantined,
              })),
            });
          }
          await new Promise(resolveWait => {
            let doneCalled = false;
            const wake = () => {
              if (doneCalled) return;
              doneCalled = true;
              clearTimeout(timer);
              leaseWaiters.delete(wake);
              res.off('close', wake);
              resolveWait();
            };
            const timer = setTimeout(wake, Math.min(150, Math.max(1, deadline - Date.now())));
            leaseWaiters.add(wake);
            res.on('close', wake);
          });
          continue;
        }
        const now = Date.now();
        let lease;
        try {
          lease = store.openLease(device.id, principal, body.run_id, now + ttlS * 1000,
            ttlS, autoRenew, now + maxDurationS * 1000);
        } catch {
          if (Date.now() < deadline && body.device_id === undefined) continue;
          throw new RequestError(409, 'device_busy_or_unavailable');
        }
        device.opening = true;
        try {
          const result = await rpc(device, 'lease.open', leaseArgs(lease));
          requireValid(result?.accepted, 409, 'device_not_ready');
          store.run("UPDATE leases SET status='active' WHERE id=?", lease.id);
          device.confirmedLease = lease.id;
          lease = store.get('SELECT * FROM leases WHERE id=?', lease.id);
          return send(res, 201, {
            ...leaseArgs(lease),
            device_id: lease.device_id,
            expires_at: lease.expires_at,
            auto_renew: Boolean(lease.auto_renew),
            max_expires_at: lease.max_expires_at,
          });
        } catch {
          await closeLease(lease);
          if (body.device_id === undefined && Date.now() < deadline && !res.destroyed) continue;
          throw new RequestError(409, 'device_not_ready');
        } finally {
          device.opening = false;
        }
      }
    }
    if (resource === 'leases') {
      const lease = store.get('SELECT * FROM leases WHERE id=? AND principal=?', id ?? '', principal);
      requireValid(lease, 404, 'lease_not_found');
      if (method === 'DELETE' && !action) return send(res, await closeLease(lease) ? 204 : 202);
      if (method === 'GET' && action === 'recording') {
        const includeReads = url.searchParams.get('include_reads') === 'true';
        const rows = store.all('SELECT id, request, status FROM operations WHERE lease_id=? ORDER BY rowid', lease.id);
        const steps = [];
        for (const row of rows) {
          if (row.status !== 'succeeded') continue;
          const parsed = JSON.parse(row.request);
          if (!includeReads && recordingSkippedReads.has(parsed.command)) continue;
          const args = { ...parsed.args };
          if (uiActionCommands.has(parsed.command)) {
            delete args.window_id;
            delete args.revision;
          }
          steps.push({ command: parsed.command, args, timeout_ms: parsed.timeout_ms });
        }
        return send(res, 200, { version: 1, lease_id: lease.id, run_id: lease.run_id, steps });
      }
      if (method === 'GET' && action === 'events') {
        const after = req.headers['last-event-id'] ?? '0';
        requireValid(/^\d{1,15}$/.test(after));
        res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-store', 'X-Accel-Buffering': 'no' });
        res.write(': connected\n\n');
        const records = store.all('SELECT * FROM events WHERE lease_id=? AND id>? ORDER BY id DESC LIMIT 257',
          lease.id, Number(after)).reverse();
        if (records.length > 256) {
          res.write('event: replay_gap\ndata: {}\n\n');
          records.shift();
        }
        for (const event of records) res.write(`id: ${event.id}\nevent: ${event.type}\ndata: ${event.payload}\n\n`);
        if (!subscribers.has(lease.id)) subscribers.set(lease.id, new Set());
        subscribers.get(lease.id).add(res);
        res.on('close', () => {
          const streams = subscribers.get(lease.id);
          streams?.delete(res);
          if (streams?.size === 0) subscribers.delete(lease.id);
        });
        return;
      }
      requireValid(lease.status === 'active' && lease.expires_at > Date.now(), 409, 'lease_lost');
      const device = devices.get(lease.device_id);
      if (method === 'POST' && action === 'renew') {
        const body = await json(req);
        requireValid(isInteger(body.ttl_s, minTtl, maxTtl));
        requireValid(device?.confirmedLease === lease.id, 409, 'device_not_ready');
        try {
          const proposed = Date.now() + body.ttl_s * 1000;
          const nextMax = Math.max(lease.max_expires_at ?? 0, proposed);
          const result = await rpc(device, 'lease.renew', { ...leaseArgs(lease), ttl_s: body.ttl_s });
          requireValid(result?.accepted && store.run(
            "UPDATE leases SET expires_at=?, max_expires_at=? WHERE id=? AND status='active' AND expires_at=? AND expires_at>?",
            proposed, nextMax, lease.id, lease.expires_at, Date.now()).changes, 409, 'lease_lost');
          return send(res, 200, { expires_at: proposed });
        } catch {
          throw new RequestError(409, 'lease_lost');
        }
      }
      if (method === 'POST' && action === 'commands') {
        const idem = req.headers['idempotency-key'];
        requireValid(isId(idem));
        const waitParam = url.searchParams.get('wait_ms');
        const waitMs = waitParam === null ? 0 : Number(waitParam);
        requireValid(waitParam === null || isInteger(waitMs, 0, 60_000));
        const body = validateCommand(await json(req));
        const operationId = enqueueOperation(lease, device, body, idem);
        if (waitMs > 0) {
          const read = () => store.get('SELECT * FROM operations WHERE id=?', operationId);
          const op = await waitForOperation(operationId, read, waitMs, res);
          if (op && !['queued', 'running'].includes(op.status)) {
            return send(res, 200, formatOperation(op));
          }
        }
        return send(res, 202, { operation_id: operationId, status_url: '/v1/operations/' + operationId });
      }
      if (method === 'POST' && action === 'replay') {
        const body = await json(req);
        const stopOnError = body.stop_on_error ?? true;
        const stepTimeoutMs = body.step_timeout_ms ?? 30_000;
        requireValid(Array.isArray(body.steps) && body.steps.length >= 1 && body.steps.length <= 100 &&
          typeof stopOnError === 'boolean' && isInteger(stepTimeoutMs, 100, 120_000));
        const validatedSteps = body.steps.map(step => {
          requireValid(isObject(step));
          return validateCommand({
            command: step.command,
            args: step.args ?? {},
            timeout_ms: step.timeout_ms ?? stepTimeoutMs,
          });
        });
        const results = [];
        let completed = 0;
        let failedIndex;
        let failedError;
        for (let i = 0; i < validatedSteps.length; i++) {
          const currentLease = store.get('SELECT * FROM leases WHERE id=?', lease.id);
          requireValid(currentLease?.status === 'active' && currentLease.expires_at > Date.now(), 409, 'lease_lost');
          const stepCmd = validatedSteps[i];
          const opId = enqueueOperation(currentLease, device, stepCmd, randomUUID());
          const op = await waitForOperation(opId, () => store.get('SELECT * FROM operations WHERE id=?', opId),
            Math.min(60_000, stepCmd.timeout_ms + 2000), res);
          const formatted = formatOperation(op);
          results.push({ index: i, command: stepCmd.command, ...formatted });
          if (op.status === 'succeeded') {
            completed++;
          } else {
            if (failedIndex === undefined) {
              failedIndex = i;
              failedError = formatted.error ?? { reason: op.status };
            }
            if (stopOnError) break;
          }
        }
        const response = {
          passed: failedIndex === undefined,
          completed_steps: completed,
          total_steps: validatedSteps.length,
          results,
        };
        if (failedIndex !== undefined) {
          response.failed_step_index = failedIndex;
          response.error = failedError;
          const latestLease = store.get('SELECT * FROM leases WHERE id=?', lease.id);
          if (latestLease?.status === 'active' && latestLease.expires_at > Date.now()
              && device?.hello?.commands?.includes('get_failure_bundle')) {
            try {
              const bundleOpId = enqueueOperation(latestLease, device,
                { command: 'get_failure_bundle', args: {}, timeout_ms: 5000 }, randomUUID());
              const bundleOp = await waitForOperation(bundleOpId,
                () => store.get('SELECT * FROM operations WHERE id=?', bundleOpId), 5000, res);
              if (bundleOp?.status === 'succeeded' && bundleOp.result) {
                response.failure_bundle = JSON.parse(bundleOp.result);
              }
            } catch {}
          }
        }
        return send(res, 200, response);
      }
    }
    if (resource === 'operations' && method === 'GET') {
      const read = () => store.get('SELECT o.* FROM operations o JOIN leases l ON l.id=o.lease_id WHERE o.id=? AND l.principal=?',
        id ?? '', principal);
      let operation = read();
      requireValid(operation, 404, 'operation_not_found');
      const wait = Number(url.searchParams.get('wait_ms') ?? 0);
      requireValid(isInteger(wait, 0, 60_000));
      operation = await waitForOperation(operation.id, read, wait, res);
      return send(res, 200, formatOperation(operation));
    }
    if (resource === 'runs' && action === 'artifacts' && subaction === 'stage' && method === 'POST') {
      requireValid(isId(id));
      const body = await json(req);
      const hasPath = typeof body.path === 'string' && body.path.length > 0 && body.path.length <= 2048;
      const hasUrl = typeof body.url === 'string' && body.url.length > 0 && body.url.length <= 2048;
      requireValid(hasPath !== hasUrl && (body.sha256 === undefined || isHash(body.sha256)));
      const descriptor = {
        id: randomUUID(),
        principal,
        run_id: id,
        kind: 'apk',
        maxSize: apkLimit,
        sha256: body.sha256,
        content_type: 'application/vnd.android.package-archive',
      };
      if (hasPath) {
        const allowedDirs = Array.isArray(config.allowed_stage_dirs) ? config.allowed_stage_dirs : [];
        let realSource;
        try {
          realSource = await realpath(body.path);
        } catch {
          throw new RequestError(404, 'artifact_not_found');
        }
        let allowed = false;
        for (const dir of allowedDirs) {
          if (typeof dir !== 'string' || !isAbsolute(dir)) continue;
          const realDir = await realpath(dir).catch(() => null);
          if (realDir && (realSource === realDir || realSource.startsWith(realDir.endsWith(sep) ? realDir : realDir + sep))) {
            allowed = true;
            break;
          }
        }
        requireValid(allowed, 403, 'stage_source_not_allowed');
        const info = await stat(realSource).catch(() => null);
        requireValid(info?.isFile(), 400, 'artifact_rejected');
        requireValid(info.size >= 1 && info.size <= apkLimit, 413, 'artifact_too_large');
        const stored = await saveStreamArtifact(createReadStream(realSource), { ...descriptor, size: info.size });
        return send(res, 201, stored);
      }
      const allowedUrls = Array.isArray(config.allowed_stage_urls) ? config.allowed_stage_urls : [];
      const urlAllowed = body.url.startsWith('https://') && allowedUrls.some(prefix =>
        typeof prefix === 'string' && prefix.startsWith('https://') && body.url.startsWith(prefix));
      requireValid(urlAllowed, 403, 'stage_source_not_allowed');
      const fetched = await fetch(body.url, { redirect: 'error', signal: AbortSignal.timeout(60_000) });
      requireValid(fetched.ok && fetched.body, 502, 'stage_fetch_failed');
      const stored = await saveStreamArtifact(Readable.fromWeb(fetched.body), descriptor);
      return send(res, 201, stored);
    }
    if (resource === 'runs' && action === 'artifacts' && !subaction && method === 'POST') {
      const size = Number(req.headers['content-length']);
      const contentType = req.headers['content-type'];
      const sha256 = req.headers['x-content-sha256'];
      const kind = contentType === 'application/octet-stream' ? 'dex' : 'apk';
      requireValid(isId(id) && isInteger(size, 1, apkLimit) &&
        isHash(sha256) && ['application/vnd.android.package-archive', 'application/octet-stream'].includes(contentType));
      const descriptor = { id: randomUUID(), principal, run_id: id, kind,
        size, sha256, content_type: contentType };
      await saveArtifact(req, descriptor);
      return send(res, 201, { artifact_id: descriptor.id, sha256, kind });
    }
    if (resource === 'artifacts' && method === 'GET') {
      const artifact = store.get('SELECT * FROM artifacts WHERE id=? AND principal=? AND expires_at>?',
        id ?? '', principal, Date.now());
      requireValid(artifact, 404, 'artifact_not_found');
      return readArtifact(req, res, artifact);
    }
    throw new RequestError(404, 'not_found');
  }

  const handler = (req, res) => {
    route(req, res).catch(error => {
      if (res.headersSent) return res.destroy();
      if (error instanceof RequestError) {
        return send(res, error.status, {
          error: error.reason ?? error.message,
          ...(error.details !== undefined ? { details: error.details } : {}),
        });
      }
      console.error('Control plane request failed', error.code ?? error.name);
      send(res, 500, { error: 'internal_error' });
    });
  };
  const server = config.tls ? createHttpsServer({
    key: readFileSync(config.tls.key), cert: readFileSync(config.tls.cert), minVersion: 'TLSv1.2',
  }, handler) : createHttpServer(handler);
  const websocket = new WebSocketServer({
    noServer: true, maxPayload: frameLimit,
    handleProtocols: protocols => protocols.has(subprotocol) ? subprotocol : false,
  });
  server.on('upgrade', (req, socket, head) => {
    try {
      requireValid(req.url === '/v1/device-stream' &&
        req.headers['sec-websocket-protocol']?.split(',').map(value => value.trim()).includes(subprotocol),
      404, 'not_found');
      const id = authenticateDevice(req);
      websocket.handleUpgrade(req, socket, head, ws => addSocket(ws, id));
    } catch (error) {
      socket.end(`HTTP/1.1 ${error.status ?? 400} Rejected\r\nConnection: close\r\n\r\n`);
    }
  });
  const timer = setInterval(async () => {
    if (timerRunning) return;
    timerRunning = true;
    try {
      const now = Date.now();
      for (const device of devices.values()) {
        if (now - device.lastSeen >= offlineMillis) device.ws.terminate();
      }
      for (const entries of [challenges, tokens, grants]) {
        for (const [id, entry] of entries) if (entry.expires <= now) entries.delete(id);
      }
      const autoRenewLeases = store.all("SELECT * FROM leases WHERE status='active' AND auto_renew=1");
      if (autoRenewLeases.length) {
        await Promise.allSettled(autoRenewLeases.map(lease => maybeAutoRenew(lease, devices.get(lease.device_id))));
      }
      const currentNow = Date.now();
      for (const lease of store.all("SELECT * FROM leases WHERE status='closing' OR (status='active' AND expires_at<=?)", currentNow)) {
        void closeLease(lease);
      }
      for (const artifact of store.all('SELECT id FROM artifacts WHERE expires_at<=? LIMIT 64', currentNow)) {
        await rm(join(store.artifacts, artifact.id), { force: true });
        store.run('DELETE FROM artifacts WHERE id=?', artifact.id);
      }
      store.run('DELETE FROM events WHERE created_at<?', currentNow - resultLifetime);
      store.run("DELETE FROM operations WHERE created_at<? AND status IN ('succeeded','failed','unknown')", currentNow - resultLifetime);
      store.run("DELETE FROM leases WHERE status='closed' AND expires_at<? AND id NOT IN (SELECT lease_id FROM operations)", currentNow - resultLifetime);
      for (const streams of subscribers.values()) for (const stream of streams) {
        if (!stream.write(': keepalive\n\n')) stream.end();
      }
    } catch (error) {
      console.error('Control plane cleanup failed', error.code ?? error.name);
    } finally {
      timerRunning = false;
    }
  }, 2000);
  timer.unref();
  server.on('close', () => clearInterval(timer));
  return { server, shutdown: () => {
    for (const waiters of operationWaiters.values()) for (const resolveWaiter of waiters) resolveWaiter();
    operationWaiters.clear();
    notifyLeaseWaiters();
    for (const streams of subscribers.values()) for (const stream of streams) stream.end();
    for (const device of devices.values()) device.ws.terminate();
    return new Promise(resolve => server.close(() => {
      try { store.close(); } catch {}
      resolve();
    }));
  } };
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  const file = process.env.NEWBLACKBOX_BRIDGE_CONFIG;
  if (!file) throw new Error('Set NEWBLACKBOX_BRIDGE_CONFIG to the private configuration file');
  const config = JSON.parse(readFileSync(file, 'utf8'));
  const { server } = createControlPlane(config);
  const host = config.host ?? '127.0.0.1';
  if (!config.tls && !['127.0.0.1', '::1', 'localhost'].includes(host)) {
    throw new Error('Configure TLS for a non-loopback listener');
  }
  server.listen(config.port ?? 8787, host, () => console.log('NewBlackbox control plane listening'));
}
