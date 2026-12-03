package top.niunaijun.blackbox.bridge;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class BridgeGuestProfilerTest {

    @Test
    public void validatesAllowedProcReadPaths() {
        String[] valid = {
                "status", "stat", "statm", "smaps_rollup", "smaps", "maps",
                "cmdline", "comm", "oom_score", "oom_score_adj", "oom_adj",
                "limits", "io", "sched", "schedstat", "wchan", "cgroup", "mountinfo",
                "fdinfo/0", "fdinfo/42",
                "task/1234/status", "task/1234/stat", "task/1234/statm",
                "task/1234/comm", "task/1234/sched", "task/1234/schedstat",
                "task/1234/wchan", "task/1234/io"
        };
        for (String path : valid) {
            assertEquals(path, BridgeGuestProfiler.validateProcReadPath(path));
        }
    }

    @Test
    public void rejectsUnsafeOrDisallowedProcReadPaths() {
        String[] invalid = {
                null,
                "",
                "/status",
                "status/",
                "../status",
                "task/../status",
                "./status",
                "task//123/status",
                "task\\123\\status",
                "bad\0char",
                "bad\nchar",
                "/etc/passwd",
                "mem",
                "environ",
                "pagemap",
                "auxv",
                "attr/current",
                "fd/0",
                "fdinfo/abc",
                "fdinfo/12/extra",
                "task/abc/status",
                "task/123/mem",
                "task/123/environ",
                "task/123"
        };
        for (String path : invalid) {
            try {
                BridgeGuestProfiler.validateProcReadPath(path);
                fail("Expected IllegalArgumentException for proc read path: " + path);
            } catch (IllegalArgumentException expected) {
                // Expected rejection.
            }
        }
    }

    @Test
    public void validatesProcListPaths() {
        String[] valid = {"", "fd", "fdinfo", "task", "task/1", "task/99999"};
        for (String path : valid) {
            assertEquals(path, BridgeGuestProfiler.validateProcListPath(path));
        }
        String[] invalid = {
                null, "/", "/fd", "fd/", "..", ".", "task/..", "task/abc",
                "task/123/status", "attr", "mem", "fd//1", "fd\\1", "fd\0"
        };
        for (String path : invalid) {
            try {
                BridgeGuestProfiler.validateProcListPath(path);
                fail("Expected IllegalArgumentException for proc list path: " + path);
            } catch (IllegalArgumentException expected) {
                // Expected rejection.
            }
        }
    }

    @Test
    public void parsesProcStatusFields() {
        String sample =
                "Name:\tcom.example.app\n"
                        + "State:\tS (sleeping)\n"
                        + "Tgid:\t4321\n"
                        + "Pid:\t4321\n"
                        + "VmSize:\t 1548292 kB\n"
                        + "VmRSS:\t  124512 kB\n"
                        + "VmSwap:\t    8192 kB\n"
                        + "Threads:\t42\n";
        Map<String, Long> parsed = BridgeGuestProfiler.parseProcStatus(sample);
        assertEquals(Long.valueOf(1548292L), parsed.get("vm_size_kb"));
        assertEquals(Long.valueOf(124512L), parsed.get("vm_rss_kb"));
        assertEquals(Long.valueOf(8192L), parsed.get("vm_swap_kb"));
        assertEquals(Long.valueOf(42L), parsed.get("threads"));
        assertTrue(BridgeGuestProfiler.parseProcStatus("").isEmpty());
    }

    @Test
    public void formatsDumpsysMeminfoText() throws Exception {
        JSONObject stats = new JSONObject()
                .put("summary.java-heap", "23000")
                .put("summary.native-heap", "12000")
                .put("summary.code", "5000")
                .put("summary.stack", "400")
                .put("summary.graphics", "1000")
                .put("summary.private-other", "3401")
                .put("summary.system", "1000")
                .put("summary.total-pss", "45801")
                .put("summary.total-swap", "170");

        JSONObject proc = new JSONObject()
                .put("pid", 4321)
                .put("process_name", "com.example.app")
                .put("package_name", "com.example.app")
                .put("user_id", 0)
                .put("role", "guest")
                .put("attached", true)
                .put("total_pss_kb", 45801)
                .put("total_private_dirty_kb", 43000)
                .put("total_private_clean_kb", 1000)
                .put("total_shared_dirty_kb", 170)
                .put("total_swappable_pss_kb", 170)
                .put("dalvik_pss_kb", 23456)
                .put("dalvik_private_dirty_kb", 23000)
                .put("dalvik_shared_dirty_kb", 50)
                .put("native_pss_kb", 12345)
                .put("native_private_dirty_kb", 12000)
                .put("native_shared_dirty_kb", 100)
                .put("other_pss_kb", 10000)
                .put("other_private_dirty_kb", 8000)
                .put("other_shared_dirty_kb", 20)
                .put("vm_rss_kb", 124512)
                .put("vm_size_kb", 1548292)
                .put("vm_swap_kb", 8192)
                .put("threads", 42)
                .put("fd_count", 85)
                .put("oom_score_adj", 0)
                .put("memory_stats", stats);

        JSONObject meminfo = new JSONObject()
                .put("device_memory", new JSONObject()
                        .put("total_kb", 3900000L)
                        .put("avail_kb", 1200000L)
                        .put("threshold_kb", 256000L)
                        .put("low_memory", false))
                .put("processes", new JSONArray().put(proc));

        String formatted = BridgeGuestProfiler.formatDumpsysMeminfo(meminfo);
        assertTrue(formatted.contains("Applications Memory Usage (in Kilobytes):"));
        assertTrue(formatted.contains("** MEMINFO in pid 4321 [com.example.app] **"));
        assertTrue(formatted.contains("                 Pss  Private  Private   Shared"));
        assertTrue(formatted.contains("        TOTAL  45801    43000     1000      170"));
        assertTrue(formatted.contains("App Summary"));
        assertTrue(formatted.contains("Java Heap:"));
        assertTrue(formatted.contains("Native Heap:"));
        assertTrue(formatted.contains("Code:"));
        assertTrue(formatted.contains("Stack:"));
        assertTrue(formatted.contains("Graphics:"));
        assertTrue(formatted.contains("Private Other:"));
        assertTrue(formatted.contains("System:"));
        assertTrue(formatted.contains("TOTAL:"));
        assertTrue(formatted.contains("VmRSS: 124512 kB"));
        assertTrue(formatted.contains("VmSize: 1548292 kB"));
        assertTrue(formatted.contains("Threads: 42"));
        assertTrue(formatted.contains("FDs: 85"));
        assertTrue(formatted.contains("oom_score_adj: 0"));
        assertTrue(formatted.contains("Total RAM:"));
    }
}
