package top.niunaijun.blackbox.fake.service;

import android.content.Context;

public class IClipboardProxy extends SimpleSystemServiceProxy {
    public IClipboardProxy() {
        super(Context.CLIPBOARD_SERVICE, "android.content.IClipboard$Stub");
    }
}
