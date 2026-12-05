package top.niunaijun.blackboxa.gms;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Process;
import android.os.storage.StorageVolume;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

import black.android.os.storage.BRStorageVolume;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.IOCore;
import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.entity.pm.InstallResult;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public class PathStealthInstrumentationTest {

    @Test
    public void storageVolumeReturnsOriginalExternalPath() throws Exception {
        StorageVolume[] volumes = BlackBoxCore.getBStorageManager()
                .getVolumeList(Process.myUid(), "com.dts.freefiremax", 0, 0);
        assertNotNull(volumes);
        assertTrue(volumes.length > 0);
        for (StorageVolume volume : volumes) {
            File dir = BRStorageVolume.get(volume).mPath();
            if (dir != null) {
                String path = dir.getAbsolutePath();
                assertFalse("StorageVolume leaked blackbox path: " + path, path.contains("blackbox"));
                assertFalse("StorageVolume leaked host pkg: " + path, path.contains("top.niunaijun"));
            }
        }
    }

    @Test
    public void guestProcessSeesOriginalPathsRedirectsIoAndFiltersProc() throws Exception {
        Context testCtx = InstrumentationRegistry.getInstrumentation().getContext();
        String testPkg = testCtx.getPackageName();
        boolean installedForTest = !BlackBoxCore.getBPackageManager().isInstalled(testPkg, 0);
        InstallResult installed = BlackBoxCore.get().installPackageAsUser(testPkg, 0);
        assertTrue("Could not install the storage test fixture: " + installed.msg, installed.success);
        File reportFile = new File(BEnvironment.getVirtualRoot(), "stealth-report.json");
        if (reportFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            reportFile.delete();
        }
        try {
            Intent launch = new Intent()
                    .setPackage(testPkg)
                    .setComponent(new ComponentName(testPkg, StealthCheckActivity.class.getName()))
                    .putExtra(StealthCheckActivity.EXTRA_REPORT_PATH, reportFile.getAbsolutePath())
                    .putExtra(StealthCheckActivity.EXTRA_HOST_PID, Process.myPid())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            BlackBoxCore.getBActivityManager().startActivity(launch, 0);

            long deadline = System.currentTimeMillis() + 15000L;
            while (!reportFile.exists() && System.currentTimeMillis() < deadline) {
                Thread.sleep(150L);
            }
            assertTrue("Timed out waiting for virtual guest StealthCheckActivity report", reportFile.exists());

            byte[] bytes = new byte[(int) reportFile.length()];
            try (FileInputStream fis = new FileInputStream(reportFile)) {
                int read = fis.read(bytes);
                assertTrue(read > 0);
            }
            JSONObject report = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            assertTrue("Guest check failed: " + report.optString("error"), report.optBoolean("ok", false));

            String expectedData = IOCore.getDisplayDataDir(testPkg);
            if (IOCore.shouldSpoofInternalDataDir()) {
                assertEquals(expectedData, report.getString("dataDir"));
                assertEquals(expectedData, report.getString("appInfoDataDir"));
                assertEquals(expectedData, report.getString("pmAppInfoDataDir"));
                assertEquals(expectedData + "/files", report.getString("filesDir"));
                assertEquals(expectedData + "/files", report.getString("filesCanonical"));
            }
            String filesCanonical = report.getString("filesCanonical");
            assertFalse("Canonical path leaked /blackbox: " + filesCanonical,
                    filesCanonical.contains("/blackbox"));
            assertFalse("OBB dir leaked blackbox: " + report.getString("obbDir"),
                    report.getString("obbDir").contains("/blackbox")
                            || report.getString("obbDir").contains("top.niunaijun.blackbox/"));
            assertTrue("Expected standard OBB path",
                    report.getString("obbDir").endsWith("/Android/obb/" + testPkg));
            assertFalse("External files dir leaked blackbox: " + report.getString("extFilesDir"),
                    report.getString("extFilesDir").contains("/blackbox")
                            || report.getString("extFilesDir").contains("top.niunaijun.blackbox/"));
            assertTrue("Expected standard external files dir",
                    report.getString("extFilesDir").endsWith("/Android/data/" + testPkg + "/files"));
            assertFalse("External root leaked blackbox: " + report.getString("extRoot"),
                    report.getString("extRoot").contains("/blackbox")
                            || report.getString("extRoot").contains("top.niunaijun.blackbox"));

            assertTrue(report.getBoolean("internalRenameOk"));
            assertEquals("internal-ok", report.getString("internalReadBack"));
            assertEquals(11L, report.getLong("statInternalSize"));

            assertTrue(report.getBoolean("extLongExists"));
            assertTrue("Expected shortened external hotfix path < 240 chars, got "
                    + report.getInt("extLongLen"), report.getInt("extLongLen") < 240);

            // Verify external file physically landed inside BlackBox's isolated sandbox dir
            File realExtFile = new File(
                    BEnvironment.getExternalUserDir(0),
                    "Android/data/" + testPkg + "/files/contentcache/Temp/android/MultiThread/CompulsoryRes/gameassetbundles/localization/lochotfix.xvkrvINa6tWn~2FriJ2NoBgyAyp3o~3D.flag");
            assertTrue("Redirected external file missing at " + realExtFile.getAbsolutePath(),
                    realExtFile.exists());

            String assetPath = report.getString("assetPath");
            assertEquals(report.getString("extFilesDir") + "/" + StealthCheckActivity.NESTED_ASSET, assetPath);
            assertTrue(assetPath.length() < 256);
            assertEquals(assetPath, report.getString("assetCanonical"));
            assertEquals(8L, report.getLong("assetSize"));
            assertEquals("asset-ok", report.getString("assetContent"));
            assertTrue(report.getBoolean("assetListed"));
            assertTrue(report.getBoolean("partialGone"));
            assertTrue(report.getBoolean("assetDeleted"));
            File backingAsset = new File(BEnvironment.getExternalDataFilesDir(testPkg, 0),
                    StealthCheckActivity.NESTED_ASSET);
            assertTrue("Fixture should exceed 256 bytes in backing storage", backingAsset.getPath().length() > 256);
            assertFalse(backingAsset.exists());

            // Verify internal file physically landed inside BlackBox's isolated internal dataDir
            File realInternalFile = new File(
                    BEnvironment.getDataDir(testPkg, 0),
                    "files/stealth_internal_renamed.txt");
            assertTrue("Redirected internal file missing at " + realInternalFile.getAbsolutePath(),
                    realInternalFile.exists());

            // Verify /proc/self/maps, smaps, thread-self, task/<tid>, mounts, fd readlink, and host probe blocking
            assertTrue("Expected non-empty filtered /proc/self/maps", report.getInt("mapsLineCount") > 0);
            assertFalse("Expected /proc/self/maps not to leak host/blackbox markers",
                    report.getBoolean("mapsContainsBlackbox"));
            assertTrue("Expected non-empty filtered /proc/self/smaps", report.getInt("smapsLineCount") > 0);
            assertFalse("Expected /proc/self/smaps not to leak host/blackbox markers",
                    report.getBoolean("smapsContainsBlackbox"));
            assertTrue("Expected non-empty filtered /proc/thread-self/maps", report.getInt("threadSelfMapsLineCount") > 0);
            assertFalse("Expected /proc/thread-self/maps not to leak host/blackbox markers",
                    report.getBoolean("threadSelfMapsContainsBlackbox"));
            assertTrue("Expected non-empty filtered /proc/<tid>/maps", report.getInt("tidMapsLineCount") > 0);
            assertFalse("Expected /proc/<tid>/maps not to leak host/blackbox markers",
                    report.getBoolean("tidMapsContainsBlackbox"));
            assertTrue("Expected non-empty filtered /proc/self/task/<tid>/maps", report.getInt("taskMapsLineCount") > 0);
            assertFalse("Expected /proc/self/task/<tid>/maps not to leak host/blackbox markers",
                    report.getBoolean("taskMapsContainsBlackbox"));
            assertTrue("Expected non-empty filtered /proc/self/mounts", report.getInt("mountsLineCount") > 0);
            assertFalse("Expected /proc/self/mounts not to leak host/blackbox markers",
                    report.getBoolean("mountsContainsBlackbox"));
            assertEquals(testPkg, report.getString("threadSelfCmdline"));
            assertEquals("/proc/self/maps", report.getString("mapsFdLink"));
            assertEquals("/proc/self/maps", report.getString("mapsCanonical"));
            assertFalse("Host /data/data path should appear non-existent to guest",
                    report.getBoolean("hostDataExists"));
            assertFalse("Host /data/user/0 path should appear non-existent to guest",
                    report.getBoolean("hostUserDataExists"));
            assertFalse("BlackBox system dir should appear non-existent to guest",
                    report.getBoolean("blackboxSystemExists"));
            assertTrue("Virtual container package path should be blocked",
                    report.getBoolean("virtualAppBlocked"));
            assertFalse("/proc/self/map_files should not be listable",
                    report.getBoolean("mapFilesListed"));
            assertTrue("Expected non-empty /proc/self/status", report.getInt("statusLineCount") > 0);
            assertFalse("Expected /proc/self/status not to leak host/blackbox markers",
                    report.getBoolean("statusContainsBlackbox"));
            String expectedComm = testPkg.length() > 15
                    ? testPkg.substring(testPkg.length() - 15)
                    : testPkg;
            String procStat = report.getString("procStat");
            assertFalse("Expected /proc/self/stat not to leak host :pN suffix: " + procStat,
                    procStat.contains(":p"));
            assertTrue("Expected /proc/self/stat to report guest comm (" + expectedComm + "): " + procStat,
                    procStat.contains("(" + expectedComm + ")"));
            assertEquals("Expected /proc/self/comm to report guest comm",
                    expectedComm, report.getString("procComm"));
            assertFalse("/proc/self/pagemap should not be readable",
                    report.getBoolean("pagemapReadable"));
            assertTrue("Expected /proc/self/./maps to be readable",
                    report.getInt("dotMapsCount") > 0);
            assertFalse("Expected /proc/self/./maps not to leak blackbox paths",
                    report.getBoolean("dotMapsLeaked"));
            assertTrue("Expected /proc/self/fd/../maps to be readable",
                    report.getInt("dotDotMapsCount") > 0);
            assertFalse("Expected /proc/self/fd/../maps not to leak blackbox paths",
                    report.getBoolean("dotDotMapsLeaked"));
            assertFalse("/proc/self/map_files should not report exists()",
                    report.getBoolean("mapFilesExists"));
            assertTrue("Expected host PID > 0 in test report",
                    report.getInt("hostPid") > 0);
            assertFalse("/proc/<hostPid> should be hidden via File.exists()",
                    report.getBoolean("hostPidExists"));
            assertFalse("/proc/<hostPid>/cmdline should not be readable",
                    report.getBoolean("hostPidCmdlineReadable"));
            assertTrue("/proc list should remain non-empty",
                    report.getBoolean("procListNonEmpty"));
            assertTrue("Guest self PID should remain visible in /proc list",
                    report.getBoolean("selfPidInProcList"));
            assertFalse("Host PID should be filtered from /proc list",
                    report.getBoolean("hostPidInProcList"));

            String sourceDir = report.getString("sourceDir");
            String publicSourceDir = report.getString("publicSourceDir");
            String nativeLibraryDir = report.getString("nativeLibraryDir");
            String pmSourceDir = report.getString("pmSourceDir");
            String pmPublicSourceDir = report.getString("pmPublicSourceDir");
            String pmNativeLibraryDir = report.getString("pmNativeLibraryDir");

            assertFalse("sourceDir must not be empty", sourceDir.isEmpty());
            assertTrue("Expected APK path in sourceDir, got: " + sourceDir,
                    sourceDir.endsWith(".apk") && sourceDir.contains(testPkg));
            assertFalse("sourceDir leaked /blackbox/: " + sourceDir,
                    sourceDir.contains("/blackbox/"));
            assertTrue("sourceDir is not a readable APK file: " + sourceDir,
                    report.getBoolean("sourceDirUsable"));

            assertEquals("publicSourceDir should match sourceDir", sourceDir, publicSourceDir);
            assertTrue("publicSourceDir is not a readable APK file: " + publicSourceDir,
                    report.getBoolean("publicSourceDirUsable"));

            assertFalse("nativeLibraryDir must not be empty", nativeLibraryDir.isEmpty());
            assertTrue("nativeLibraryDir should reference guest package: " + nativeLibraryDir,
                    nativeLibraryDir.contains(testPkg) && nativeLibraryDir.startsWith("/"));
            assertFalse("nativeLibraryDir leaked /blackbox/: " + nativeLibraryDir,
                    nativeLibraryDir.contains("/blackbox/"));

            assertEquals("PM sourceDir mismatch", sourceDir, pmSourceDir);
            assertEquals("PM publicSourceDir mismatch", publicSourceDir, pmPublicSourceDir);
            assertEquals("PM nativeLibraryDir mismatch", nativeLibraryDir, pmNativeLibraryDir);
            if (IOCore.shouldSpoofInternalDataDir()) {
                assertTrue("Expected spoofed /data/app sourceDir: " + sourceDir,
                        sourceDir.startsWith("/data/app/"));
                assertFalse("sourceDir leaked host package: " + sourceDir,
                        sourceDir.contains("top.niunaijun.blackbox/"));
                assertFalse("nativeLibraryDir leaked host package: " + nativeLibraryDir,
                        nativeLibraryDir.contains("top.niunaijun.blackbox/"));
            }
            assertTrue("Concurrent /proc reads failed or leaked",
                    report.getBoolean("concurrentProcOk"));
            assertFalse("Parent traversal files/../../ must not expose container directories",
                    report.getBoolean("dotDotParentListed"));
            assertTrue("Relative .. inside guest files dir should still resolve",
                    report.getBoolean("dotDotInsideWorks"));
            if (IOCore.shouldSpoofInternalDataDir()) {
                String tmpdir = report.getString("javaIoTmpdir");
                assertFalse("java.io.tmpdir leaked host/blackbox path: " + tmpdir,
                        tmpdir.contains("top.niunaijun.blackbox") || tmpdir.contains("/blackbox/"));
            }
        } finally {
            //noinspection ResultOfMethodCallIgnored
            reportFile.delete();
            BlackBoxCore.get().stopPackage(testPkg, 0);
            if (installedForTest) {
                BlackBoxCore.get().uninstallPackageAsUser(testPkg, 0);
            }
        }
    }
}
