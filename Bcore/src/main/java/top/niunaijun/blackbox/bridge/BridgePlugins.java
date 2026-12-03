package top.niunaijun.blackbox.bridge;

import android.content.Context;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.entity.location.BLocation;
import top.niunaijun.blackbox.fake.frameworks.BLocationManager;

final class BridgePlugins {
    private static final Set<String> TOP_KEYS = new HashSet<>(Arrays.asList(
            "mock_location", "permissions", "network", "biometric"));
    private static final Set<String> PERMISSION_MODES = new HashSet<>(Arrays.asList(
            "auto_grant", "auto_deny", "custom"));
    private static final Set<String> BIOMETRIC_MODES = new HashSet<>(Arrays.asList(
            "succeed", "fail", "cancel", "none"));

    private BridgePlugins() {}

    static JSONObject validate(JSONObject config) throws Exception {
        JSONObject result = new JSONObject();
        if (config == null || config.length() == 0) return result;

        Iterator<String> keys = config.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (!TOP_KEYS.contains(key)) {
                throw new IllegalArgumentException("Unknown bridge plugin: " + key);
            }
        }

        if (config.has("mock_location")) {
            JSONObject location = config.optJSONObject("mock_location");
            if (location == null) throw new IllegalArgumentException("Invalid mock_location");
            double latitude = location.getDouble("latitude");
            double longitude = location.getDouble("longitude");
            if (!Double.isFinite(latitude) || Math.abs(latitude) > 90
                    || !Double.isFinite(longitude) || Math.abs(longitude) > 180) {
                throw new IllegalArgumentException("Invalid mock location coordinates");
            }
            JSONObject cleanLocation = new JSONObject().put("latitude", latitude).put("longitude", longitude);
            if (location.has("accuracy") && !location.isNull("accuracy")) {
                double accuracy = location.getDouble("accuracy");
                if (!Double.isFinite(accuracy) || accuracy < 0 || accuracy > 100_000) {
                    throw new IllegalArgumentException("Invalid mock location accuracy");
                }
                cleanLocation.put("accuracy", accuracy);
            }
            result.put("mock_location", cleanLocation);
        }

        if (config.has("permissions")) {
            JSONObject permissions = config.optJSONObject("permissions");
            if (permissions == null) throw new IllegalArgumentException("Invalid permissions plugin");
            String mode = permissions.optString("mode", "");
            if (!PERMISSION_MODES.contains(mode)) {
                throw new IllegalArgumentException("Invalid permissions mode");
            }
            JSONObject cleanPermissions = new JSONObject().put("mode", mode);
            if (permissions.has("grant")) cleanPermissions.put("grant", validateStringArray(permissions.optJSONArray("grant"), 64, 128));
            if (permissions.has("deny")) cleanPermissions.put("deny", validateStringArray(permissions.optJSONArray("deny"), 64, 128));
            result.put("permissions", cleanPermissions);
        }

