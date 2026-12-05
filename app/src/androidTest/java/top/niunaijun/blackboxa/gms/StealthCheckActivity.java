package top.niunaijun.blackboxa.gms;

import android.app.Activity;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import android.os.Environment;
import android.system.Os;
import android.system.OsConstants;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public class StealthCheckActivity extends Activity {
    public static final String EXTRA_REPORT_PATH = "report_path";
    public static final String EXTRA_HOST_PID = "host_pid";
    static final String NESTED_ASSET = "storage-test/assets/localization/season/characters/variants/"
            + "wardrobe_hair_collection_female_special_edition_night_sky_gold_overlay_"
            + "4aa4287d.BcD1u7Ztig35JLLv~2Fyfo0Fl7WFs~3D.asset";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String reportPath = getIntent() != null ? getIntent().getStringExtra(EXTRA_REPORT_PATH) : null;
        if (reportPath != null && !reportPath.isEmpty()) {
            JSONObject report = new JSONObject();
            try {
                String filesDir = getFilesDir().getAbsolutePath();
                File virtualInternalFilesDir = new File("/data/user/0/" + getPackageName() + "/files");
                virtualInternalFilesDir.mkdirs();
                String filesCanonical = virtualInternalFilesDir.getCanonicalPath();
                String dataDir = getDataDir().getAbsolutePath();
                String obbDir = getObbDir().getAbsolutePath();
                String extFilesDir = getExternalFilesDir(null).getAbsolutePath();
                String extRoot = Environment.getExternalStorageDirectory().getAbsolutePath();
                ApplicationInfo pmAppInfo = getPackageManager().getApplicationInfo(getPackageName(), 0);

                report.put("filesDir", filesDir);
                report.put("filesCanonical", filesCanonical);
                report.put("dataDir", dataDir);
                report.put("obbDir", obbDir);
                report.put("extFilesDir", extFilesDir);
                report.put("extRoot", extRoot);
                report.put("appInfoDataDir", getApplicationInfo().dataDir);
                report.put("pmAppInfoDataDir", pmAppInfo.dataDir);

                // Verify IO write/read/rename works inside redirected virtual internal & external paths
                File internalFile = new File(virtualInternalFilesDir, "stealth_internal.txt");
                try (FileOutputStream fos = new FileOutputStream(internalFile)) {
                    fos.write("internal-ok".getBytes(StandardCharsets.UTF_8));
                }
                File internalRenamed = new File(virtualInternalFilesDir, "stealth_internal_renamed.txt");
                boolean internalRenameOk = internalFile.renameTo(internalRenamed);
                String internalReadBack;
                try (FileInputStream fis = new FileInputStream(internalRenamed)) {
                    byte[] buf = new byte[64];
                    int n = fis.read(buf);
                    internalReadBack = n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : "";
                }
                report.put("internalRenameOk", internalRenameOk);
                report.put("internalReadBack", internalReadBack);

                // Long filename test under virtual external filesDir (verifies shorter original path works cleanly)
                File extDir = new File(extFilesDir, "contentcache/Temp/android/MultiThread/CompulsoryRes/gameassetbundles/localization");
                extDir.mkdirs();
                File extLong = new File(extDir, "lochotfix.xvkrvINa6tWn~2FriJ2NoBgyAyp3o~3D.flag");
                try (FileOutputStream fos = new FileOutputStream(extLong)) {
                    fos.write("1".getBytes(StandardCharsets.UTF_8));
                }
                report.put("extLongPath", extLong.getAbsolutePath());
                report.put("extLongLen", extLong.getAbsolutePath().length());
                report.put("extLongExists", extLong.exists());

                File asset = new File(extFilesDir, NESTED_ASSET);
                File parent = asset.getParentFile();
                if (!parent.mkdirs() && !parent.isDirectory()) {
                    throw new IllegalStateException("Could not create external asset directory");
                }
                File partial = new File(parent, asset.getName() + ".tmp");
                byte[] assetBytes = "asset-ok".getBytes(StandardCharsets.UTF_8);
                FileDescriptor fd = Os.open(partial.getAbsolutePath(),
                        OsConstants.O_WRONLY | OsConstants.O_CREAT | OsConstants.O_TRUNC, 0600);
                try {
                    if (Os.write(fd, assetBytes, 0, assetBytes.length) != assetBytes.length) {
                        throw new IllegalStateException("Incomplete asset write");
                    }
                } finally {
                    Os.close(fd);
                }
                Os.rename(partial.getAbsolutePath(), asset.getAbsolutePath());
                String[] entries = parent.list();
                report.put("assetListed", entries != null && Arrays.asList(entries).contains(asset.getName()));
                report.put("partialGone", !partial.exists());
                report.put("assetSize", Os.stat(asset.getAbsolutePath()).st_size);
                report.put("assetPath", asset.getAbsolutePath());
                report.put("assetCanonical", asset.getCanonicalPath());
                try (FileInputStream in = new FileInputStream(asset)) {
                    byte[] readBack = new byte[assetBytes.length];
                    int count = in.read(readBack);
                    report.put("assetContent", new String(readBack, 0, Math.max(0, count), StandardCharsets.UTF_8));
                }
                Os.remove(asset.getAbsolutePath());
                report.put("assetDeleted", !asset.exists());

                // Verify /proc/self/maps, smaps, thread-self, task/<tid>, mounts, fd readlink, and host probe blocking
                ReportProcScan mapsScan = scanProcFile("/proc/self/maps");
                report.put("mapsLineCount", mapsScan.lineCount);
                report.put("mapsContainsBlackbox", mapsScan.leaked);

                ReportProcScan smapsScan = scanProcFile("/proc/self/smaps");
                report.put("smapsLineCount", smapsScan.lineCount);
                report.put("smapsContainsBlackbox", smapsScan.leaked);

                ReportProcScan threadSelfScan = scanProcFile("/proc/thread-self/maps");
                report.put("threadSelfMapsLineCount", threadSelfScan.lineCount);
                report.put("threadSelfMapsContainsBlackbox", threadSelfScan.leaked);

                int tid = Os.gettid();
                ReportProcScan tidMapsScan = scanProcFile("/proc/" + tid + "/maps");
                report.put("tidMapsLineCount", tidMapsScan.lineCount);
                report.put("tidMapsContainsBlackbox", tidMapsScan.leaked);

                ReportProcScan taskMapsScan = scanProcFile("/proc/self/task/" + tid + "/maps");
                report.put("taskMapsLineCount", taskMapsScan.lineCount);
                report.put("taskMapsContainsBlackbox", taskMapsScan.leaked);

                ReportProcScan mountsScan = scanProcFile("/proc/self/mounts");
                report.put("mountsLineCount", mountsScan.lineCount);
                report.put("mountsContainsBlackbox", mountsScan.leaked);

                String cmdline = readSingleLine("/proc/thread-self/cmdline");
                report.put("threadSelfCmdline", cmdline);

                FileDescriptor mapsFd = Os.open("/proc/self/maps", OsConstants.O_RDONLY, 0);
                try {
                    int fdNum = getFdNumber(mapsFd);
                    String fdLink = fdNum >= 0 ? Os.readlink("/proc/self/fd/" + fdNum) : "";
                    report.put("mapsFdLink", fdLink);
                } finally {
                    Os.close(mapsFd);
                }
                report.put("mapsCanonical", new File("/proc/self/maps").getCanonicalPath());

                report.put("hostDataExists", new File("/data/data/top.niunaijun.blackbox").exists());
                report.put("hostUserDataExists", new File("/data/user/0/top.niunaijun.blackbox").exists());
                report.put("blackboxSystemExists", new File("/data/user/0/top.niunaijun.blackbox/blackbox/system").exists());
                report.put("virtualAppBlocked", !new File("/data/data/com.lody.virtual").exists());
                report.put("mapFilesListed", new File("/proc/self/map_files").list() != null);

                ReportProcScan statusScan = scanProcFile("/proc/self/status");
                report.put("statusLineCount", statusScan.lineCount);
                report.put("statusContainsBlackbox", statusScan.leaked);

                String procStat = readSingleLine("/proc/self/stat");
                report.put("procStat", procStat);

                String procComm = readSingleLine("/proc/self/comm");
                report.put("procComm", procComm);

                boolean pagemapReadable = false;
                try (FileInputStream ignored = new FileInputStream("/proc/self/pagemap")) {
                    pagemapReadable = true;
                } catch (Throwable ignored) {
                }
                report.put("pagemapReadable", pagemapReadable);

                ReportProcScan dotMaps = scanProcFile("/proc/self/./maps");
                report.put("dotMapsCount", dotMaps.lineCount);
                report.put("dotMapsLeaked", dotMaps.leaked);

                ReportProcScan dotDotMaps = scanProcFile("/proc/self/fd/../maps");
                report.put("dotDotMapsCount", dotDotMaps.lineCount);
                report.put("dotDotMapsLeaked", dotDotMaps.leaked);

                report.put("mapFilesExists", new File("/proc/self/map_files").exists());

                int hostPid = getIntent().getIntExtra(EXTRA_HOST_PID, -1);
                report.put("hostPid", hostPid);
                report.put("hostPidExists", hostPid > 0 && new File("/proc/" + hostPid).exists());
                boolean hostPidCmdlineReadable = false;
                if (hostPid > 0) {
                    try (FileInputStream ignored = new FileInputStream("/proc/" + hostPid + "/cmdline")) {
                        hostPidCmdlineReadable = true;
                    } catch (Throwable ignored) {
                    }
                }
                report.put("hostPidCmdlineReadable", hostPidCmdlineReadable);
                String[] procEntries = new File("/proc").list();
                boolean procListNonEmpty = procEntries != null && procEntries.length > 0;
                boolean selfPidInProcList = false;
                boolean hostPidInProcList = false;
                if (procEntries != null) {
                    String selfPidStr = String.valueOf(Os.getpid());
                    String hostPidStr = String.valueOf(hostPid);
                    for (String entry : procEntries) {
                        if (selfPidStr.equals(entry)) {
                            selfPidInProcList = true;
                        }
                        if (hostPid > 0 && hostPidStr.equals(entry)) {
                            hostPidInProcList = true;
                        }
                    }
                }
                report.put("procListNonEmpty", procListNonEmpty);
                report.put("selfPidInProcList", selfPidInProcList);
                report.put("hostPidInProcList", hostPidInProcList);

                ApplicationInfo curAi = getApplicationInfo();
                if (curAi == null) {
                    throw new IllegalStateException("getApplicationInfo() returned null");
                }
                report.put("sourceDir", curAi.sourceDir);
                report.put("publicSourceDir", curAi.publicSourceDir);
                report.put("nativeLibraryDir", curAi.nativeLibraryDir != null ? curAi.nativeLibraryDir : "");
                report.put("pmSourceDir", pmAppInfo.sourceDir);
                report.put("pmPublicSourceDir", pmAppInfo.publicSourceDir);
                report.put("pmNativeLibraryDir", pmAppInfo.nativeLibraryDir != null ? pmAppInfo.nativeLibraryDir : "");
                File srcFile = curAi.sourceDir != null ? new File(curAi.sourceDir) : null;
                File pubFile = curAi.publicSourceDir != null ? new File(curAi.publicSourceDir) : null;
                boolean srcReadable = srcFile != null && srcFile.isFile() && srcFile.canRead() && srcFile.length() > 0;
                boolean pubReadable = pubFile != null && pubFile.isFile() && pubFile.canRead() && pubFile.length() > 0;
                report.put("sourceDirUsable", srcReadable);
                report.put("publicSourceDirUsable", pubReadable);

                // Verify concurrent /proc/self/comm and /proc/<tid>/maps reads never collide or leak.
                final boolean[] concurrentOk = {true};
                final int mainTid = Os.gettid();
                Thread t1 = new Thread(() -> {
                    try {
                        for (int i = 0; i < 16; i++) {
                            String c = readSingleLine("/proc/self/comm");
                            if (c.isEmpty() || c.contains(":p")) {
                                concurrentOk[0] = false;
                            }
                        }
                    } catch (Throwable ignored) {
                        concurrentOk[0] = false;
                    }
                }, "proc-race-a");
                Thread t2 = new Thread(() -> {
                    try {
                        for (int i = 0; i < 16; i++) {
                            ReportProcScan s = scanProcFile("/proc/" + mainTid + "/maps");
                            if (s.lineCount == 0 || s.leaked) {
                                concurrentOk[0] = false;
                            }
                        }
                    } catch (Throwable ignored) {
                        concurrentOk[0] = false;
                    }
                }, "proc-race-b");
                t1.start();
                t2.start();
                t1.join(5000L);
                t2.join(5000L);
                report.put("concurrentProcOk", concurrentOk[0] && !t1.isAlive() && !t2.isAlive());

                String tmpdir = System.getProperty("java.io.tmpdir", "");
                report.put("javaIoTmpdir", tmpdir != null ? tmpdir : "");
                String[] dotDotParent = new File("/data/user/0/" + getPackageName() + "/files/../../").list();
                report.put("dotDotParentListed", dotDotParent != null && dotDotParent.length > 0);
                boolean dotDotInside = new File("/data/user/0/" + getPackageName() + "/files/sub/../stealth_internal_renamed.txt").exists();
                report.put("dotDotInsideWorks", dotDotInside);

                report.put("statInternalSize", Os.stat(internalRenamed.getAbsolutePath()).st_size);
                report.put("ok", true);
            } catch (Throwable t) {
                try {
                    report.put("ok", false);
                    report.put("error", t.getClass().getName() + ": " + t.getMessage());
                } catch (Throwable ignored) {
                }
            }
            try (FileOutputStream out = new FileOutputStream(reportPath)) {
                out.write(report.toString().getBytes(StandardCharsets.UTF_8));
            } catch (Throwable ignored) {
            }
        }
        finish();
    }

    private static final class ReportProcScan {
        final int lineCount;
        final boolean leaked;

        ReportProcScan(int lineCount, boolean leaked) {
            this.lineCount = lineCount;
            this.leaked = leaked;
        }
    }

    private static ReportProcScan scanProcFile(String path) throws Exception {
        boolean leaked = false;
        int lineCount = 0;
        try (BufferedReader br = new BufferedReader(new FileReader(path))) {
            String line;
            while ((line = br.readLine()) != null) {
                lineCount++;
                if (line.contains("/blackbox/")
                        || line.contains("top.niunaijun.blackbox")
                        || line.contains("libblackbox.so")) {
                    leaked = true;
                }
            }
        }
        return new ReportProcScan(lineCount, leaked);
    }

    private static String readSingleLine(String path) throws Exception {
        try (BufferedReader br = new BufferedReader(new FileReader(path))) {
            String line = br.readLine();
            return line != null ? line.replace("\0", "") : "";
        }
    }

    private static int getFdNumber(FileDescriptor fd) {
        try {
            java.lang.reflect.Field f = FileDescriptor.class.getDeclaredField("descriptor");
            f.setAccessible(true);
            return f.getInt(fd);
        } catch (Throwable ignored) {
            return -1;
        }
    }
}
