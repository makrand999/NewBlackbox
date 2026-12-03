import { createHash, randomUUID } from 'node:crypto';
import { McpServer } from '@modelcontextprotocol/sdk/server/mcp.js';
import { StreamableHTTPServerTransport } from '@modelcontextprotocol/sdk/server/streamableHttp.js';
import { z } from 'zod';
import { RequestError } from './protocol.mjs';

const id = z.string().regex(/^[A-Za-z0-9_.-]{1,100}$/);
const nodeId = z.string().regex(/^[A-Za-z0-9_.#:-]{1,140}$/);
const ttl = z.number().int().min(15).max(600);
const inlineApkLimit = 64 * 1024;

const selectorSchema = z.object({
  node_id: nodeId.optional(),
  resource_id: z.string().max(256).optional(),
  text: z.string().max(512).optional(),
  text_contains: z.string().max(512).optional(),
  description: z.string().max(512).optional(),
  description_contains: z.string().max(512).optional(),
  class_name: z.string().max(256).optional(),
  clickable: z.boolean().optional(),
  enabled: z.boolean().optional(),
  index: z.number().int().min(0).max(1000).optional(),
});

export async function serveMcp(req, res, body, requestBridge) {
  const server = new McpServer({ name: 'blackbox', version: '1.0.0' });
  const transport = new StreamableHTTPServerTransport({ enableJsonResponse: true });

  function tool(name, description, inputSchema, action) {
    server.registerTool(name, { description, inputSchema }, async input => {
      try {
        const value = await action(input);
        return value.content ? { content: value.content } : { content: [{ type: 'text', text: JSON.stringify(value) }] };
      } catch (error) {
        return { isError: true, content: [{ type: 'text', text: error instanceof RequestError ?
          error.message : 'Control plane request failed' }] };
      }
    });
  }

  async function execSync(leaseId, command, args = {}, timeoutMs = 30_000, waitMs = 30_000, idemKey = randomUUID()) {
    const boundedWait = Math.min(60_000, Math.max(0, waitMs));
    return requestBridge(
      `/v1/leases/${leaseId}/commands?wait_ms=${boundedWait}`,
      'POST',
      { command, args, timeout_ms: timeoutMs },
      { 'Idempotency-Key': idemKey },
      false,
      boundedWait + 5_000,
    );
  }

  tool('list_devices', 'List enrolled BlackBox Android devices, readiness, unready reasons, and capabilities.', {
    ready: z.boolean().optional(),
  }, ({ ready }) => requestBridge('/v1/devices' + (ready ? '?ready=true' : '')));

  tool('recover_device', 'Attempt to recover a quarantined offline/idle BlackBox device.', {
    device_id: id,
  }, ({ device_id }) => requestBridge(`/v1/devices/${device_id}/recover`, 'POST', {}));

  tool('open_lease', 'Open an exclusive test lease on a specific or auto-selected ready BlackBox device.', {
    device_id: id.optional(),
    run_id: id,
    ttl_s: ttl.default(120),
    abi: z.string().min(1).max(32).optional(),
    min_api: z.number().int().min(1).max(100).optional(),
    required_commands: z.array(id).max(64).optional(),
    wait_ms: z.number().int().min(0).max(30_000).default(0),
    auto_renew: z.boolean().default(true),
    max_duration_s: z.number().int().min(15).max(14_400).optional(),
  }, input => requestBridge('/v1/leases', 'POST', input, {}, false, (input.wait_ms ?? 0) + 10_000));

  tool('renew_lease', 'Renew a BlackBox test lease.', {
    lease_id: id, ttl_s: ttl.default(120),
  }, ({ lease_id, ttl_s }) => requestBridge(`/v1/leases/${lease_id}/renew`, 'POST', { ttl_s }));

  tool('close_lease', 'Close the lease and clean up its test guest.', {
    lease_id: id,
  }, ({ lease_id }) => requestBridge(`/v1/leases/${lease_id}`, 'DELETE'));

  tool('run_command', 'Queue a command for the test guest. Optionally wait synchronously via wait_ms.', {
    lease_id: id, command: id, args: z.record(z.string(), z.unknown()).default({}),
    timeout_ms: z.number().int().min(100).max(120_000).optional(),
    wait_ms: z.number().int().min(0).max(60_000).optional(),
    idempotency_key: id.optional(),
  }, ({ lease_id, idempotency_key, wait_ms, ...input }) =>
    requestBridge(
      `/v1/leases/${lease_id}/commands` + (wait_ms !== undefined ? `?wait_ms=${wait_ms}` : ''),
      'POST',
      input,
      { 'Idempotency-Key': idempotency_key ?? randomUUID() },
      false,
      (wait_ms ?? 0) + 15_000,
    ));

  tool('execute_command', 'Execute a bridge command and wait synchronously for its terminal result.', {
    lease_id: id, command: id, args: z.record(z.string(), z.unknown()).default({}),
    timeout_ms: z.number().int().min(100).max(120_000).default(30_000),
    wait_ms: z.number().int().min(100).max(60_000).default(30_000),
    idempotency_key: id.optional(),
  }, ({ lease_id, command, args, timeout_ms, wait_ms, idempotency_key }) =>
    execSync(lease_id, command, args, timeout_ms, wait_ms, idempotency_key ?? randomUUID()));

  tool('get_operation', 'Read the status or result of a queued command.', {
    operation_id: id, wait_ms: z.number().int().min(0).max(60_000).default(5000),
  }, ({ operation_id, wait_ms }) =>
    requestBridge(`/v1/operations/${operation_id}?wait_ms=${wait_ms}`, 'GET', undefined, {}, false, wait_ms + 5_000));

  tool('get_screenshot', 'Read a screenshot artifact returned by a successful screenshot command.', {
    artifact_id: id,
  }, ({ artifact_id }) => requestBridge(`/v1/artifacts/${artifact_id}`, 'GET', undefined, {}, true));

  tool('upload_small_apk', 'Upload a small test APK as base64. Use stage_apk or HTTP artifacts for larger APKs.', {
    run_id: id, apk_base64: z.string().max(Math.ceil(inlineApkLimit / 3) * 4),
  }, ({ run_id, apk_base64 }) => {
    const bytes = Buffer.from(apk_base64, 'base64');
    if (!bytes.length || bytes.length > inlineApkLimit || bytes.toString('base64') !== apk_base64) {
      throw new RequestError(400, 'invalid_apk_base64');
    }
    return requestBridge(`/v1/runs/${run_id}/artifacts`, 'POST', bytes, {
      'Content-Type': 'application/vnd.android.package-archive',
      'X-Content-SHA256': createHash('sha256').update(bytes).digest('hex'),
    });
  });

  tool('stage_apk', 'Stage a large APK from an allowlisted server path or HTTPS artifact URL.', {
    run_id: id,
    path: z.string().min(1).max(2048).optional(),
    url: z.string().min(1).max(2048).optional(),
    sha256: z.string().regex(/^[0-9a-f]{64}$/).optional(),
  }, ({ run_id, ...body }) =>
    requestBridge(`/v1/runs/${run_id}/artifacts/stage`, 'POST', body, {}, false, 60_000));

  tool('observe', 'Inspect current guest UI tree, optional screenshot (returned inline), logs, and notifications in one call.', {
    lease_id: id,
    include_screenshot: z.boolean().default(true),
    include_logs: z.boolean().default(false),
    include_notifications: z.boolean().default(false),
    max_width_px: z.number().int().min(64).max(1920).default(720),
    format: z.enum(['jpeg', 'webp']).default('jpeg'),
  }, async ({ lease_id, include_screenshot, include_logs, include_notifications, max_width_px, format }) => {
    const uiOp = await execSync(lease_id, 'get_ui_tree', {}, 15_000, 15_000);
    const summary = { ui_tree: uiOp };
    let imageBlock = null;
    if (include_screenshot && uiOp?.status === 'succeeded' && uiOp.result?.window_id) {
      const shotOp = await execSync(lease_id, 'screenshot', {
        window_id: uiOp.result.window_id, format, max_width_px,
      }, 15_000, 15_000);
      summary.screenshot = shotOp;
      if (shotOp?.status === 'succeeded' && shotOp.result?.artifact_id) {
        const img = await requestBridge(`/v1/artifacts/${shotOp.result.artifact_id}`, 'GET', undefined, {}, true);
        imageBlock = img?.content?.[0] ?? null;
      }
    }
    if (include_logs) {
      summary.logs = await execSync(lease_id, 'get_logs', { limit: 50 }, 10_000, 10_000);
    }
    if (include_notifications) {
      summary.notifications = await execSync(lease_id, 'get_notifications', {}, 10_000, 10_000);
    }
    const content = [{ type: 'text', text: JSON.stringify(summary) }];
    if (imageBlock) content.push(imageBlock);
    return { content };
  });

  tool('screenshot', 'Capture a screenshot of the active guest window and return it inline.', {
    lease_id: id,
    window_id: id.optional(),
    format: z.enum(['jpeg', 'webp']).default('jpeg'),
    max_width_px: z.number().int().min(64).max(1920).default(1080),
  }, async ({ lease_id, window_id, format, max_width_px }) => {
    const args = { format, max_width_px };
    if (window_id !== undefined) args.window_id = window_id;
    const op = await execSync(lease_id, 'screenshot', args, 15_000, 15_000);
    const content = [{ type: 'text', text: JSON.stringify(op) }];
    if (op?.status === 'succeeded' && op.result?.artifact_id) {
      const img = await requestBridge(`/v1/artifacts/${op.result.artifact_id}`, 'GET', undefined, {}, true);
      if (img?.content?.[0]) content.push(img.content[0]);
    }
    return { content };
  });

  tool('tap', 'Tap a UI element by selector, node_id, pixel coordinates, or normalized [0..1] coordinates.', {
    lease_id: id,
    window_id: id.optional(),
    revision: z.number().int().min(0).optional(),
    node_id: nodeId.optional(),
    selector: selectorSchema.optional(),
    x_px: z.number().int().min(0).max(16384).optional(),
    y_px: z.number().int().min(0).max(16384).optional(),
    x_norm: z.number().min(0).max(1).optional(),
    y_norm: z.number().min(0).max(1).optional(),
  }, ({ lease_id, ...args }) => execSync(lease_id, 'tap', args, 15_000, 15_000));

  tool('long_press', 'Long-press a UI element by selector, node_id, pixel coords, or normalized coords.', {
    lease_id: id,
    window_id: id.optional(),
    revision: z.number().int().min(0).optional(),
    node_id: nodeId.optional(),
    selector: selectorSchema.optional(),
    x_px: z.number().int().min(0).max(16384).optional(),
    y_px: z.number().int().min(0).max(16384).optional(),
    x_norm: z.number().min(0).max(1).optional(),
    y_norm: z.number().min(0).max(1).optional(),
    duration_ms: z.number().int().min(300).max(5000).default(700),
  }, ({ lease_id, ...args }) => execSync(lease_id, 'long_press', args, 15_000, 15_000));

  tool('set_text', 'Focus an input field (optional selector/node_id) and set or append text.', {
    lease_id: id,
    window_id: id.optional(),
    revision: z.number().int().min(0).optional(),
    node_id: nodeId.optional(),
    selector: selectorSchema.optional(),
    text: z.string().max(4096),
    replace: z.boolean().default(true),
  }, ({ lease_id, ...args }) => execSync(lease_id, 'set_text', args, 15_000, 15_000));

  tool('swipe', 'Swipe across the active window using pixel or normalized [0..1] coordinates.', {
    lease_id: id,
    window_id: id.optional(),
    revision: z.number().int().min(0).optional(),
    from_px: z.array(z.number().int().min(0).max(16384)).length(2).optional(),
    to_px: z.array(z.number().int().min(0).max(16384)).length(2).optional(),
    from_norm: z.array(z.number().min(0).max(1)).length(2).optional(),
    to_norm: z.array(z.number().min(0).max(1)).length(2).optional(),
    duration_ms: z.number().int().min(50).max(2000).default(300),
  }, ({ lease_id, ...args }) => execSync(lease_id, 'swipe', args, 15_000, 15_000));

  tool('scroll_to', 'Scroll until a UI element matching selector becomes visible.', {
    lease_id: id,
    window_id: id.optional(),
    selector: selectorSchema,
    direction: z.enum(['down', 'up', 'left', 'right']).default('down'),
    max_swipes: z.number().int().min(1).max(20).default(6),
    container_node_id: nodeId.optional(),
  }, ({ lease_id, ...args }) => execSync(lease_id, 'scroll_to', args, 30_000, 32_000));

  tool('wait_for', 'Wait on-device for a UI selector, text, activity, disappearance (gone), or UI idle.', {
    lease_id: id,
    selector: selectorSchema.optional(),
    text: z.string().max(512).optional(),
    text_contains: z.string().max(512).optional(),
    resource_id: z.string().max(256).optional(),
    description: z.string().max(512).optional(),
    activity_name: z.string().max(256).optional(),
    gone: z.boolean().optional(),
    idle_ms: z.number().int().min(100).max(10_000).optional(),
    timeout_ms: z.number().int().min(100).max(60_000).default(10_000),
    poll_ms: z.number().int().min(50).max(2000).default(200),
  }, ({ lease_id, ...args }) =>
    execSync(lease_id, 'wait_for', args, Math.min(120_000, args.timeout_ms + 2000), Math.min(60_000, args.timeout_ms + 2000)));

  tool('run_steps', 'Run a deterministic sequence of UI steps on the device in a single round trip.', {
    lease_id: id,
    steps: z.array(z.object({
      command: z.string().min(1).max(64),
      args: z.record(z.string(), z.unknown()).default({}),
    })).min(1).max(32),
    stop_on_error: z.boolean().default(true),
    capture_on_failure: z.boolean().default(true),
    timeout_ms: z.number().int().min(100).max(120_000).default(60_000),
  }, ({ lease_id, timeout_ms, ...args }) =>
    execSync(lease_id, 'run_steps', args, timeout_ms, Math.min(60_000, timeout_ms)));

  tool('export_recording', 'Export succeeded operations from a lease as a portable replayable JSON test spec.', {
    lease_id: id,
    include_reads: z.boolean().default(false),
  }, ({ lease_id, include_reads }) =>
    requestBridge(`/v1/leases/${lease_id}/recording` + (include_reads ? '?include_reads=true' : '')));

  tool('replay_recording', 'Replay a recorded step list against an active lease, capturing a failure bundle on error.', {
    lease_id: id,
    steps: z.array(z.object({
      command: z.string().min(1).max(64),
      args: z.record(z.string(), z.unknown()).default({}),
      timeout_ms: z.number().int().min(100).max(120_000).optional(),
    })).min(1).max(100),
    stop_on_error: z.boolean().default(true),
    step_timeout_ms: z.number().int().min(100).max(120_000).default(30_000),
  }, ({ lease_id, ...body }) =>
    requestBridge(`/v1/leases/${lease_id}/replay`, 'POST', body, {}, false, 120_000));

  res.on('close', () => { void server.close().catch(() => {}); });
  await server.connect(transport);
  await transport.handleRequest(req, res, body);
}
