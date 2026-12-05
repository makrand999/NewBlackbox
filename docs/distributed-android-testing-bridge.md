# Distributed Android Testing Bridge

A physical Android device runs agent-selected test APKs in NewBlackbox. Its integrated Test Bridge service keeps an outbound connection to the VPS, and the testing agent calls an HTTP API on the VPS. One BlackBox APK contains guest execution, device enrollment, and transport. Remote testing requires Android 10 or later and runs without root.

## Architecture

```text
 VPS                                                   Android test user
 ┌─────────────────┐                                   ┌───────────────────────────┐
 │ Testing agent   │                                   │ BlackBox main process      │
 └────────┬────────┘                                   │ enrollment and transport   │
          │ HTTPS                                      │ foreground service         │
 ┌────────▼──────────────┐                             └────┬────┬─────────────────┘
 │ Node control plane      │◄── outbound WSS and HTTPS ────────┘    │
 │ agent API, registry,  │                                       │
 │ leases, command state │                              app-private Binder
 └────────┬──────────────┘
          │                                                     │
 ┌────────▼──────────────┐                             ┌─────────▼─────────────────┐
 │ SQLite metadata and   │                             │ NewBlackbox Bcore :black  │
 │ private artifact disk │                             │ broker and guest lifecycle│
 └───────────────────────┘                             └─────────┬─────────────────┘
                                                                  │ Binder
                                                        ┌─────────▼─────────────────┐
                                                        │ NewBlackbox guest :pN     │
                                                        │ APK, activity UI, hooks   │
                                                        └───────────────────────────┘
```

NewBlackbox installs in a dedicated Android OS user with test-only accounts and data. A dedicated physical test device is the fallback on devices without secondary-user support. Bcore’s virtual users divide guest state for test runs. Guest processes share the NewBlackbox Android UID, so those users provide application-level separation and share the host app’s OS permissions. Arming the runner lets the authenticated agent choose a signed APK for the test lease. The shared UID makes this architecture suitable for trusted test builds. Keep personal apps, accounts, and files out of the Android environment running the lab.

The transport service runs in BlackBox’s main process and binds to an app-private broker in Bcore’s `:black` process. The per-device private key lives in Android Keystore under the BlackBox UID. Guest processes share that UID and may be able to use app-scoped resources, including the device signing identity. Enroll a dedicated test device or user and use APKs you trust. Binder exchanges controls and read-only descriptors or pipes for artifacts. The VPS issues short-lived artifact grants to the transport service.

### Runtime and recovery

- The operator starts the transport foreground service from a visible activity. It posts an ongoing notification with a stop action and publishes the runner’s readiness. Start with Android 10+ on ARM64 and validate foreground service type and background-start behavior on Android 12–15. The current NewBlackbox manifest and target SDK are starting points for that validation. Reconnecting uses Android network callbacks and jittered backoff from 1 to 60 seconds. Use bounded wake locks for active operations and uploads. Treat battery optimization exemptions as operator-managed settings on dedicated devices.
- Android distinguishes an active foreground service from permission to start an activity. The operator opens a visible BlackBox runner to arm a UI session. Launch can proceed while that runner is visible or an existing valid guest task is foregrounded. When the phone locks, the Android user changes, or the runner loses the foreground, report `device_not_ready` or `no_active_window` as appropriate. Surface a notification that returns the operator to the runner. Force-stop requires operator restart.
- The control plane grants one lease per physical device. The broker serializes mutations. A lease can attach to apps already installed in normal BlackBox virtual profiles or install a temporary APK into a reserved virtual user. On expiry or local stop, it invalidates in-flight UI actions. It detaches from existing profiles and cleans up temporary lease-owned profiles. If cleanup is uncertain, quarantine the virtual user and refuse another session until reconciliation.
- A guest Binder death invalidates the window and pending operations. Distinguish expected stops and resets from unexpected deaths. Emit `guest.exited` with the available crash information and keep the transport and broker alive. A main-thread watchdog reports a hung guest separately. Stop only that guest after a bounded grace period when recovery is enabled. On a broker restart the transport reconnects to Binder, reconciles the active lease and guest generation, and publishes readiness after cleanup.

## NewBlackbox integration

Paths below refer to existing code unless labeled proposed.

