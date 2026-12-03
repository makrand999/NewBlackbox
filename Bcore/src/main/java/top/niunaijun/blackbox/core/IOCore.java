package top.niunaijun.blackbox.core;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;
import android.os.Process;
import android.text.TextUtils;

import java.io.File;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import top.niunaijun.blackbox.BlackBoxCore;

import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.utils.FileUtils;
import top.niunaijun.blackbox.utils.TrieTree;


@SuppressLint("SdCardPath")
public class IOCore {
    public static final String TAG = "IOCore";

    private static final IOCore sIOCore = new IOCore();
    private static final TrieTree mTrieTree = new TrieTree();
    private static final TrieTree sBlackTree = new TrieTree();
    private final Map<String, String> mRedirectMap = new LinkedHashMap<>();

    private static final Map<String, Map<String, String>> sCachePackageRedirect = new HashMap<>();

    public static IOCore get() {
        return sIOCore;
    }

    
    public void addRedirect(String origPath, String redirectPath) {
        addRedirectRule(origPath, redirectPath, false);
    }

    public void addRedirectRule(String origPath, String redirectPath, boolean isFile) {
        if (TextUtils.isEmpty(origPath) || TextUtils.isEmpty(redirectPath)
                || origPath.equals(redirectPath) || mRedirectMap.get(origPath) != null)
            return;

        mTrieTree.add(origPath);
        mRedirectMap.put(origPath, redirectPath);
        File redirectFile = new File(redirectPath);
        if (!redirectFile.exists()) {
            if (isFile) {
                File parent = redirectFile.getParentFile();
                if (parent != null && !parent.exists()) {
                    FileUtils.mkdirs(parent.getAbsolutePath());
                }
            } else {
                FileUtils.mkdirs(redirectPath);
            }
        }
        NativeCore.addIORule(origPath, redirectPath);
    }

    public void addBlackRedirect(String path) {
        if (TextUtils.isEmpty(path))
            return;
        sBlackTree.add(path);
    }

    public String redirectPath(String path) {
        if (TextUtils.isEmpty(path))
            return path;
        if (path.contains("/blackbox/")) {
            return path;
        }
        String search = sBlackTree.search(path);
        if (!TextUtils.isEmpty(search))
            return path;

        String key = mTrieTree.search(path);
        if (!TextUtils.isEmpty(key)) {
            String target = mRedirectMap.get(key);
            if (target != null) {
                path = target + path.substring(key.length());
            }
        }

        return path;
    }

    public File redirectPath(File path) {
        if (path == null)
            return null;
        String pathStr = path.getAbsolutePath();
        return new File(redirectPath(pathStr));
    }

    public String redirectPath(String path, Map<String, String> rule) {
        if (TextUtils.isEmpty(path))
            return path;

        String key = mTrieTree.search(path);
        if (!TextUtils.isEmpty(key)) {
            String target = rule.get(key);
            if (target != null) {
                path = target + path.substring(key.length());
            }
        }

        return path;
    }

    public File redirectPath(File path, Map<String, String> rule) {
        if (path == null)
            return null;
        String pathStr = path.getAbsolutePath();
        return new File(redirectPath(pathStr, rule));
    }

    public void enableRedirect(Context context) {
        String packageName = context != null ? context.getPackageName() : top.niunaijun.blackbox.app.BActivityThread.getAppPackageName();
        ApplicationInfo packageInfo = BlackBoxCore.getBPackageManager().getApplicationInfo(
                packageName, PackageManager.GET_META_DATA, top.niunaijun.blackbox.app.BActivityThread.getUserId());
        enableRedirect(packageName, packageInfo);
    }

