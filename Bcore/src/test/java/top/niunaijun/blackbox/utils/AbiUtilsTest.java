package top.niunaijun.blackbox.utils;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AbiUtilsTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private File createApkWithEntries(String name, String... entries) throws IOException {
        File file = tmp.newFile(name);
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(file))) {
            for (String entry : entries) {
                zos.putNextEntry(new ZipEntry(entry));
                zos.write(new byte[]{1, 2, 3, 4});
                zos.closeEntry();
            }
        }
        return file;
    }

    @Test
    public void detectsArmeabiV7aWithoutArmeabiShadowing() throws Exception {
        File apk = createApkWithEntries("v7a.apk", "classes.dex", "lib/armeabi-v7a/libnative.so");
        AbiUtils abi = new AbiUtils(apk);
        assertFalse(abi.isEmptyAib());
        assertTrue(abi.is32Bit());
        assertFalse(abi.is64Bit());
    }

    @Test
    public void scansBaseAndSplitApksTogether() throws Exception {
        File base = createApkWithEntries("base.apk", "classes.dex", "AndroidManifest.xml");
        File split = createApkWithEntries("split_config.arm64_v8a.apk", "lib/arm64-v8a/libsplit.so");

        AbiUtils baseOnly = new AbiUtils(base);
        assertTrue(baseOnly.isEmptyAib());

        AbiUtils combined = new AbiUtils(Arrays.asList(base, split));
        assertFalse(combined.isEmptyAib());
        assertTrue(combined.is64Bit());
        assertFalse(combined.is32Bit());
    }

    @Test
    public void detectsX86AndX86_64() throws Exception {
        File x86 = createApkWithEntries("x86.apk", "lib/x86/libfoo.so");
        AbiUtils abi32 = new AbiUtils(x86);
        assertTrue(abi32.is32Bit());
        assertFalse(abi32.is64Bit());

        File x86_64 = createApkWithEntries("x86_64.apk", "lib/x86_64/libfoo.so");
        AbiUtils abi64 = new AbiUtils(x86_64);
        assertTrue(abi64.is64Bit());
        assertFalse(abi64.is32Bit());
    }
}
