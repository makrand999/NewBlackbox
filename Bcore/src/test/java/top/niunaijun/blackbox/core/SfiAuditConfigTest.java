package top.niunaijun.blackbox.core;

import org.junit.Test;

import top.niunaijun.blackbox.app.configuration.ClientConfiguration;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

public class SfiAuditConfigTest {

    @Test
    public void clientConfigurationDefaultsSfiAuditToDisabled() {
        ClientConfiguration config = new ClientConfiguration() {
            @Override
            public String getHostPackageName() {
                return "top.niunaijun.blackbox";
            }
        };
        assertFalse(config.isSfiAuditEnabled());
        assertFalse(config.isHideRoot());
        assertFalse(config.isDisableFlagSecure());
        assertEquals("top.niunaijun.blackbox", config.getHostPackageName());
    }
}
