package top.niunaijun.blackbox.bridge;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.AtomicFile;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public final class BridgePolicy {
    public static final int FIRST_USER = 10000;
    public static final int LAST_USER = 19999;
    public static final int REQUEST = 1;
    public static final String ACTION_TEST_HOOKS = "top.niunaijun.blackbox.bridge.TEST_HOOKS";
    public static final String ACTION_RESTART_GUEST = "top.niunaijun.blackbox.bridge.RESTART_GUEST";
    public static final String EXTRA_PACKAGE_NAME = "package_name";
    public static final String EXTRA_USER_ID = "user_id";

    private BridgePolicy() {}

    public static boolean isTestUser(int userId) {
        return userId >= FIRST_USER && userId <= LAST_USER;
    }

    public static boolean isTestHookCommand(String command) {
        return "list_test_hooks".equals(command) || "set_test_hook".equals(command)
                || "stop_test_guest".equals(command) || "restart_test_guest".equals(command);
    }

    public static boolean canLaunchInBackground(Context context) {
        return context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                && Settings.canDrawOverlays(context);
    }

    public static File directory(Context context) {
        return new File(context.getNoBackupFilesDir(), "test-bridge");
    }

    public static void setRunnerVisible(Context context, boolean visible) {
        File directory = directory(context);
        try {
            write(directory, "runner", new JSONObject()
                    .put("boot", bootCount(context))
                    .put("expires", visible ? SystemClock.elapsedRealtime() + 4500 : 0));
        } catch (Exception e) {
            new AtomicFile(new File(directory, "runner")).delete();
        }
    }

    public static boolean runnerVisible(Context context) {
        JSONObject runner = read(directory(context), "runner");
        return runner.optInt("boot", -2) == bootCount(context) &&
                runner.optLong("expires") > SystemClock.elapsedRealtime();
    }

    private static int bootCount(Context context) {
        return Settings.Global.getInt(context.getContentResolver(), "boot_count", -1);
    }

    static JSONObject read(File directory, String name) {
        try {
            return new JSONObject(new String(new AtomicFile(new File(directory, name)).readFully(),
                    StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    static void write(File directory, String name, JSONObject value) throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Bridge storage unavailable");
        AtomicFile file = new AtomicFile(new File(directory, name));
        FileOutputStream output = file.startWrite();
        try {
            output.write(value.toString().getBytes(StandardCharsets.UTF_8));
            file.finishWrite(output);
        } catch (IOException e) {
            file.failWrite(output);
            throw e;
        }
    }
}
