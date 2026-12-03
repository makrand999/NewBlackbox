package top.niunaijun.blackbox.bridge;

import android.content.pm.PackageManager;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

public class BridgePluginRulesTest {

    @Test
    public void evaluatesPermissionModesAndOverrides() {
        Set<String> grant = new HashSet<>(Collections.singletonList("android.permission.CAMERA"));
        Set<String> deny = new HashSet<>(Collections.singletonList("android.permission.ACCESS_FINE_LOCATION"));

        assertEquals(Integer.valueOf(PackageManager.PERMISSION_GRANTED),
                GuestBridgePlugins.evaluatePermission("auto_grant", grant, deny, "android.permission.RECORD_AUDIO"));
        assertEquals(Integer.valueOf(PackageManager.PERMISSION_DENIED),
                GuestBridgePlugins.evaluatePermission("auto_grant", grant, deny, "android.permission.ACCESS_FINE_LOCATION"));

        assertEquals(Integer.valueOf(PackageManager.PERMISSION_DENIED),
                GuestBridgePlugins.evaluatePermission("auto_deny", grant, deny, "android.permission.RECORD_AUDIO"));
        assertEquals(Integer.valueOf(PackageManager.PERMISSION_GRANTED),
                GuestBridgePlugins.evaluatePermission("auto_deny", grant, deny, "android.permission.CAMERA"));

        assertEquals(Integer.valueOf(PackageManager.PERMISSION_GRANTED),
                GuestBridgePlugins.evaluatePermission("custom", grant, deny, "android.permission.CAMERA"));
        assertEquals(Integer.valueOf(PackageManager.PERMISSION_DENIED),
                GuestBridgePlugins.evaluatePermission("custom", grant, deny, "android.permission.ACCESS_FINE_LOCATION"));
        assertNull(GuestBridgePlugins.evaluatePermission("custom", grant, deny, "android.permission.POST_NOTIFICATIONS"));
        assertNull(GuestBridgePlugins.evaluatePermission(null, grant, deny, "android.permission.CAMERA"));
    }

    @Test
    public void matchesNetworkRulesInOrder() {
        List<GuestBridgePlugins.NetworkRule> rules = Arrays.asList(
                new GuestBridgePlugins.NetworkRule("post-login", "/v1/login", "api.example.com", "POST",
                        200, Collections.emptyMap(), "{\"ok\":true}", 0, false),
                new GuestBridgePlugins.NetworkRule("fallback-api", "/v1/", "api.example.com", "",
                        503, Collections.emptyMap(), "unavailable", 0, false)
        );

        GuestBridgePlugins.NetworkRule loginMatch = GuestBridgePlugins.matchNetworkRule(
                rules, "post", "https://api.example.com/v1/login", "api.example.com");
        assertNotNull(loginMatch);
        assertEquals("post-login", loginMatch.id);

        GuestBridgePlugins.NetworkRule getMatch = GuestBridgePlugins.matchNetworkRule(
                rules, "GET", "https://api.example.com/v1/login", "api.example.com");
        assertNotNull(getMatch);
        assertEquals("fallback-api", getMatch.id);

        assertNull(GuestBridgePlugins.matchNetworkRule(
                rules, "GET", "https://other.example.com/v1/login", "other.example.com"));
    }
}
