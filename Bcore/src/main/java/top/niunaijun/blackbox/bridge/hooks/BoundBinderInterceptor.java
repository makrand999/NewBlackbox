package top.niunaijun.blackbox.bridge.hooks;

import android.content.ComponentName;
import android.content.Intent;
import android.os.IBinder;

/**
 * Intercepts remote {@link IBinder} instances delivered to guest {@code ServiceConnection}s
 * (including host Google Play Services / Play Store / system bound services).
 */
public interface BoundBinderInterceptor {
    /**
     * Called when a bound service connects. Return {@code service} unchanged to pass through,
     * or return a wrapper {@link IBinder} to intercept {@code transact(...)} calls.
     */
    IBinder onServiceConnected(Intent intent, ComponentName name, IBinder service);
}