        if (config.has("network")) {
            JSONObject network = config.optJSONObject("network");
            if (network == null) throw new IllegalArgumentException("Invalid network plugin");
            JSONObject cleanNetwork = new JSONObject();
            cleanNetwork.put("capture", network.optBoolean("capture", false));
            cleanNetwork.put("offline", network.optBoolean("offline", false));
            if (network.has("rules")) {
                JSONArray rules = network.optJSONArray("rules");
                if (rules == null || rules.length() > 32) {
                    throw new IllegalArgumentException("Invalid network rules");
                }
                JSONArray cleanRules = new JSONArray();
                for (int i = 0; i < rules.length(); i++) {
                    JSONObject rule = rules.optJSONObject(i);
                    if (rule == null) throw new IllegalArgumentException("Invalid network rule entry");
                    int statusCode = rule.optInt("status_code", 200);
                    int delayMs = rule.optInt("delay_ms", 0);
                    String body = rule.optString("body", "");
                    String urlContains = rule.optString("url_contains", "");
                    String host = rule.optString("host", "");
                    String method = rule.optString("method", "");
                    String id = rule.optString("id", "rule-" + i);
                    if (statusCode < 100 || statusCode > 599 || delayMs < 0 || delayMs > 10_000
                            || body.length() > 65536 || urlContains.length() > 256
                            || host.length() > 128 || method.length() > 16 || id.length() > 64) {
                        throw new IllegalArgumentException("Invalid network rule values");
                    }
                    JSONObject cleanRule = new JSONObject()
                            .put("id", id)
                            .put("url_contains", urlContains)
                            .put("host", host)
                            .put("method", method)
                            .put("status_code", statusCode)
                            .put("body", body)
                            .put("delay_ms", delayMs)
                            .put("fail_io", rule.optBoolean("fail_io", false));
                    if (rule.has("headers")) {
                        JSONObject headers = rule.optJSONObject("headers");
                        if (headers == null || headers.length() > 16) {
                            throw new IllegalArgumentException("Invalid rule headers");
                        }
                        JSONObject cleanHeaders = new JSONObject();
                        Iterator<String> hKeys = headers.keys();
                        while (hKeys.hasNext()) {
                            String hk = hKeys.next();
                            String hv = headers.optString(hk, "");
                            if (hk.length() > 64 || hv.length() > 512) {
                                throw new IllegalArgumentException("Invalid rule header entry");
                            }
                            cleanHeaders.put(hk, hv);
                        }
                        cleanRule.put("headers", cleanHeaders);
                    }
                    cleanRules.put(cleanRule);
                }
                cleanNetwork.put("rules", cleanRules);
            }
            result.put("network", cleanNetwork);
        }

        if (config.has("biometric")) {
            JSONObject bio = config.optJSONObject("biometric");
            if (bio == null) throw new IllegalArgumentException("Invalid biometric plugin");
            String mode = bio.optString("mode", "");
            if (!BIOMETRIC_MODES.contains(mode)) {
                throw new IllegalArgumentException("Invalid biometric mode");
            }
            JSONObject cleanBio = new JSONObject().put("mode", mode);
            if (bio.has("error_code")) cleanBio.put("error_code", bio.getInt("error_code"));
            if (bio.has("error_message")) {
                String msg = bio.optString("error_message", "");
                if (msg.length() > 200) throw new IllegalArgumentException("Invalid biometric message");
                cleanBio.put("error_message", msg);
            }
            result.put("biometric", cleanBio);
        }

        return result;
    }

    private static JSONArray validateStringArray(JSONArray array, int maxLen, int maxItemLen) {
        if (array == null || array.length() > maxLen) {
            throw new IllegalArgumentException("Invalid string array");
        }
        JSONArray out = new JSONArray();
        for (int i = 0; i < array.length(); i++) {
            String value = array.optString(i, "");
            if (value.isEmpty() || value.length() > maxItemLen) {
                throw new IllegalArgumentException("Invalid array entry");
            }
            out.put(value);
        }
        return out;
    }

    static void apply(int userId, String pkg, JSONObject config) throws Exception {
        JSONObject location = config == null ? null : config.optJSONObject("mock_location");
        BLocationManager manager = BLocationManager.get();
        if (location == null) {
            manager.setPattern(userId, pkg, BLocationManager.CLOSE_MODE);
        } else {
            manager.setLocation(userId, pkg, new BLocation(location.getDouble("latitude"), location.getDouble("longitude")));
            manager.setPattern(userId, pkg, BLocationManager.OWN_MODE);
        }

        Context context = BlackBoxCore.getContext();
        if (context == null) return;
        File dir = BridgePolicy.directory(context);
        String filename = GuestBridgePlugins.configFilename(userId);
        if (config == null || config.length() == 0) {
            new AtomicFile(new File(dir, filename)).delete();
            return;
        }
        JSONObject persisted = new JSONObject(config.toString());
        if (pkg != null && !pkg.isEmpty()) persisted.put("package_name", pkg);
        BridgePolicy.write(dir, filename, persisted);
    }

    static void clear(int userId, String pkg) {
        BLocationManager.get().setPattern(userId, pkg, BLocationManager.CLOSE_MODE);
        Context context = BlackBoxCore.getContext();
        if (context != null) {
            new AtomicFile(new File(BridgePolicy.directory(context), GuestBridgePlugins.configFilename(userId))).delete();
        }
    }
}