| Responsibility | Existing integration point and proposed change |
| --- | --- |
| Local controls and transport | Add a runner screen in `app` and an integrated foreground transport service. Keep runner start/stop and readiness scoped to the main process using the host bootstrapping in [App.kt](../app/src/main/java/top/niunaijun/blackboxa/app/App.kt) and [AppManager.kt](../app/src/main/java/top/niunaijun/blackboxa/app/AppManager.kt). |
| Install and launch | Add a lab lifecycle controller in `:black`. Reuse `installPackageAsUser(File, userId)`, the virtual launch-intent resolver, `startActivity`, and `stopPackage`. The broker launches without requesting broad storage access. Require a staged, validated single APK and preallocated bridge user. Treat launch as ready only after the matching guest activity reports a stable resumed window. Existing package storage is keyed by package name, so decline package collisions with unrelated virtual users and serialize all writes to a package used by the bridge. [BlackBoxCore](../Bcore/src/main/java/top/niunaijun/blackbox/BlackBoxCore.java) · [BPackageManagerService](../Bcore/src/main/java/top/niunaijun/blackbox/core/system/pm/BPackageManagerService.java) · [BEnvironment](../Bcore/src/main/java/top/niunaijun/blackbox/core/env/BEnvironment.java) |
| Reset | Stop all processes for the bridge user and wait for process death. Replace the user with a new reserved virtual user, reinstall the pinned APK, and verify clean credential-encrypted, device-encrypted, and virtual external storage. Audit virtual jobs, accounts, permissions, and other user-keyed state before reusing IDs. The current `clearPackage` has a void return and cannot attest to a complete reset. Keep previous user IDs quarantined until deletion is verified. [BUserManagerService](../Bcore/src/main/java/top/niunaijun/blackbox/core/system/user/BUserManagerService.java) · [BPackageInstallerService](../Bcore/src/main/java/top/niunaijun/blackbox/core/system/pm/BPackageInstallerService.java) · [BEnvironment](../Bcore/src/main/java/top/niunaijun/blackbox/core/env/BEnvironment.java) |
| Guest Binder and UI ownership | In `BActivityThread`, register a proposed `IGuestTestUi` Binder for bridge-owned processes during app bind. Reuse instrumentation lifecycle callbacks to track the resumed activity with a weak reference. Match package, virtual user, PID, and process generation against the broker’s `ProcessRecord`. Clear focus on pause and view ownership on destruction. Run view access on the guest main thread. [BActivityThread](../Bcore/src/main/java/top/niunaijun/blackbox/app/BActivityThread.java) · [BaseInstrumentationDelegate](../Bcore/src/main/java/top/niunaijun/blackbox/fake/delegate/BaseInstrumentationDelegate.java) · [IBActivityThread](../Bcore/src/main/aidl/top/niunaijun/blackbox/core/IBActivityThread.aidl) |
| Guest process exit and logs | Extend the existing Binder death handling to emit an exit event after process bookkeeping. Add a bounded structured buffer for bridge-tagged guest diagnostics and optional test-app logs. Attach package, virtual user, process generation and sequence at collection. Capture Java exception summaries where available and distinguish requested stops, hangs and abrupt exits. Android can restrict native tombstone and log access, so advertise that capability only where it is verified. Keep the stream scoped to the run. [BProcessManagerService](../Bcore/src/main/java/top/niunaijun/blackbox/core/system/BProcessManagerService.java) · [ProcessRecord](../Bcore/src/main/java/top/niunaijun/blackbox/core/system/ProcessRecord.java) · [CrashHandler](../Bcore/src/main/java/top/niunaijun/blackbox/core/CrashHandler.java) |
| Plugins | Add a registry of built-in plugins with typed config and a scope of virtual user, package, and process generation. Apply config before guest application initialization. Built-in examples are mock location and fixture stubs for approved test endpoints. Pass the session config into the guest at bind and use existing location plumbing or narrowly scoped Java/native adapters as appropriate. Recycle the process between configurations for hooks installed for process lifetime. [HookManager](../Bcore/src/main/java/top/niunaijun/blackbox/fake/hook/HookManager.java) · [BLocationManager](../Bcore/src/main/java/top/niunaijun/blackbox/fake/frameworks/BLocationManager.java) · [NativeCore](../Bcore/src/main/java/top/niunaijun/blackbox/core/NativeCore.java) |

### UI and input

Read semantics from the resumed guest activity’s root, using Android accessibility node providers where exposed for virtual descendants. Include node ID, parent ID, class or role, resource ID, text, content description, enabled and focused states, supported actions, and window-local pixel bounds `[left, top, right, bottom]`. Mask password text. Give each snapshot a `window_id` and monotonic `revision`. Keep stable node IDs within a window where the view or provider exposes stable identity, and require a current revision for input. Return metadata with a capped full tree first. Add deltas when the client supplies a retained revision and stable node IDs are available. Fall back to a bounded full tree after cache eviction or navigation. Advertise limited support for Compose, WebView, canvas, and `SurfaceView` where the app exposes incomplete semantics.

