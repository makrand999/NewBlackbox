package top.niunaijun.blackboxa.bridge;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;

final class DeviceIdentity {
    private static final String PROVIDER = "AndroidKeyStore";
    private static final String ALIAS = "newblackbox-testing-device";

    private DeviceIdentity() {}

    private static synchronized KeyStore.PrivateKeyEntry entry() throws Exception {
        KeyStore store = KeyStore.getInstance(PROVIDER);
        store.load(null);
        if (!store.containsAlias(ALIAS)) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER);
            generator.initialize(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256).build());
            generator.generateKeyPair();
        }
        return (KeyStore.PrivateKeyEntry) store.getEntry(ALIAS, null);
    }

    static String publicKey() throws Exception {
        String key = Base64.encodeToString(entry().getCertificate().getPublicKey().getEncoded(), Base64.NO_WRAP);
        StringBuilder pem = new StringBuilder("-----BEGIN PUBLIC KEY-----\n");
        for (int i = 0; i < key.length(); i += 64) {
            pem.append(key, i, Math.min(i + 64, key.length())).append('\n');
        }
        return pem.append("-----END PUBLIC KEY-----").toString();
    }

    static String sign(String nonce) throws Exception {
        Signature signature = Signature.getInstance("SHA256withECDSA");
        signature.initSign(entry().getPrivateKey());
        signature.update(Base64.decode(nonce, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP));
        return Base64.encodeToString(signature.sign(), Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
    }
}
