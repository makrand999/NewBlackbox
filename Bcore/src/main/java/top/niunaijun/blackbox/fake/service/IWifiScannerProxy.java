package top.niunaijun.blackbox.fake.service;

public class IWifiScannerProxy extends SimpleSystemServiceProxy {

    public IWifiScannerProxy() {
        super("wifiscanner", "android.net.wifi.IWifiScanner$Stub");
    }
}