Dispatch taps, swipes, and supported keys to the matched activity window on its UI thread. Prefer semantic actions on current node IDs. Type through the focused guest’s input connection or a supported editable view. Validate bounds, focus, window ID, and revision immediately before dispatch. Return `stale_window` or `stale_revision` on mismatch so the agent can refresh. Only the resumed guest window for the active lease is eligible for input.

Capture that window with `PixelCopy` where supported. Use an ordinary view drawing fallback for compatible windows and advertise capture limitations. Respect secure windows and keep NewBlackbox’s existing secure-window override off in the enrolled build. Encode JPEG or WebP off the UI thread, constrain output dimensions and response size, and release bitmap buffers after upload. Capture uses no whole-device screen recording.

## Device protocol

Use JSON-RPC 2.0 over authenticated WSS for controls. Stream artifacts over HTTPS to avoid base64 and keep screenshots and APK transfers from blocking control traffic. Negotiate subprotocol `newblackbox.test.v1`. The transport service connects to `GET /v1/device-stream` and authenticates with a short-lived device token obtained by signing a challenge with its enrolled Keystore key. A managed deployment may use mTLS instead. TLS stays enabled over WireGuard or Tailscale. The agent and device have distinct credentials and endpoints.

Provision the device ID and public key with an operator-approved enrollment. The transport service posts `device_id` to `POST /v1/device-auth/challenge` and receives a single-use `challenge_id` and `nonce`. It posts `device_id`, `challenge_id`, and the signature over the issued challenge to `POST /v1/device-auth/token`, which returns an `access_token` and `expires_in_s`. It presents the token as a bearer credential in the WebSocket upgrade. The server binds authorization to the enrolled device ID and disconnects revoked devices.

The transport service sends `device.hello` with `boot_id`, BlackBox and Android versions, ABI list, display geometry, available operations, and last terminal operation per active lease. The server returns `connection_epoch`, heartbeat interval, and current lease state. Send `device.heartbeat` notifications every 15 seconds while connected, with readiness, lease ID and generation, and last completed operation. Mark offline on disconnect or after 45 seconds without a heartbeat. An unexpired lease may resume after reconnect. A newer connection fences older sockets immediately. `lease.open`, `lease.renew`, and `lease.close` are acknowledged server requests carrying the lease ID, fencing generation, and, where applicable, a bounded TTL. The device measures remaining lease time with a monotonic clock. A stale connection, expired lease, or mismatched generation invalidates commands.

Every `device.execute` request has an RPC `id` and `params` containing `operation_id`, `lease_id`, `lease_generation`, `connection_epoch`, `timeout_ms`, a command, and its typed arguments. The device starts a monotonic deadline upon receipt, bounded by the lease. Acknowledged terminal responses use normal JSON-RPC results and errors. Completion can be returned on a resumed connection by issuing a new RPC ID with the same operation ID, subject to lease validity.

```json
{"jsonrpc":"2.0","id":"rpc-91","method":"device.execute","params":{"operation_id":"op-81","lease_id":"lease-32","lease_generation":4,"connection_epoch":12,"timeout_ms":1500,"command":"tap","args":{"window_id":"win-7","revision":18,"x_px":180,"y_px":410}}}
{"jsonrpc":"2.0","id":"rpc-91","result":{"operation_id":"op-81","status":"succeeded","value":{"dispatched":true}}}
```

Journal mutating operations by lease generation and operation ID before execution. Store their command hash and terminal result in a bounded replay cache with durable storage for active leases. A repeated operation ID with different arguments yields `operation_conflict`. After crash or timeout, an action that may have been delivered becomes `outcome_unknown`. The agent reads the current UI or lifecycle state before submitting a new mutation. Input delivery acknowledgment and app reaction are separate outcomes. Reconcile interrupted install, stop and reset against actual state. For an expired lease, reject retransmission and retain its operation status on the VPS until retention expiry.

- Use stable error data with `reason` and `retryable`. JSON-RPC protocol errors use standard codes. Application codes use `-32001` for `lease_lost`, `-32002` for `device_not_ready` or `no_active_window`, `-32003` for `stale_window` or `stale_revision`, `-32004` for `guest_exited` or `guest_hung`, `-32005` for `unsupported`, `-32006` for `deadline_exceeded` or `outcome_unknown`, `-32007` for `artifact_rejected`, `-32008` for `operation_conflict`, `-32009` for `reset_incomplete`, `-32015` for `element_not_found`, `-32016` for `snapshot_not_found`, and `-32017` for `step_failed`. Device events use JSON-RPC notifications with lease ID, generation, monotonic event sequence, and the relevant guest process generation. Surface a sequence gap when events fall out of the replay buffer.