    public void enableRedirect(String packageName, ApplicationInfo packageInfo) {
        Map<String, String> rule = new LinkedHashMap<>();
        Map<String, String> fileRule = new LinkedHashMap<>();
        Set<String> blackRule = new HashSet<>();

        try {
            if (packageInfo == null) {
                packageInfo = BlackBoxCore.getBPackageManager().getApplicationInfo(
                        packageName, PackageManager.GET_META_DATA, top.niunaijun.blackbox.app.BActivityThread.getUserId());
            }
            int systemUserId = BlackBoxCore.getHostUserId();
            int virtualUserId = top.niunaijun.blackbox.app.BActivityThread.getUserId();

            if (packageInfo != null) {
                rule.put(String.format("/data/data/%s/lib", packageName), packageInfo.nativeLibraryDir);
                rule.put(String.format("/data/user/%d/%s/lib", systemUserId, packageName), packageInfo.nativeLibraryDir);

                rule.put(String.format("/data/data/%s", packageName), packageInfo.dataDir);
                rule.put(String.format("/data/user/%d/%s", systemUserId, packageName), packageInfo.dataDir);

                String deDir = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !TextUtils.isEmpty(packageInfo.deviceProtectedDataDir)
                        ? packageInfo.deviceProtectedDataDir
                        : BEnvironment.getDeDataDir(packageName, virtualUserId).getAbsolutePath();
                rule.put(String.format("/data/user_de/%d/%s", systemUserId, packageName), deDir);

                if (virtualUserId != systemUserId) {
                    rule.put(String.format("/data/user/%d/%s/lib", virtualUserId, packageName), packageInfo.nativeLibraryDir);
                    rule.put(String.format("/data/user/%d/%s", virtualUserId, packageName), packageInfo.dataDir);
                    rule.put(String.format("/data/user_de/%d/%s", virtualUserId, packageName), deDir);
                }
            }

            File profilesRoot = new File(BEnvironment.getVirtualRoot(), "profiles");
            FileUtils.mkdirs(profilesRoot.getAbsolutePath());
            rule.put("/data/misc/profiles", profilesRoot.getAbsolutePath());

            File profilesCurDir = new File(profilesRoot, String.format("cur/%d/%s", virtualUserId, packageName));
            File profilesRefDir = new File(profilesRoot, String.format("ref/%d/%s", virtualUserId, packageName));
            FileUtils.mkdirs(profilesCurDir.getAbsolutePath());
            FileUtils.mkdirs(profilesRefDir.getAbsolutePath());
            rule.put(String.format("/data/misc/profiles/cur/%d/%s", virtualUserId, packageName), profilesCurDir.getAbsolutePath());
            rule.put(String.format("/data/misc/profiles/ref/%d/%s", virtualUserId, packageName), profilesRefDir.getAbsolutePath());
            if (systemUserId != virtualUserId) {
                rule.put(String.format("/data/misc/profiles/cur/%d/%s", systemUserId, packageName), profilesCurDir.getAbsolutePath());
                rule.put(String.format("/data/misc/profiles/ref/%d/%s", systemUserId, packageName), profilesRefDir.getAbsolutePath());
            }

            if (BlackBoxCore.getContext() != null && BlackBoxCore.getContext().getExternalCacheDir() != null) {
                File external = BEnvironment.getExternalUserDir(virtualUserId);

                rule.put("/sdcard", external.getAbsolutePath());
                rule.put("/mnt/sdcard", external.getAbsolutePath());
                rule.put("/storage/self/primary", external.getAbsolutePath());
                rule.put(String.format("/storage/emulated/%d", systemUserId), external.getAbsolutePath());
                if (virtualUserId != systemUserId) {
                    rule.put(String.format("/storage/emulated/%d", virtualUserId), external.getAbsolutePath());
                }

                blackRule.add("/sdcard/Pictures");
                blackRule.add("/mnt/sdcard/Pictures");
                blackRule.add("/storage/self/primary/Pictures");
                blackRule.add(String.format("/storage/emulated/%d/Pictures", systemUserId));
            }
            if (BlackBoxCore.get().isHideRoot()) {
                hideRoot(fileRule);
            }
            proc(fileRule);
        } catch (Exception e) {
            e.printStackTrace();
        }
        for (Map.Entry<String, String> entry : rule.entrySet()) {
            get().addRedirectRule(entry.getKey(), entry.getValue(), false);
        }
        for (Map.Entry<String, String> entry : fileRule.entrySet()) {
            get().addRedirectRule(entry.getKey(), entry.getValue(), true);
        }
        for (String s : blackRule) {
            get().addBlackRedirect(s);
        }
        NativeCore.enableIO();
    }

    private void hideRoot(Map<String, String> rule) {
        rule.put("/system/app/Superuser.apk", "/system/app/Superuser.apk-fake");
        rule.put("/sbin/su", "/sbin/su-fake");
        rule.put("/system/bin/su", "/system/bin/su-fake");
        rule.put("/system/xbin/su", "/system/xbin/su-fake");
        rule.put("/data/local/xbin/su", "/data/local/xbin/su-fake");
        rule.put("/data/local/bin/su", "/data/local/bin/su-fake");
        rule.put("/system/sd/xbin/su", "/system/sd/xbin/su-fake");
        rule.put("/system/bin/failsafe/su", "/system/bin/failsafe/su-fake");
        rule.put("/data/local/su", "/data/local/su-fake");
        rule.put("/su/bin/su", "/su/bin/su-fake");
    }

    private void proc(Map<String, String> rule) {
        int appPid = BlackBoxCore.getAppPid();
        int pid = Process.myPid();
        String selfProc = "/proc/self/";
        String proc = "/proc/" + pid + "/";

        String cmdline = new File(BEnvironment.getProcDir(appPid), "cmdline").getAbsolutePath();
        rule.put(proc + "cmdline", cmdline);
        rule.put(selfProc + "cmdline", cmdline);
    }
}
