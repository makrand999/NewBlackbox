package top.niunaijun.blackbox.bridge;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.ProtocolException;
import java.net.Proxy;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.net.URLStreamHandlerFactory;
import java.nio.charset.StandardCharsets;
import java.security.Permission;
import java.security.cert.Certificate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocketFactory;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;

public final class GuestBridgePlugins {
    private static final int MAX_NETWORK_LOGS = 100;
    private static final ArrayDeque<JSONObject> NETWORK_LOGS = new ArrayDeque<>();
    private static final AtomicBoolean FACTORY_INSTALLED = new AtomicBoolean(false);

    private static volatile boolean active;
    private static volatile boolean testHooksReady;
    private static volatile JSONObject loadedMockLocation;
    private static volatile String permissionMode;
    private static volatile Set<String> grantPermissions = Collections.emptySet();
    private static volatile Set<String> denyPermissions = Collections.emptySet();
    private static volatile boolean networkCapture;
    private static volatile boolean networkOffline;
    private static volatile List<NetworkRule> networkRules = Collections.emptyList();
    private static volatile List<NetworkRule> scriptNetworkRules = Collections.emptyList();
    private static volatile String biometricMode;
    private static volatile int biometricErrorCode = 11;
    private static volatile String biometricErrorMessage = "Simulated biometric error";
    private static long networkSequence;
    private static long droppedNetworkLogs;

    public static final class NetworkRule {
        final String id;
        final String urlContains;
        final String host;
        final String method;
        final int statusCode;
        final Map<String, String> headers;
        final String body;
        final int delayMs;
        final boolean failIo;

        public NetworkRule(String id, String urlContains, String host, String method, int statusCode,
                           Map<String, String> headers, String body, int delayMs, boolean failIo) {
            this.id = id == null ? "" : id;
            this.urlContains = urlContains == null ? "" : urlContains;
            this.host = host == null ? "" : host;
            this.method = method == null ? "" : method;
            this.statusCode = statusCode;
            this.headers = headers == null ? Collections.emptyMap() : Collections.unmodifiableMap(headers);
            this.body = body == null ? "" : body;
            this.delayMs = Math.max(0, delayMs);
            this.failIo = failIo;
        }
    }

    private GuestBridgePlugins() {}

    static String configFilename(int userId) {
        return "plugins-" + userId + ".json";
    }

    static Integer evaluatePermission(String mode, Set<String> grant, Set<String> deny, String permission) {
        if (mode == null || permission == null) return null;
        if ("auto_grant".equals(mode)) {
            if (deny != null && deny.contains(permission)) return PackageManager.PERMISSION_DENIED;
            return PackageManager.PERMISSION_GRANTED;
        }
        if ("auto_deny".equals(mode)) {
            if (grant != null && grant.contains(permission)) return PackageManager.PERMISSION_GRANTED;
            return PackageManager.PERMISSION_DENIED;
        }
        if ("custom".equals(mode)) {
            if (grant != null && grant.contains(permission)) return PackageManager.PERMISSION_GRANTED;
            if (deny != null && deny.contains(permission)) return PackageManager.PERMISSION_DENIED;
            return null;
        }
        return null;
    }

    static NetworkRule matchNetworkRule(List<NetworkRule> rules, String method, String url, String host) {
        if (rules == null || rules.isEmpty()) return null;
        for (NetworkRule rule : rules) {
            if (rule == null) continue;
            if (!rule.method.isEmpty()) {
                if (method == null || !rule.method.equalsIgnoreCase(method)) continue;
            }
            if (!rule.host.isEmpty()) {
                if (host == null || !rule.host.equalsIgnoreCase(host)) continue;
            }
            if (!rule.urlContains.isEmpty()) {
                if (url == null || !url.contains(rule.urlContains)) continue;
            }
            return rule;
        }
        return null;
    }

    public static void setScriptNetworkRules(List<NetworkRule> rules) {
        scriptNetworkRules = rules == null ? Collections.emptyList() : new ArrayList<>(rules);
        if (!scriptNetworkRules.isEmpty()) {
            installHttpFactory();
        }
    }

