package top.niunaijun.blackbox.gms.embedded;

import android.content.Context;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Encrypted credential store backed by AndroidKeyStore AES/GCM/NoPadding (API 23+).
 */
public final class EmbeddedGoogleStore {
    private static final byte VERSION_ENCRYPTED = 1;
    private static final byte VERSION_PLAIN = 2;

    private final String alias;
    private final Context context;
    private final AtomicFile file;

    public EmbeddedGoogleStore(Context context) {
        this.context = context.getApplicationContext();
        this.alias = this.context.getPackageName() + ".blackbox.embedded.google.v1";
        this.file = new AtomicFile(new File(this.context.getNoBackupFilesDir(), "embedded-google-v1.enc"));
    }

    private SecretKey key() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        if (!keyStore.containsAlias(alias)) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                throw new UnsupportedOperationException("AndroidKeyStore AES requires API 23+");
            }
            KeyGenerator keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            keyGenerator.init(new KeyGenParameterSpec.Builder(
                    alias, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build());
            keyGenerator.generateKey();
        }
        return (SecretKey) keyStore.getKey(alias, null);
    }

    public synchronized JSONObject read() throws Exception {
        if (!file.getBaseFile().exists()) {
            return new JSONObject();
        }
        byte[] raw = file.readFully();
        if (raw.length >= 2 && raw[0] == VERSION_PLAIN && Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return new JSONObject(new String(raw, 1, raw.length - 1, StandardCharsets.UTF_8));
        }
        if (raw.length >= 30 && raw[0] == VERSION_ENCRYPTED) {
            int ivLen = raw[1] & 0xFF;
            int offset = ivLen + 2;
            if (ivLen != 12 || raw.length <= offset) {
                throw new IOException("Invalid credential-store nonce");
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, Arrays.copyOfRange(raw, 2, offset)));
            cipher.updateAAD(context.getPackageName().getBytes(StandardCharsets.UTF_8));
            byte[] plain = cipher.doFinal(raw, offset, raw.length - offset);
            try {
                return new JSONObject(new String(plain, StandardCharsets.UTF_8));
            } finally {
                Arrays.fill(plain, (byte) 0);
            }
        }
        throw new IOException("Invalid embedded Google credential store");
    }

    public synchronized void write(JSONObject data) throws Exception {
        byte[] plain = data.toString().getBytes(StandardCharsets.UTF_8);
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                FileOutputStream out = file.startWrite();
                try {
                    out.write(VERSION_PLAIN);
                    out.write(plain);
                    file.finishWrite(out);
                } catch (Exception e) {
                    file.failWrite(out);
                    throw e;
                }
                return;
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key());
            cipher.updateAAD(context.getPackageName().getBytes(StandardCharsets.UTF_8));
            byte[] iv = cipher.getIV();
            byte[] encrypted = cipher.doFinal(plain);
            FileOutputStream out = file.startWrite();
            try {
                out.write(VERSION_ENCRYPTED);
                out.write(iv.length);
                out.write(iv);
                out.write(encrypted);
                file.finishWrite(out);
            } catch (Exception e) {
                file.failWrite(out);
                throw e;
            }
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }
}
