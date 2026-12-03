package top.niunaijun.blackbox.bridge;

import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayDeque;

import top.niunaijun.blackbox.app.BActivityThread;

public final class GuestLaunchTrace {
    private static final int CAPACITY = 48;
    private static final ArrayDeque<JSONObject> EVENTS = new ArrayDeque<>();
    private static int recorded;

    private GuestLaunchTrace() {}

    public static void record(String stage, String component) {
        if (BActivityThread.getAppConfig() == null) return;
        try {
            String name = component == null || component.length() <= 160
                    ? component : component.substring(0, 160);
            JSONObject event = new JSONObject().put("stage", stage)
                    .put("elapsed_realtime_ms", SystemClock.elapsedRealtime())
                    .put("component", name == null ? JSONObject.NULL : name);
            synchronized (EVENTS) {
                if (EVENTS.size() == CAPACITY) EVENTS.removeFirst();
                EVENTS.addLast(event);
                recorded++;
            }
        } catch (JSONException ignored) {
            // Diagnostics must not interrupt guest startup.
        }
    }

    static JSONObject snapshot() throws JSONException {
        synchronized (EVENTS) {
            return new JSONObject().put("stages", new JSONArray(EVENTS))
                    .put("dropped_stages", recorded - EVENTS.size());
        }
    }
}
