package top.niunaijun.blackboxa.gms;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.system.OsConstants;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.nio.charset.StandardCharsets;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.IOCore;
import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.entity.pm.InstallResult;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public class SfiAuditInstrumentationTest {

    private JSONObject launchGuestCheck(String testPkg, String mode, long tripwireAddr, String reportName) throws Exception {
        File reportFile = new File(BEnvironment.getVirtualRoot(), reportName);
        if (reportFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            reportFile.delete();
        }
        Intent launch = new Intent()
                .setPackage(testPkg)
                .setComponent(new ComponentName(testPkg, SfiAuditCheckActivity.class.getName()))
                .putExtra(SfiAuditCheckActivity.EXTRA_REPORT_PATH, reportFile.getAbsolutePath())
                .putExtra(SfiAuditCheckActivity.EXTRA_MODE, mode)
                .putExtra(SfiAuditCheckActivity.EXTRA_TRIPWIRE_ADDR, tripwireAddr)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        BlackBoxCore.getBActivityManager().startActivity(launch, 0);

        long deadline = System.currentTimeMillis() + 20000L;
        while (!reportFile.exists() && System.currentTimeMillis() < deadline) {
            Thread.sleep(150L);
        }
        assertTrue("Timed out waiting for SfiAuditCheckActivity report (" + mode + ")", reportFile.exists());

        byte[] bytes = new byte[(int) reportFile.length()];
        try (FileInputStream fis = new FileInputStream(reportFile)) {
            int read = fis.read(bytes);
            assertTrue(read > 0);
        }
        return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
    }

    private JSONObject queryGuestAudit(String testPkg, String command) throws Exception {
        Bundle res = BlackBoxCore.getBActivityManager().queryGuestSfiAudit(testPkg, 0, command);
        assertNotNull("queryGuestSfiAudit(" + command + ") returned null", res);
        assertFalse("queryGuestSfiAudit(" + command + ") failed: " + res.getString("error"),
                res.containsKey("error"));
        String json = res.getString("json");
        assertNotNull("Missing json field in bridge response for " + command, json);
        return new JSONObject(json);
    }

    @Test
    public void allThreeLayersDetectVmProbeHookBypassAndRawScan() throws Exception {
        Context testCtx = InstrumentationRegistry.getInstrumentation().getContext();
        String testPkg = testCtx.getPackageName();
        File marker = IOCore.getSfiAuditMarkerFile();
        File traceFile = IOCore.getSfiAuditTraceFile(testPkg);
        boolean installedForTest = !BlackBoxCore.getBPackageManager().isInstalled(testPkg, 0);
        try {
            File vRoot = marker.getParentFile();
            if (vRoot != null && !vRoot.exists()) {
                //noinspection ResultOfMethodCallIgnored
                vRoot.mkdirs();
            }
            assertTrue("Could not create SFI audit marker", marker.exists() || marker.createNewFile());
            if (traceFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                traceFile.delete();
            }

            InstallResult installed = BlackBoxCore.get().installPackageAsUser(testPkg, 0);
            assertTrue("Could not install test fixture: " + installed.msg, installed.success);
            BlackBoxCore.get().stopPackage(testPkg, 0);

            // Warm up guest process to fetch tripwire address and load libsfiprobe.so cleanly.
            JSONObject warmup = launchGuestCheck(testPkg, SfiAuditCheckActivity.MODE_WARMUP, 0L, "sfi-warmup.json");
            assertTrue("Warmup failed: " + warmup.optString("error"), warmup.optBoolean("ok", false));

            JSONObject info = queryGuestAudit(testPkg, "sfi_audit_info");
            assertTrue("Expected SfiAudit enabled in guest", info.getBoolean("enabled"));
            long tripwireAddr = info.getLong("tripwireAddress");
            assertTrue("Expected non-zero tripwire address", tripwireAddr != 0L);

            queryGuestAudit(testPkg, "sfi_audit_reset");

            JSONObject report = launchGuestCheck(testPkg, SfiAuditCheckActivity.MODE_VM_FIRST, tripwireAddr, "sfi-audit-vm-first.json");
            assertTrue("Guest probe failed: " + report.optString("error"), report.optBoolean("ok", false));

            assertEquals("PLT /proc/self/maps should succeed and be filtered", 1, report.getInt("mapsPlt"));
            assertEquals("/proc/self/mem must fail with EACCES", OsConstants.EACCES, report.getInt("procMemErrno"));
            assertEquals("syscall(__NR_openat, /proc/self/maps) must be filtered", 1, report.getInt("syscallMaps"));
            assertEquals("dlsym(openat) on /proc/self/maps must be filtered", 1, report.getInt("dlsymMaps"));
            assertEquals("All 4 memory syscalls against tripwire must fail (0x0F)", 0x0F, report.getInt("memMask"));
            assertTrue("dl_iterate_phdr must not expose host/blackbox modules", report.getBoolean("linkerClean"));
            assertTrue("dladdr must not expose host/blackbox modules", report.getBoolean("dladdrClean"));
            assertTrue("getppid must be > 0", report.getInt("ppid") > 0);
            assertTrue("pmPkgCount must be >= 0", report.getInt("pmPkgCount") >= 0);
            assertTrue("amProcCount must be >= 0", report.getInt("amProcCount") >= 0);
            assertTrue("Guest SIGSEGV handler must receive chained fault on tripwire", report.getBoolean("rawTripwireCaught"));
            assertEquals("Host leak probe fd must be blocked (-1)", -1, report.getInt("leakFd"));

            JSONObject audit = queryGuestAudit(testPkg, "sfi_audit_dump");
            assertTrue("Audit report must show enabled=true", audit.getBoolean("enabled"));
            assertEquals("VM_DETECTION_FIRST", audit.getString("verdict"));
            assertTrue("Expected criticalHostLeakCount >= 1", audit.getLong("criticalHostLeakCount") >= 1L);
            assertTrue("Expected firstCriticalLeakSeq > 0", audit.getLong("firstCriticalLeakSeq") > 0L);
            long firstVm = audit.getLong("firstVmProbeSeq");
            long firstBypass = audit.getLong("firstHookBypassSeq");
            long firstRaw = audit.getLong("firstRawMemScanSeq");
            assertTrue("Expected firstVmProbeSeq > 0", firstVm > 0);
            assertTrue("Expected firstHookBypassSeq > firstVmProbeSeq", firstBypass > firstVm);
            assertTrue("Expected firstRawMemScanSeq > firstVmProbeSeq", firstRaw > firstVm);

            JSONArray events = audit.getJSONArray("events");
            boolean sawProcMaps = false;
            boolean sawProcMemBlocked = false;
            boolean sawPltSyscallBypass = false;
            boolean sawDlsymBypass = false;
            boolean sawMemProbeBlocked = false;
            boolean sawSigsegvInstall = false;
            boolean sawTripwireHitFromProbe = false;
            boolean sawCriticalHostLeakWithBt = false;
            boolean sawPropQuery = false;
            boolean sawProcessParent = false;
            boolean sawSelinuxAttr = false;
            boolean sawStatfsProbe = false;
            boolean sawPmQuery = false;
            boolean sawAmQuery = false;

            for (int i = 0; i < events.length(); i++) {
                JSONObject ev = events.getJSONObject(i);
                String cat = ev.getString("category");
                String layer = ev.getString("layer");
                String action = ev.getString("action");
                String sev = ev.optString("severity", "");
                String bt = ev.optString("backtrace", "");
                String target = ev.optString("target", "");
                String mod = ev.optString("callerModule", "");
                if ("PROC_MAPS".equals(cat)) {
                    sawProcMaps = true;
                } else if ("PROC_MEM".equals(cat) && "BLOCKED".equals(action)) {
                    sawProcMemBlocked = true;
                } else if ("HOOK_BYPASS".equals(cat) && "PLT_SYSCALL".equals(layer)) {
                    sawPltSyscallBypass = true;
                } else if ("HOOK_BYPASS".equals(cat) && "DLSYM".equals(layer)) {
                    sawDlsymBypass = true;
                } else if ("MEM_PROBE_SYSCALL".equals(cat) && "BLOCKED".equals(action)) {
                    sawMemProbeBlocked = true;
                } else if ("SIGSEGV_INSTALL".equals(cat) && "CHAINED".equals(action)) {
                    sawSigsegvInstall = true;
                } else if ("RAW_MEMORY_SCAN".equals(cat) && "TRIPWIRE_HIT".equals(action)
                        && mod.contains("libsfiprobe.so")) {
                    sawTripwireHitFromProbe = true;
                } else if ("CRITICAL_HOST_LEAK".equals(cat)
                        && "CRITICAL".equals(sev)
                        && "LEAK_DETECTED".equals(action)
                        && target.contains("leak_canary")
                        && bt.contains("libsfiprobe.so")) {
                    sawCriticalHostLeakWithBt = true;
                } else if ("PROP_QUERY".equals(cat) && "ro.debuggable".equals(target)) {
                    sawPropQuery = true;
                } else if ("PROCESS_PARENT".equals(cat)) {
                    sawProcessParent = true;
                } else if ("SELINUX_ATTR".equals(cat)) {
                    sawSelinuxAttr = true;
                } else if ("STATFS_PROBE".equals(cat)) {
                    sawStatfsProbe = true;
                } else if ("PM_QUERY".equals(cat) && "getInstalledPackages".equals(target)) {
                    sawPmQuery = true;
                } else if ("AM_QUERY".equals(cat) && "getRunningAppProcesses".equals(target)) {
                    sawAmQuery = true;
                }
            }

            assertTrue("Missing PROC_MAPS event in: " + events, sawProcMaps);
            assertTrue("Missing PROC_MEM BLOCKED event in: " + events, sawProcMemBlocked);
            assertTrue("Missing PLT_SYSCALL HOOK_BYPASS event in: " + events, sawPltSyscallBypass);
            assertTrue("Missing DLSYM HOOK_BYPASS event in: " + events, sawDlsymBypass);
            assertTrue("Missing MEM_PROBE_SYSCALL BLOCKED event in: " + events, sawMemProbeBlocked);
            assertTrue("Missing SIGSEGV_INSTALL CHAINED event in: " + events, sawSigsegvInstall);
            assertTrue("Missing RAW_MEMORY_SCAN TRIPWIRE_HIT from libsfiprobe.so in: " + events, sawTripwireHitFromProbe);
            assertTrue("Missing CRITICAL_HOST_LEAK with libsfiprobe.so backtrace in: " + events, sawCriticalHostLeakWithBt);
            assertTrue("Missing PROP_QUERY event in: " + events, sawPropQuery);
            assertTrue("Missing PROCESS_PARENT event in: " + events, sawProcessParent);
            assertTrue("Missing SELINUX_ATTR event in: " + events, sawSelinuxAttr);
            assertTrue("Missing STATFS_PROBE event in: " + events, sawStatfsProbe);
            assertTrue("Missing PM_QUERY event in: " + events, sawPmQuery);
            assertTrue("Missing AM_QUERY event in: " + events, sawAmQuery);

            assertTrue("Expected persistent JSONL trace file at " + traceFile.getAbsolutePath(),
                    traceFile.exists() && traceFile.length() > 0);
            int traceLines = 0;
            try (BufferedReader br = new BufferedReader(new FileReader(traceFile))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (!line.trim().isEmpty()) {
                        JSONObject parsed = new JSONObject(line);
                        assertTrue(parsed.getLong("seq") > 0);
                        traceLines++;
                    }
                }
            }
            assertTrue("Expected valid JSONL lines in trace file", traceLines >= 6);
        } finally {
            BlackBoxCore.get().stopPackage(testPkg, 0);
            if (marker.exists()) {
                //noinspection ResultOfMethodCallIgnored
                marker.delete();
            }
            if (installedForTest) {
                BlackBoxCore.get().uninstallPackageAsUser(testPkg, 0);
            }
        }
    }

    @Test
    public void rawMemoryScanFirstFlagsCorrectVerdict() throws Exception {
        Context testCtx = InstrumentationRegistry.getInstrumentation().getContext();
        String testPkg = testCtx.getPackageName();
        File marker = IOCore.getSfiAuditMarkerFile();
        boolean installedForTest = !BlackBoxCore.getBPackageManager().isInstalled(testPkg, 0);
        try {
            File vRoot = marker.getParentFile();
            if (vRoot != null && !vRoot.exists()) {
                //noinspection ResultOfMethodCallIgnored
                vRoot.mkdirs();
            }
            assertTrue("Could not create SFI audit marker", marker.exists() || marker.createNewFile());

            InstallResult installed = BlackBoxCore.get().installPackageAsUser(testPkg, 0);
            assertTrue("Could not install test fixture: " + installed.msg, installed.success);
            BlackBoxCore.get().stopPackage(testPkg, 0);

            JSONObject warmup = launchGuestCheck(testPkg, SfiAuditCheckActivity.MODE_WARMUP, 0L, "sfi-raw-warmup.json");
            assertTrue("Warmup failed: " + warmup.optString("error"), warmup.optBoolean("ok", false));

            JSONObject info = queryGuestAudit(testPkg, "sfi_audit_info");
            long tripwireAddr = info.getLong("tripwireAddress");
            assertTrue("Expected non-zero tripwire address", tripwireAddr != 0L);

            queryGuestAudit(testPkg, "sfi_audit_reset");

            JSONObject report = launchGuestCheck(testPkg, SfiAuditCheckActivity.MODE_RAW_FIRST, tripwireAddr, "sfi-audit-raw-first.json");
            assertTrue("Guest probe failed: " + report.optString("error"), report.optBoolean("ok", false));
            assertTrue("Guest SIGSEGV handler must catch raw tripwire", report.getBoolean("rawTripwireCaught"));

            JSONObject audit = queryGuestAudit(testPkg, "sfi_audit_dump");
            assertEquals("RAW_MEMORY_SCAN_FIRST", audit.getString("verdict"));
            assertTrue("Expected firstRawMemScanSeq > 0", audit.getLong("firstRawMemScanSeq") > 0);
            assertFalse("Expected no hook bypass before raw scan in raw_first mode",
                    audit.getLong("firstHookBypassSeq") > 0);
        } finally {
            BlackBoxCore.get().stopPackage(testPkg, 0);
            if (marker.exists()) {
                //noinspection ResultOfMethodCallIgnored
                marker.delete();
            }
            if (installedForTest) {
                BlackBoxCore.get().uninstallPackageAsUser(testPkg, 0);
            }
        }
    }
}
