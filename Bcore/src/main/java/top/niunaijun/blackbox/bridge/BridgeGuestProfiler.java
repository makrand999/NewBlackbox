package top.niunaijun.blackbox.bridge;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;
import android.os.Debug;
import android.os.Process;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.StructStat;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import top.niunaijun.blackbox.core.system.BProcessManagerService;
import top.niunaijun.blackbox.core.system.ProcessRecord;

public final class BridgeGuestProfiler {
    public static final int MAX_PROC_FILE_BYTES = 2 * 1024 * 1024;
    public static final int MAX_READ_CHUNK = 32 * 1024;
    public static final int MAX_LIST_ENTRIES = 2048;

    private static final int MAX_PROC_PATH_LENGTH = 256;
    private static final Pattern NUMERIC_ID = Pattern.compile("^[0-9]{1,10}$");

    private static final Set<String> ALLOWED_PROC_FILES = Collections.unmodifiableSet(
            new LinkedHashSet<>(Arrays.asList(
                    "status", "stat", "statm", "smaps_rollup", "smaps", "maps",
                    "cmdline", "comm", "oom_score", "oom_score_adj", "oom_adj",
                    "limits", "io", "sched", "schedstat", "wchan", "cgroup", "mountinfo"
            )));

    private static final Set<String> ALLOWED_TASK_FILES = Collections.unmodifiableSet(
            new LinkedHashSet<>(Arrays.asList(
                    "status", "stat", "statm", "comm", "sched", "schedstat", "wchan", "io"
            )));

    private static final List<String> ALLOWED_PROC_DIRS = Arrays.asList("fd", "fdinfo", "task");

    private BridgeGuestProfiler() {}

    public static String validateProcReadPath(String path) {
        if (path == null || path.isEmpty()) {
            throw new IllegalArgumentException("Proc read path must not be empty");
        }
        String[] parts = splitAndValidatePath(path);
        if (parts.length == 1) {
            if (ALLOWED_PROC_FILES.contains(parts[0])) return path;
        } else if (parts.length == 2) {
            if ("fdinfo".equals(parts[0]) && NUMERIC_ID.matcher(parts[1]).matches()) return path;
        } else if (parts.length == 3) {
            if ("task".equals(parts[0]) && NUMERIC_ID.matcher(parts[1]).matches()
                    && ALLOWED_TASK_FILES.contains(parts[2])) {
                return path;
            }
        }
        throw new IllegalArgumentException("Disallowed proc read path: " + path);
    }

    public static String validateProcListPath(String path) {
        if (path == null) {
            throw new IllegalArgumentException("Proc list path must not be null");
        }
        if (path.isEmpty()) return "";
        String[] parts = splitAndValidatePath(path);
        if (parts.length == 1) {
            if ("fd".equals(parts[0]) || "fdinfo".equals(parts[0]) || "task".equals(parts[0])) {
                return path;
            }
        } else if (parts.length == 2) {
            if ("task".equals(parts[0]) && NUMERIC_ID.matcher(parts[1]).matches()) {
                return path;
            }
        }
        throw new IllegalArgumentException("Disallowed proc list path: " + path);
    }