    public static void addScriptNetworkRule(NetworkRule rule) {
        if (rule == null) return;
        List<NetworkRule> next = new ArrayList<>(scriptNetworkRules);
        next.add(rule);
        scriptNetworkRules = next;
        installHttpFactory();
    }

    public static void installForGuestProcess() {
        testHooksReady = false;
        loadConfiguration();
        testHooksReady = true;
    }

    private static void loadConfiguration() {
        int userId = BActivityThread.getUserId();
        String pkg = BActivityThread.getAppPackageName();
        if (!BridgePolicy.isTestUser(userId) || pkg == null) {
            clearActive();
            return;
        }
        Context context = BlackBoxCore.getContext();
        if (context == null) {
            clearActive();
            return;
        }
        JSONObject stored = BridgePolicy.read(BridgePolicy.directory(context), configFilename(userId));
        if (stored.length() == 0) {
            clearActive();
            return;
        }
        String boundPkg = stored.optString("package_name", "");
        if (!boundPkg.isEmpty() && !boundPkg.equals(pkg)) {
            clearActive();
            return;
        }

        JSONObject permissions = stored.optJSONObject("permissions");
        if (permissions != null) {
            permissionMode = permissions.optString("mode", null);
            grantPermissions = stringSet(permissions.optJSONArray("grant"));
            denyPermissions = stringSet(permissions.optJSONArray("deny"));
        } else {
            permissionMode = null;
            grantPermissions = Collections.emptySet();
            denyPermissions = Collections.emptySet();
        }

        JSONObject network = stored.optJSONObject("network");
        if (network != null) {
            networkCapture = network.optBoolean("capture", false);
            networkOffline = network.optBoolean("offline", false);
            networkRules = parseRules(network.optJSONArray("rules"));
        } else {
            networkCapture = false;
            networkOffline = false;
            networkRules = Collections.emptyList();
        }

        JSONObject biometric = stored.optJSONObject("biometric");
        if (biometric != null) {
            biometricMode = biometric.optString("mode", null);
            biometricErrorCode = biometric.optInt("error_code", 11);
            biometricErrorMessage = biometric.optString("error_message", "Simulated biometric error");
        } else {
            biometricMode = null;
        }

        active = true;
        loadedMockLocation = stored.optJSONObject("mock_location");
        if (networkCapture || networkOffline || !networkRules.isEmpty()) {
            installHttpFactory();
        }
    }

    private static void clearActive() {
        active = false;
        loadedMockLocation = null;
        permissionMode = null;
        grantPermissions = Collections.emptySet();
        denyPermissions = Collections.emptySet();
        networkCapture = false;
        networkOffline = false;
        networkRules = Collections.emptyList();
        biometricMode = null;
    }

    static JSONObject testHookState() throws org.json.JSONException {
        JSONObject state = new JSONObject().put("ready", testHooksReady);
        if (testHooksReady) {
            JSONObject point = loadedMockLocation;
            state.put("mock_location", point != null).put("offline", networkOffline)
                    .put("location", point);
        }
        return state;
    }

    private static boolean isActiveGuest() {
        return active && BridgePolicy.isTestUser(BActivityThread.getUserId());
    }

    public static boolean hasPermissionPolicy() {
        return isActiveGuest() && permissionMode != null;
    }

    public static Integer checkPermissionOverride(String permission) {
        if (!hasPermissionPolicy()) return null;
        return evaluatePermission(permissionMode, grantPermissions, denyPermissions, permission);
    }

    public static boolean isNetworkOffline() {
        return isActiveGuest() && networkOffline;
    }

    public static boolean isBiometricActive() {
        return isActiveGuest() && biometricMode != null && !biometricMode.isEmpty();
    }

    public static String getBiometricMode() {
        return isBiometricActive() ? biometricMode : null;
    }

    public static int getBiometricErrorCode() {
        return biometricErrorCode;
    }

    public static String getBiometricErrorMessage() {
        return biometricErrorMessage;
    }

