import assert from 'node:assert/strict';
import test from 'node:test';
import { isMutation, validateCommand } from './protocol.mjs';

test('validates script and guest inspection commands', () => {
  const upsert = validateCommand({
    command: 'upsert_script',
    args: {
      id: 'hide-banner',
      name: 'Hide Banner',
      package_name: 'com.example.app',
      enabled: true,
      ui_rules: [{ selector: { resource_id_contains: 'ad' }, action: { type: 'hide' } }],
    },
  });
  assert.equal(upsert.command, 'upsert_script');
  assert.equal(isMutation('upsert_script'), true);

  validateCommand({ command: 'list_scripts', args: { package_name: 'com.example.app' } });
  assert.equal(isMutation('list_scripts'), false);

  validateCommand({ command: 'set_script_enabled', args: { id: 'hide-banner', enabled: false } });
  assert.equal(isMutation('set_script_enabled'), true);

  validateCommand({ command: 'inspect_guest_ui', args: { max_nodes: 200, include_invisible: false } });
  assert.equal(isMutation('inspect_guest_ui'), false);

  validateCommand({ command: 'inspect_guest_classes', args: { query: 'MainActivity', limit: 50 } });
  assert.equal(isMutation('inspect_guest_classes'), false);

  validateCommand({ command: 'inspect_guest_libs', args: { library: 'libapp.so', symbol_filter: 'check' } });
  assert.equal(isMutation('inspect_guest_libs'), false);

  validateCommand({ command: 'inspect_guest_prefs', args: { prefs_name: 'app_prefs' } });
  assert.equal(isMutation('inspect_guest_prefs'), false);

  validateCommand({ command: 'upsert_script', args: { id: 'js-mod', script_js: 'ssl.unpin();' } });
  validateCommand({ command: 'inspect_guest_instances', args: { class_name: 'com.example.App', max_instances: 10 } });
  assert.equal(isMutation('inspect_guest_instances'), false);

  validateCommand({ command: 'invoke_guest_method', args: { class_name: 'com.example.Cfg', method_name: 'reset' } });
  assert.equal(isMutation('invoke_guest_method'), true);

  validateCommand({ command: 'inspect_guest_databases', args: { db_name: 'main.db', sql: 'SELECT * FROM cfg' } });
  assert.equal(isMutation('inspect_guest_databases'), false);

  validateCommand({ command: 'memory_maps', args: { filter: 'libapp' } });
  validateCommand({ command: 'memory_scan', args: { query: 'E0 03 ?? 2A', mode: 'aob', limit: 50 } });
  validateCommand({ command: 'memory_read_bytes', args: { address: '0x70001000', size: 64 } });
  assert.equal(isMutation('memory_scan'), false);

  validateCommand({ command: 'memory_write_bytes', args: { address: '0x70001000', hex: '1F2003D5', code_patch: true } });
  assert.equal(isMutation('memory_write_bytes'), true);

  validateCommand({ command: 'native_patch', args: { id: 'p1', library: 'libapp.so', offset: 4096, hex: '1F2003D5' } });
  validateCommand({ command: 'trace_start', args: { library: 'libapp.so', symbol_filter: 'check', ssl_tap: true } });
  validateCommand({ command: 'trace_read', args: { limit: 100 } });
  validateCommand({ command: 'trace_stop', args: {} });
  validateCommand({ command: 'get_native_trace', args: { limit: 50, clear: false } });
  validateCommand({ command: 'get_ssl_logs', args: { limit: 50, clear: true } });
  validateCommand({ command: 'eval_script', args: { script_js: 'memory.maps("libapp")' } });
  validateCommand({ command: 'memory_pointer_chain', args: { library: 'libapp.so', offsets: ['0x1000', '0x18'], size: 8 } });
  assert.equal(isMutation('memory_pointer_chain'), false);
  validateCommand({
    command: 'memory_freeze',
    args: { action: 'set', id: 'gold', library: 'libapp.so', offsets: ['0x1000', '0x18'], value_type: 'i32', value: 9999 },
  });
  assert.equal(isMutation('memory_freeze'), true);
});

test('rejects invalid script commands', () => {
  assert.throws(() => validateCommand({ command: 'upsert_script', args: { id: '../bad' } }));
  assert.throws(() => validateCommand({ command: 'set_script_enabled', args: { id: 'ok', enabled: 'yes' } }));
  assert.throws(() => validateCommand({ command: 'inspect_guest_ui', args: { max_nodes: 9999 } }));
});
