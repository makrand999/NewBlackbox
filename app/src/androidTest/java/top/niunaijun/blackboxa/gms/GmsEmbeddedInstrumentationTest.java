package top.niunaijun.blackboxa.gms;

import android.accounts.Account;
import android.accounts.AuthenticatorDescription;
import android.app.Activity;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.RemoteException;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.TextView;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.fake.frameworks.BAccountManager;
import top.niunaijun.blackbox.gms.GmsBridge;
import top.niunaijun.blackbox.gms.GmsCallbacksProxy;
import top.niunaijun.blackbox.gms.GmsServiceBrokerProxy;
import top.niunaijun.blackbox.gms.GmsSignInBridgeActivity;
import top.niunaijun.blackbox.gms.GmsSignInParcelCodec;
import top.niunaijun.blackbox.gms.embedded.EmbeddedGoogleAuth;
import top.niunaijun.blackbox.gms.embedded.EmbeddedGoogleConsentActivity;
import top.niunaijun.blackbox.gms.embedded.EmbeddedGoogleLoginActivity;
import top.niunaijun.blackbox.gms.embedded.EmbeddedGoogleStore;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public class GmsEmbeddedInstrumentationTest {

    private Context targetContext() {
        return InstrumentationRegistry.getInstrumentation().getTargetContext();
    }

    @Test
    public void embeddedGmsModeAndEncryptedStoreRoundTripWork() throws Exception {
        Context ctx = targetContext();
        assertTrue("Expected embedded GMS active when virtual microG is not installed",
                GmsBridge.isEmbeddedGmsEnabled(0));

        EmbeddedGoogleStore store = new EmbeddedGoogleStore(ctx);
        JSONObject backup = new JSONObject(store.read().toString());
        try {
            JSONObject updated = new JSONObject(backup.toString());
            JSONObject accounts = updated.optJSONObject("accounts");
            if (accounts == null) {
                accounts = new JSONObject();
            }
            accounts.put("test.gms.user@gmail.com", new JSONObject()
                    .put("id", "9988776655")
                    .put("email", "test.gms.user@gmail.com")
                    .put("token", "aas_et/dummy"));
            updated.put("accounts", accounts);
            store.write(updated);

            Account[] realAccounts = GmsBridge.getRealGoogleAccounts(ctx);
            assertNotNull(realAccounts);
            boolean found = false;
            for (Account acc : realAccounts) {
                assertEquals("com.google", acc.type);
                if ("test.gms.user@gmail.com".equals(acc.name)) {
                    found = true;
                }
            }
            assertTrue("Expected encrypted store account exposed through EmbeddedGoogleProvider", found);
            assertEquals("9988776655",
                    GmsBridge.requestGoogleAccountId(ctx, new Account("test.gms.user@gmail.com", "com.google")));
        } finally {
            store.write(backup);
        }
    }

    @Test
    public void accountManagerServiceIncludesGoogleAuthenticatorAndAccounts() throws Exception {
        Context ctx = targetContext();
        AuthenticatorDescription[] types = BAccountManager.get().getAuthenticatorTypes();
        assertNotNull(types);
        boolean hasGoogleAuth = false;
        for (AuthenticatorDescription desc : types) {
            if ("com.google".equals(desc.type)) {
                hasGoogleAuth = true;
                break;
            }
        }
        assertTrue("Expected com.google authenticator description in embedded GMS mode", hasGoogleAuth);

        EmbeddedGoogleStore store = new EmbeddedGoogleStore(ctx);
        JSONObject backup = new JSONObject(store.read().toString());
        try {
            JSONObject updated = new JSONObject(backup.toString());
            JSONObject accounts = updated.optJSONObject("accounts");
            if (accounts == null) {
                accounts = new JSONObject();
            }
            accounts.put("test.acct.mgr@gmail.com", new JSONObject()
                    .put("id", "1122334455")
                    .put("email", "test.acct.mgr@gmail.com")
                    .put("token", "aas_et/dummy2"));
            updated.put("accounts", accounts);
            store.write(updated);

            Account[] googleAccounts = BAccountManager.get()
                    .getAccountsByTypeForPackage("com.google", ctx.getPackageName());
            assertNotNull(googleAccounts);
            boolean found = false;
            for (Account acc : googleAccounts) {
                if ("test.acct.mgr@gmail.com".equals(acc.name)) {
                    found = true;
                    break;
                }
            }
            assertTrue("Expected embedded Google account exposed via BAccountManager", found);

            Account[] asUser = BAccountManager.get().getAccountsAsUser("com.google");
            assertNotNull(asUser);
            boolean foundAsUser = false;
            for (Account acc : asUser) {
                if ("test.acct.mgr@gmail.com".equals(acc.name)) {
                    foundAsUser = true;
                    break;
                }
            }
            assertTrue("Expected embedded Google account exposed via getAccountsAsUser", foundAsUser);
        } finally {
            store.write(backup);
        }
    }

    @Test
    public void embeddedGoogleProviderRespondsToHostCalls() throws Exception {
        Context ctx = targetContext();
        Bundle accountsRes = EmbeddedGoogleAuth.call(ctx, "accounts", null);
        assertNotNull(accountsRes);
        assertNotNull(accountsRes.getStringArrayList("accounts"));

        // Uninstalled package must be rejected cleanly with CommonStatusCodes.DEVELOPER_ERROR (10)
        Bundle badReq = new Bundle();
        badReq.putString("guest", "com.nonexistent.fake.pkg");
        badReq.putInt("userId", 0);
        badReq.putString("email", "nobody@example.com");
        badReq.putString("type", "oauth2:email");
        Bundle errorRes = EmbeddedGoogleAuth.call(ctx, "rawToken", badReq);
        assertNotNull(errorRes);
        assertEquals("Expected errorCode 10 for non-installed guest package",
                10, errorRes.getInt("errorCode", 0));
    }

    @Test
    public void signInIntentAndIdTokenHelpersWork() {
        Context ctx = targetContext();
        Intent signInIntent = new Intent(GmsBridge.ACTION_GOOGLE_SIGN_IN)
                .setClassName(GmsBridge.GMS_PACKAGE, GmsBridge.SIGN_IN_HUB_ACTIVITY);
        assertTrue(GmsBridge.isGoogleSignInIntent(signInIntent));
        assertTrue(GmsBridge.isGmsService(null, signInIntent.getComponent(), signInIntent));

        Intent bridged = GmsBridge.createSignInBridgeIntent(ctx, signInIntent, "com.example.guest", 0);
        assertEquals(GmsSignInBridgeActivity.class.getName(), bridged.getComponent().getClassName());
        assertEquals("com.example.guest", bridged.getStringExtra(GmsBridge.EXTRA_CALLING_PACKAGE));
        assertTrue(GmsBridge.isEmbeddedGoogleActivityIntent(bridged));

        long expFuture = (System.currentTimeMillis() / 1000L) + 3600L;
        String header = Base64.encodeToString("{\"alg\":\"RS256\",\"kid\":\"key-1\"}".getBytes(StandardCharsets.UTF_8),
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        String payloadJson = "{\"iss\":\"https://accounts.google.com\",\"aud\":\"client-xyz\",\"exp\":" + expFuture + ",\"sub\":\"12345\"}";
        String payload = Base64.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8),
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        String fakeJwt = header + "." + payload + ".c2lnbmF0dXJl";
        assertTrue(GmsBridge.isValidGoogleIdToken(fakeJwt, "client-xyz"));
        assertFalse(GmsBridge.isValidGoogleIdToken(fakeJwt, "wrong-client"));
    }

    @Test
    public void serviceBrokerProxyShortCircuitsService91AndRewritesService44() throws Exception {
        final AtomicInteger forwardedCount = new AtomicInteger(0);
        final AtomicInteger parsedServiceId = new AtomicInteger(-1);
        final AtomicReference<String> parsedCallingPkg = new AtomicReference<>();
        final AtomicReference<Bundle> parsedExtraArgs = new AtomicReference<>();

        Binder fakeHostBroker = new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                if (code == GmsServiceBrokerProxy.TRANSACTION_GET_SERVICE) {
                    forwardedCount.incrementAndGet();
                    data.enforceInterface(GmsServiceBrokerProxy.DESCRIPTOR);
                    IBinder cb = data.readStrongBinder();
                    int hasReq = data.readInt();
                    if (hasReq != 0) {
                        int objHeader = data.readInt();
                        int len = (objHeader >>> 16) & 0xFFFF;
                        if (len == 0xFFFF) len = data.readInt();
                        int end = Math.min(data.dataPosition() + len, data.dataSize());
                        while (data.dataPosition() < end && data.dataPosition() < data.dataSize()) {
                            int fh = data.readInt();
                            int fid = fh & 0xFFFF;
                            int flen = (fh >>> 16) & 0xFFFF;
                            if (flen == 0xFFFF) flen = data.readInt();
                            int fStart = data.dataPosition();
                            int fEnd = fStart + flen;
                            if (fid == 2) {
                                parsedServiceId.set(data.readInt());
                            } else if (fid == 4) {
                                parsedCallingPkg.set(data.readString());
                            } else if (fid == 7) {
                                parsedExtraArgs.set(Bundle.CREATOR.createFromParcel(data));
                            }
                            data.setDataPosition(fEnd);
                        }
                    }
                    // Respond cleanly with no exception and invoke callback status=0 with dummy binder
                    if (reply != null) reply.writeNoException();
                    if (cb != null) {
                        Parcel cbData = Parcel.obtain();
                        Parcel cbReply = Parcel.obtain();
                        try {
                            cbData.writeInterfaceToken(GmsCallbacksProxy.DESCRIPTOR);
                            cbData.writeInt(0);
                            cbData.writeStrongBinder(new Binder());
                            cbData.writeInt(0);
                            cb.transact(GmsCallbacksProxy.TRANSACTION_ON_POST_INIT_COMPLETE, cbData, cbReply, 0);
                        } catch (RemoteException ignored) {
                        } finally {
                            cbData.recycle();
                            cbReply.recycle();
                        }
                    }
                    return true;
                }
                return false;
            }
        };

        String guestPkg = BlackBoxCore.getBPackageManager().isInstalled("com.dts.freefiremax", 0)
                ? "com.dts.freefiremax"
                : targetContext().getPackageName();
        IBinder proxy = GmsServiceBrokerProxy.wrap(fakeHostBroker, guestPkg, 0);
        assertNotNull(proxy);

        // 1) Service 91 must short-circuit directly to GmsVirtualAuthService without forwarding to host broker
        final CountDownLatch latch91 = new CountDownLatch(1);
        final AtomicInteger status91 = new AtomicInteger(-1);
        final AtomicReference<String> desc91 = new AtomicReference<>();
        Binder callbacks91 = new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                if (code == GmsCallbacksProxy.TRANSACTION_ON_POST_INIT_COMPLETE) {
                    data.enforceInterface(GmsCallbacksProxy.DESCRIPTOR);
                    status91.set(data.readInt());
                    IBinder svc = data.readStrongBinder();
                    try {
                        desc91.set(svc != null ? svc.getInterfaceDescriptor() : null);
                    } catch (RemoteException ignored) {
                    }
                    if (reply != null) reply.writeNoException();
                    latch91.countDown();
                    return true;
                }
                return false;
            }
        };
        sendGetServiceSafeParcel(proxy, callbacks91, 91, guestPkg);
        assertTrue("Timed out waiting for service 91 callback", latch91.await(3, TimeUnit.SECONDS));
        assertEquals(0, status91.get());
        assertEquals("com.google.android.gms.auth.api.signin.internal.ISignInService", desc91.get());
        assertEquals(0, forwardedCount.get());

        // 2) Service 44 must rewrite calling package to hostPkg and enrich extraArgs
        final CountDownLatch latch44 = new CountDownLatch(1);
        Binder callbacks44 = new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                if (code == GmsCallbacksProxy.TRANSACTION_ON_POST_INIT_COMPLETE) {
                    if (reply != null) reply.writeNoException();
                    latch44.countDown();
                    return true;
                }
                return false;
            }
        };
        sendGetServiceSafeParcel(proxy, callbacks44, 44, guestPkg);
        assertTrue("Timed out waiting for service 44 callback", latch44.await(3, TimeUnit.SECONDS));
        assertEquals(1, forwardedCount.get());
        assertEquals(44, parsedServiceId.get());
        assertEquals(BlackBoxCore.getHostPkg(), parsedCallingPkg.get());
        assertNotNull(parsedExtraArgs.get());
        assertEquals(guestPkg, parsedExtraArgs.get().getString("calling_package"));
        assertEquals(guestPkg, parsedExtraArgs.get().getString("real_calling_package"));
    }

    private static void sendGetServiceSafeParcel(
            IBinder broker, IBinder callbacks, int serviceId, String callingPkg) throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(GmsServiceBrokerProxy.DESCRIPTOR);
            data.writeStrongBinder(callbacks);
            data.writeInt(1); // non-null GetServiceRequest
            data.writeInt(0xFFFF0000 | 0x4F45);
            int objLenPos = data.dataPosition();
            data.writeInt(0);
            int objStart = data.dataPosition();

            // field 1: version = 1
            data.writeInt((4 << 16) | 1);
            data.writeInt(1);
            // field 2: serviceId
            data.writeInt((4 << 16) | 2);
            data.writeInt(serviceId);
            // field 3: gmsVersion
            data.writeInt((4 << 16) | 3);
            data.writeInt(12451000);
            // field 4: callingPackage
            int f4Hdr = data.dataPosition();
            data.writeInt(0);
            int f4Start = data.dataPosition();
            data.writeString(callingPkg);
            int f4End = data.dataPosition();
            data.setDataPosition(f4Hdr);
            data.writeInt(((f4End - f4Start) << 16) | 4);
            data.setDataPosition(f4End);

            // field 7: empty Bundle extraArgs
            int f7Hdr = data.dataPosition();
            data.writeInt(0);
            int f7Start = data.dataPosition();
            new Bundle().writeToParcel(data, 0);
            int f7End = data.dataPosition();
            data.setDataPosition(f7Hdr);
            data.writeInt(((f7End - f7Start) << 16) | 7);
            data.setDataPosition(f7End);

            int objEnd = data.dataPosition();
            data.setDataPosition(objLenPos);
            data.writeInt(objEnd - objStart);
            data.setDataPosition(objEnd);

            broker.transact(GmsServiceBrokerProxy.TRANSACTION_GET_SERVICE, data, reply, 0);
            reply.readException();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    @Test
    public void realGuestSignInSdkParcelRoundTripWorksIfFreeFireInstalled() throws Exception {
        if (!BlackBoxCore.getBPackageManager().isInstalled("com.dts.freefiremax", 0)) {
            return;
        }
        Context ctx = targetContext();
        Parcelable status = GmsBridge.createStatus(0, "OK", "com.dts.freefiremax", 0);
        assertNotNull("Expected SafeParcelable Status built against Free Fire GMS classes", status);

        long expFuture = (System.currentTimeMillis() / 1000L) + 3600L;
        Parcelable googleAccount = GmsBridge.createGoogleSignInAccount(
                ctx, "com.dts.freefiremax", 0, "1001", "fake.id.token", "codexaccc1@gmail.com",
                "Test User", "Test", "User", null, "auth_code_1", expFuture, "obf-1001",
                Arrays.asList("openid", "email"));
        assertNotNull("Expected GoogleSignInAccount built against Free Fire GMS classes", googleAccount);

        Parcelable signInAccount = GmsBridge.createSignInAccount(
                "com.dts.freefiremax", 0, "codexaccc1@gmail.com", googleAccount, "1001");
        assertNotNull("Expected SignInAccount built against Free Fire GMS classes", signInAccount);

        Class<?> optionsCls = GmsBridge.resolveClass(
                "com.google.android.gms.auth.api.signin.GoogleSignInOptions",
                "com.dts.freefiremax", 0);
        assertNotNull(optionsCls);
    }

    private static boolean containsText(View root, String needle) {
        if (root instanceof TextView) {
            CharSequence cs = ((TextView) root).getText();
            if (cs != null && cs.toString().contains(needle)) {
                return true;
            }
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (containsText(vg.getChildAt(i), needle)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean containsWebView(View root) {
        if (root instanceof WebView) {
            return true;
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (containsWebView(vg.getChildAt(i))) {
                    return true;
                }
            }
        }
        return false;
    }

    @Test
    public void uiActivitiesRenderAndCloseCleanly() {
        Instrumentation inst = InstrumentationRegistry.getInstrumentation();
        Context ctx = targetContext();

        // 1) GmsSignInBridgeActivity with valid SafeParcelable GoogleSignInOptions loaded via guest ClassLoader
        String testPkg = InstrumentationRegistry.getInstrumentation().getContext().getPackageName();
        boolean installedForTest = false;
        if (!BlackBoxCore.getBPackageManager().isInstalled(testPkg, 0)) {
            installedForTest = BlackBoxCore.get().installPackageAsUser(testPkg, 0).success;
        }
        try {
            Parcelable fakeOpts = new FakeGoogleSignInOptions("client-123.apps.googleusercontent.com");
            Intent orig = new Intent(GmsBridge.ACTION_GOOGLE_SIGN_IN)
                    .setClassName(GmsBridge.GMS_PACKAGE, GmsBridge.SIGN_IN_HUB_ACTIVITY)
                    .putExtra("googleSignInOptions", fakeOpts);
            Intent bridge = GmsBridge.createSignInBridgeIntent(ctx, orig, testPkg, 0)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            Activity a1 = inst.startActivitySync(bridge);
            assertNotNull(a1);
            inst.waitForIdleSync();
            assertFalse(a1.isFinishing());
            assertTrue("Expected Google brand UI inside GmsSignInBridgeActivity",
                    containsText(a1.getWindow().getDecorView(), "Sign in with Google"));
            a1.finish();
            inst.waitForIdleSync();
        } finally {
            if (installedForTest) {
                BlackBoxCore.get().uninstallPackageAsUser(testPkg, 0);
            }
        }

        // 2) EmbeddedGoogleConsentActivity
        Bundle req = new Bundle();
        req.putString("token", "test-consent-token");
        req.putString("guest", "com.dts.freefiremax");
        req.putInt("userId", 0);
        req.putString("email", "codexaccc1@gmail.com");
        req.putStringArrayList("scopes", new ArrayListLike().of("openid", "email"));
        Intent consent = new Intent(ctx, EmbeddedGoogleConsentActivity.class)
                .putExtra("request", req)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Activity a2 = inst.startActivitySync(consent);
        assertNotNull(a2);
        inst.waitForIdleSync();
        assertFalse(a2.isFinishing());
        assertTrue("Expected consent heading inside EmbeddedGoogleConsentActivity",
                containsText(a2.getWindow().getDecorView(), "You're in control of your account"));
        a2.finish();
        inst.waitForIdleSync();

        // 3) EmbeddedGoogleLoginActivity
        Intent login = EmbeddedGoogleAuth.loginIntent(ctx, null)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Activity a3 = inst.startActivitySync(login);
        assertNotNull(a3);
        inst.waitForIdleSync();
        assertFalse(a3.isFinishing());
        assertTrue("Expected WebView inside EmbeddedGoogleLoginActivity",
                containsWebView(a3.getWindow().getDecorView()));
        a3.finish();
        inst.waitForIdleSync();
    }

    private static final class ArrayListLike extends java.util.ArrayList<String> {
        ArrayListLike of(String... items) {
            Collections.addAll(this, items);
            return this;
        }
    }

    public static final class FakeGoogleSignInOptions implements Parcelable {
        private final String serverClientId;

        FakeGoogleSignInOptions(String serverClientId) {
            this.serverClientId = serverClientId;
        }

        FakeGoogleSignInOptions(Parcel in) {
            this.serverClientId = in.readString();
        }

        @Override
        public int describeContents() {
            return 0;
        }

        @Override
        public void writeToParcel(Parcel out, int flags) {
            out.writeInt(0xFFFF0000 | 20293);
            int objLenPos = out.dataPosition();
            out.writeInt(0);
            int objStart = out.dataPosition();

            // Field 4: idTokenRequested = true
            out.writeInt((4 << 16) | 4);
            out.writeInt(1);

            // Field 7: serverClientId
            int f7Hdr = out.dataPosition();
            out.writeInt(0);
            int f7Start = out.dataPosition();
            out.writeString(serverClientId);
            int f7End = out.dataPosition();
            out.setDataPosition(f7Hdr);
            out.writeInt(((f7End - f7Start) << 16) | 7);
            out.setDataPosition(f7End);

            int objEnd = out.dataPosition();
            out.setDataPosition(objLenPos);
            out.writeInt(objEnd - objStart);
            out.setDataPosition(objEnd);
        }

        public static final Creator<FakeGoogleSignInOptions> CREATOR = new Creator<FakeGoogleSignInOptions>() {
            @Override
            public FakeGoogleSignInOptions createFromParcel(Parcel in) {
                GmsSignInParcelCodec.Options opts = GmsSignInParcelCodec.readOptions(in);
                return new FakeGoogleSignInOptions(opts.serverClientId);
            }

            @Override
            public FakeGoogleSignInOptions[] newArray(int size) {
                return new FakeGoogleSignInOptions[size];
            }
        };
    }
}
