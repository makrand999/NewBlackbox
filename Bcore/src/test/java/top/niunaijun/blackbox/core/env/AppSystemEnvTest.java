package top.niunaijun.blackbox.core.env;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AppSystemEnvTest {

    @Test
    public void recognizesCoreGooglePackages() {
        assertTrue(AppSystemEnv.isGooglePackage("com.google.android.gms"));
        assertTrue(AppSystemEnv.isGooglePackage("com.android.vending"));
        assertTrue(AppSystemEnv.isGooglePackage("com.google.android.gsf"));
        assertFalse(AppSystemEnv.isGooglePackage("com.skgames.trafficrider"));
        assertFalse(AppSystemEnv.isGooglePackage("top.niunaijun.blackbox"));
        assertFalse(AppSystemEnv.isGooglePackage(null));
    }
}
