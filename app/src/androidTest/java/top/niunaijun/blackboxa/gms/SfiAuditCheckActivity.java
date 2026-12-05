package top.niunaijun.blackboxa.gms;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.pm.PackageInfo;
import android.os.Bundle;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

public class SfiAuditCheckActivity extends Activity {
    public static final String EXTRA_REPORT_PATH = "report_path";
    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_TRIPWIRE_ADDR = "tripwire_addr";
    public static final String MODE_WARMUP = "warmup";
    public static final String MODE_VM_FIRST = "vm_first";
    public static final String MODE_RAW_FIRST = "raw_first";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String reportPath = getIntent() != null ? getIntent().getStringExtra(EXTRA_REPORT_PATH) : null;
        String mode = getIntent() != null ? getIntent().getStringExtra(EXTRA_MODE) : MODE_VM_FIRST;
        long tripwireAddr = getIntent() != null ? getIntent().getLongExtra(EXTRA_TRIPWIRE_ADDR, 0L) : 0L;

        if (reportPath != null && !reportPath.isEmpty()) {
            JSONObject report = new JSONObject();
            try {
                report.put("mode", mode);
                if (MODE_WARMUP.equals(mode)) {
                    // Load probe library during warmup so later reset starts with clean module & GOT state.
                    report.put("linkerCleanInit", SfiNativeProbe.probeLinkerEnum());
                } else if (MODE_RAW_FIRST.equals(mode)) {
                    boolean rawTripwireCaught = SfiNativeProbe.probeRawReadTripwire(tripwireAddr);
                    report.put("rawTripwireCaught", rawTripwireCaught);
                } else {
                    int mapsPlt = SfiNativeProbe.probeProcMapsPlt();
                    int procMemErrno = SfiNativeProbe.probeProcMem();
                    int syscallMaps = SfiNativeProbe.probeSyscallOpenatMaps();
                    int dlsymMaps = SfiNativeProbe.probeDlsymOpenat();
                    int memMask = SfiNativeProbe.probeMemorySyscalls(tripwireAddr);
                    boolean linkerClean = SfiNativeProbe.probeLinkerEnum();
                    boolean dladdrClean = SfiNativeProbe.probeDladdrClean();
                    String propDebuggable = SfiNativeProbe.probeSystemProperty("ro.debuggable");
                    int ppid = SfiNativeProbe.probeGetppid();
                    String selinuxAttr = SfiNativeProbe.probeSelinuxAttr();
                    int xattrRes = SfiNativeProbe.probeGetxattr(getFilesDir().getAbsolutePath(), "security.selinux");
                    long statfsType = SfiNativeProbe.probeStatfs(getFilesDir().getAbsolutePath());
                    java.util.List<PackageInfo> pkgs = getPackageManager().getInstalledPackages(0);
                    ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
                    java.util.List<ActivityManager.RunningAppProcessInfo> procs =
                            am != null ? am.getRunningAppProcesses() : null;
                    boolean rawTripwireCaught = SfiNativeProbe.probeRawReadTripwire(tripwireAddr);
                    int leakFd = SfiNativeProbe.probeCriticalHostLeak("/data/user/0/top.niunaijun.blackbox/leak_canary");

                    report.put("mapsPlt", mapsPlt);
                    report.put("procMemErrno", procMemErrno);
                    report.put("syscallMaps", syscallMaps);
                    report.put("dlsymMaps", dlsymMaps);
                    report.put("memMask", memMask);
                    report.put("linkerClean", linkerClean);
                    report.put("dladdrClean", dladdrClean);
                    report.put("propDebuggable", propDebuggable);
                    report.put("ppid", ppid);
                    report.put("selinuxAttr", selinuxAttr);
                    report.put("xattrRes", xattrRes);
                    report.put("statfsType", statfsType);
                    report.put("pmPkgCount", pkgs != null ? pkgs.size() : -1);
                    report.put("amProcCount", procs != null ? procs.size() : -1);
                    report.put("rawTripwireCaught", rawTripwireCaught);
                    report.put("leakFd", leakFd);
                }
                report.put("ok", true);
            } catch (Throwable t) {
                try {
                    report.put("ok", false);
                    report.put("error", t.getClass().getName() + ": " + t.getMessage());
                } catch (Throwable ignored) {
                }
            }
            try {
                File out = new File(reportPath);
                File parent = out.getParentFile();
                if (parent != null && !parent.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    fos.write(report.toString().getBytes(StandardCharsets.UTF_8));
                }
            } catch (Throwable ignored) {
            }
        }
        finish();
    }
}
