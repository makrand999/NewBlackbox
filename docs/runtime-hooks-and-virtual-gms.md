# Runtime Hooks & Virtual GMS (microG)

NewBlackbox includes two agent-first debugging/compatibility systems built into the test bridge and ADB shell so agents can diagnose and work around app compatibility issues **without rebuilding or reinstalling the BlackBox APK**.

---

## 1. Hot-Pushable Runtime Hook System (`blackbox hook`)

Hooks are stored atomically in BlackBox's app-private bridge directory (`test-bridge/hooks/`) and applied inside the guest process by [DynamicHookRuntime.java](../Bcore/src/main/java/top/niunaijun/blackbox/bridge/hooks/DynamicHookRuntime.java) during `BActivityThread.handleBindApplication` (immediately before `Application.onCreate()`).

### Implementation files
- [BridgeHookStore.java](../Bcore/src/main/java/top/niunaijun/blackbox/bridge/hooks/BridgeHookStore.java) — atomic persistence (`rules.json`, `dex.json`, `dex/<id>.dex`, `last-status.json`) and schema/DEX validation.
- [DynamicHookRuntime.java](../Bcore/src/main/java/top/niunaijun/blackbox/bridge/hooks/DynamicHookRuntime.java) — guest-process hook engine (declarative JSON rules + `InMemoryDexClassLoader` DEX modules + hit counters/event trace).
- [SafeParcelRewriter.java](../Bcore/src/main/java/top/niunaijun/blackbox/bridge/hooks/SafeParcelRewriter.java) — SafeParcelable field rewriter using `Parcel.appendFrom` (preserves embedded `IBinder`s) and reply `SecurityException` inspector.
- [DynamicHookModule.java](../Bcore/src/main/java/top/niunaijun/blackbox/bridge/hooks/DynamicHookModule.java) & [DynamicHookContext.java](../Bcore/src/main/java/top/niunaijun/blackbox/bridge/hooks/DynamicHookContext.java) — public R8-kept API for dynamic `.dex` modules.
- [BoundBinderInterceptor.java](../Bcore/src/main/java/top/niunaijun/blackbox/bridge/hooks/BoundBinderInterceptor.java) — interceptor hook for remote `IBinder`s delivered via [ServiceConnectionDelegate.java](../Bcore/src/main/java/top/niunaijun/blackbox/fake/delegate/ServiceConnectionDelegate.java) and [IActivityManagerProxy.java](../Bcore/src/main/java/top/niunaijun/blackbox/fake/service/IActivityManagerProxy.java).
- Bridge & ADB wiring: [BridgeBrokerService.java](../Bcore/src/main/java/top/niunaijun/blackbox/bridge/BridgeBrokerService.java), [AdbCommandExecutor.java](../app/src/main/java/top/niunaijun/blackboxa/bridge/AdbCommandExecutor.java), [TransportService.java](../app/src/main/java/top/niunaijun/blackboxa/bridge/TransportService.java), [protocol.mjs](../control-plane/protocol.mjs).

### ADB CLI commands
```bash
adb shell "blackbox hook help"
adb shell "blackbox hook list [package_name]"
adb shell "blackbox hook status"
adb shell "blackbox hook add-rule '<json>'"
adb shell "blackbox hook add-rule --file /data/local/tmp/rule.json"
adb shell "blackbox hook remove-rule <id|--all>"
adb shell "blackbox hook push-dex <id> <entry_class> </data/local/tmp/mod.dex> [package_name] [config_json]"
adb shell "blackbox hook remove-dex <id|--all>"
adb shell "blackbox hook clear"
```

### Declarative JSON rule types

| `type` | Purpose | Key `config` fields |
| --- | --- | --- |
| `bound_binder` | Wrap remote `IBinder`s from `bindService` (e.g., host GMS `IGmsServiceBroker`) | `target_package`, `action_contains`, `component_contains`, `interface_descriptor`, `tx_code`, `rewrite_calling_package`, `rewrite_safeparcel_field`, `match_value`, `replacement_value`, `catch_reply_security_exception`, `log` |
| `service_method` | Hook a method (or `*`) on any `HookManager` proxy or Android `ServiceManager` service | `service`, `method`, `action` (`rewrite_package_args` \| `return_value` \| `catch_exception` \| `log`), `return_value`, `return_type`, `exception_contains`, `log` |
| `build_field` | Override static `android.os.Build.*` string fields | `field` (`MODEL`, `MANUFACTURER`, `BRAND`, `DEVICE`, `PRODUCT`, `FINGERPRINT`, `HARDWARE`, `TAGS`, `TYPE`), `value` |
| `uncaught_exception_guard` | Intercept/log matching uncaught exceptions (useful for crash tracing or suppressing non-fatal SDK throws) | `exception_class_contains`, `message_contains`, `stack_contains`, `rescue_main_looper`, `log` |

