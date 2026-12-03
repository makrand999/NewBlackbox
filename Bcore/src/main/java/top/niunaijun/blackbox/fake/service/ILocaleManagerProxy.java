package top.niunaijun.blackbox.fake.service;

public class ILocaleManagerProxy extends SimpleSystemServiceProxy {
    public ILocaleManagerProxy() {
        super("locale", "android.app.ILocaleManager$Stub");
    }
}
