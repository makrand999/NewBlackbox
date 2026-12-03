package top.niunaijun.blackbox.fake.service;

import java.lang.reflect.Method;

import top.niunaijun.blackbox.bridge.GuestBridgePlugins;

public class IBiometricServiceProxy extends SimpleSystemServiceProxy {
    public IBiometricServiceProxy() {
        super("biometric", "android.hardware.biometrics.IBiometricService$Stub");
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (GuestBridgePlugins.isBiometricActive()) {
            String name = method.getName();
            String mode = GuestBridgePlugins.getBiometricMode();
            if ("canAuthenticate".equals(name)) {
                return "none".equals(mode) ? 11 : 0;
            }
            if ("hasBiometrics".equals(name)) {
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
