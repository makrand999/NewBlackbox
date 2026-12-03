package top.niunaijun.blackbox.fake.service;

import android.os.IBinder;

import java.lang.reflect.Method;

import black.android.os.BRServiceManager;
import top.niunaijun.blackbox.fake.hook.BinderInvocationStub;
import top.niunaijun.blackbox.utils.AttributionSourceUtils;
import top.niunaijun.blackbox.utils.MethodParameterUtils;
import top.niunaijun.blackbox.utils.Reflector;

/**
 * Shared BinderInvocationStub base for system services that require
 * AIDL Stub wrapping plus AttributionSource, callingPackage, and UID normalization.
 */
public abstract class SimpleSystemServiceProxy extends BinderInvocationStub {
    private final String mServiceName;
    private final String mStubClassName;

    protected SimpleSystemServiceProxy(String serviceName, String stubClassName) {
        super(BRServiceManager.get().getService(serviceName));
        mServiceName = serviceName;
        mStubClassName = stubClassName;
    }

    @Override
    protected Object getWho() {
        IBinder binder = BRServiceManager.get().getService(mServiceName);
        if (binder == null) {
            return null;
        }
        try {
            return Reflector.on(mStubClassName)
                    .method("asInterface", IBinder.class)
                    .call(binder);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Override
    protected void inject(Object baseInvocation, Object proxyInvocation) {
        replaceSystemService(mServiceName);
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (args != null) {
            AttributionSourceUtils.fixAttributionSourceInArgs(args);
            MethodParameterUtils.replaceFirstAppPkg(args);
            MethodParameterUtils.replaceLastUid(args);
        }
        return super.invoke(proxy, method, args);
    }

    @Override
    public boolean isBadEnv() {
        return false;
    }
}
