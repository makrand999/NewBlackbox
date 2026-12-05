package top.niunaijun.blackbox.bridge;

import android.os.Bundle;

interface IBridgeTestHooks {
    // Keep requests synchronous so the broker can resolve the Binder caller process.
    Bundle request(String method, String arguments);
}
