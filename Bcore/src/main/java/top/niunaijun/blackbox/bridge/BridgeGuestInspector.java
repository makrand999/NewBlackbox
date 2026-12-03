package top.niunaijun.blackbox.bridge;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.ProcessRecord;

final class BridgeGuestInspector {
    private static final int MAX_SPLITS = 32;
    private static final int MAX_ENTRIES = 100_000;
    private static final int MAX_LIBRARIES = 40;

    private BridgeGuestInspector() {}

    static JSONObject inspect(PackageInfo metadata, int userId, List<ProcessRecord> records, long deadline)
            throws Exception {
        ApplicationInfo app = metadata.applicationInfo;
        String packageName = metadata.packageName;
        String[] compatibleAbis = BlackBoxCore.is64Bit() ? Build.SUPPORTED_64_BIT_ABIS : Build.SUPPORTED_32_BIT_ABIS;
        Set<String> packagedAbis = new TreeSet<>();
        JSONObject base = archive(app.sourceDir, packagedAbis, deadline);
        JSONArray splits = new JSONArray();
        String[] splitPaths = app.splitSourceDirs == null ? new String[0] : app.splitSourceDirs;
        String[] splitNames = metadata.splitNames == null ? new String[0] : metadata.splitNames;
        int splitCount = Math.max(splitPaths.length, splitNames.length);
        for (int i = 0; i < Math.min(splitCount, MAX_SPLITS) && SystemClock.elapsedRealtime() < deadline; i++) {
            JSONObject split = archive(i < splitPaths.length ? splitPaths[i] : null, packagedAbis, deadline);
            if (i < splitNames.length) split.put("split_name", splitNames[i]);
            splits.put(split);
        }

        boolean complete = "readable".equals(base.getString("status")) && splits.length() == splitCount;
        int incompleteSplits = splitCount - splits.length();
        for (int i = 0; i < splits.length(); i++) {
            if (!"readable".equals(splits.getJSONObject(i).getString("status"))) incompleteSplits++;
        }
        complete &= incompleteSplits == 0;
        Object nativeMatch = JSONObject.NULL;
        if (complete && !packagedAbis.isEmpty()) {
            nativeMatch = Arrays.stream(compatibleAbis).anyMatch(packagedAbis::contains);
        }

        JSONArray processes = new JSONArray();
        for (ProcessRecord record : records) {
            if (record.userId != userId || !packageName.equals(record.getPackageName())) continue;
            processes.put(new JSONObject().put("process_name", record.processName).put("pid", record.pid)
                    .put("attached", record.bActivityThread != null && record.bActivityThread.asBinder().isBinderAlive()));
        }

        return new JSONObject().put("package_name", packageName).put("user_id", userId)
                .put("version_code", metadata.getLongVersionCode())
                .put("version_name", metadata.versionName == null ? JSONObject.NULL : metadata.versionName)
                .put("target_sdk", app.targetSdkVersion)
                .put("debuggable", (app.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0)
                .put("base_apk", base).put("splits", splits).put("recorded_split_count", splitCount)
                .put("incomplete_split_count", incompleteSplits)
                .put("native_scan_complete", complete).put("packaged_native_abis", new JSONArray(packagedAbis))
                .put("compatible_process_abis", new JSONArray(Arrays.asList(compatibleAbis)))
                .put("native_abi_match", nativeMatch).put("processes", processes)
                .put("storage", new JSONObject()
                        .put("obb", directory(BEnvironment.getExternalObbDir(packageName, userId), ".obb", deadline))
                        .put("data_present", isDirectory(BEnvironment.getDataDir(packageName, userId)))
                        .put("native_libs", app.nativeLibraryDir == null ? JSONObject.NULL
                                : directory(new File(app.nativeLibraryDir), ".so", deadline)));
    }

    private static JSONObject archive(String path, Set<String> packagedAbis, long deadline) throws Exception {
        JSONObject result = new JSONObject();
        if (path == null || path.isEmpty()) return result.put("status", "path_missing");
        File apk = new File(path);
        if (!apk.isFile()) return result.put("status", "file_missing");
        result.put("size_bytes", apk.length());

        Set<String> abis = new TreeSet<>();
        Set<String> libraries = new TreeSet<>();
        int count = 0;
        boolean complete = true;
        try (ZipFile zip = new ZipFile(apk)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            for (int visited = 0; entries.hasMoreElements(); visited++) {
                if (visited >= MAX_ENTRIES || SystemClock.elapsedRealtime() >= deadline) {
                    complete = false;
                    break;
                }
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (entry.isDirectory() || !name.startsWith("lib/") || !name.endsWith(".so")) continue;
                int separator = name.indexOf('/', 4);
                if (separator <= 4 || name.indexOf('/', separator + 1) != -1) continue;
                String abi = name.substring(4, separator);
                String library = name.substring(separator + 1);
                if (!abi.matches("[A-Za-z0-9_-]{1,24}")) continue;
                if (abis.size() < 32) abis.add(abi);
                if (libraries.size() < MAX_LIBRARIES && library.matches("[A-Za-z0-9._+-]{1,128}")) {
                    libraries.add(library);
                }
                count++;
            }
        } catch (IOException unavailable) {
            return result.put("status", "unreadable");
        }
        packagedAbis.addAll(abis);
        return result.put("status", complete ? "readable" : "scan_incomplete")
                .put("native_abis", new JSONArray(abis)).put("native_library_names", new JSONArray(libraries))
                .put("native_library_entry_count", count);
    }

    private static boolean isDirectory(File directory) {
        return Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    private static JSONObject directory(File directory, String suffix, long deadline) throws Exception {
        if (!isDirectory(directory)) return new JSONObject().put("present", false);
        int count = 0;
        long bytes = 0;
        boolean scanned = true;
        try (var files = Files.newDirectoryStream(directory.toPath())) {
            int visited = 0;
            for (var file : files) {
                if (++visited > 2048 || SystemClock.elapsedRealtime() >= deadline) {
                    scanned = false;
                    break;
                }
                if (!file.getFileName().toString().endsWith(suffix)
                        || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                bytes += Files.size(file);
                count++;
            }
        } catch (IOException | java.nio.file.DirectoryIteratorException unavailable) {
            scanned = false;
        }
        return new JSONObject().put("present", true).put("file_count", count)
                .put("bytes", bytes).put("scan_complete", scanned);
    }
}
