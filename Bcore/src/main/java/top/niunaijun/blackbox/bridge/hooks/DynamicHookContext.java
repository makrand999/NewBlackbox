package top.niunaijun.blackbox.bridge.hooks;

import android.content.Context;

import org.json.JSONObject;

import top.niunaijun.blackbox.fake.hook.IInjectHook;
import top.niunaijun.blackbox.fake.hook.MethodHook;

/**
 * Runtime context passed to {@link DynamicHookModule#install(DynamicHookContext)}.
 */
public final class DynamicHookContext {
    private final String moduleId;
    private final String packageName;
    private final int userId;
    private final String processName;
    private final String hostPackageName;
    private final Context hostContext;
    private final Context packageContext;
    private final ClassLoader guestClassLoader;
    private final JSONObject config;

    public DynamicHookContext(String moduleId, String packageName, int userId, String processName,
                              String hostPackageName, Context hostContext, Context packageContext,
                              ClassLoader guestClassLoader, JSONObject config) {
        this.moduleId = moduleId;
        this.packageName = packageName;
        this.userId = userId;
        this.processName = processName;
        this.hostPackageName = hostPackageName;
        this.hostContext = hostContext;
        this.packageContext = packageContext;
        this.guestClassLoader = guestClassLoader;
        this.config = config == null ? new JSONObject() : config;
    }

    public String getModuleId() {
        return moduleId;
    }

    public String getPackageName() {
        return packageName;
    }

    public int getUserId() {
        return userId;
    }

    public String getProcessName() {
        return processName;
    }

    public String getHostPackageName() {
        return hostPackageName;
    }

    public Context getHostContext() {
        return hostContext;
    }

    public Context getPackageContext() {
        return packageContext;
    }

    public ClassLoader getGuestClassLoader() {
        return guestClassLoader;
    }

    public JSONObject getConfig() {
        return config;
    }

    /**
     * Registers and immediately injects a custom {@link IInjectHook} into {@code HookManager}.
     */
    public void registerHook(IInjectHook hook) {
        DynamicHookRuntime.registerInjectorHook(hook);
    }

    /**
     * Attaches a {@link MethodHook} to an existing hooked system service (matched by either
     * Android {@code ServiceManager} name such as {@code "activity"} / {@code "package"} or
     * proxy simple class name such as {@code "IActivityManagerProxy"}). If the service is not
     * yet hooked in {@code ServiceManager}, installs a dynamic proxy wrapper for it.
     */
    public boolean addServiceMethodHook(String serviceOrProxyName, String methodName, MethodHook hook) {
        return DynamicHookRuntime.attachServiceMethodHook(serviceOrProxyName, methodName, hook);
    }

    /**
     * Registers an interceptor invoked whenever a bound service delivers its {@link android.os.IBinder}.
     */
    public void addBoundBinderInterceptor(BoundBinderInterceptor interceptor) {
        DynamicHookRuntime.addBoundBinderInterceptor(interceptor);
    }

    public void log(String message) {
        DynamicHookRuntime.logModule(moduleId, message);
    }

    public void recordEvent(String eventType, String detail) {
        DynamicHookRuntime.recordEvent(moduleId, eventType, detail);
    }
}
