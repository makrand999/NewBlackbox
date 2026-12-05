# Agent-Authored Runtime Scripts & Frida-Style Inspection in NewBlackbox

NewBlackbox includes an agent-first runtime APK customization engine and a clean user-facing **Script Manager UI** (plus an optional in-app floating quick-toggle pill). Agents inspect live virtualized APKs and author `.bbscript.json` scripts to customize UI elements, intercept Java/Kotlin and native code, scan/patch guest memory, tap SSL traffic, and modify SharedPreferences/network behavior — while end users see simple enable/disable toggles, search/app filters, and typed script options.

---

## 1. Architecture Overview

| Layer | Component | Responsibility |
| --- | --- | --- |
| Persistence | `BridgeScriptStore` (`Bcore/.../bridge/scripts/`) | Atomic JSON script storage (`test-bridge/scripts/scripts.json`), compiled DEX payloads, `.bbscript.json` import/export, schema validation, and runtime status snapshots. |
| Guest Runtime | `GuestScriptRuntime` & `ScriptUiEngine` | Applies UI rules, SharedPreferences overrides, Intent guards, network mocks/blocks, `java_hook`, `native_hook`, `memory_patch`, `memory_freeze`, SSL unpinning/tap, and `script_js` / `dex_entry_class` inside virtual `:pN` processes, with live reload and UI revert. |
| Java/Kotlin Hooking | `ArtJavaHook` (`ArtJavaHook.cpp`, `art_hook_trampoline_*.S`), `ArtHookStubs`, `GuestJavaHookBridge` | 64-slot ART method/constructor interception via `kAccNative` + `art_quick_generic_jni_trampoline` and LinearAlloc-tracked backup stubs (`ArtHookStubs`), with `RegisterNatives` binary-translator compatibility. |
| Native & Memory Engine | `ScriptNativeHook` (`ScriptNativeHook.cpp`), `GuestNativeCallbackBridge` | 64 `DobbyHook` function slots (`return_val`, `nop_void`, `call_and_override`, `log`, and synchronous `ACTION_JS_CALLBACK` `onEnter`/`onLeave`), 32 `DobbyInstrument` probes with `_Unwind_Backtrace`, `/proc/self/maps` parser, AOB/typed memory scanner, pointer-chain resolver, 32-slot 25ms memory value freezer, safe R/W, reversible `CodePatch`, and `libssl` tap/unpin. |
| Imperative JS VM | `GuestMiniScriptVm` | Zero-compile JS + Frida-compatible scripting runtime (`script_js` / `eval_script`) with lexical closures, `try/catch/throw`, `for`/`while`, `JSON`, `Object`, `Math`, and Frida globals (`Java`, `Interceptor`, `Module`, `Memory`, `console`). |
| User UI | `ScriptManagerActivity`, `ScriptDetailSheet`, `GuestScriptOverlay` | Searchable, app-filterable Script Manager in BlackBox plus an optional draggable `"S"` pill in guest apps with inline `settings_schema` option editors, live Frozen Values HUD (`Unfreeze All`), and Restart App action. |
| Control Plane | `BridgeBrokerService`, `AdbCommandExecutor`, `control-plane/protocol.mjs`, `control-plane/mcp.mjs` | Exposes script management, `start_session`, `get_context`, `upload_dex_artifact` (`dex_artifact_id`), live guest inspection commands, and `blackbox://schemas/*` MCP resources over ADB and MCP. |

---

## 2. Script Bundle Schema (`newblackbox.script.v1`)

Scripts can be pushed programmatically by an agent or imported/exported as `.bbscript.json` files:

```json
{
  "format": "newblackbox.script.v1",
  "id": "demo-customizer",
  "name": "App Customizer",
  "version": "1.0.0",
  "author": "agent",
  "description": "Customizes UI text and overrides feature checks.",
  "package_name": "com.example.app",
  "enabled": true,
  "settings_schema": [
    {
      "key": "banner_text",
      "label": "Banner Label",
      "type": "string",
      "default": "Custom Active"
    },
    {
      "key": "unlock_pro",
      "label": "Unlock Pro Features",
      "type": "boolean",
      "default": true
    }
  ],
  "ui_rules": [
    {
      "id": "rewrite-status",
      "activity_contains": "MainActivity",
      "selector": { "text_contains": "Free Plan" },
      "action": {
        "type": "set_text",
        "text": "{{settings.banner_text}}"
      }
    }
  ],
  "behavior_rules": [
    {
      "id": "pro-hook",
      "type": "java_hook",
      "config": {
        "class_name": "com.example.app.BillingManager",
        "method_name": "isPro",
        "param_types": [],
        "phase": "replace",
        "return_value": "{{settings.unlock_pro}}",
        "log": true
      }
    }
  ],
  "script_js": "log('Loaded with pro=' + settings.get('unlock_pro', false));"
}
```

### Supported `ui_rules` Actions

Selectors match live Android `View` trees by `id`, `id_suffix`, `class_name`, `text`, `text_contains`, `text_regex`, `content_desc`, or parent/child hints, and revert cleanly when disabled:

