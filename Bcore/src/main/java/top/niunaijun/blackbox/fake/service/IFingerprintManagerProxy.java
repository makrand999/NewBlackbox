package top.niunaijun.blackbox.fake.service;

import android.content.Context;

import java.lang.reflect.Method;

import top.niunaijun.blackbox.bridge.GuestBridgePlugins;
import top.niunaijun.blackbox.fake.service.base.PkgMethodProxy;


public class IFingerprintManagerProxy extends SimpleSystemServiceProxy {
    public IFingerprintManagerProxy() {
        super(Context.FINGERPRINT_SERVICE, "android.hardware.fingerprint.IFingerprintService$Stub");
    }

    @Override
    protected void onBindMethod() {
        super.onBindMethod();
        addMethodHook(new PkgMethodProxy("isHardwareDetected"));
        addMethodHook(new PkgMethodProxy("hasEnrolledFingerprints"));
        addMethodHook(new PkgMethodProxy("authenticate"));
        addMethodHook(new PkgMethodProxy("cancelAuthentication"));
        addMethodHook(new PkgMethodProxy("getEnrolledFingerprints"));
        addMethodHook(new PkgMethodProxy("getAuthenticatorId"));
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (GuestBridgePlugins.isBiometricActive()) {
            String name = method.getName();
            String mode = GuestBridgePlugins.getBiometricMode();
            if ("isHardwareDetected".equals(name) || "hasEnrolledFingerprints".equals(name)) {
                return !"none".equals(mode);
            }
            if ("authenticate".equals(name)) {
                GuestBridgePlugins.simulateBiometricAuth(args);
                Class<?> ret = method.getReturnType();
                if (ret == long.class || ret == Long.class) return 1L;
                if (ret == int.class || ret == Integer.class) return 0;
                if (ret == boolean.class || ret == Boolean.class) return true;
                return null;
            }
        }
        return super.invoke(proxy, method, args);
    }
}
