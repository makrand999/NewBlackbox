package top.niunaijun.blackbox.fake.service;

public class IGameManagerProxy extends SimpleSystemServiceProxy {
    public IGameManagerProxy() {
        super("game", "android.app.IGameManagerService$Stub");
    }
}
