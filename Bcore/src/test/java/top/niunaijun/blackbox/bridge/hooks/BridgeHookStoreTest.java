package top.niunaijun.blackbox.bridge.hooks;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class BridgeHookStoreTest {

    @Test
    public void validatesIdsClassNamesAndPackageFilters() {
        assertTrue(BridgeHookStore.isValidId("gms-broker-rewrite_1.0"));
        assertFalse(BridgeHookStore.isValidId("../escape"));
        assertFalse(BridgeHookStore.isValidId("has space"));
        assertFalse(BridgeHookStore.isValidId(""));

        assertTrue(BridgeHookStore.isValidClassName("com.example.hooks.GmsHook"));
        assertTrue(BridgeHookStore.isValidClassName("com.example.Outer$Inner"));
        assertFalse(BridgeHookStore.isValidClassName("123Invalid"));
        assertFalse(BridgeHookStore.isValidClassName("com.example..Bad"));

        assertTrue(BridgeHookStore.matchesPackage("*", "com.skgames.trafficrider"));
        assertTrue(BridgeHookStore.matchesPackage("com.skgames.*", "com.skgames.trafficrider"));
        assertTrue(BridgeHookStore.matchesPackage("com.skgames.trafficrider", "com.skgames.trafficrider"));
        assertFalse(BridgeHookStore.matchesPackage("com.other.app", "com.skgames.trafficrider"));
        assertFalse(BridgeHookStore.matchesPackage("com.skgames.*", null));
    }

    @Test
    public void validatesDexMagicAndSizeBounds() {
        byte[] validDex = new byte[128];
        validDex[0] = 'd';
        validDex[1] = 'e';
        validDex[2] = 'x';
        validDex[3] = '\n';
        validDex[4] = '0';
        validDex[5] = '3';
        validDex[6] = '9';
        validDex[7] = 0;
        assertTrue(BridgeHookStore.isValidDexBytes(validDex));

        byte[] badMagic = validDex.clone();
        badMagic[0] = 'P';
        assertFalse(BridgeHookStore.isValidDexBytes(badMagic));

        byte[] tooSmall = new byte[32];
        System.arraycopy(validDex, 0, tooSmall, 0, 8);
        assertFalse(BridgeHookStore.isValidDexBytes(tooSmall));
    }

    @Test
    public void parsesSafeParcelHeadersCorrectly() {
        int compact = (12 << 16) | SafeParcelRewriter.GMS_CALLING_PACKAGE_FIELD_ID;
        assertEquals(4, SafeParcelRewriter.fieldId(compact));
        assertFalse(SafeParcelRewriter.hasExtendedLength(compact));
        assertEquals(12, SafeParcelRewriter.compactLength(compact));

        int extended = SafeParcelRewriter.extendedHeader(SafeParcelRewriter.SAFEPARCEL_OBJECT_MAGIC);
        assertEquals(SafeParcelRewriter.SAFEPARCEL_OBJECT_MAGIC, SafeParcelRewriter.fieldId(extended));
        assertTrue(SafeParcelRewriter.hasExtendedLength(extended));
    }

    @Test
    public void coercesTypedReturnValues() {
        assertEquals(Boolean.TRUE, DynamicHookRuntime.coerceReturnValue(boolean.class, true, ""));
        assertEquals(Boolean.FALSE, DynamicHookRuntime.coerceReturnValue(boolean.class, null, ""));
        assertEquals(Integer.valueOf(42), DynamicHookRuntime.coerceReturnValue(int.class, 42, ""));
        assertEquals(Integer.valueOf(0), DynamicHookRuntime.coerceReturnValue(int.class, null, ""));
        assertEquals("ok", DynamicHookRuntime.coerceReturnValue(String.class, "ok", ""));
        assertNull(DynamicHookRuntime.coerceReturnValue(void.class, "ignored", ""));
    }
}
