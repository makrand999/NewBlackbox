package top.niunaijun.blackbox.fake.service;


public class ISystemUpdateProxy extends SimpleSystemServiceProxy {
    public ISystemUpdateProxy() {
        super("system_update", "android.os.ISystemUpdateManager$Stub");
    }
}