### Command arguments and results

IDs are opaque strings and integers below are nonnegative unless otherwise stated. All fields shown are required unless explicitly optional. Coordinates are in pixels relative to the captured guest window.

| Command | Arguments | Result |
| --- | --- | --- |
| `list_installed_apps` | Optional `user_id` and `offset` | Up to 100 apps from existing BlackBox profiles and a nullable `next_offset` |
| `attach_app` | `user_id`, `package_name` | Selected app, guest generation, and `window_id` if the app is in the foreground |
| `install_apk` | `artifact_id` | `package_name`, `version_code`, `sha256` |
| `launch` | `{}` | `guest_generation`, `window_id` |
| `stop` | `{}` | `stopped` |
| `get_ui_tree` | Optional `since_revision` with `window_id` | `window_id`, `revision`, `width_px`, `height_px`, `mode` (full or delta), `nodes`, `truncated`. For a delta include `base_revision` and `removed_node_ids`. |
| `tap` | `window_id`, `revision`, and node ID or `x_px`, `y_px` | `dispatched` |
| `swipe` | `window_id`, `revision`, `from_px`, `to_px` arrays of two integers, `duration_ms` | `dispatched` |
| `type` | `window_id`, `revision`, `text` | `dispatched` |
| `key` | `window_id`, `revision`, `key` from the guest key allowlist | `dispatched` |
| `screenshot` | `window_id`. Optional `format` and `max_width_px`. | `artifact_id`, `window_id`, `width_px`, `height_px`, `content_type`, `sha256` |
| `get_logs` | Optional `after_cursor` and `limit` | Lifecycle and crash entries, pagination, and recent guest warnings when Android makes them available |
| `inspect_guest` | `{}` | Selected package, launch activity, guest processes and window status, recorded APK splits, native ABIs, and virtual storage summaries |
| `sample_guest_threads` | Optional `process_name` reported by `inspect_guest` | Java stack samples and thread state for the selected guest process, including its main thread |
| `get_guest_launch_trace` | `{}` | Broker launch events and startup milestones in live guest processes, with monotonic device timestamps |
| `list_guest_files` | `scope`, optional relative `path` and `offset` | Guest directory entries, sizes, and pagination |
| `read_guest_file` | `scope`, relative `path`, optional byte `offset` and `length` | Up to 32 KiB of base64 bytes and an end-of-file flag |
| `reset_state` | `mode` of `fresh` or `snapshot`. Snapshot mode requires `snapshot_id`. | `guest_generation`, `baseline_sha256` |
| `create_snapshot` | `{}` | `snapshot_id`, `sha256` |
| `configure_plugins` | `mock_location` with numeric `latitude` and `longitude`, or `{}` to clear settings | `configured` |

Cap control payloads at 256 KiB, starting with up to 1,500 tree nodes subject to serialized size. Return bounded log pages and a cursor. Begin with one in-flight guest command per device, a short bounded server queue, and heartbeat handling independent of guest calls. Enforce command-specific limits for type length, gesture duration, screenshot dimensions, and log volume. Track control round-trip, guest execution, UI main-thread time, encoding, and upload separately. Initial lab targets on Wi-Fi with a nearby VPS are p95 under 250 ms for a small tree and under 500 ms for a 720p screenshot. Record actual distributions before treating those budgets as service guarantees.

### Artifact flow

The agent uploads a single APK along with its digest. The server assigns an immutable artifact ID. It validates size and SHA-256 and records the owner and run. The device reads the package name and version from the signed APK. The transport service obtains a short-lived, method-bound grant for that lease, streams into a temporary file, and validates size and digest before passing a read-only descriptor to the broker. The device verifies the artifact digest and validates that Android can parse its signing information before Bcore installation. MVP supports a monolithic APK with a supported ABI.

For screenshots, larger UI dumps, and crash bundles, the transport service uploads to a grant bound to the operation, lease, content type and maximum size. The VPS stores artifacts under server-generated names on a private volume, commits them atomically after length and digest checks, and reports artifact IDs through the API. Use size limits and TTLs per class. A new lease cannot read a previous lease’s artifacts without explicit access to that test run. The Nginx `/apks/` release directory is for publishing BlackBox builds and the VPS test artifact store uses separate authenticated endpoints.

The transport service calls `POST /v1/device-artifact-grants` with its device credential, lease ID, generation, operation ID, and direction. A download grant also includes the artifact ID. An upload grant includes content type, byte length, and SHA-256. Return the grant credential and a same-origin `GET /v1/device-artifacts/{artifact_id}` or `PUT /v1/device-artifacts/{artifact_id}` URL. A successful upload returns `201` with the accepted artifact ID and digest. Range reads for resumable APK downloads must remain bound to the immutable digest. Repeating a completed upload with the same grant and digest returns the original result.

