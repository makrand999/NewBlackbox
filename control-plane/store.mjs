import { DatabaseSync } from 'node:sqlite';
import { randomUUID } from 'node:crypto';
import { mkdirSync } from 'node:fs';
import { join } from 'node:path';

export class Store {
  constructor(directory) {
    mkdirSync(directory, { recursive: true, mode: 0o700 });
    this.artifacts = join(directory, 'artifacts');
    mkdirSync(this.artifacts, { recursive: true, mode: 0o700 });
    this.db = new DatabaseSync(join(directory, 'bridge.sqlite'));
    this.db.exec(`
      PRAGMA journal_mode = WAL;
      PRAGMA foreign_keys = ON;
      CREATE TABLE IF NOT EXISTS devices (
        id TEXT PRIMARY KEY, lease_generation INTEGER NOT NULL DEFAULT 0,
        connection_epoch INTEGER NOT NULL DEFAULT 0
      );
      CREATE TABLE IF NOT EXISTS device_enrollments (
        id TEXT PRIMARY KEY, public_key TEXT NOT NULL, created_at INTEGER NOT NULL,
        FOREIGN KEY(id) REFERENCES devices(id) ON DELETE CASCADE
      );
      CREATE TABLE IF NOT EXISTS leases (
        id TEXT PRIMARY KEY, device_id TEXT NOT NULL, run_id TEXT NOT NULL,
        principal TEXT NOT NULL, generation INTEGER NOT NULL, expires_at INTEGER NOT NULL,
        status TEXT NOT NULL, FOREIGN KEY(device_id) REFERENCES devices(id)
      );
      CREATE UNIQUE INDEX IF NOT EXISTS active_device_lease ON leases(device_id)
        WHERE status IN ('opening', 'active', 'closing');
      CREATE TABLE IF NOT EXISTS operations (
        id TEXT PRIMARY KEY, lease_id TEXT NOT NULL, idem_key TEXT NOT NULL,
        request TEXT NOT NULL, status TEXT NOT NULL, result TEXT, created_at INTEGER NOT NULL,
        UNIQUE(lease_id, idem_key), FOREIGN KEY(lease_id) REFERENCES leases(id)
      );
      CREATE TABLE IF NOT EXISTS events (
        id INTEGER PRIMARY KEY, lease_id TEXT NOT NULL, type TEXT NOT NULL,
        payload TEXT NOT NULL, created_at INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS artifacts (
        id TEXT PRIMARY KEY, principal TEXT NOT NULL, run_id TEXT NOT NULL, kind TEXT NOT NULL,
        size INTEGER NOT NULL, sha256 TEXT NOT NULL, content_type TEXT NOT NULL,
        expires_at INTEGER NOT NULL
      );
      UPDATE leases SET status = 'closing' WHERE status = 'opening';
      UPDATE operations SET status = 'unknown',
        result = '{"reason":"outcome_unknown","retryable":false}' WHERE status = 'running';
      UPDATE operations SET status = 'failed',
        result = '{"reason":"device_not_ready","retryable":true}' WHERE status = 'queued';
    `);
    const columns = new Set(this.all('PRAGMA table_info(leases)').map(column => column.name));
    if (!columns.has('auto_renew')) {
      this.db.exec('ALTER TABLE leases ADD COLUMN auto_renew INTEGER NOT NULL DEFAULT 0');
    }
    if (!columns.has('ttl_s')) {
      this.db.exec('ALTER TABLE leases ADD COLUMN ttl_s INTEGER NOT NULL DEFAULT 120');
    }
    if (!columns.has('max_expires_at')) {
      this.db.exec('ALTER TABLE leases ADD COLUMN max_expires_at INTEGER NOT NULL DEFAULT 0');
    }
  }

  get(sql, ...values) { return this.db.prepare(sql).get(...values); }
  all(sql, ...values) { return this.db.prepare(sql).all(...values); }
  run(sql, ...values) { return this.db.prepare(sql).run(...values); }

  transaction(action) {
    this.db.exec('BEGIN IMMEDIATE');
    try {
      const result = action();
      this.db.exec('COMMIT');
      return result;
    } catch (error) {
      this.db.exec('ROLLBACK');
      throw error;
    }
  }

  openLease(deviceId, principal, runId, expiresAt, ttlS = 120, autoRenew = false, maxExpiresAt = expiresAt) {
    return this.transaction(() => {
      const id = randomUUID();
      const { lease_generation: generation } = this.get(
        'UPDATE devices SET lease_generation = lease_generation + 1 WHERE id = ? RETURNING lease_generation',
        deviceId);
      this.run('INSERT INTO leases (id, device_id, run_id, principal, generation, expires_at, status, auto_renew, ttl_s, max_expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)',
        id, deviceId, runId, principal, generation, expiresAt, 'opening', autoRenew ? 1 : 0, ttlS, maxExpiresAt);
      return this.get('SELECT * FROM leases WHERE id = ?', id);
    });
  }

  activeLease(deviceId) {
    return this.get("SELECT * FROM leases WHERE device_id = ? AND status IN ('opening','active','closing')",
      deviceId);
  }

  close() {
    this.db.close();
  }
}
