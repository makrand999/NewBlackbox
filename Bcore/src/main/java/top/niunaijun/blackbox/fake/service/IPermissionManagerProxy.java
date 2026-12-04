package top.niunaijun.blackbox.fake.service;

import android.content.pm.PackageManager;

import java.lang.reflect.Method;

import black.android.app.BRActivityThread;
import black.android.app.BRContextImpl;
import black.android.os.BRServiceManager;
import black.android.permission.BRIPermissionManagerStub;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.fake.hook.BinderInvocationStub;
import top.niunaijun.blackbox.fake.hook.MethodHook;
import top.niunaijun.blackbox.fake.service.base.PkgMethodProxy;
import top.niunaijun.blackbox.fake.service.base.ValueMethodProxy;
import top.niunaijun.blackbox.utils.MethodParameterUtils;
import top.niunaijun.blackbox.utils.Reflector;
import top.niunaijun.blackbox.utils.compat.BuildCompat;


public class IPermissionManagerProxy extends BinderInvocationStub {
    public static final String TAG = "IPermissionManagerProxy";

    private static final String P = "permissionmgr";

    public IPermissionManagerProxy() {
        super(BRServiceManager.get().getService(P));
    }

    @Override
    protected Object getWho() {
        return BRIPermissionManagerStub.get().asInterface(BRServiceManager.get().getService(P));
    }

    @Override
    protected void inject(Object baseInvocation, Object proxyInvocation) {
        replaceSystemService("permissionmgr");
        BRActivityThread.getWithException()._set_sPermissionManager(proxyInvocation);
        
    }

    @Override
    protected void onBindMethod() {
        super.onBindMethod();
        addMethodHook(new ValueMethodProxy("addPermissionAsync", true));
        addMethodHook(new ValueMethodProxy("addPermission", true));
        addMethodHook(new ValueMethodProxy("performDexOpt", true));
        addMethodHook(new ValueMethodProxy("performDexOptIfNeeded", false));
        addMethodHook(new ValueMethodProxy("performDexOptSecondary", true));
        addMethodHook(new ValueMethodProxy("addOnPermissionsChangeListener", 0));
        addMethodHook(new ValueMethodProxy("removeOnPermissionsChangeListener", 0));
        addMethodHook(new ValueMethodProxy("checkDeviceIdentifierAccess", false));
        addMethodHook(new CheckPermissionHook("checkPermission", true));
        addMethodHook(new CheckPermissionHook("checkUidPermission", false));
        addMethodHook(new MethodHook() {
            @Override
            protected String getMethodName() {
                return "shouldShowRequestPermissionRationale";
            }

            @Override
            protected Object hook(Object who, Method method, Object[] args) throws Throwable {
                if (top.niunaijun.blackbox.bridge.GuestBridgePlugins.hasPermissionPolicy() && args != null) {
                    for (Object arg : args) {
                        if (arg instanceof String
                                && top.niunaijun.blackbox.bridge.GuestBridgePlugins.checkPermissionOverride((String) arg) != null) {
                            return false;
                        }
                    }
                }
                MethodParameterUtils.replaceFirstAppPkg(args);
                return method.invoke(who, args);
            }
        });
        if (BuildCompat.isOreo()) {
            addMethodHook(new ValueMethodProxy("notifyDexLoad", 0));
            addMethodHook(new ValueMethodProxy("notifyPackageUse", 0));
            addMethodHook(new ValueMethodProxy("setInstantAppCookie", false));
            addMethodHook(new ValueMethodProxy("isInstantApp", false));
        }
    }

    private static final class CheckPermissionHook extends MethodHook {
        private final String methodName;
        private final boolean replacePkg;

        CheckPermissionHook(String methodName, boolean replacePkg) {
            this.methodName = methodName;
            this.replacePkg = replacePkg;
        }

        @Override
        protected String getMethodName() {
            return methodName;
        }

        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            if (args != null && args.length > 0 && args[0] instanceof String) {
                String perm = (String) args[0];
                Integer override = top.niunaijun.blackbox.bridge.GuestBridgePlugins.checkPermissionOverride(perm);
                if (override != null) {
                    return override;
                }
                if ("android.permission.FAKE_PACKAGE_SIGNATURE".equals(perm)) {
                    return PackageManager.PERMISSION_GRANTED;
                }
            }
            if (replacePkg) {
                if (args != null && args.length > 1 && args[1] instanceof String) {
                    String pkg = (String) args[1];
                    if (BlackBoxCore.getBPackageManager().isInstalled(pkg, top.niunaijun.blackbox.app.BActivityThread.getUserId())) {
                        args[1] = BlackBoxCore.getHostPkg();
                    }
                }
                MethodParameterUtils.replaceFirstAppPkg(args);
            }
            return method.invoke(who, args);
        }
    }

    @Override
    public boolean isBadEnv() {
        return false;
    }

}