#### Example: Rewrite host GMS `IGmsServiceBroker.getService` calling package
Fixes `SecurityException: Unknown calling package name '<guest>'` when using host Google Play Services:
```bash
adb shell 'blackbox hook add-rule {"id":"gms-broker-rewrite","package_name":"*","type":"bound_binder","enabled":true,"config":{"target_package":"com.google.android.gms","interface_descriptor":"com.google.android.gms.common.internal.IGmsServiceBroker","tx_code":46,"rewrite_calling_package":true,"catch_reply_security_exception":true,"log":true}}'
```

### Dynamic `.dex` hook workflow (~5s loop, no APK rebuild)
1. Implement `top.niunaijun.blackbox.bridge.hooks.DynamicHookModule`:
   ```java
   package myhook;

   import top.niunaijun.blackbox.bridge.hooks.DynamicHookContext;
   import top.niunaijun.blackbox.bridge.hooks.DynamicHookModule;

   public class ExampleHook implements DynamicHookModule {
       @Override
       public void install(DynamicHookContext ctx) {
           ctx.log("Loaded in " + ctx.getPackageName());
           // ctx.addServiceMethodHook(...), ctx.addBoundBinderInterceptor(...), ctx.registerHook(...)
       }
   }
   ```
2. Compile with `javac` against `android.jar` + `Bcore` classes jar, then dex with `d8 --min-api 26`.
3. Push and register:
   ```bash
   adb push classes.dex /data/local/tmp/myhook.dex
   adb shell "blackbox hook push-dex my-hook myhook.ExampleHook /data/local/tmp/myhook.dex com.example.app"
   adb shell "blackbox launch com.example.app"
   adb shell "blackbox hook status"
   ```

---

## 2. Virtual GMS / microG (`blackbox gms`)

When `com.google.android.gms`, `com.android.vending`, or `com.google.android.gsf` is **not** installed in a virtual user, BlackBox routes Google calls to host GMS. When a virtual microG APK **is** installed in that virtual user, [AppSystemEnv.java](../Bcore/src/main/java/top/niunaijun/blackbox/core/env/AppSystemEnv.java) automatically routes activity, service, provider, broadcast, and package queries to the in-container microG instead.

### Key virtualization hooks
- **Dynamic routing:** [AppSystemEnv.java](../Bcore/src/main/java/top/niunaijun/blackbox/core/env/AppSystemEnv.java) (`isGooglePackage`, `isVirtualGooglePackageInstalled`, `isHostGooglePackage`).
- **Signature spoofing:** [PackageManagerCompat.java](../Bcore/src/main/java/top/niunaijun/blackbox/core/system/pm/PackageManagerCompat.java) serves Google's signing cert (via host signature or microG's `fake-signature` manifest metadata) and grants `android.permission.FAKE_PACKAGE_SIGNATURE` in [IPackageManagerProxy.java](../Bcore/src/main/java/top/niunaijun/blackbox/fake/service/IPackageManagerProxy.java), [IPermissionManagerProxy.java](../Bcore/src/main/java/top/niunaijun/blackbox/fake/service/IPermissionManagerProxy.java), and [IPermissionCheckerProxy.java](../Bcore/src/main/java/top/niunaijun/blackbox/fake/service/IPermissionCheckerProxy.java).
- **Cross-process UID resolution:** `IPackageManagerProxy.GetPackagesForUid` and `GetPackageUid` resolve virtual packages sharing BlackBox's Linux UID so virtual microG accepts Binder calls from guest apps and reads their real APK certificates.
- **Binder parcel squashing:** `PackageManagerCompat.generatePackageInfo` reuses `pi.applicationInfo` across component arrays so large manifests (like microG GmsCore) stay well under Android's 1 MB Binder buffer limit.

### ADB CLI commands
```bash
adb push com.android.vending.apk /data/local/tmp/
adb push com.google.android.gms.apk /data/local/tmp/
adb shell "blackbox gms install /data/local/tmp/com.android.vending.apk 0"
adb shell "blackbox gms install /data/local/tmp/com.google.android.gms.apk 0"
adb shell "blackbox gms status 0"
adb shell "blackbox gms open 0"        # Opens microG Settings to sign in to a Google account
adb shell "blackbox gms uninstall 0"   # Reverts user 0 back to host GMS
```
