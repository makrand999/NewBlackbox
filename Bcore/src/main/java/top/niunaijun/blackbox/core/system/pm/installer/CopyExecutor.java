package top.niunaijun.blackbox.core.system.pm.installer;


import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.pm.BPackageSettings;
import top.niunaijun.blackbox.entity.pm.InstallOption;
import top.niunaijun.blackbox.utils.FileUtils;
import top.niunaijun.blackbox.utils.NativeUtils;


public class CopyExecutor implements Executor {

    @Override
    public int exec(BPackageSettings ps, InstallOption option, int userId) {
        try {
            if (!option.isFlag(InstallOption.FLAG_SYSTEM)) {
                List<File> allApks = new ArrayList<>();
                if (ps.pkg.baseCodePath != null) {
                    allApks.add(new File(ps.pkg.baseCodePath));
                }
                if (ps.pkg.splitCodePaths != null) {
                    for (String splitPath : ps.pkg.splitCodePaths) {
                        if (splitPath != null && !splitPath.isEmpty()) {
                            allApks.add(new File(splitPath));
                        }
                    }
                }
                NativeUtils.copyNativeLib(allApks, BEnvironment.getAppLibDir(ps.pkg.packageName));
            }
        } catch (Exception e) {
            e.printStackTrace();
            return -1;
        }
        if (option.isFlag(InstallOption.FLAG_STORAGE)) {
            
            File origFile = new File(ps.pkg.baseCodePath);
            File newFile = BEnvironment.getBaseApkDir(ps.pkg.packageName);
            try {
                if (option.isFlag(InstallOption.FLAG_URI_FILE)) {
                    boolean b = FileUtils.renameTo(origFile, newFile);
                    if (!b) {
                        FileUtils.copyFile(origFile, newFile);
                    }
                } else {
                    FileUtils.copyFile(origFile, newFile);
                }
                newFile.setReadOnly();
                
                ps.pkg.baseCodePath = newFile.getAbsolutePath();

                if (ps.pkg.splitCodePaths != null && ps.pkg.splitCodePaths.length > 0) {
                    File appDir = BEnvironment.getAppDir(ps.pkg.packageName);
                    List<String> copiedSplits = new ArrayList<>(ps.pkg.splitCodePaths.length);
                    for (int i = 0; i < ps.pkg.splitCodePaths.length; i++) {
                        String splitPath = ps.pkg.splitCodePaths[i];
                        if (splitPath == null || splitPath.isEmpty()) {
                            continue;
                        }
                        File origSplit = new File(splitPath);
                        if (!origSplit.exists() || !origSplit.isFile()) {
                            continue;
                        }
                        String targetName = origSplit.getName();
                        if (!targetName.endsWith(".apk")) {
                            targetName = "split_" + i + ".apk";
                        }
                        File newSplit = new File(appDir, targetName);
                        FileUtils.copyFile(origSplit, newSplit);
                        newSplit.setReadOnly();
                        copiedSplits.add(newSplit.getAbsolutePath());
                    }
                    ps.pkg.splitCodePaths = copiedSplits.toArray(new String[0]);
                }
            } catch (IOException e) {
                e.printStackTrace();
                return -1;
            }
        } else if (option.isFlag(InstallOption.FLAG_SYSTEM)) {
            
        }
        return 0;
    }
}
