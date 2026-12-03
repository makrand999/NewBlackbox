package top.niunaijun.blackbox.bridge;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.fail;

public class BridgeGuestFilesTest {

    @Test
    public void validatesSafeRelativePaths() {
        assertArrayEquals(new String[0], BridgeGuestFiles.pathParts("", true));
        assertArrayEquals(new String[]{"prefs", "user.xml"}, BridgeGuestFiles.pathParts("prefs/user.xml", false));
    }

    @Test
    public void rejectsPathTraversalAndInvalidSegments() {
        String[] badPaths = {
                "",
                "../secret.xml",
                "sub/../secret.xml",
                "./secret.xml",
                "/absolute/path",
                "bad\\segment",
                "sub//empty",
                "ctrl\nchar"
        };
        for (String path : badPaths) {
            try {
                BridgeGuestFiles.pathParts(path, false);
                fail("Expected IllegalArgumentException for path: " + path);
            } catch (IllegalArgumentException expected) {
                // Expected rejection.
            }
        }
    }
}