## Testing agent HTTP API

Run one Node.js service on the VPS with device registry and operation metadata in SQLite WAL mode on a local persistent disk. Allocate leases with a transaction and a unique active lease per device. Persist fencing generations across restarts. Store principal, run ID and lease ID on each operation. Return an opaque operation ID and expose explicit operation state so the agent can recover across HTTP timeouts. On service restart, reconnect and reconcile before issuing commands to a device.

| Route | Request | Response |
| --- | --- | --- |
| `GET /v1/devices` | Optional `ready=true` | `200` with device ID, `active_lease_id`, `active_run_id`, `last_seen_ms`, `boot_id`, versions, ABI, display, supported commands and readiness. |
| `GET /v1/leases` | Agent bearer token | `200` with active leases owned by the authenticated agent token. |
| `POST /v1/leases` | `device_id`, `run_id`, and `ttl_s` | `201` with `lease_id`, `lease_generation` and `expires_at` after the device acknowledges the lease. `409` with device readiness details if busy or unavailable. |
| `POST /v1/leases/{lease_id}/renew` | `ttl_s` | `200` with the acknowledged `expires_at`. |
| `DELETE /v1/leases/{lease_id}` | No body | `202` while cleanup is pending and `204` once released. |
| `POST /v1/leases/{lease_id}/commands` | `Idempotency-Key` header and JSON body with command, args and optional timeout | `202` with operation ID and status URL. Same key and arguments return the original operation. `409` on mismatched arguments or expired lease. |
| `GET /v1/operations/{operation_id}` | Optional `wait_ms`, bounded by the server | `200` with queued, running, succeeded, failed, or unknown status and a result or typed error when terminal. Reads stay available to the authorized run owner after lease expiration until retention expiry. |
| `GET /v1/leases/{lease_id}/events` | Optional SSE `Last-Event-ID` | Ordered guest lifecycle, readiness, and operation events with a replay gap event where necessary. |
| `POST /v1/runs/{run_id}/artifacts` | Stream APK with declared SHA-256, content length and type | `201` with artifact ID. Reject oversized, nonmatching or unauthorized input. |
| `GET /v1/artifacts/{artifact_id}` | Run-scoped authorization | Stream the artifact with content type, length, and digest. |

## Implementation phases

1. **Tunnel and guest lifecycle.** Create a lab build with integrated transport. Implement device enrollment, WSS, heartbeats, registry, leases and APK staging. Add the Binder broker with install, launch, stop, fresh reset, and exit events. Verify with an approved fixture on one non-rooted phone. Two competing agents should receive one lease. Kill the guest, cut network during install, and restart the VPS. Confirm that the transport survives guest exit, duplicate installs reconcile, and abandoned users never become available before cleanup. Smoke-test across Android 12–15 with the runner visible, device locked, and service resumed by the operator.
2. **UI, input and screenshots.** Add guest activity tracking, tree snapshots, window-scoped input, and JPEG/WebP capture. Validate against fixtures with editable fields, scrolling, screen rotation, Compose or WebView content, and a secure window. Exercise stale revisions, foreground loss, a responsive app crash, and an unresponsive main thread. Record p50 and p95 timings in a repeatable 100-iteration test and verify that APK transfer leaves heartbeats and control traffic responsive.
3. **State snapshots and plugins.** Quiesce the guest and snapshot only verified bridge-owned virtual state using an integrity-checked manifest bound to the APK hash and snapshot version. Restore into a fresh virtual user, rewrite or regenerate user-keyed state through Bcore APIs, and expose the restored user only after validation. Fall back to fresh reset if a snapshot is incompatible. Add capability-gated typed plugins, starting with mock location and test fixture stubs. Measure reset times and verify that repeated runs return the same fixture state and that plugin effects end with the session.

Before lab rollout, verify the Android profile boundary on a real phone, validate manifest and foreground service behavior against the deployment target SDK, and measure APK and UI behavior on representative targets. The shared Bcore UID and platform-specific UI capture are the main constraints to resolve before expanding beyond the trusted lab.

## Run the bridge

Use Node.js 24 or later on the VPS. Install the control plane dependencies and run its simulated-device integration test.

```sh
cd control-plane
npm ci
npm test
```

### VPS and MCP

