package top.niunaijun.blackbox.core.env;

import android.content.ComponentName;
import android.content.Intent;
import android.os.Build;

import java.util.ArrayList;
import java.util.List;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;


public class AppSystemEnv {
    private static final List<String> sSystemPackages = new ArrayList<>();
    private static final List<String> sSuPackages = new ArrayList<>();

    private static final List<String> sPreInstallPackages = new ArrayList<>();

    static {
        sSystemPackages.add("android");
        sSystemPackages.add("com.google.android.webview");
        sSystemPackages.add("com.google.android.webview.dev");
        sSystemPackages.add("com.google.android.webview.beta");
        sSystemPackages.add("com.google.android.webview.canary");
        sSystemPackages.add("com.android.webview");
        sSystemPackages.add("com.android.camera");
        sSystemPackages.add("com.android.talkback");
        sSystemPackages.add("com.miui.gallery");

        sSystemPackages.add("com.google.android.inputmethod.latin");

        sSystemPackages.add("com.huawei.webview");

        sSystemPackages.add("com.coloros.safecenter");
        sSystemPackages.add("com.android.providers.downloads");
        sSystemPackages.add("com.android.providers.contacts");
        sSystemPackages.add("com.android.providers.calendar");
        sSystemPackages.add("com.android.documentsui");
        sSystemPackages.add("com.google.android.documentsui");
        sSystemPackages.add("com.android.permissioncontroller");
        sSystemPackages.add("com.android.chrome");

        sSuPackages.add("com.noshufou.android.su");
        sSuPackages.add("com.noshufou.android.su.elite");
        sSuPackages.add("eu.chainfire.supersu");
        sSuPackages.add("com.koushikdutta.superuser");
        sSuPackages.add("com.thirdparty.superuser");
        sSuPackages.add("com.yellowes.su");

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && Build.VERSION.SDK_INT < 29) {
            // Reserved for older Android overrides.
        }
    }

    public static boolean isOpenPackage(String packageName) {
        return sSystemPackages.contains(packageName) || isHostGooglePackage(packageName);
    }

    public static boolean isOpenPackage(ComponentName componentName) {
        return componentName != null && isOpenPackage(componentName.getPackageName());
    }

    /**
     * Returns {@code true} if {@code packageName} is one of the core Google / microG
     * Play Services package IDs ({@code com.google.android.gms}, {@code com.android.vending},
     * {@code com.google.android.gsf}).
     */
    public static boolean isGooglePackage(String packageName) {
        return "com.android.vending".equals(packageName)
                || "com.google.android.gms".equals(packageName)
                || "com.google.android.gsf".equals(packageName);
    }

    /**
     * Returns {@code true} when a virtual Google / microG package is installed inside
     * BlackBox for {@code userId}.
     */
    public static boolean isVirtualGooglePackageInstalled(String packageName, int userId) {
        if (!isGooglePackage(packageName) || userId < 0) {
            return false;
        }
        try {
            if (BlackBoxCore.get().isServerProcess()) {
                return top.niunaijun.blackbox.core.system.pm.BPackageManagerService.get()
                        .isInstalled(packageName, userId);
            }
            return BlackBoxCore.getBPackageManager().isInstalled(packageName, userId);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Returns {@code true} when {@code packageName} should be routed to the host phone's
     * Google Play Services instead of a virtualized in-container GMS / microG package.
     *
     * <p>If a virtual GMS / microG APK with that package name is installed in the active
     * virtual user, this returns {@code false} so all activity/service/provider/package
     * traffic routes to the virtualized microG inside BlackBox.</p>
     */
    public static boolean isHostGooglePackage(String packageName) {
        int userId = resolveActiveUserId();
        return isHostGooglePackage(packageName, userId);
    }

    public static boolean isHostGooglePackage(String packageName, int userId) {
        if (!isGooglePackage(packageName)) {
            return false;
        }
        return !isVirtualGooglePackageInstalled(packageName, userId);
    }

    private static int resolveActiveUserId() {
        try {
            if (BlackBoxCore.get().isBlackProcess()) {
                int uid = BActivityThread.getUserId();
                if (uid >= 0) return uid;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    public static boolean targetsHostGooglePackage(Intent intent) {
        if (intent == null) {
            return false;
        }
        if (intent.getComponent() == null && intent.getSelector() != null) {
            intent = intent.getSelector();
        }
        ComponentName component = intent.getComponent();
        String targetPkg = component == null ? intent.getPackage() : component.getPackageName();
        return isHostGooglePackage(targetPkg);
    }

    public static boolean isBlackPackage(String packageName) {
        if (BlackBoxCore.get().isHideRoot() && sSuPackages.contains(packageName)) {
            return true;
        }
        return false;
    }

    public static List<String> getPreInstallPackages() {
        return sPreInstallPackages;
    }
}