    public static boolean handlePermissionRequestIntent(Intent intent, int requestCode) {
        if (!hasPermissionPolicy() || intent == null) return false;
        String action = intent.getAction();
        if (!"android.content.pm.action.REQUEST_PERMISSIONS".equals(action)
                && !"android.content.pm.action.REQUEST_PERMISSIONS_FOR_OTHER".equals(action)) {
            return false;
        }
        String[] perms = intent.getStringArrayExtra("android.content.pm.extra.REQUEST_PERMISSIONS_NAMES");
        if (perms == null) perms = new String[0];
        final String[] finalPerms = perms;
        final int[] grantResults = new int[finalPerms.length];
        Context host = BlackBoxCore.getContext();
        PackageManager hostPm = host != null ? host.getPackageManager() : null;
        String hostPkg = BlackBoxCore.getHostPkg();
        for (int i = 0; i < finalPerms.length; i++) {
            Integer override = checkPermissionOverride(finalPerms[i]);
            if (override != null) {
                grantResults[i] = override;
            } else if (hostPm != null && finalPerms[i] != null) {
                grantResults[i] = hostPm.checkPermission(finalPerms[i], hostPkg);
            } else {
                grantResults[i] = PackageManager.PERMISSION_DENIED;
            }
        }
        new Handler(Looper.getMainLooper()).post(() -> {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
            Activity activity = GuestBridgeUi.getResumedActivity();
            if (activity != null && !activity.isFinishing() && requestCode >= 0) {
                try {
                    activity.onRequestPermissionsResult(requestCode, finalPerms, grantResults);
                } catch (Throwable ignored) {}
            }
        });
        return true;
    }

    public static boolean simulateBiometricAuth(Object[] args) {
        if (!isBiometricActive() || args == null) return false;
        Object receiver = null;
        for (Object arg : args) {
            if (arg == null) continue;
            for (Method m : arg.getClass().getMethods()) {
                if ("onAuthenticationSucceeded".equals(m.getName())) {
                    receiver = arg;
                    break;
                }
            }
            if (receiver != null) break;
        }
        if (receiver == null) return true;
        final Object callback = receiver;
        final String mode = biometricMode;
        final int errCode = biometricErrorCode;
        final String errMsg = biometricErrorMessage;
        new Handler(Looper.getMainLooper()).postDelayed(() -> dispatchBiometricCallback(callback, mode, errCode, errMsg), 50);
        return true;
    }

    private static void dispatchBiometricCallback(Object callback, String mode, int errCode, String errMsg) {
        try {
            if ("succeed".equals(mode)) {
                for (Method m : callback.getClass().getMethods()) {
                    if (!"onAuthenticationSucceeded".equals(m.getName())) continue;
                    Class<?>[] params = m.getParameterTypes();
                    Object[] callArgs = new Object[params.length];
                    for (int i = 0; i < params.length; i++) {
                        callArgs[i] = defaultBiometricArg(params[i], 2);
                    }
                    m.invoke(callback, callArgs);
                    return;
                }
            } else if ("fail".equals(mode)) {
                for (Method m : callback.getClass().getMethods()) {
                    if (!"onAuthenticationFailed".equals(m.getName())) continue;
                    Class<?>[] params = m.getParameterTypes();
                    Object[] callArgs = new Object[params.length];
                    for (int i = 0; i < params.length; i++) {
                        callArgs[i] = defaultBiometricArg(params[i], 0);
                    }
                    m.invoke(callback, callArgs);
                    return;
                }
            } else {
                int code = "cancel".equals(mode) ? 10 : errCode;
                String msg = "cancel".equals(mode) ? "Canceled" : errMsg;
                for (Method m : callback.getClass().getMethods()) {
                    if (!"onError".equals(m.getName())) continue;
                    Class<?>[] params = m.getParameterTypes();
                    Object[] callArgs = new Object[params.length];
                    boolean setFirstInt = false;
                    for (int i = 0; i < params.length; i++) {
                        if (params[i] == int.class || params[i] == Integer.class) {
                            if (!setFirstInt) {
                                callArgs[i] = code;
                                setFirstInt = true;
                            } else {
                                callArgs[i] = 0;
                            }
                        } else if (params[i] == String.class || CharSequence.class.isAssignableFrom(params[i])) {
                            callArgs[i] = msg;
                        } else {
                            callArgs[i] = defaultBiometricArg(params[i], 0);
                        }
                    }
                    m.invoke(callback, callArgs);
                    return;
                }
            }
        } catch (Throwable ignored) {}
    }