Create a private configuration file outside the checkout with a random device enrollment password and a separate random MCP agent token. Store the SHA-256 digest of the enrollment password in `enrollment_password_sha256` and the agent token under `agent_tokens`. The control plane binds to loopback behind Nginx. Use the packaged systemd unit and Nginx location as deployment examples. [Systemd unit](../control-plane/deploy/newblackbox-bridge.service) · [Nginx location](../control-plane/deploy/nginx-blackbox-bridge.conf)

```json
{
  "host": "127.0.0.1",
  "port": 8787,
  "data_dir": "/var/lib/newblackbox-bridge",
  "enrollment_password_sha256": "<sha256 of a randomly generated enrollment password>",
  "agent_tokens": {
    "qa-runner": "<separate randomly generated agent token>"
  }
}
```

Use `NEWBLACKBOX_BRIDGE_CONFIG=/path/to/private.json npm start` from `control-plane/` for a foreground run. The deployed Android base URL is `https://mitasia.in/blackbox/`. The deployed MCP URL is `https://mitasia.in/blackbox/mcp` and uses Streamable HTTP with an `Authorization: Bearer <agent token>` header.

MCP clients can list devices, manage leases, queue bridge commands, poll operation results, retrieve screenshots, and upload APKs of up to 64 KiB inline. Use the authenticated HTTP artifact endpoint for larger APKs.

### Android enrollment

Install the single BlackBox APK. In **BlackBox → Settings → Android test runner → Configure VPS connection**, enter the VPS base URL and the device enrollment password. Tap **Connect**. BlackBox registers its Android Keystore public key and saves the returned device ID. Subsequent connections use signed challenges, and the password can be left blank for the saved VPS.

Return to the test runner and tap **Arm runner** if it is disarmed. On dedicated lab devices, use **Lab settings** to enable **Keep screen awake**, enable **Auto-arm on startup and reboot**, and grant the overlay permission under **Background launch** (`SYSTEM_ALERT_WINDOW`). These settings let the device launch and re-launch guest APKs unattended across guest exits, updates, and reboots.

For off-screen UI runs, enable **Lab settings → Run new test sessions on a private display** before opening a lease. Arm the runner and grant **Background launch** for launches while the phone is asleep. Install the APK into the lease’s fresh test user. Headless sessions use a private 720 × 1280 display at 240 dpi and verify the guest window’s display ID before reporting a successful launch, including when `wait_for_window` is false. Changing the switch takes effect on the next lease. Closing or expiring the lease releases its display and CPU wake lock.

This mode requires Android secondary-display activity support. Android or device power policy can deny the launch or suspend rendering while locked. Attaching an existing virtual user requires a foreground session. Guest requests that would open an external host activity are unsupported in headless mode. Headless mode enables screen-off guest UI operations; commands that inspect host apps, files, or memory retain their existing unlock requirements.

### Autonomous testing capabilities

