package top.niunaijun.blackbox.bridge;

import org.json.JSONObject;

import java.util.Iterator;

/** Overrides for the test fixtures managed by the runner. */
final class BridgeTestHooks {
    private Boolean locationEnabled;
    private Boolean offlineEnabled;
    private JSONObject savedLocation;

    static boolean validUpdate(JSONObject args) {
        Iterator<String> keys = args.keys();
        while (keys.hasNext()) {
            switch (keys.next()) {
                case "scope": case "hook": case "enabled": case "location": break;
                default: return false;
            }
        }
        String hook = args.optString("hook");
        if (!(args.opt("scope") instanceof String) || !(args.opt("enabled") instanceof Boolean)) return false;
        if ("offline".equals(hook)) return !args.has("location");
        if (!"mock_location".equals(hook)) return false;
        if (!args.has("location")) return true;
        JSONObject point = args.optJSONObject("location");
        return point != null && point.length() == 2
                && point.opt("latitude") instanceof Number && point.opt("longitude") instanceof Number
                && Math.abs(point.optDouble("latitude")) <= 90 && Math.abs(point.optDouble("longitude")) <= 180;
    }

    boolean update(JSONObject args, JSONObject base) throws Exception {
        if (!validUpdate(args)) return false;
        boolean enabled = args.getBoolean("enabled");
        if ("offline".equals(args.getString("hook"))) {
            offlineEnabled = enabled;
            return true;
        }
        JSONObject point = args.optJSONObject("location");
        if (point == null) point = savedLocation != null ? savedLocation : base.optJSONObject("mock_location");
        if (point == null && enabled) return false;
        savedLocation = point;
        locationEnabled = enabled;
        return true;
    }

    JSONObject applyTo(JSONObject base) throws Exception {
        JSONObject effective = new JSONObject(base.toString());
        if (Boolean.FALSE.equals(locationEnabled)) {
            effective.remove("mock_location");
        } else if (Boolean.TRUE.equals(locationEnabled)) {
            effective.put("mock_location", savedLocation);
        }
        if (offlineEnabled != null) {
            JSONObject network = effective.optJSONObject("network");
            if (network == null && offlineEnabled) {
                network = new JSONObject();
                effective.put("network", network);
            }
            if (network != null) network.put("offline", offlineEnabled);
        }
        return effective;
    }

    JSONObject nextLaunch(JSONObject base) throws Exception {
        JSONObject next = fixtureState(applyTo(base));
        if (savedLocation != null) next.put("saved_location", savedLocation);
        return next;
    }

    static JSONObject fixtureState(JSONObject config) throws Exception {
        JSONObject network = config.optJSONObject("network");
        return new JSONObject().put("mock_location", config.optJSONObject("mock_location") != null)
                .put("offline", network != null && network.optBoolean("offline", false))
                .put("saved_location", config.optJSONObject("mock_location"));
    }

    static boolean matchesNextLaunch(JSONObject running, JSONObject next) {
        if (running.optBoolean("offline") != next.optBoolean("offline")
                || running.optBoolean("mock_location") != next.optBoolean("mock_location")) return false;
        if (!next.optBoolean("mock_location")) return true;
        JSONObject loadedPoint = running.optJSONObject("location");
        JSONObject nextPoint = next.optJSONObject("saved_location");
        return loadedPoint != null && nextPoint != null
                && loadedPoint.optDouble("latitude") == nextPoint.optDouble("latitude")
                && loadedPoint.optDouble("longitude") == nextPoint.optDouble("longitude");
    }
}