- `set_text`, `set_text_color`, `set_background`, `set_alpha`
- `hide`, `show`, `disable`, `enable`, `set_clickable`
- `auto_click`
- `inject_banner`

### Supported `behavior_rules` Types

| Type | Scope | Notes |
| --- | --- | --- |
| `shared_prefs` | Live reload | Intercepts `SharedPreferences` reads by `key` / `key_prefix` and `value_type`. |
| `intent_guard` | Live reload | Blocks or rewrites `startActivity` / `sendBroadcast` Intents by action, component, or data. |
| `network_rule` | Live reload | Blocks hosts/URLs or returns mock status codes, headers, and response bodies. |
| `java_hook` | Live reload | Hooks arbitrary Java/Kotlin methods or constructors (`class_name`, `method_name`, optional `param_types`, `phase`: `replace`/`before`/`after`/`log`, `return_value`, `arg_overrides`, `throw_exception`). |
| `java_native_hook` | App startup | Replaces registered JNI method implementations (`signature`, `is_static`, `action`, `return_value`). |
| `native_hook` | App startup | Installs `DobbyHook` on native `.so` symbol or offset (`return_val`/`return_bool`, `nop_void`, `call_and_override`, `log`). |
| `native_probe` | App startup | Non-blocking `DobbyInstrument` trace probe with registers, string dereferencing (`read_str_mask`), and backtrace. |
| `memory_patch` | Live revert | Reversible hex byte patches at `<library> + <offset>` via `DobbyCodePatch`. |
| `memory_freeze` | Live reload | Cheat-Engine value freeze (32 slots, 25ms background pin loop) at `<library> + <offset>`, direct `address`, or multi-level `pointer_chain` (`i32`, `i64`, `f32`, `f64`, `utf8`, `aob`/`hex`). |
| `ssl_unpin` / `ssl_tap` | Live reload | Bypasses TrustManager/HostnameVerifier/OkHttp/`libssl` pinning and logs decrypted `SSL_read`/`SSL_write` previews. |
| `bound_binder`, `service_method`, `build_field`, `uncaught_exception_guard` | App startup | System service / Binder / `Build.*` overrides and crash guards. |

---

## 3. Imperative Scripting (`script_js` & `eval_script`)

`GuestMiniScriptVm` supports JS closures, `function` declarations, `let`/`const`/`var`, `if`/`else`, `for (... of ...)`, `for (init; cond; step)`, `while`, `break`/`continue`, `try/catch/finally/throw`, `?:`, `typeof`, compound assignments (`+=`, `-=`, `++`, `--`), property/index assignment, `JSON`, `Object`, `Math`, `console`, and both compact NewBlackbox namespaces and Frida-style APIs:

```js
// Frida-compatible Java hooking
Java.perform(() => {
  let TextView = Java.use("android.widget.TextView");
  TextView.setText.overload("java.lang.CharSequence").implementation = function(text) {
    let s = "" + text;
    if (s.contains("Trial")) {
      return this.setText("Unlocked Mode");
    }
    return this.setText(text);
  };
});

// Native hooking with synchronous onEnter / onLeave callbacks
let target = Module.findExportByName("libapp.so", "check_license");
if (target) {
  Interceptor.attach(target, {
    onEnter: (ctx) => { log("check_license arg0=" + ctx.arg(0)); },
    onLeave: (ctx) => { ctx.replace(1); }
  });
}

// Memory scanning, pointer-chain resolution, patching, and value freezing
let hits = Memory.scanSync("libgame.so", "1f 20 03 d5");
log("Found " + JSON.stringify(hits));
let chain = memory.readChain("libgame.so", ["0x12340", "0x18", "0x40"], 4);
if (chain.ok) {
  memory.freeze(chain.resolved_address, 99999, "i32");
}
log("Active freezes: " + JSON.stringify(memory.freezes()));
```

Over the ADB / MCP control plane, agents also have direct inspection and live Cheat-Engine actions including `memory_maps`, `memory_scan`, `memory_read`, `memory_write`, `memory_pointer_chain`, and `memory_freeze` (`set` / `remove` / `clear` / `list`).

---

## 4. User Experience & Safeguards

1. **Host Script Manager UI**: Overflow menu -> `Script Manager` (or per-app `Scripts` menu action) lists all installed scripts with live status (`Active · N hits`), real-time search, per-app filter chips, `.bbscript.json` file/clipboard import & export, dynamic `settings_schema` option editors, and delete/toggle controls.
2. **In-Guest Floating Pill (`"S"`)**: Toggleable via host Settings -> `In-app script floating button`. Displays a draggable `"S"` badge inside virtualized apps with scripts so users can toggle scripts, edit `settings_schema` options inline, monitor/unfreeze active **Frozen Values**, or trigger **Restart App** without leaving the app.
3. **Host Safety**: Target APKs remain unmodified on disk; scripts execute only inside BlackBox's virtualized `:pN` guest processes with bounded limits and reversible live state.