- **Multi-window & accessibility UI engine:** `get_ui_tree` inspects the focused guest window via `WindowInspector.getGlobalWindowViews()` (supporting `AlertDialog`, `BottomSheetDialog`, and `PopupWindow`), traverses `AccessibilityNodeProvider` virtual trees (Jetpack Compose, WebView, Flutter), prunes non-semantic layout wrappers by default (up to 1,000 nodes), and supports `tap`, `long_press`, `swipe`, `set_text`, `scroll_to`, `wait_for`, and `run_steps` with optional `window_id`/`revision`, semantic `selector` objects, or normalized `[0..1]` coordinates. Screenshots report `window_width_px`, `window_height_px`, and `scale`.
- **App provisioning & state setup:** `install_apk` accepts `split_artifact_ids` and `replace: true` for in-lease upgrades. `list_host_apps` and `clone_host_app` clone host-installed packages into test users. `launch` accepts optional `component`, `action`, `data_uri`, `mime_type`, `categories`, `extras`, `clear_task`, and `wait_for_window`; `send_broadcast` dispatches scoped broadcasts to guest receivers. `list_guest_files`, `read_guest_file`, `write_guest_file`, and `delete_guest_file` cover `obb`, `external_files`, `files`, `shared_prefs`, and `databases` scopes. `create_snapshot` supports cross-lease `persistent` named snapshots (`list_snapshots`, `delete_snapshot`, and `reset_state` by `snapshot_id` or `snapshot_name`).
- **In-process plugins & failure diagnostics:** `configure_plugins` supports `mock_location`, `permissions` (`auto_grant`, `auto_deny`, `custom`), `network` (`capture`, `offline`, and HTTP `rules` via `URLStreamHandlerFactory` + `IConnectivityManagerProxy`), and `biometric` (`succeed`, `fail`, `cancel`, `none`). `BridgeLogCollector` streams per-PID logs into a crash-surviving ring buffer (`get_logs` with `min_level` and `tag_filter`), `get_failure_bundle` captures crash/ANR/exit/UI diagnostics on `guest.exited` or `guest_hung`, `get_notifications` reads virtual guest notifications, and `get_network_logs` retrieves captured/stubbed HTTP calls.
- **Control plane, pool scheduling & typed MCP tools:** `GET /v1/devices` reports `unready_reasons`, `quarantined`, `can_launch_background`, `runner_visible`, `active_lease_id`, `active_run_id`, `last_seen_ms`, and `boot_id`; `POST /v1/devices/{device_id}/recover` (MCP `recover_device`) triggers recovery. `POST /v1/leases` supports device pool auto-selection (`abi`, `min_api`, `required_commands`, `wait_ms`) and rolling `auto_renew` (`max_duration_s`). `POST /v1/leases/{lease_id}/commands?wait_ms=...` and `execute_command` return synchronous results (with automatic `failure_bundle` enrichment on `guest_exited` / `guest_hung` in MCP). `POST /v1/runs/{run_id}/artifacts/stage` (MCP `stage_apk`) stages large APKs from allowlisted `allowed_stage_dirs` or `allowed_stage_urls`, and `upload_dex_artifact` / `dex_artifact_id` stream DEX modules via `/v1/device-artifacts/{id}`. `GET /v1/leases/{lease_id}/recording` (`export_recording`) and `POST /v1/leases/{lease_id}/replay` (`replay_recording`) export and replay deterministic regression specs.
- **Agent-first MCP ergonomics & context:** `start_session` bootstraps device recovery, an auto-renewing lease, app attach/clone/launch, and initial UI/guest state in one call; `get_context` and `observe` return unified situational context (lease/device state, guest info, UI tree, inline screenshot, active script status, warnings, and failure bundle); `lease_id` is optional across MCP lease tools when one active lease exists; and MCP resources (`blackbox://schemas/commands`, `blackbox://schemas/script-v1`) expose the full command catalog and `.bbscript.json` DSL directly to remote agents. Also all guest inspection, scripting, memory, and trace commands now run in private-display headless sessions as well as unlocked foreground sessions.

With `BRIDGE_ORIGIN` and `BRIDGE_AGENT_TOKEN` set in the agent environment, use the API to upload the fixture and open a lease.

```sh
test_digest=$(sha256sum fixture.apk | cut -d ' ' -f 1)
curl --fail-with-body "$BRIDGE_ORIGIN/v1/runs/run-1/artifacts" \
  -H "Authorization: Bearer $BRIDGE_AGENT_TOKEN" \
  -H 'Content-Type: application/vnd.android.package-archive' \
  -H "X-Content-SHA256: $test_digest" --data-binary @fixture.apk
curl --fail-with-body "$BRIDGE_ORIGIN/v1/leases" \
  -H "Authorization: Bearer $BRIDGE_AGENT_TOKEN" \
  -H 'Content-Type: application/json' \
  --data '{"device_id":"lab-phone","run_id":"run-1","ttl_s":120}'
```

Submit `install_apk` with the returned artifact ID, poll the operation status, then submit `launch`. Use fresh idempotency keys for intentional command repetitions. For input, first read the UI tree and pass its window ID and revision into the command. Renew before expiry when necessary and delete the lease after the run.

The first implementation provides full Android View trees and bounded deltas, window-scoped controls, JPEG/WebP screenshots, run-scoped diagnostics, local per-lease file snapshots, and a mock-location plugin. Virtual semantics for custom renderers, arbitrary native tombstones, direct client-certificate authentication, and restoration of external account or job state remain follow-up work. Snapshot restore transfers the lease guest's files into a new virtual user. Applications that embed user IDs or use Android Keystore for persisted state may require a fresh reset.

### Test an existing BlackBox app

Tap **Arm runner**, then open the cloned app in BlackBox. The runner stays armed while the transport service is active. The agent opens a lease, calls `list_installed_apps`, then calls `attach_app` with that app's `user_id` and `package_name`. If the guest is already in the foreground, the returned window ID is ready for UI commands. If it is in the background, bring it to the foreground or run `launch` with the BlackBox runner visible.

Existing app data remains in its regular virtual profile when the lease ends. Explicit guest controls include UI inspection, input, screenshots, launch, stop, and named memory buffers exposed by debuggable apps. Reset, snapshot, and plugin changes are available for temporary apps installed by the lease.

### Diagnose a launch inside BlackBox

`launch` reports `launch_dispatch_failed` for a refused foreground dispatch and
`headless_launch_failed` for a refused private-display dispatch. When Android
returns a start result, the error includes it as `start_result`.
`launch_window_timeout` means dispatch completed but a guest window could not
be confirmed before the deadline. A confirmed window result includes
`activity_resumed`. When `wait_for_window` is false and no rejection text is
configured, foreground dispatch can return immediately with `window_confirmed: false`.