    private static String[] splitAndValidatePath(String path) {
        if (path.length() > MAX_PROC_PATH_LENGTH
                || path.startsWith("/") || path.endsWith("/")
                || path.contains("//") || path.contains("\\")) {
            throw new IllegalArgumentException("Invalid proc path: " + path);
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c < 32 || c == 127) {
                throw new IllegalArgumentException("Invalid control character in proc path");
            }
        }
        String[] parts = path.split("/", -1);
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                throw new IllegalArgumentException("Invalid segment in proc path: " + path);
            }
        }
        return parts;
    }

    public static Map<String, Long> parseProcStatus(String content) {
        Map<String, Long> result = new LinkedHashMap<>();
        if (content == null || content.isEmpty()) return result;
        String[] lines = content.split("\n");
        for (String rawLine : lines) {
            int colon = rawLine.indexOf(':');
            if (colon <= 0) continue;
            String key = rawLine.substring(0, colon).trim();
            String valueText = rawLine.substring(colon + 1).trim();
            String outKey;
            switch (key) {
                case "VmSize":
                    outKey = "vm_size_kb";
                    break;
                case "VmRSS":
                    outKey = "vm_rss_kb";
                    break;
                case "VmSwap":
                    outKey = "vm_swap_kb";
                    break;
                case "Threads":
                    outKey = "threads";
                    break;
                default:
                    continue;
            }
            Long parsed = parseLeadingLong(valueText);
            if (parsed != null) {
                result.put(outKey, parsed);
            }
        }
        return result;
    }

    private static Long parseLeadingLong(String valueText) {
        if (valueText == null || valueText.isEmpty()) return null;
        int end = 0;
        while (end < valueText.length() && !Character.isWhitespace(valueText.charAt(end))) {
            end++;
        }
        if (end == 0) return null;
        try {
            return Long.parseLong(valueText.substring(0, end));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static String formatDumpsysMeminfo(JSONObject meminfo) {
        if (meminfo == null) return "";
        StringBuilder out = new StringBuilder();
        out.append("Applications Memory Usage (in Kilobytes):\n");

        JSONArray processes = meminfo.optJSONArray("processes");
        if (processes != null && processes.length() > 0) {
            out.append("Total PSS by process:\n");
            for (int i = 0; i < processes.length(); i++) {
                JSONObject p = processes.optJSONObject(i);
                if (p == null) continue;
                out.append(String.format(Locale.US, "    %,8dK: %s (pid %d / %s)\n",
                        p.optLong("total_pss_kb", 0),
                        p.optString("process_name", "<unknown>"),
                        p.optInt("pid", 0),
                        p.optString("role", "guest")));
            }
            out.append('\n');

            for (int i = 0; i < processes.length(); i++) {
                JSONObject p = processes.optJSONObject(i);
                if (p == null) continue;
                appendProcessMeminfo(out, p);
            }
        } else {
            out.append("No matching same-UID processes running.\n\n");
        }

        JSONObject dev = meminfo.optJSONObject("device_memory");
        if (dev != null) {
            out.append(String.format(Locale.US,
                    "Total RAM: %,dK (free %,dK, threshold %,dK, low_memory=%s)\n",
                    dev.optLong("total_kb", 0),
                    dev.optLong("avail_kb", 0),
                    dev.optLong("threshold_kb", 0),
                    dev.optBoolean("low_memory", false)));
        }
        return out.toString();
    }

    private static void appendProcessMeminfo(StringBuilder out, JSONObject p) {
        int pid = p.optInt("pid", 0);
        String name = p.optString("process_name", "<unknown>");
        String pkg = p.optString("package_name", "");
        String role = p.optString("role", "guest");
        int userId = p.optInt("user_id", -1);
        out.append(String.format(Locale.US, "** MEMINFO in pid %d [%s] **", pid, name));
        if (!pkg.isEmpty()) {
            out.append(" (pkg=").append(pkg).append(", role=").append(role);
            if (userId >= 0) out.append(", user=").append(userId);
            out.append(')');
        }
        out.append('\n');

        out.append("                 Pss  Private  Private   Shared\n");
        out.append("               Total    Dirty    Clean    Dirty\n");
        out.append("              ------   ------   ------   ------\n");
        out.append(String.format(Locale.US, "  Native Heap %6d   %6d        0   %6d\n",
                p.optInt("native_pss_kb", 0),
                p.optInt("native_private_dirty_kb", 0),
                p.optInt("native_shared_dirty_kb", 0)));
        out.append(String.format(Locale.US, "  Dalvik Heap %6d   %6d        0   %6d\n",
                p.optInt("dalvik_pss_kb", 0),
                p.optInt("dalvik_private_dirty_kb", 0),
                p.optInt("dalvik_shared_dirty_kb", 0)));
        out.append(String.format(Locale.US, "        Other %6d   %6d   %6d   %6d\n",
                p.optInt("other_pss_kb", 0),
                p.optInt("other_private_dirty_kb", 0),
                p.optInt("total_private_clean_kb", 0),
                p.optInt("other_shared_dirty_kb", 0)));
        out.append(String.format(Locale.US, "        TOTAL %6d   %6d   %6d   %6d\n\n",
                p.optInt("total_pss_kb", 0),
                p.optInt("total_private_dirty_kb", 0),
                p.optInt("total_private_clean_kb", 0),
                p.optInt("total_shared_dirty_kb", 0)));

        JSONObject stats = p.optJSONObject("memory_stats");
        long javaHeap = statValue(stats, "summary.java-heap", p.optLong("dalvik_pss_kb", 0));
        long nativeHeap = statValue(stats, "summary.native-heap", p.optLong("native_pss_kb", 0));
        long code = statValue(stats, "summary.code", 0);
        long stack = statValue(stats, "summary.stack", 0);
        long graphics = statValue(stats, "summary.graphics", 0);
        long privateOther = statValue(stats, "summary.private-other", p.optLong("other_private_dirty_kb", 0));
        long system = statValue(stats, "summary.system", 0);
        long total = statValue(stats, "summary.total-pss", p.optLong("total_pss_kb", 0));
        long totalSwap = statValue(stats, "summary.total-swap", p.optLong("total_swappable_pss_kb", 0));

        out.append(" App Summary\n");
        out.append("                       Pss(KB)\n");
        out.append("                        ------\n");
        out.append(String.format(Locale.US, "           Java Heap: %8d\n", javaHeap));
        out.append(String.format(Locale.US, "         Native Heap: %8d\n", nativeHeap));
        out.append(String.format(Locale.US, "                Code: %8d\n", code));
        out.append(String.format(Locale.US, "               Stack: %8d\n", stack));
        out.append(String.format(Locale.US, "            Graphics: %8d\n", graphics));
        out.append(String.format(Locale.US, "       Private Other: %8d\n", privateOther));
        out.append(String.format(Locale.US, "              System: %8d\n\n", system));
        out.append(String.format(Locale.US, "               TOTAL: %8d       TOTAL SWAP PSS: %8d\n",
                total, totalSwap));

        StringBuilder procLine = new StringBuilder();
        if (p.has("vm_rss_kb")) procLine.append("  VmRSS: ").append(p.optLong("vm_rss_kb")).append(" kB");
        if (p.has("vm_size_kb")) procLine.append("  VmSize: ").append(p.optLong("vm_size_kb")).append(" kB");
        if (p.has("vm_swap_kb")) procLine.append("  VmSwap: ").append(p.optLong("vm_swap_kb")).append(" kB");
        if (p.has("threads")) procLine.append("  Threads: ").append(p.optLong("threads"));
        if (p.has("fd_count")) procLine.append("  FDs: ").append(p.optLong("fd_count"));
        if (p.has("oom_score_adj")) procLine.append("  oom_score_adj: ").append(p.optLong("oom_score_adj"));
        if (procLine.length() > 0) {
            out.append("\n Proc Status\n").append("   ").append(procLine.toString().trim()).append('\n');
        }
        out.append('\n');
    }

    private static long statValue(JSONObject stats, String key, long fallback) {
        if (stats == null || !stats.has(key)) return fallback;
        String raw = stats.optString(key, "");
        if (raw.isEmpty()) return fallback;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static final class ProcTarget {
        final int pid;
        final String processName;
        final String packageName;
        final int userId;
        final String role;
        final boolean attached;

        ProcTarget(int pid, String processName, String packageName, int userId, String role, boolean attached) {
            this.pid = pid;
            this.processName = processName == null ? "" : processName;
            this.packageName = packageName == null ? "" : packageName;
            this.userId = userId;
            this.role = role;
            this.attached = attached;
        }
    }

    private static ProcTarget authorizePid(Context context, int pid, String processNameHint)
            throws IOException, ErrnoException {
        if (pid <= 0) {
            throw new IllegalArgumentException("Invalid pid: " + pid);
        }
        int myUid = Process.myUid();
        List<ProcessRecord> guestRecords = BProcessManagerService.get().getRunningProcesses();
        ProcTarget matched = null;
        if (guestRecords != null) {
            for (ProcessRecord record : guestRecords) {
                if (record != null && record.pid == pid) {
                    boolean alive = record.bActivityThread != null && record.bActivityThread.asBinder().isBinderAlive();
                    matched = new ProcTarget(pid, record.processName, record.getPackageName(),
                            record.userId, "guest", alive);
                    break;
                }
            }
        }
        if (matched == null) {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.RunningAppProcessInfo> running = am != null ? am.getRunningAppProcesses() : null;
            if (running != null) {
                for (ActivityManager.RunningAppProcessInfo info : running) {
                    if (info.pid == pid && info.uid == myUid) {
                        String pkg = (info.pkgList != null && info.pkgList.length > 0)
                                ? info.pkgList[0] : context.getPackageName();
                        matched = new ProcTarget(pid, info.processName, pkg, -1, "host", true);
                        break;
                    }
                }
            }
        }
        if (matched == null) {
            throw new IOException("PID is not a running same-UID BlackBox process: " + pid);
        }
        StructStat stat = Os.stat("/proc/" + pid);
        if (stat.st_uid != myUid) {
            throw new IOException("Refusing foreign-UID pid: " + pid);
        }
        if (processNameHint != null && !processNameHint.isEmpty() && matched.processName.isEmpty()) {
            return new ProcTarget(pid, processNameHint, matched.packageName, matched.userId, matched.role, matched.attached);
        }
        return matched;
    }

    public static JSONObject readProc(Context context, int pid, String processName, String path,
                                      int offset, int length, long deadline) throws Exception {
        String normalized = validateProcReadPath(path);
        if (offset < 0 || offset > MAX_PROC_FILE_BYTES) {
            throw new IllegalArgumentException("Invalid offset: " + offset);
        }
        if (length < 1 || length > MAX_READ_CHUNK) {
            throw new IllegalArgumentException("Invalid length: " + length);
        }
        ProcTarget target = authorizePid(context, pid, processName);
        String resolvedName = (processName != null && !processName.isEmpty()) ? processName : target.processName;

        File file = new File("/proc/" + pid + "/" + normalized);
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        boolean truncated = false;
        try (FileInputStream fis = new FileInputStream(file)) {
            while (true) {
                if (SystemClock.elapsedRealtime() >= deadline) {
                    throw new IOException("Proc read deadline exceeded");
                }
                int remaining = MAX_PROC_FILE_BYTES - buffer.size();
                if (remaining <= 0) {
                    if (fis.read() != -1) {
                        truncated = true;
                    }
                    break;
                }
                int count = fis.read(chunk, 0, Math.min(chunk.length, remaining));
                if (count < 0) break;
                if (count > 0) buffer.write(chunk, 0, count);
            }
        }
        byte[] all = buffer.toByteArray();
        int totalBytes = all.length;
        int start = Math.min(offset, totalBytes);
        int end = Math.min(totalBytes, start + length);
        int sliceLen = end - start;
        boolean eof = end >= totalBytes;

        return new JSONObject()
                .put("pid", pid)
                .put("process_name", resolvedName)
                .put("path", normalized)
                .put("offset", offset)
                .put("length", sliceLen)
                .put("total_bytes", totalBytes)
                .put("truncated", truncated)
                .put("eof", eof)
                .put("data_base64", Base64.encodeToString(all, start, sliceLen, Base64.NO_WRAP));
    }

    public static JSONObject listProc(Context context, int pid, String processName, String path,
                                      long deadline) throws Exception {
        String normalized = validateProcListPath(path);
        ProcTarget target = authorizePid(context, pid, processName);
        String resolvedName = (processName != null && !processName.isEmpty()) ? processName : target.processName;
        String procRoot = "/proc/" + pid;
        List<JSONObject> entryList = new ArrayList<>();
        boolean truncated = false;

        if (normalized.isEmpty()) {
            for (String name : ALLOWED_PROC_FILES) {
                if (SystemClock.elapsedRealtime() >= deadline) {
                    truncated = true;
                    break;
                }
                if (new File(procRoot, name).exists()) {
                    entryList.add(new JSONObject().put("name", name).put("type", "file"));
                }
            }
            for (String dir : ALLOWED_PROC_DIRS) {
                if (SystemClock.elapsedRealtime() >= deadline) {
                    truncated = true;
                    break;
                }
                if (new File(procRoot, dir).isDirectory()) {
                    entryList.add(new JSONObject().put("name", dir).put("type", "directory"));
                }
            }
        } else if ("fd".equals(normalized) || "fdinfo".equals(normalized) || "task".equals(normalized)) {
            File dir = new File(procRoot, normalized);
            List<String> names = new ArrayList<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir.toPath())) {
                for (Path child : stream) {
                    if (SystemClock.elapsedRealtime() >= deadline) {
                        truncated = true;
                        break;
                    }
                    String name = child.getFileName().toString();
                    if (NUMERIC_ID.matcher(name).matches()) {
                        names.add(name);
                    }
                }
            }
            names.sort(Comparator.comparingLong(Long::parseLong));
            if (names.size() > MAX_LIST_ENTRIES) {
                names = names.subList(0, MAX_LIST_ENTRIES);
                truncated = true;
            }
            for (String name : names) {
                if ("fd".equals(normalized)) {
                    JSONObject item = new JSONObject().put("name", name).put("type", "symlink");
                    try {
                        String linkTarget = Os.readlink(procRoot + "/fd/" + name);
                        item.put("target", linkTarget);
                    } catch (ErrnoException ignored) {
                    }
                    entryList.add(item);
                } else if ("fdinfo".equals(normalized)) {
                    entryList.add(new JSONObject().put("name", name).put("type", "file"));
                } else {
                    entryList.add(new JSONObject().put("name", name).put("type", "directory"));
                }
            }
        } else if (normalized.startsWith("task/")) {
            File tidDir = new File(procRoot, normalized);
            if (!tidDir.isDirectory()) {
                throw new IOException("Task directory not found: " + normalized);
            }
            List<String> names = new ArrayList<>();
            for (String leaf : ALLOWED_TASK_FILES) {
                if (SystemClock.elapsedRealtime() >= deadline) {
                    truncated = true;
                    break;
                }
                if (new File(tidDir, leaf).exists()) {
                    names.add(leaf);
                }
            }
            Collections.sort(names);
            for (String name : names) {
                entryList.add(new JSONObject().put("name", name).put("type", "file"));
            }
        }

        JSONArray entries = new JSONArray();
        for (JSONObject item : entryList) {
            entries.put(item);
        }
        return new JSONObject()
                .put("pid", pid)
                .put("process_name", resolvedName)
                .put("path", normalized)
                .put("entries", entries)
                .put("truncated", truncated);
    }

    public static JSONObject listProcProcesses(Context context, List<ProcessRecord> guestRecords,
                                               String activePackage, int activeUserId) throws Exception {
        Map<Integer, ProcTarget> targets = collectSameUidTargets(context, guestRecords, true);
        List<ProcTarget> ordered = new ArrayList<>(targets.values());
        ordered.sort(Comparator.comparingInt(t -> t.pid));

        JSONArray processes = new JSONArray();
        JSONArray entries = new JSONArray();
        for (ProcTarget t : ordered) {
            JSONObject proc = new JSONObject()
                    .put("pid", t.pid)
                    .put("process_name", t.processName)
                    .put("package_name", t.packageName)
                    .put("user_id", t.userId)
                    .put("role", t.role)
                    .put("attached", t.attached);
            processes.put(proc);
            entries.put(new JSONObject()
                    .put("name", String.valueOf(t.pid))
                    .put("type", "directory")
                    .put("pid", t.pid)
                    .put("process_name", t.processName)
                    .put("package_name", t.packageName)
                    .put("user_id", t.userId)
                    .put("role", t.role)
                    .put("attached", t.attached));
        }
        return new JSONObject()
                .put("path", "")
                .put("active_package", activePackage == null ? JSONObject.NULL : activePackage)
                .put("active_user_id", activeUserId)
                .put("processes", processes)
                .put("entries", entries);
    }

    public static JSONObject collectMemInfo(Context context, List<ProcessRecord> guestRecords,
                                            String requestedPackage, Integer requestedPid,
                                            String activePackage, int activeUserId,
                                            boolean includeHost) throws Exception {
        ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) {
            throw new IOException("ActivityManager unavailable");
        }

        ActivityManager.MemoryInfo sysMem = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(sysMem);
        JSONObject deviceMemory = new JSONObject()
                .put("total_kb", sysMem.totalMem / 1024L)
                .put("avail_kb", sysMem.availMem / 1024L)
                .put("threshold_kb", sysMem.threshold / 1024L)
                .put("low_memory", sysMem.lowMemory);

        Map<Integer, ProcTarget> targets = resolveMemInfoTargets(
                context, am, guestRecords, requestedPackage, requestedPid, activePackage, activeUserId, includeHost);

        int[] pids = new int[targets.size()];
        List<ProcTarget> targetList = new ArrayList<>(targets.values());
        for (int i = 0; i < targetList.size(); i++) {
            pids[i] = targetList.get(i).pid;
        }

        Debug.MemoryInfo[] memInfos = pids.length > 0 ? am.getProcessMemoryInfo(pids) : new Debug.MemoryInfo[0];
        JSONArray processes = new JSONArray();
        long totalPssKb = 0;
        for (int i = 0; i < targetList.size(); i++) {
            ProcTarget t = targetList.get(i);
            Debug.MemoryInfo mi = (memInfos != null && i < memInfos.length) ? memInfos[i] : null;
            JSONObject entry = new JSONObject()
                    .put("pid", t.pid)
                    .put("process_name", t.processName)
                    .put("package_name", t.packageName)
                    .put("user_id", t.userId)
                    .put("role", t.role)
                    .put("attached", t.attached);
            if (mi != null) {
                int totalPss = mi.getTotalPss();
                totalPssKb += Math.max(0, totalPss);
                entry.put("total_pss_kb", totalPss)
                        .put("total_private_dirty_kb", mi.getTotalPrivateDirty())
                        .put("total_private_clean_kb", mi.getTotalPrivateClean())
                        .put("total_shared_dirty_kb", mi.getTotalSharedDirty())
                        .put("total_shared_clean_kb", mi.getTotalSharedClean())
                        .put("total_swappable_pss_kb", mi.getTotalSwappablePss())
                        .put("dalvik_pss_kb", mi.dalvikPss)
                        .put("dalvik_private_dirty_kb", mi.dalvikPrivateDirty)
                        .put("dalvik_shared_dirty_kb", mi.dalvikSharedDirty)
                        .put("native_pss_kb", mi.nativePss)
                        .put("native_private_dirty_kb", mi.nativePrivateDirty)
                        .put("native_shared_dirty_kb", mi.nativeSharedDirty)
                        .put("other_pss_kb", mi.otherPss)
                        .put("other_private_dirty_kb", mi.otherPrivateDirty)
                        .put("other_shared_dirty_kb", mi.otherSharedDirty);
                JSONObject statsJson = new JSONObject();
                if (Build.VERSION.SDK_INT >= 23) {
                    Map<String, String> memStats = mi.getMemoryStats();
                    if (memStats != null) {
                        for (Map.Entry<String, String> statEntry : memStats.entrySet()) {
                            statsJson.put(statEntry.getKey(), statEntry.getValue());
                        }
                    }
                }
                entry.put("memory_stats", statsJson);
            }
            enrichProcessFromProc(t.pid, entry);
            processes.put(entry);
        }

        return new JSONObject()
                .put("active_package", activePackage == null ? JSONObject.NULL : activePackage)
                .put("active_user_id", activeUserId)
                .put("total_pss_kb", totalPssKb)
                .put("device_memory", deviceMemory)
                .put("processes", processes);
    }

    private static Map<Integer, ProcTarget> resolveMemInfoTargets(
            Context context,
            ActivityManager am,
            List<ProcessRecord> guestRecords,
            String requestedPackage,
            Integer requestedPid,
            String activePackage,
            int activeUserId,
            boolean includeHost) throws IOException, ErrnoException {
        Map<Integer, ProcTarget> result = new LinkedHashMap<>();
        if (requestedPid != null) {
            ProcTarget single = authorizePid(context, requestedPid, null);
            result.put(single.pid, single);
            return result;
        }

        int myUid = Process.myUid();
        Map<Integer, ProcTarget> allGuests = new LinkedHashMap<>();
        if (guestRecords != null) {
            for (ProcessRecord record : guestRecords) {
                if (record == null || record.pid <= 0) continue;
                if (!isOwnUidPid(record.pid, myUid)) continue;
                boolean alive = record.bActivityThread != null && record.bActivityThread.asBinder().isBinderAlive();
                allGuests.put(record.pid, new ProcTarget(
                        record.pid, record.processName, record.getPackageName(),
                        record.userId, "guest", alive));
            }
        }

        Map<Integer, ProcTarget> hostProcs = new LinkedHashMap<>();
        List<ActivityManager.RunningAppProcessInfo> running = am.getRunningAppProcesses();
        if (running != null) {
            for (ActivityManager.RunningAppProcessInfo info : running) {
                if (info.pid <= 0 || info.uid != myUid || allGuests.containsKey(info.pid)) continue;
                if (!isOwnUidPid(info.pid, myUid)) continue;
                String pkg = (info.pkgList != null && info.pkgList.length > 0)
                        ? info.pkgList[0] : context.getPackageName();
                hostProcs.put(info.pid, new ProcTarget(info.pid, info.processName, pkg, -1, "host", true));
            }
        }

        if (requestedPackage != null) {
            boolean preferActiveUser = requestedPackage.equals(activePackage) && activeUserId >= 0;
            if (preferActiveUser) {
                for (ProcTarget g : allGuests.values()) {
                    if (requestedPackage.equals(g.packageName) && g.userId == activeUserId) {
                        result.put(g.pid, g);
                    }
                }
            }
            if (result.isEmpty()) {
                for (ProcTarget g : allGuests.values()) {
                    if (requestedPackage.equals(g.packageName)) {
                        result.put(g.pid, g);
                    }
                }
            }
            if (requestedPackage.equals(context.getPackageName())) {
                result.putAll(hostProcs);
            }
            return result;
        }

        if (activePackage != null && activeUserId >= 0) {
            for (ProcTarget g : allGuests.values()) {
                if (activePackage.equals(g.packageName) && g.userId == activeUserId) {
                    result.put(g.pid, g);
                }
            }
            if (!result.isEmpty()) {
                if (includeHost) {
                    result.putAll(hostProcs);
                }
                return result;
            }
        }

        result.putAll(allGuests);
        result.putAll(hostProcs);
        return result;
    }

    private static Map<Integer, ProcTarget> collectSameUidTargets(
            Context context, List<ProcessRecord> guestRecords, boolean includeHost) {
        int myUid = Process.myUid();
        Map<Integer, ProcTarget> result = new LinkedHashMap<>();
        if (guestRecords != null) {
            for (ProcessRecord record : guestRecords) {
                if (record == null || record.pid <= 0) continue;
                if (!isOwnUidPid(record.pid, myUid)) continue;
                boolean alive = record.bActivityThread != null && record.bActivityThread.asBinder().isBinderAlive();
                result.put(record.pid, new ProcTarget(
                        record.pid, record.processName, record.getPackageName(),
                        record.userId, "guest", alive));
            }
        }
        if (includeHost) {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.RunningAppProcessInfo> running = am != null ? am.getRunningAppProcesses() : null;
            if (running != null) {
                for (ActivityManager.RunningAppProcessInfo info : running) {
                    if (info.pid <= 0 || info.uid != myUid || result.containsKey(info.pid)) continue;
                    if (!isOwnUidPid(info.pid, myUid)) continue;
                    String pkg = (info.pkgList != null && info.pkgList.length > 0)
                            ? info.pkgList[0] : context.getPackageName();
                    result.put(info.pid, new ProcTarget(info.pid, info.processName, pkg, -1, "host", true));
                }
            }
        }
        return result;
    }

    private static boolean isOwnUidPid(int pid, int myUid) {
        try {
            return Os.stat("/proc/" + pid).st_uid == myUid;
        } catch (ErrnoException ignored) {
            return false;
        }
    }

    private static void enrichProcessFromProc(int pid, JSONObject entry) {
        try {
            String status = readSmallProcText(new File("/proc/" + pid + "/status"), 64 * 1024);
            if (status != null) {
                Map<String, Long> parsed = parseProcStatus(status);
                for (Map.Entry<String, Long> kv : parsed.entrySet()) {
                    entry.put(kv.getKey(), kv.getValue());
                }
            }
        } catch (Exception ignored) {
        }
        try {
            String oomAdj = readSmallProcText(new File("/proc/" + pid + "/oom_score_adj"), 64);
            if (oomAdj != null) {
                entry.put("oom_score_adj", Integer.parseInt(oomAdj.trim()));
            }
        } catch (Exception ignored) {
        }
        try {
            File fdDir = new File("/proc/" + pid + "/fd");
            String[] fds = fdDir.list();
            if (fds != null) {
                entry.put("fd_count", fds.length);
            }
        } catch (Exception ignored) {
        }
    }

    private static String readSmallProcText(File file, int maxBytes) throws IOException {
        if (!file.exists()) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        try (FileInputStream fis = new FileInputStream(file)) {
            while (out.size() < maxBytes) {
                int r = fis.read(buf, 0, Math.min(buf.length, maxBytes - out.size()));
                if (r < 0) break;
                if (r > 0) out.write(buf, 0, r);
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
