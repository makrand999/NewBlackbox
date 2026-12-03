package top.niunaijun.blackbox.bridge;

import android.os.Process;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;

public final class BridgeCrashReport {
    private BridgeCrashReport() {}

    public static void record(Throwable error) {
        int userId = BActivityThread.getUserId();
        if (!BridgePolicy.isTestUser(userId) || error == null) return;
        try {
            JSONArray frames = new JSONArray();
            StackTraceElement[] trace = error.getStackTrace();
            for (int i = 0; i < Math.min(24, trace.length); i++) frames.put(trace[i].toString());
            BridgePolicy.write(BridgePolicy.directory(BlackBoxCore.getContext()), filename(userId, Process.myPid()),
                    new JSONObject().put("package_name", BActivityThread.getAppPackageName())
                            .put("exception", error.getClass().getName())
                            .put("timestamp_ms", System.currentTimeMillis()).put("frames", frames));
        } catch (Exception ignored) {}
    }

    static JSONObject consume(File directory, int userId, int pid) {
        String file = filename(userId, pid);
        JSONObject result = BridgePolicy.read(directory, file);
        new AtomicFile(new File(directory, file)).delete();
        return result;
    }

    private static String filename(int userId, int pid) {
        return "crash-" + userId + "-" + pid;
    }
}