Set `environment_rejection_text` to the app's exact expected rejection message
in the `launch` arguments. Launch then waits for a window and checks its visible
UI text, or a documented rejection code displayed as that text. A match records
`environment_rejected` with the message, activity, and window ID in the operation's
`error.evidence`. The check observes the first eligible window and follows the
same secure-window restrictions as UI inspection. Use a separate `wait_for`
after launch to look for dialogs that appear later.
For coverage of an app that explicitly rejects virtualization, install and run
that case directly on a supported physical device.

With an app selected in the lease, run `inspect_guest` through the MCP `run_command` tool. It reports source APK readability, recorded splits, native ABIs, launch activity, live virtual processes, window status, and counts of OBB files and extracted native libraries. The APK scan reads the ZIP directory and returns a bounded set of library names. A null ABI match means the visible archives either contain no native libraries or could not all be inspected. A zero split count means the virtual package records no splits.

For a startup failure, compare the pre-launch and post-launch `inspect_guest` results, then call `get_logs` for lifecycle events, crash summaries, and recent guest-scoped warnings. Use `sample_guest_threads` to sample Java stacks on a live guest process even when its activity is unfocused or the UI thread is slow. Use `get_ui_tree` or `screenshot` once an eligible guest window is focused. Android keeps system-wide logs, unrestricted native debugging and device administration behind its own permissions.

Run `get_guest_launch_trace` to see which stages completed between app binding and the first activity pre-draw. A pre-draw event means Android reached the view traversal before drawing. Game rendering may still be stalled. Use the broker events and `get_logs` when the guest exits before its in-process timeline can be read. For an ANR, `get_logs` includes the Android exit description and `latest_anr.main_thread` when Android makes the trace available to BlackBox.

### Manage test hooks

In the **Test Runner**, open **Test hooks** after an APK is installed in a test
lease. The sheet shows whether mock location and offline mode loaded in the
current guest processes. Each switch sets the state for the next fresh launch.
Pausing mock location retains its coordinates. **Restart app now** stops and
relaunches the guest to apply the saved state immediately. **Stop app**
leaves the guest closed and preserves its settings.

Agents use `list_test_hooks` to read `next_launch`, `processes`, and the current
`scope`. Pass that scope to `set_test_hook` with the hook ID
(`mock_location` or `offline`) and `enabled`. When first enabling mock location,
also provide a `location` object with `latitude` and `longitude`.
`restart_test_guest` and `stop_test_guest` accept the same scope. A changed target requires a fresh
list. Overrides apply to their package in the current test lease and expire
with the lease. Explicit overrides take precedence over the equivalent
`configure_plugins` settings.

Use `list_guest_files` and `read_guest_file` with `obb`, `external_files`, or `files` scopes of the app selected in the lease. The bridge takes relative paths, skips symbolic and hard links, and reads only regular files. Read results can be retained in the test run history. The directory result includes `scan_complete` when a scan encounters its time or entry limit.

## Inspect and modify test memory

A debuggable APK installed in the active lease can expose named byte buffers from its own application process. Keep these buffers dedicated to test data. Operation requests and results may persist in the control plane's run history.

Add this metadata to the APK's debug manifest inside the `application` element.

```xml
<meta-data android:name="top.niunaijun.blackbox.TEST_MEMORY" android:value="true" />
```

Add the following to the APK's public `Application` subclass, and keep the public method name if you minify the debug build. Use the same byte array throughout the test. Synchronize on the array when the application accesses it from another thread.

```java
private final byte[] testState = {1, 2, 3, 4};

public java.util.Map<String, byte[]> getBlackBoxTestMemoryRegions() {
    return java.util.Collections.singletonMap("fixture.state", testState);
}
```

After launching the fixture, pass the active `window_id` to each command. A guest may expose up to 32 named regions of up to 16 KiB each. Offsets are relative to the named region and start at zero.

| Command | Additional arguments | Result |
| --- | --- | --- |
| `memory_list` | None | Region names and byte sizes |
| `memory_dump` | `region` | Complete region as `data_base64` |
| `memory_read` | `region`, `offset`, `length` | Requested bytes as `data_base64` |
| `memory_write` | `region`, `offset`, `data_base64` | Number of bytes written |

For example, send this command through the usual lease command endpoint with an idempotency key.

```json
{"command":"memory_write","args":{"window_id":"win-7","region":"fixture.state","offset":1,"data_base64":"CQg="}}
```
