package top.niunaijun.blackbox.bridge.scripts;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import top.niunaijun.blackbox.bridge.hooks.DynamicHookRuntime;
import top.niunaijun.blackbox.core.NativeCore;
import top.niunaijun.blackbox.fake.hook.MethodHook;

/**
 * {@code frida-trace}-style live call tracer unifying wildcard native symbol traces,
 * Android service proxy calls, SSL plaintext events, and script events.
 */
public final class GuestScriptTrace {
    private static final int MAX_EVENTS = 256;
    private static final ArrayDeque<JSONObject> EVENTS = new ArrayDeque<>();
    private static final AtomicBoolean TRACING = new AtomicBoolean(false);
    private static final AtomicLong SEQ = new AtomicLong(0);

    private GuestScriptTrace() {}

    public static JSONObject start(JSONObject args) throws Exception {
        TRACING.set(true);
        if (args.optBoolean("clear", true)) {
            synchronized (EVENTS) {
                EVENTS.clear();
            }
            NativeCore.getNativeHookTrace(1, true);
            NativeCore.getNativeSslTrace(1, true);
        }

        int hookedNative = 0;
        String lib = args.optString("library", "").trim();
        String symFilter = args.optString("symbol_filter", "").trim();
        if (!lib.isEmpty()) {
            int maxHooks = Math.max(1, Math.min(24, args.optInt("max_hooks", 12)));
            JSONObject symRes = new JSONObject(NativeCore.queryGuestLibrarySymbols(lib, symFilter, maxHooks));
            JSONArray syms = symRes.optJSONArray("symbols");
            if (syms != null) {
                boolean backtrace = args.optBoolean("backtrace", true);
                for (int i = 0; i < syms.length(); i++) {
                    JSONObject s = syms.optJSONObject(i);
                    if (s == null) continue;
                    String name = s.optString("name");
                    if (name.isEmpty()) continue;
                    if (NativeCore.registerScriptNativeHookEx(
                            "trace:" + lib + ":" + name, lib, name, -1L, 2, 0L, backtrace, 0)) {
                        hookedNative++;
                    }
                }
            }
        }

        int hookedServices = 0;
        JSONArray services = args.optJSONArray("services");
        if (services != null) {
            for (int i = 0; i < services.length(); i++) {
                final String svc = services.optString(i, "").trim();
                if (svc.isEmpty()) continue;
                boolean ok = DynamicHookRuntime.attachServiceMethodHook(svc, "*", new MethodHook() {
                    @Override
                    protected Object hook(Object who, Method method, Object[] mArgs) throws Throwable {
                        if (TRACING.get()) {
                            record("service", svc + "." + method.getName(),
                                    summarize(mArgs));
                        }
                        return method.invoke(who, mArgs);
                    }
                });
                if (ok) hookedServices++;
            }
        }

        if (args.optBoolean("ssl_tap", false)) {
            ScriptSslHook.apply(true, args.optBoolean("ssl_unpin", false));
        }

        return new JSONObject()
                .put("tracing", true)
                .put("hooked_native_symbols", hookedNative)
                .put("hooked_services", hookedServices);
    }

    public static JSONObject stop() throws Exception {
        TRACING.set(false);
        return read(new JSONObject().put("limit", 200));
    }

    public static JSONObject read(JSONObject args) throws Exception {
        int limit = Math.max(1, Math.min(200, args.optInt("limit", 100)));
        boolean clear = args.optBoolean("clear", false);

        JSONArray javaEvents = new JSONArray();
        synchronized (EVENTS) {
            int skip = Math.max(0, EVENTS.size() - limit);
            int idx = 0;
            for (JSONObject ev : EVENTS) {
                if (idx++ >= skip) javaEvents.put(ev);
            }
            if (clear) EVENTS.clear();
        }

        JSONObject nativeTrace = new JSONObject(NativeCore.getNativeHookTrace(limit, clear));
        JSONObject sslTrace = new JSONObject(NativeCore.getNativeSslTrace(limit, clear));

        return new JSONObject()
                .put("tracing", TRACING.get())
                .put("java_events", javaEvents)
                .put("native_events", nativeTrace.optJSONArray("events"))
                .put("ssl_events", sslTrace.optJSONArray("events"));
    }

    public static boolean isTracing() {
        return TRACING.get();
    }

    public static void record(String category, String target, String detail) {
        if (!TRACING.get()) return;
        synchronized (EVENTS) {
            while (EVENTS.size() >= MAX_EVENTS) EVENTS.removeFirst();
            try {
                EVENTS.addLast(new JSONObject()
                        .put("seq", SEQ.incrementAndGet())
                        .put("ts_ms", System.currentTimeMillis())
                        .put("category", category)
                        .put("target", target)
                        .put("detail", detail == null ? "" : (detail.length() > 300 ? detail.substring(0, 300) : detail)));
            } catch (Throwable ignored) {}
        }
    }

    private static String summarize(Object[] args) {
        if (args == null || args.length == 0) return "()";
        StringBuilder sb = new StringBuilder("(");
        int max = Math.min(args.length, 5);
        for (int i = 0; i < max; i++) {
            if (i > 0) sb.append(", ");
            Object a = args[i];
            String s = a == null ? "null" : String.valueOf(a);
            sb.append(s.length() > 48 ? s.substring(0, 48) + "..." : s);
        }
        if (args.length > max) sb.append(", ...");
        sb.append(')');
        return sb.toString();
    }
}
