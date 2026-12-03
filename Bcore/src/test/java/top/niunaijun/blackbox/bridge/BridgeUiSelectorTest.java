package top.niunaijun.blackbox.bridge;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class BridgeUiSelectorTest {

    private List<BridgeUiSelector.NodeMeta> sampleNodes() {
        return Arrays.asList(
                new BridgeUiSelector.NodeMeta(
                        "node-1", "com.app:id/title", "Welcome Home", "Header banner",
                        "android.widget.TextView", false, true, true, 0, 0, 1080, 100
                ),
                new BridgeUiSelector.NodeMeta(
                        "node-2#v14", "com.app:id/btn_login", "Sign In", "Login button",
                        "android.widget.Button", true, true, true, 100, 200, 500, 320
                ),
                new BridgeUiSelector.NodeMeta(
                        "node-3#v15", "com.app:id/btn_login", "Sign In", "Second login button",
                        "android.widget.Button", true, false, true, 100, 340, 500, 460
                ),
                new BridgeUiSelector.NodeMeta(
                        "node-4", "com.app:id/hidden", "Secret", "",
                        "android.widget.TextView", true, true, false, 0, 0, 10, 10
                )
        );
    }

    @Test
    public void matchesSelectorsAndIndexes() {
        List<BridgeUiSelector.NodeMeta> nodes = sampleNodes();

        BridgeUiSelector.SelectorSpec byVirtualId = new BridgeUiSelector.SelectorSpec(
                "node-2#v14", null, null, null, null, null, null, null, null, 0);
        assertTrue(byVirtualId.hasCriteria());
        assertEquals("node-2#v14", byVirtualId.findMatch(nodes).id);

        BridgeUiSelector.SelectorSpec byContainsAndIndex = new BridgeUiSelector.SelectorSpec(
                null, "com.app:id/btn_login", null, "sign in", null, null, null, true, null, 1);
        BridgeUiSelector.NodeMeta second = byContainsAndIndex.findMatch(nodes);
        assertNotNull(second);
        assertEquals("node-3#v15", second.id);

        BridgeUiSelector.SelectorSpec enabledOnly = new BridgeUiSelector.SelectorSpec(
                null, "com.app:id/btn_login", null, null, null, "button", null, null, true, 1);
        assertNull(enabledOnly.findMatch(nodes));

        BridgeUiSelector.SelectorSpec hiddenIgnored = new BridgeUiSelector.SelectorSpec(
                null, "com.app:id/hidden", null, null, null, null, null, null, null, 0);
        assertNull(hiddenIgnored.findMatch(nodes));

        BridgeUiSelector.SelectorSpec empty = new BridgeUiSelector.SelectorSpec(
                null, null, null, null, null, null, null, null, null, 0);
        assertFalse(empty.hasCriteria());
        assertNull(empty.findMatch(nodes));
    }

    @Test
    public void clampsNormalizedCoordinatesToWindowBounds() {
        assertEquals(0, BridgeUiSelector.normToPx(0.0, 1080));
        assertEquals(1079, BridgeUiSelector.normToPx(1.0, 1080));
        assertEquals(0, BridgeUiSelector.normToPx(-0.5, 1080));
        assertEquals(1079, BridgeUiSelector.normToPx(1.8, 1080));
        assertEquals(0, BridgeUiSelector.normToPx(Double.NaN, 1080));
        assertEquals(0, BridgeUiSelector.normToPx(0.5, 1));
        assertEquals(540, BridgeUiSelector.normToPx(0.5, 1081));
    }
}
