package top.niunaijun.blackbox.bridge;

import android.app.Application;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;

final class GuestBridgeMemory {
    private static final String OPT_IN = "top.niunaijun.blackbox.TEST_MEMORY";
    private static final String PROVIDER = "getBlackBoxTestMemoryRegions";
    private static final int MAX_BYTES = 16 * 1024;
    private static final int MAX_REGIONS = 32;
    private static final int MAX_ENCODED = 4 * ((MAX_BYTES + 2) / 3);

    private GuestBridgeMemory() {}

    static boolean handles(String command) {
        return "memory_list".equals(command) || "memory_dump".equals(command)
                || "memory_read".equals(command) || "memory_write".equals(command);
    }

    static Bundle execute(String command, JSONObject args, String windowId, long deadline) throws Exception {
        Application application = BActivityThread.getApplication();
        ApplicationInfo info = BlackBoxCore.getBPackageManager().getApplicationInfo(
                BActivityThread.getAppPackageName(), PackageManager.GET_META_DATA, BActivityThread.getUserId());
        if (application == null || info == null || (info.flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0
                || info.metaData == null || !info.metaData.getBoolean(OPT_IN)) {
            return GuestBridgeUi.error("unsupported");
        }

        Map<String, byte[]> regions = regions(application);
        if (regions == null) return GuestBridgeUi.error("unsupported");
        if (SystemClock.elapsedRealtime() >= deadline) return GuestBridgeUi.error("deadline_exceeded");

        JSONObject response = new JSONObject().put("window_id", windowId);
        if ("memory_list".equals(command)) {
            JSONArray entries = new JSONArray();
            for (Map.Entry<String, byte[]> region : regions.entrySet()) {
                entries.put(new JSONObject().put("region", region.getKey())
                        .put("size_bytes", region.getValue().length));
            }
            return GuestBridgeUi.value(response.put("regions", entries));
        }

        String name = args.optString("region");
        byte[] buffer = regions.get(name);
        if (buffer == null) return GuestBridgeUi.error("memory_region_not_found");
        boolean write = "memory_write".equals(command);
        boolean dump = "memory_dump".equals(command);
        byte[] replacement = write ? decode(args.optString("data_base64")) : null;
        int offset = dump ? 0 : boundedInteger(args, "offset");
        int length = dump ? buffer.length : write ? (replacement == null ? -1 : replacement.length)
                : boundedInteger(args, "length");
        if (offset < 0 || length < 1 || offset > buffer.length || length > buffer.length - offset) {
            return GuestBridgeUi.error("memory_range_invalid");
        }

        response.put("region", name).put("offset", offset).put("length", length);
        byte[] snapshot = null;
        synchronized (buffer) {
            if (SystemClock.elapsedRealtime() >= deadline) return GuestBridgeUi.error("deadline_exceeded");
            if (write) {
                System.arraycopy(replacement, 0, buffer, offset, length);
            } else {
                snapshot = Arrays.copyOfRange(buffer, offset, offset + length);
            }
        }
        if (write) return GuestBridgeUi.value(response.put("written", length));
        return GuestBridgeUi.value(response.put("data_base64", Base64.encodeToString(snapshot, Base64.NO_WRAP)));
    }

    private static Map<String, byte[]> regions(Application application) throws Exception {
        Method provider;
        try {
            provider = application.getClass().getMethod(PROVIDER);
        } catch (NoSuchMethodException absent) {
            return null;
        }
        if (Modifier.isStatic(provider.getModifiers()) || !Map.class.isAssignableFrom(provider.getReturnType())) return null;
        Object result = provider.invoke(application);
        if (!(result instanceof Map)) return null;
        Map<?, ?> exposed = (Map<?, ?>) result;
        if (exposed.size() > MAX_REGIONS) return null;
        Map<String, byte[]> regions = new TreeMap<>();
        for (Map.Entry<?, ?> entry : exposed.entrySet()) {
            if (!(entry.getKey() instanceof String) || !(entry.getValue() instanceof byte[])) return null;
            String name = (String) entry.getKey();
            byte[] data = (byte[]) entry.getValue();
            if (!name.matches("[A-Za-z0-9_.-]{1,64}") || data.length < 1 || data.length > MAX_BYTES) return null;
            regions.put(name, data);
            if (regions.size() > MAX_REGIONS) return null;
        }
        return regions;
    }

    private static int boundedInteger(JSONObject args, String key) {
        Object value = args.opt(key);
        if (!(value instanceof Integer) && !(value instanceof Long)) return -1;
        long number = ((Number) value).longValue();
        return number >= 0 && number <= MAX_BYTES ? (int) number : -1;
    }

    private static byte[] decode(String encoded) {
        if (encoded.isEmpty() || encoded.length() > MAX_ENCODED || encoded.length() % 4 != 0) return null;
        try {
            byte[] decoded = Base64.decode(encoded, Base64.NO_WRAP);
            if (decoded.length < 1 || decoded.length > MAX_BYTES
                    || !encoded.equals(Base64.encodeToString(decoded, Base64.NO_WRAP))) return null;
            return decoded;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }
}
