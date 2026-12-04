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
            String perm = (String) args[0];
            Integer override = GuestBridgePlugins.checkPermissionOverride(perm);
            if (override != null) {
                return override == PackageManager.PERMISSION_GRANTED ? 0 : 2;
            }
            if ("android.permission.FAKE_PACKAGE_SIGNATURE".equals(perm)) {
                return 0;
            }
        }
        return super.invoke(proxy, method, args);
    }
}
