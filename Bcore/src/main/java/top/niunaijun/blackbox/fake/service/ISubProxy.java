package top.niunaijun.blackbox.fake.service;

public class ISubProxy extends SimpleSystemServiceProxy {
    public ISubProxy() {
        super("isub", "com.android.internal.telephony.ISub$Stub");
    }
}