    private static Object defaultBiometricArg(Class<?> type, int intDefault) {
        if (type == int.class || type == Integer.class) return intDefault;
        if (type == long.class || type == Long.class) return 0L;
        if (type == boolean.class || type == Boolean.class) return false;
        return null;
    }

    static Bundle getNetworkLogs(JSONObject args) throws Exception {
        long afterId = args.optLong("after_id", 0);
        int limit = Math.max(1, Math.min(200, args.optInt("limit", 50)));
        boolean clear = args.optBoolean("clear", false);
        JSONArray entries = new JSONArray();
        long nextId = afterId;
        long dropped;
        synchronized (NETWORK_LOGS) {
            for (JSONObject entry : NETWORK_LOGS) {
                long id = entry.optLong("id");
                if (id <= afterId) continue;
                if (entries.length() >= limit) break;
                entries.put(entry);
                nextId = id;
            }
            dropped = droppedNetworkLogs;
            if (clear) {
                NETWORK_LOGS.clear();
            }
        }
        return GuestBridgeUi.value(new JSONObject()
                .put("entries", entries)
                .put("next_id", nextId)
                .put("dropped", dropped));
    }

    private static Set<String> stringSet(JSONArray array) {
        if (array == null || array.length() == 0) return Collections.emptySet();
        Set<String> set = new HashSet<>();
        for (int i = 0; i < array.length(); i++) {
            String value = array.optString(i, null);
            if (value != null && !value.isEmpty()) set.add(value);
        }
        return Collections.unmodifiableSet(set);
    }

