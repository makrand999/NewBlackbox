package top.niunaijun.blackbox.fake.service;

import android.content.Context;

import java.lang.reflect.Method;

import black.android.app.BRIAlarmManagerStub;
import black.android.os.BRServiceManager;
import top.niunaijun.blackbox.fake.hook.BinderInvocationStub;
import top.niunaijun.blackbox.fake.hook.MethodHook;
import top.niunaijun.blackbox.fake.hook.ProxyMethod;
import top.niunaijun.blackbox.utils.AttributionSourceUtils;
import top.niunaijun.blackbox.utils.MethodParameterUtils;


public class IAlarmManagerProxy extends BinderInvocationStub {

    public IAlarmManagerProxy() {
        super(BRServiceManager.get().getService(Context.ALARM_SERVICE));
    }

    @Override
    protected Object getWho() {
        return BRIAlarmManagerStub.get().asInterface(BRServiceManager.get().getService(Context.ALARM_SERVICE));
    }

    @Override
    protected void inject(Object baseInvocation, Object proxyInvocation) {
        replaceSystemService(Context.ALARM_SERVICE);
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        MethodParameterUtils.replaceFirstAppPkg(args);
        AttributionSourceUtils.fixAttributionSourceInArgs(args);
        return super.invoke(proxy, method, args);
    }

    @ProxyMethod("set")
    public static class Set extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            MethodParameterUtils.replaceFirstAppPkg(args);
            AttributionSourceUtils.fixAttributionSourceInArgs(args);
            return method.invoke(who, args);
        }
    }

    @ProxyMethod("setExact")
    public static class SetExact extends Set {
    }

    @ProxyMethod("setWindow")
    public static class SetWindow extends Set {
    }

    @ProxyMethod("setRepeating")
    public static class SetRepeating extends Set {
    }

    @ProxyMethod("setInexactRepeating")
    public static class SetInexactRepeating extends Set {
    }

    @ProxyMethod("setExactAndAllowWhileIdle")
    public static class SetExactAndAllowWhileIdle extends Set {
    }

    @ProxyMethod("setAndAllowWhileIdle")
    public static class SetAndAllowWhileIdle extends Set {
    }

    @ProxyMethod("canScheduleExactAlarms")
    public static class CanScheduleExactAlarms extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            MethodParameterUtils.replaceFirstAppPkg(args);
            return method.invoke(who, args);
        }
    }

    @Override
    public boolean isBadEnv() {
        return false;
    }
}
