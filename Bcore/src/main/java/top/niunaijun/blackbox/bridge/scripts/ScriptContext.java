package top.niunaijun.blackbox.bridge.scripts;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;

import org.json.JSONObject;

import top.niunaijun.blackbox.bridge.hooks.BoundBinderInterceptor;
import top.niunaijun.blackbox.bridge.hooks.DynamicHookRuntime;
import top.niunaijun.blackbox.core.NativeCore;
import top.niunaijun.blackbox.fake.hook.IInjectHook;
import top.niunaijun.blackbox.fake.hook.MethodHook;

/**
 * Rich runtime API passed to compiled {@link ScriptModule} instances inside the guest process.
 */
public final class ScriptContext {
    public interface ActivityCallback {
        void onActivity(Activity activity);
    }

    public interface IntentInterceptor {
        /** Return false to block the intent, or true to allow (after optionally mutating it). */
        boolean onIntent(String phase, Intent intent);
    }

    private final String scriptId;
    private final String packageName;
    private final int userId;
    private final String processName;
    private final Context hostContext;
    private final Context packageContext;
    private final ClassLoader guestClassLoader;

    ScriptContext(String scriptId, String packageName, int userId, String processName,
                  Context hostContext, Context packageContext, ClassLoader guestClassLoader) {
        this.scriptId = scriptId;
        this.packageName = packageName;
        this.userId = userId;
        this.processName = processName;
        this.hostContext = hostContext;
        this.packageContext = packageContext;
        this.guestClassLoader = guestClassLoader;
    }

    public String getScriptId() {
        return scriptId;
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

    public Context getHostContext() {
        return hostContext;
    }

    public Context getPackageContext() {
        return packageContext;
    }

    public ClassLoader getGuestClassLoader() {
        return guestClassLoader;
    }

    /** Returns live user-configured settings for this script (re-reads latest values on reload). */
    public JSONObject getSettings() {
        return GuestScriptRuntime.getLiveSettings(scriptId);
    }

    public void registerHook(IInjectHook hook) {
        DynamicHookRuntime.registerInjectorHook(hook);
    }

    public boolean addServiceMethodHook(String serviceOrProxyName, String methodName, MethodHook hook) {
        return DynamicHookRuntime.attachServiceMethodHook(serviceOrProxyName, methodName, hook);
    }

    public void addBoundBinderInterceptor(BoundBinderInterceptor interceptor) {
        DynamicHookRuntime.addBoundBinderInterceptor(interceptor);
    }

    public boolean addNativeHook(String id, String library, String symbol, long offset, int action, long returnValue) {
        return NativeCore.registerScriptNativeHook(scriptId + ":" + id, library, symbol, offset, action, returnValue);
    }

    public void addUiRule(JSONObject uiRule) {
        ScriptUiEngine.addDynamicRule(scriptId, uiRule);
    }

    public void addSharedPrefsRule(JSONObject ruleConfig) {
        ScriptSharedPrefsHook.addDynamicRule(scriptId, ruleConfig);
    }

    public void addIntentInterceptor(IntentInterceptor interceptor) {
        GuestScriptRuntime.addIntentInterceptor(scriptId, interceptor);
    }

    public void onActivityCreated(ActivityCallback callback) {
        GuestScriptRuntime.addActivityCreatedCallback(scriptId, callback);
    }

    public void onActivityResumed(ActivityCallback callback) {
        GuestScriptRuntime.addActivityResumedCallback(scriptId, callback);
    }

    public void log(String message) {
        GuestScriptRuntime.logScript(scriptId, message);
    }

    public void recordEvent(String eventType, String detail) {
        GuestScriptRuntime.recordEvent(scriptId, eventType, detail);
    }

    public GuestJavaHookBridge.HookHandle hookJavaMethod(
            String className,
            String methodName,
            java.util.List<String> paramTypes,
            GuestJavaHookBridge.Callback callback) throws Exception {
        java.lang.reflect.Member member = GuestJavaHookBridge.resolveMember(
                guestClassLoader, className, methodName, paramTypes);
        return GuestJavaHookBridge.hook(scriptId, member, callback);
    }
}
