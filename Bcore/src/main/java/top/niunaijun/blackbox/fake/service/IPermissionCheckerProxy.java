package top.niunaijun.blackbox.fake.service;

import android.content.pm.PackageManager;

import java.lang.reflect.Method;

import top.niunaijun.blackbox.bridge.GuestBridgePlugins;

public class IPermissionCheckerProxy extends SimpleSystemServiceProxy {
    public IPermissionCheckerProxy() {
        super("permission_checker", "android.permission.IPermissionChecker$Stub");
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if ("checkPermission".equals(method.getName()) && args != null && args.length > 0 && args[0] instanceof String) {
            Integer override = GuestBridgePlugins.checkPermissionOverride((String) args[0]);
            if (override != null) {
                return override == PackageManager.PERMISSION_GRANTED ? 0 : 2;
            }
        }
        return super.invoke(proxy, method, args);
    }
}
