package top.niunaijun.blackboxa.bridge;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

public class AdbProcPathTest {

    @Test
    public void parsesValidProcPaths() {
        AdbCommandExecutor.ProcPath root = AdbCommandExecutor.parseProcPath("/proc");
        assertNotNull(root);
        assertEquals(AdbCommandExecutor.ProcPath.Kind.ROOT, root.kind);
        assertEquals("", root.relPath);

        AdbCommandExecutor.ProcPath rootSlash = AdbCommandExecutor.parseProcPath("/proc/");
        assertNotNull(rootSlash);
        assertEquals(AdbCommandExecutor.ProcPath.Kind.ROOT, rootSlash.kind);

        AdbCommandExecutor.ProcPath pidRoot = AdbCommandExecutor.parseProcPath("/proc/4321");
        assertNotNull(pidRoot);
        assertEquals(AdbCommandExecutor.ProcPath.Kind.PID, pidRoot.kind);
        assertEquals(Integer.valueOf(4321), pidRoot.pid);
        assertEquals("", pidRoot.relPath);

        AdbCommandExecutor.ProcPath pidStatus = AdbCommandExecutor.parseProcPath("/proc/4321/status");
        assertNotNull(pidStatus);
        assertEquals(AdbCommandExecutor.ProcPath.Kind.PID, pidStatus.kind);
        assertEquals(Integer.valueOf(4321), pidStatus.pid);
        assertEquals("status", pidStatus.relPath);

        AdbCommandExecutor.ProcPath selfTask = AdbCommandExecutor.parseProcPath("/proc/self/task/12/stat");
        assertNotNull(selfTask);
        assertEquals(AdbCommandExecutor.ProcPath.Kind.SELF, selfTask.kind);
        assertNull(selfTask.pid);
        assertEquals("task/12/stat", selfTask.relPath);

        AdbCommandExecutor.ProcPath guestFd = AdbCommandExecutor.parseProcPath("/proc/guest/fd/");
        assertNotNull(guestFd);
        assertEquals(AdbCommandExecutor.ProcPath.Kind.GUEST, guestFd.kind);
        assertNull(guestFd.pid);
        assertEquals("fd", guestFd.relPath);
    }

    @Test
    public void rejectsInvalidProcPaths() {
        String[] invalid = {
                null,
                "",
                "/guest/obb/main.obb",
                "/data/local/tmp",
                "/proc/0/status",
                "/proc/-1/status",
                "/proc/abc/status",
                "/proc/4321/../status",
                "/proc/4321/./status",
                "/proc/4321//status",
                "/proc/4321/task\\1/status",
                "/proc/4321/bad\0"
        };
        for (String path : invalid) {
            assertNull("Expected null for invalid proc path: " + path,
                    AdbCommandExecutor.parseProcPath(path));
        }
    }
}
