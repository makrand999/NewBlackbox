package top.niunaijun.blackbox.core;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class IOCoreStealthTest {

    @Test
    public void rewritesBlackboxAppDirAndSubpathsToDisplayAppDir() {
        String pkg = "com.example.guest";
        String realAppDir = "/data/user/0/top.niunaijun.blackbox/blackbox/data/app/com.example.guest";
        String displayAppDir = IOCore.getDisplayAppDir(pkg);
        assertEquals("/data/app/com.example.guest", displayAppDir);

        assertEquals(
                "/data/app/com.example.guest/base.apk",
                IOCore.rewriteAppSubPath(realAppDir + "/base.apk", realAppDir, displayAppDir, pkg)
        );
        assertEquals(
                "/data/app/com.example.guest/lib/arm64",
                IOCore.rewriteAppSubPath(realAppDir + "/lib/arm64", realAppDir, displayAppDir, pkg)
        );
        assertEquals(
                "/data/app/com.example.guest/split_config.arm64_v8a.apk",
                IOCore.rewriteAppSubPath(realAppDir + "/split_config.arm64_v8a.apk", realAppDir, displayAppDir, pkg)
        );
    }

    @Test
    public void rewritesMarkerFallbackAndLeavesSystemPathsUntouched() {
        String pkg = "com.example.guest";
        String displayAppDir = IOCore.getDisplayAppDir(pkg);

        assertEquals(
                "/data/app/com.example.guest/base.apk",
                IOCore.rewriteAppSubPath(
                        "/mnt/expand/uuid/blackbox/data/app/com.example.guest/base.apk",
                        "/other/path",
                        displayAppDir,
                        pkg
                )
        );
        assertEquals(
                "/system/app/WebView/WebView.apk",
                IOCore.rewriteAppSubPath("/system/app/WebView/WebView.apk", "/data/blackbox/app", displayAppDir, pkg)
        );
        assertNull(IOCore.rewriteAppSubPath(null, "/data/blackbox/app", displayAppDir, pkg));
        assertEquals("", IOCore.rewriteAppSubPath("", "/data/blackbox/app", displayAppDir, pkg));
    }
}