    private static List<NetworkRule> parseRules(JSONArray array) {
        if (array == null || array.length() == 0) return Collections.emptyList();
        List<NetworkRule> rules = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            JSONObject obj = array.optJSONObject(i);
            if (obj == null) continue;
            Map<String, String> headers = new LinkedHashMap<>();
            JSONObject rawHeaders = obj.optJSONObject("headers");
            if (rawHeaders != null) {
                Iterator<String> keys = rawHeaders.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    headers.put(key, rawHeaders.optString(key, ""));
                }
            }
            rules.add(new NetworkRule(
                    obj.optString("id", ""),
                    obj.optString("url_contains", ""),
                    obj.optString("host", ""),
                    obj.optString("method", ""),
                    obj.optInt("status_code", 200),
                    headers,
                    obj.optString("body", ""),
                    obj.optInt("delay_ms", 0),
                    obj.optBoolean("fail_io", false)
            ));
        }
        return Collections.unmodifiableList(rules);
    }

    private static void recordNetworkEvent(String method, String url, int statusCode,
                                           long durationMs, boolean stubbed, String ruleId, String error) {
        if (!networkCapture && !stubbed && error == null) return;
        try {
            String boundedUrl = url == null ? "" : (url.length() > 512 ? url.substring(0, 512) : url);
            JSONObject entry = new JSONObject()
                    .put("timestamp_ms", System.currentTimeMillis())
                    .put("method", method == null ? "GET" : method)
                    .put("url", boundedUrl)
                    .put("status_code", statusCode)
                    .put("duration_ms", durationMs)
                    .put("stubbed", stubbed);
            if (ruleId != null && !ruleId.isEmpty()) entry.put("rule_id", ruleId);
            if (error != null && !error.isEmpty()) {
                entry.put("error", error.length() > 200 ? error.substring(0, 200) : error);
            }
            synchronized (NETWORK_LOGS) {
                if (NETWORK_LOGS.size() >= MAX_NETWORK_LOGS) {
                    NETWORK_LOGS.removeFirst();
                    droppedNetworkLogs++;
                }
                entry.put("id", ++networkSequence);
                NETWORK_LOGS.addLast(entry);
            }
        } catch (Exception ignored) {}
    }

    private static void installHttpFactory() {
        if (!FACTORY_INSTALLED.compareAndSet(false, true)) return;
        try {
            Field handlerField = URL.class.getDeclaredField("handler");
            handlerField.setAccessible(true);
            final URLStreamHandler httpDelegate = (URLStreamHandler) handlerField.get(new URL("http://localhost"));
            final URLStreamHandler httpsDelegate = (URLStreamHandler) handlerField.get(new URL("https://localhost"));
            if (httpDelegate == null || httpsDelegate == null) return;

            final Method openConn = URLStreamHandler.class.getDeclaredMethod("openConnection", URL.class);
            openConn.setAccessible(true);
            final Method openConnProxy = URLStreamHandler.class.getDeclaredMethod("openConnection", URL.class, Proxy.class);
            openConnProxy.setAccessible(true);

            URL.setURLStreamHandlerFactory(new URLStreamHandlerFactory() {
                @Override
                public URLStreamHandler createURLStreamHandler(String protocol) {
                    if ("http".equalsIgnoreCase(protocol)) {
                        return new InterceptingHandler(httpDelegate, openConn, openConnProxy, false);
                    }
                    if ("https".equalsIgnoreCase(protocol)) {
                        return new InterceptingHandler(httpsDelegate, openConn, openConnProxy, true);
                    }
                    return null;
                }
            });
        } catch (Throwable ignored) {
            // Do not crash guest startup if a factory is already installed or handler reflection is blocked.
        }
    }

    private static final class InterceptingHandler extends URLStreamHandler {
        private final URLStreamHandler delegate;
        private final Method openConn;
        private final Method openConnProxy;
        private final boolean https;

        InterceptingHandler(URLStreamHandler delegate, Method openConn, Method openConnProxy, boolean https) {
            this.delegate = delegate;
            this.openConn = openConn;
            this.openConnProxy = openConnProxy;
            this.https = https;
        }

        @Override
        protected URLConnection openConnection(URL url) throws IOException {
            return openInternal(url, null);
        }

        @Override
        protected URLConnection openConnection(URL url, Proxy proxy) throws IOException {
            return openInternal(url, proxy);
        }

        private URLConnection openInternal(URL url, Proxy proxy) throws IOException {
            boolean pluginNet = isActiveGuest() && (networkCapture || networkOffline || !networkRules.isEmpty());
            boolean scriptNet = !scriptNetworkRules.isEmpty();
            if (!pluginNet && !scriptNet) {
                return invokeDelegate(url, proxy);
            }
            if (https) {
                return new InterceptingHttpsConnection(url, proxy, delegate, openConn, openConnProxy);
            }
            return new InterceptingHttpConnection(url, proxy, delegate, openConn, openConnProxy);
        }

        private URLConnection invokeDelegate(URL url, Proxy proxy) throws IOException {
            try {
                return (URLConnection) (proxy == null
                        ? openConn.invoke(delegate, url)
                        : openConnProxy.invoke(delegate, url, proxy));
            } catch (Exception e) {
                if (e.getCause() instanceof IOException) throw (IOException) e.getCause();
                throw new IOException("Failed to open connection", e);
            }
        }
    }

    private static final class ConnectionCore {
        private final URL url;
        private final Proxy proxy;
        private final URLStreamHandler delegate;
        private final Method openConn;
        private final Method openConnProxy;
        private final HttpURLConnection owner;

        private HttpURLConnection real;
        private NetworkRule stubRule;
        private byte[] stubBytes;
        private boolean ruleChecked;
        private boolean executed;
        private boolean logged;
        private long startedMs;
        private IOException pendingError;

        ConnectionCore(HttpURLConnection owner, URL url, Proxy proxy, URLStreamHandler delegate,
                       Method openConn, Method openConnProxy) {
            this.owner = owner;
            this.url = url;
            this.proxy = proxy;
            this.delegate = delegate;
            this.openConn = openConn;
            this.openConnProxy = openConnProxy;
        }

        synchronized HttpURLConnection ensureReal() throws IOException {
            if (real == null) {
                try {
                    real = (HttpURLConnection) (proxy == null
                            ? openConn.invoke(delegate, url)
                            : openConnProxy.invoke(delegate, url, proxy));
                } catch (Exception e) {
                    if (e.getCause() instanceof IOException) throw (IOException) e.getCause();
                    throw new IOException("Failed to open real connection", e);
                }
            }
            return real;
        }

        synchronized void matchStubOrOffline() throws IOException {
            if (pendingError != null) throw pendingError;
            if (ruleChecked) return;
            ruleChecked = true;
            startedMs = SystemClock.elapsedRealtime();
            String method = owner.getRequestMethod();
            if (isNetworkOffline()) {
                pendingError = new IOException("Bridge simulated offline mode");
                executed = true;
                recordNetworkEvent(method, url.toString(), -1, 0, true, "offline", pendingError.getMessage());
                throw pendingError;
            }
            NetworkRule matched = isActiveGuest() ? matchNetworkRule(networkRules, method, url.toString(), url.getHost()) : null;
            if (matched == null && !scriptNetworkRules.isEmpty()) {
                matched = matchNetworkRule(scriptNetworkRules, method, url.toString(), url.getHost());
            }
            if (matched != null) {
                stubRule = matched;
            }
        }

        synchronized void prepareConnect() throws IOException {
            matchStubOrOffline();
            if (stubRule != null) {
                return;
            }
            ensureReal().connect();
        }

        synchronized OutputStream outputStream() throws IOException {
            matchStubOrOffline();
            if (stubRule != null) {
                return new java.io.ByteArrayOutputStream();
            }
            return ensureReal().getOutputStream();
        }

        synchronized void evaluateResponse() throws IOException {
            if (executed) {
                if (pendingError != null) throw pendingError;
                return;
            }
            matchStubOrOffline();
            executed = true;
            String method = owner.getRequestMethod();
            if (stubRule != null) {
                if (stubRule.delayMs > 0) {
                    SystemClock.sleep(Math.min(10_000, stubRule.delayMs));
                }
                long elapsed = SystemClock.elapsedRealtime() - startedMs;
                if (stubRule.failIo) {
                    pendingError = new IOException("Bridge simulated IO failure for rule " + stubRule.id);
                    recordNetworkEvent(method, url.toString(), -1, elapsed, true, stubRule.id, pendingError.getMessage());
                    throw pendingError;
                }
                stubBytes = stubRule.body.getBytes(StandardCharsets.UTF_8);
                recordNetworkEvent(method, url.toString(), stubRule.statusCode, elapsed, true, stubRule.id, null);
                return;
            }
            HttpURLConnection delegateConn = ensureReal();
            try {
                int code = delegateConn.getResponseCode();
                if (!logged) {
                    logged = true;
                    recordNetworkEvent(method, url.toString(), code,
                            SystemClock.elapsedRealtime() - startedMs, false, null, null);
                }
            } catch (IOException e) {
                if (!logged) {
                    logged = true;
                    recordNetworkEvent(method, url.toString(), -1,
                            SystemClock.elapsedRealtime() - startedMs, false, null, e.getMessage());
                }
                pendingError = e;
                throw e;
            }
        }

        int responseCode() throws IOException {
            evaluateResponse();
            return stubRule != null ? stubRule.statusCode : ensureReal().getResponseCode();
        }

        String responseMessage() throws IOException {
            evaluateResponse();
            return stubRule != null ? ("HTTP " + stubRule.statusCode) : ensureReal().getResponseMessage();
        }

        InputStream inputStream() throws IOException {
            evaluateResponse();
            if (stubRule != null) {
                if (stubRule.statusCode >= 400) throw new IOException("HTTP " + stubRule.statusCode);
                return new ByteArrayInputStream(stubBytes == null ? new byte[0] : stubBytes);
            }
            return ensureReal().getInputStream();
        }

        InputStream errorStream() {
            if (!executed) {
                try { evaluateResponse(); } catch (IOException ignored) {}
            }
            if (stubRule != null) {
                if (!stubRule.failIo && stubRule.statusCode >= 400) {
                    return new ByteArrayInputStream(stubBytes == null ? new byte[0] : stubBytes);
                }
                return null;
            }
            return real != null ? real.getErrorStream() : null;
        }

        String headerField(String name) {
            if (!executed) {
                try { evaluateResponse(); } catch (IOException ignored) {}
            }
            if (stubRule != null) {
                if (stubRule.failIo) return null;
                if ("content-length".equalsIgnoreCase(name) && stubBytes != null) {
                    return Integer.toString(stubBytes.length);
                }
                for (Map.Entry<String, String> entry : stubRule.headers.entrySet()) {
                    if (entry.getKey().equalsIgnoreCase(name)) return entry.getValue();
                }
                return null;
            }
            return real != null ? real.getHeaderField(name) : null;
        }

        Map<String, List<String>> headerFields() {
            if (!executed) {
                try { evaluateResponse(); } catch (IOException ignored) {}
            }
            if (stubRule != null) {
                if (stubRule.failIo) return Collections.emptyMap();
                Map<String, List<String>> map = new LinkedHashMap<>();
                for (Map.Entry<String, String> entry : stubRule.headers.entrySet()) {
                    map.put(entry.getKey(), Collections.singletonList(entry.getValue()));
                }
                if (stubBytes != null) {
                    map.put("Content-Length", Collections.singletonList(Integer.toString(stubBytes.length)));
                }
                return map;
            }
            return real != null ? real.getHeaderFields() : Collections.emptyMap();
        }
    }

    private static final class InterceptingHttpConnection extends HttpURLConnection {
        private final ConnectionCore core;

        InterceptingHttpConnection(URL url, Proxy proxy, URLStreamHandler delegate,
                                   Method openConn, Method openConnProxy) {
            super(url);
            this.core = new ConnectionCore(this, url, proxy, delegate, openConn, openConnProxy);
        }

        private HttpURLConnection realOrNull() {
            try { return core.ensureReal(); } catch (IOException ignored) { return null; }
        }

        @Override public void connect() throws IOException { core.prepareConnect(); }
        @Override public void disconnect() { if (core.real != null) core.real.disconnect(); }
        @Override public boolean usingProxy() { return core.real != null && core.real.usingProxy(); }
        @Override public int getResponseCode() throws IOException { return core.responseCode(); }
        @Override public String getResponseMessage() throws IOException { return core.responseMessage(); }
        @Override public InputStream getInputStream() throws IOException { return core.inputStream(); }
        @Override public InputStream getErrorStream() { return core.errorStream(); }
        @Override public String getHeaderField(String name) { return core.headerField(name); }
        @Override public Map<String, List<String>> getHeaderFields() { return core.headerFields(); }

        @Override
        public OutputStream getOutputStream() throws IOException {
            return core.outputStream();
        }

        @Override
        public void setRequestMethod(String method) throws ProtocolException {
            super.setRequestMethod(method);
            HttpURLConnection r = realOrNull();
            if (r != null) r.setRequestMethod(method);
        }

        @Override
        public void setRequestProperty(String key, String value) {
            super.setRequestProperty(key, value);
            HttpURLConnection r = realOrNull();
            if (r != null) r.setRequestProperty(key, value);
        }

        @Override
        public void addRequestProperty(String key, String value) {
            super.addRequestProperty(key, value);
            HttpURLConnection r = realOrNull();
            if (r != null) r.addRequestProperty(key, value);
        }

        @Override
        public void setDoOutput(boolean dooutput) {
            super.setDoOutput(dooutput);
            HttpURLConnection r = realOrNull();
            if (r != null) r.setDoOutput(dooutput);
        }

        @Override
        public void setConnectTimeout(int timeout) {
            super.setConnectTimeout(timeout);
            HttpURLConnection r = realOrNull();
            if (r != null) r.setConnectTimeout(timeout);
        }

        @Override
        public void setReadTimeout(int timeout) {
            super.setReadTimeout(timeout);
            HttpURLConnection r = realOrNull();
            if (r != null) r.setReadTimeout(timeout);
        }

        @Override
        public void setInstanceFollowRedirects(boolean followRedirects) {
            super.setInstanceFollowRedirects(followRedirects);
            HttpURLConnection r = realOrNull();
            if (r != null) r.setInstanceFollowRedirects(followRedirects);
        }

        @Override
        public Permission getPermission() throws IOException {
            return core.real != null ? core.real.getPermission() : super.getPermission();
        }
    }

    private static final class InterceptingHttpsConnection extends HttpsURLConnection {
        private final ConnectionCore core;

        InterceptingHttpsConnection(URL url, Proxy proxy, URLStreamHandler delegate,
                                    Method openConn, Method openConnProxy) {
            super(url);
            this.core = new ConnectionCore(this, url, proxy, delegate, openConn, openConnProxy);
        }

        private HttpsURLConnection realHttpsOrNull() {
            try {
                HttpURLConnection r = core.ensureReal();
                return r instanceof HttpsURLConnection ? (HttpsURLConnection) r : null;
            } catch (IOException ignored) {
                return null;
            }
        }

        @Override public void connect() throws IOException { core.prepareConnect(); }
        @Override public void disconnect() { if (core.real != null) core.real.disconnect(); }
        @Override public boolean usingProxy() { return core.real != null && core.real.usingProxy(); }
        @Override public int getResponseCode() throws IOException { return core.responseCode(); }
        @Override public String getResponseMessage() throws IOException { return core.responseMessage(); }
        @Override public InputStream getInputStream() throws IOException { return core.inputStream(); }
        @Override public InputStream getErrorStream() { return core.errorStream(); }
        @Override public String getHeaderField(String name) { return core.headerField(name); }
        @Override public Map<String, List<String>> getHeaderFields() { return core.headerFields(); }

        @Override
        public OutputStream getOutputStream() throws IOException {
            return core.outputStream();
        }

        @Override
        public String getCipherSuite() {
            HttpsURLConnection r = realHttpsOrNull();
            return r != null ? r.getCipherSuite() : "TLS_AES_128_GCM_SHA256";
        }

        @Override
        public Certificate[] getLocalCertificates() {
            HttpsURLConnection r = realHttpsOrNull();
            return r != null ? r.getLocalCertificates() : null;
        }

        @Override
        public Certificate[] getServerCertificates() throws SSLPeerUnverifiedException {
            HttpsURLConnection r = realHttpsOrNull();
            return r != null ? r.getServerCertificates() : new Certificate[0];
        }

        @Override
        public void setHostnameVerifier(HostnameVerifier v) {
            super.setHostnameVerifier(v);
            HttpsURLConnection r = realHttpsOrNull();
            if (r != null) r.setHostnameVerifier(v);
        }

        @Override
        public void setSSLSocketFactory(SSLSocketFactory sf) {
            super.setSSLSocketFactory(sf);
            HttpsURLConnection r = realHttpsOrNull();
            if (r != null) r.setSSLSocketFactory(sf);
        }

        @Override
        public void setRequestMethod(String method) throws ProtocolException {
            super.setRequestMethod(method);
            HttpsURLConnection r = realHttpsOrNull();
            if (r != null) r.setRequestMethod(method);
        }

        @Override
        public void setRequestProperty(String key, String value) {
            super.setRequestProperty(key, value);
            HttpsURLConnection r = realHttpsOrNull();
            if (r != null) r.setRequestProperty(key, value);
        }

        @Override
        public void addRequestProperty(String key, String value) {
            super.addRequestProperty(key, value);
            HttpsURLConnection r = realHttpsOrNull();
            if (r != null) r.addRequestProperty(key, value);
        }

        @Override
        public void setDoOutput(boolean dooutput) {
            super.setDoOutput(dooutput);
            HttpsURLConnection r = realHttpsOrNull();
            if (r != null) r.setDoOutput(dooutput);
        }

        @Override
        public void setConnectTimeout(int timeout) {
            super.setConnectTimeout(timeout);
            HttpsURLConnection r = realHttpsOrNull();
            if (r != null) r.setConnectTimeout(timeout);
        }

        @Override
        public void setReadTimeout(int timeout) {
            super.setReadTimeout(timeout);
            HttpsURLConnection r = realHttpsOrNull();
            if (r != null) r.setReadTimeout(timeout);
        }

        @Override
        public void setInstanceFollowRedirects(boolean followRedirects) {
            super.setInstanceFollowRedirects(followRedirects);
            HttpsURLConnection r = realHttpsOrNull();
            if (r != null) r.setInstanceFollowRedirects(followRedirects);
        }
    }
}
