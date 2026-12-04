package top.niunaijun.blackbox.gms;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.accounts.IAccountManagerResponse;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcel;
import android.os.Parcelable;
import android.util.Base64;
import android.util.Xml;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dalvik.system.PathClassLoader;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.core.env.AppSystemEnv;
import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.gms.embedded.EmbeddedGoogleAuth;
import top.niunaijun.blackbox.gms.embedded.EmbeddedGoogleConsentActivity;
import top.niunaijun.blackbox.gms.embedded.EmbeddedGoogleLoginActivity;
import top.niunaijun.blackbox.utils.compat.BuildCompat;

/**
 * Central coordinator for embedded Google Sign-In, host GMS ServiceBroker rewriting,
 * cached credential lookup, and AccountManager integration.
 */
public final class GmsBridge {
    public static final String ACTION_GOOGLE_SIGN_IN = "com.google.android.gms.auth.GOOGLE_SIGN_IN";
    public static final String ACTION_NO_IMPL = "com.google.android.gms.auth.NO_IMPL";
    public static final String ACTION_START_SIGN_IN = "com.google.android.gms.auth.api.signin.ACTION_START_SIGN_IN";

    public static final String EXTRA_CALLING_PACKAGE = "blackbox.gms.CALLING_PACKAGE";
    public static final String EXTRA_CALLING_UID = "blackbox.gms.CALLING_UID";
    public static final String EXTRA_CALLING_USER_ID = "blackbox.gms.CALLING_USER_ID";
    public static final String EXTRA_GOOGLE_SIGN_IN_ACCOUNT = "googleSignInAccount";
    public static final String EXTRA_GOOGLE_SIGN_IN_STATUS = "googleSignInStatus";
    public static final String EXTRA_GUEST_PACKAGE = "blackbox.gms.GUEST_PACKAGE";
    public static final String EXTRA_ID_TOKEN = "blackbox.gms.ID_TOKEN";
    public static final String EXTRA_ORIGINAL_INTENT = "blackbox.gms.ORIGINAL_INTENT";
    public static final String EXTRA_SERVER_AUTH_CODE = "blackbox.gms.SERVER_AUTH_CODE";
    public static final String EXTRA_SIGN_IN_ACCOUNT = "signInAccount";

    public static final String GMS_PACKAGE = "com.google.android.gms";
    public static final String GOOGLE_ACCOUNT_TYPE = "com.google";
    public static final String GSF_PACKAGE = "com.google.android.gsf";
    public static final String VENDING_PACKAGE = "com.android.vending";
    public static final String SIGN_IN_CENTER_ACTIVITY = "com.google.android.gms.auth.api.signin.internal.SignInCenterActivity";
    public static final String SIGN_IN_HUB_ACTIVITY = "com.google.android.gms.auth.api.signin.internal.SignInHubActivity";
    public static final String TAG = "BlackBoxGmsBridge";

    private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool();
    private static final ConcurrentHashMap<String, ClassLoader> GUEST_CLASSLOADERS = new ConcurrentHashMap<>();

    private GmsBridge() {
    }

    /**
     * Embedded GMS + host broker interception is active when no virtual microG APK
     * ({@code com.google.android.gms}) is installed inside {@code userId}.
     */
    public static boolean isEmbeddedGmsEnabled(int userId) {
        return !AppSystemEnv.isVirtualGooglePackageInstalled(GMS_PACKAGE, userId);
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b & 0xFF));
        }
        return sb.toString();
    }

    public static void clearCachedGoogleSignInAccount(String packageName, int userId) {
        if (packageName == null || packageName.isEmpty()) {
            return;
        }
        try {
            File file = new File(new File(BEnvironment.getDataDir(packageName, userId), "shared_prefs"),
                    "com.google.android.gms.signin.xml");
            if (file.exists()) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    public static Parcelable createGoogleSignInAccount(
            Context context,
            String callingPackage,
            int userId,
            String id,
            String idToken,
            String email,
            String displayName,
            String givenName,
            String familyName,
            Uri photoUrl,
            String serverAuthCode,
            long expirationSeconds,
            String obfuscatedId,
            List<?> scopes) {
        Class<?> cls = resolveClass("com.google.android.gms.auth.api.signin.GoogleSignInAccount", callingPackage, userId);
        if (cls == null || obfuscatedId == null || obfuscatedId.isEmpty()) {
            return null;
        }
        try {
            return GmsSignInParcelCodec.googleAccount(
                    cls, id, idToken, email, displayName, givenName, familyName,
                    photoUrl, serverAuthCode, expirationSeconds, obfuscatedId, scopes);
        } catch (Exception ignored) {
            return null;
        }
    }

    public static Parcelable createSignInAccount(
            String callingPackage, int userId, String email, Parcelable googleSignInAccount, String userIdStr) {
        Class<?> cls = resolveClass("com.google.android.gms.auth.api.signin.SignInAccount", callingPackage, userId);
        if (cls != null && googleSignInAccount != null && email != null && userIdStr != null) {
            try {
                return GmsSignInParcelCodec.signInAccount(cls, email, googleSignInAccount, userIdStr);
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    public static Intent createSignInBridgeIntent(Context context, Intent originalIntent, String callingPkg, int userId) {
        Context ctx = context != null ? context : BlackBoxCore.getContext();
        Intent bridge = new Intent(ctx, GmsSignInBridgeActivity.class);
        bridge.putExtra(EXTRA_ORIGINAL_INTENT, originalIntent);
        String resolvedPkg = (callingPkg != null && !callingPkg.isEmpty())
                ? callingPkg
                : BActivityThread.getAppPackageName();
        bridge.putExtra(EXTRA_CALLING_PACKAGE, resolvedPkg);
        bridge.putExtra(EXTRA_CALLING_UID, BActivityThread.getBUid());
        bridge.putExtra(EXTRA_CALLING_USER_ID, userId);
        return bridge;
    }

    public static Parcelable createStatus(int statusCode, String statusMessage, String callingPackage, int userId) {
        Class<?> cls = resolveClass("com.google.android.gms.common.api.Status", callingPackage, userId);
        if (cls == null) {
            return null;
        }
        try {
            return GmsSignInParcelCodec.status(cls, statusCode, statusMessage);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String getCertificateFingerprint(String packageName, int userId, String algorithm) {
        if (packageName == null || packageName.isEmpty()) {
            return null;
        }
        try {
            Signature[] sigs = getPackageSignatures(packageName, userId);
            if (sigs != null && sigs.length > 0) {
                return bytesToHex(MessageDigest.getInstance(algorithm).digest(sigs[0].toByteArray()));
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static ClassLoader getGuestClassLoader(Context context, String packageName, int userId) {
        Context ctx = context != null ? context : BlackBoxCore.getContext();
        String targetPkg = (packageName != null && !packageName.isEmpty())
                ? packageName
                : BActivityThread.getAppPackageName();
        if (targetPkg != null && !targetPkg.isEmpty()) {
            String cacheKey = userId + ":" + targetPkg;
            ClassLoader cached = GUEST_CLASSLOADERS.get(cacheKey);
            if (cached != null) {
                return cached;
            }
            try {
                ApplicationInfo ai = BlackBoxCore.get().isServerProcess()
                        ? top.niunaijun.blackbox.core.system.pm.BPackageManagerService.get()
                                .getApplicationInfo(targetPkg, 0, userId)
                        : BlackBoxCore.getBPackageManager().getApplicationInfo(targetPkg, 0, userId);
                if (ai != null && ai.sourceDir != null && !ai.sourceDir.isEmpty()) {
                    StringBuilder dexPath = new StringBuilder(ai.sourceDir);
                    if (ai.splitSourceDirs != null) {
                        for (String split : ai.splitSourceDirs) {
                            if (split != null && !split.isEmpty()) {
                                dexPath.append(File.pathSeparator).append(split);
                            }
                        }
                    }
                    PathClassLoader loader = new PathClassLoader(
                            dexPath.toString(),
                            ai.nativeLibraryDir,
                            GmsBridge.class.getClassLoader());
                    GUEST_CLASSLOADERS.putIfAbsent(cacheKey, loader);
                    return loader;
                }
            } catch (Throwable ignored) {
            }
            if (ctx != null) {
                try {
                    Context pkgCtx = ctx.createPackageContext(targetPkg,
                            Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
                    if (pkgCtx != null && pkgCtx.getClassLoader() != null) {
                        return pkgCtx.getClassLoader();
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        if (ctx != null) {
            try {
                Context gmsCtx = ctx.createPackageContext(GMS_PACKAGE,
                        Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
                if (gmsCtx != null && gmsCtx.getClassLoader() != null) {
                    return gmsCtx.getClassLoader();
                }
            } catch (Throwable ignored) {
            }
            if (ctx.getClassLoader() != null) {
                return ctx.getClassLoader();
            }
        }
        return GmsBridge.class.getClassLoader();
    }

    @SuppressWarnings("deprecation")
    public static Signature[] getPackageSignatures(String packageName, int userId) {
        if (packageName == null || packageName.isEmpty()) {
            return null;
        }
        int flags = PackageManager.GET_SIGNATURES
                | (BuildCompat.isPie() ? PackageManager.GET_SIGNING_CERTIFICATES : 0);
        try {
            PackageInfo virtualPi = BlackBoxCore.get().isServerProcess()
                    ? top.niunaijun.blackbox.core.system.pm.BPackageManagerService.get()
                            .getPackageInfo(packageName, flags, userId)
                    : BlackBoxCore.getBPackageManager().getPackageInfo(packageName, flags, userId);
            Signature[] sigs = extractSignatures(virtualPi);
            if (sigs != null && sigs.length > 0) {
                return sigs;
            }
        } catch (Throwable ignored) {
        }
        try {
            Context ctx = BlackBoxCore.getContext();
            if (ctx != null) {
                PackageInfo hostPi = ctx.getPackageManager().getPackageInfo(packageName, flags);
                Signature[] sigs = extractSignatures(hostPi);
                if (sigs != null && sigs.length > 0) {
                    return sigs;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    @SuppressWarnings("deprecation")
    private static Signature[] extractSignatures(PackageInfo pi) {
        if (pi == null) {
            return null;
        }
        if (BuildCompat.isPie() && pi.signingInfo != null) {
            try {
                Signature[] signers = pi.signingInfo.getApkContentsSigners();
                if (signers != null && signers.length > 0) {
                    return signers;
                }
            } catch (Throwable ignored) {
            }
        }
        return pi.signatures;
    }

    public static Account[] getRealGoogleAccounts(Context context) {
        return EmbeddedGoogleAuth.accounts(context);
    }

    public static String getSha1Fingerprint(String packageName, int userId) {
        return getCertificateFingerprint(packageName, userId, "SHA-1");
    }

    public static String getSha256Fingerprint(String packageName, int userId) {
        return getCertificateFingerprint(packageName, userId, "SHA-256");
    }

    public static boolean handleAccountSession(
            IAccountManagerResponse response,
            String accountType,
            String callerPkg,
            int userId,
            Account account,
            String authTokenType,
            Bundle loginOptions) {
        if (!GOOGLE_ACCOUNT_TYPE.equals(accountType) || !isEmbeddedGmsEnabled(userId)) {
            return false;
        }
        Context ctx = BlackBoxCore.getContext();
        String guestPkg = resolveSessionGuestPackage(callerPkg, loginOptions, userId);
        String email = account != null ? account.name : null;
        String tokenType = authTokenType != null ? authTokenType : "oauth2:openid email profile";
        EXECUTOR.execute(() -> {
            Bundle res;
            if (email == null) {
                res = new Bundle();
                res.putParcelable(AccountManager.KEY_INTENT, EmbeddedGoogleAuth.loginIntent(ctx, null));
            } else {
                Bundle req = new Bundle();
                req.putString("email", email);
                req.putString("guest", guestPkg);
                req.putInt("userId", userId);
                req.putString("type", tokenType);
                res = EmbeddedGoogleAuth.call(ctx, "rawToken", req);
            }
            if (response == null) {
                return;
            }
            try {
                if (res == null) {
                    response.onError(1, "Embedded Google provider unavailable");
                } else if (res.containsKey("errorCode")) {
                    response.onError(5, res.getString("errorMessage", "Google auth failed"));
                } else {
                    response.onResult(res);
                }
            } catch (Throwable ignored) {
            }
        });
        return true;
    }

    private static String resolveSessionGuestPackage(String callerPkg, Bundle options, int userId) {
        String candidate = options != null ? options.getString(EXTRA_GUEST_PACKAGE) : null;
        if (candidate == null || candidate.isEmpty()) {
            candidate = callerPkg;
        }
        if (candidate != null && !candidate.isEmpty()) {
            try {
                boolean installed = BlackBoxCore.get().isServerProcess()
                        ? top.niunaijun.blackbox.core.system.pm.BPackageManagerService.get()
                                .isInstalled(candidate, userId)
                        : BlackBoxCore.getBPackageManager().isInstalled(candidate, userId);
                if (installed) {
                    return candidate;
                }
            } catch (Throwable ignored) {
            }
        }
        return callerPkg;
    }

    public static boolean isGmsService(ComponentName resolved, ComponentName target, Intent intent) {
        if (resolved != null && GMS_PACKAGE.equals(resolved.getPackageName())) {
            return true;
        }
        if (target != null && GMS_PACKAGE.equals(target.getPackageName())) {
            return true;
        }
        return intent != null && GMS_PACKAGE.equals(intent.getPackage());
    }

    public static boolean isGoogleSignInComponent(ComponentName component) {
        if (component == null) {
            return false;
        }
        String cls = component.getClassName();
        return cls != null && (cls.contains("SignInHubActivity")
                || cls.contains("SignInCenterActivity")
                || cls.contains("auth.api.signin")
                || cls.contains("GoogleSignInActivity"));
    }

    public static boolean isGoogleSignInIntent(Intent intent) {
        if (intent == null) {
            return false;
        }
        ComponentName component = intent.getComponent();
        if (component != null && isGoogleSignInComponent(component)) {
            return true;
        }
        String action = intent.getAction();
        return ACTION_GOOGLE_SIGN_IN.equals(action)
                || ACTION_START_SIGN_IN.equals(action)
                || ACTION_NO_IMPL.equals(action);
    }

    public static boolean isEmbeddedGoogleActivityIntent(Intent intent) {
        if (intent == null || intent.getComponent() == null) {
            return false;
        }
        String cls = intent.getComponent().getClassName();
        return GmsSignInBridgeActivity.class.getName().equals(cls)
                || EmbeddedGoogleLoginActivity.class.getName().equals(cls)
                || EmbeddedGoogleConsentActivity.class.getName().equals(cls);
    }

    public static boolean isValidGoogleIdToken(String idToken, String expectedClientId) {
        if (idToken == null || expectedClientId == null) {
            return false;
        }
        try {
            String[] parts = idToken.split("\\.", -1);
            if (parts.length != 3 || parts[2].isEmpty()) {
                return false;
            }
            JSONObject header = new JSONObject(new String(Base64.decode(parts[0], Base64.URL_SAFE), StandardCharsets.UTF_8));
            JSONObject claims = new JSONObject(new String(Base64.decode(parts[1], Base64.URL_SAFE), StandardCharsets.UTF_8));
            String iss = claims.optString("iss");
            boolean nonZeroSig = false;
            for (byte b : Base64.decode(parts[2], Base64.URL_SAFE)) {
                if (b != 0) {
                    nonZeroSig = true;
                    break;
                }
            }
            return "RS256".equals(header.optString("alg"))
                    && !header.optString("kid").isEmpty()
                    && ("https://accounts.google.com".equals(iss) || "accounts.google.com".equals(iss))
                    && expectedClientId.equals(claims.optString("aud"))
                    && !claims.optString("sub").isEmpty()
                    && claims.optLong("exp", 0L) > (System.currentTimeMillis() / 1000L)
                    && nonZeroSig;
        } catch (Exception ignored) {
            return false;
        }
    }

    public static Parcelable loadCachedGoogleSignInAccount(
            String packageName, int userId, GmsSignInParcelCodec.Options options) {
        if (packageName == null || packageName.isEmpty()) {
            return null;
        }
        if (options != null && options.serverAuthCodeRequested) {
            return null;
        }
        File file = new File(new File(BEnvironment.getDataDir(packageName, userId), "shared_prefs"),
                "com.google.android.gms.signin.xml");
        if (!file.exists()) {
            return null;
        }
        try {
            HashMap<String, String> values = new HashMap<>();
            boolean validVersion = false;
            try (FileInputStream fis = new FileInputStream(file)) {
                XmlPullParser parser = Xml.newPullParser();
                parser.setInput(fis, "UTF-8");
                for (int event = parser.next(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
                    if (event == XmlPullParser.START_TAG) {
                        String nameAttr = parser.getAttributeValue(null, "name");
                        if ("int".equals(parser.getName()) && "bridgeCredentialVersion".equals(nameAttr)) {
                            validVersion = "2".equals(parser.getAttributeValue(null, "value"));
                        } else if ("string".equals(parser.getName()) && nameAttr != null) {
                            values.put(nameAttr, parser.nextText());
                        }
                    }
                }
            }
            if (!validVersion) {
                return null;
            }
            String defAccount = values.get("defaultGoogleSignInAccount");
            String accJson = values.get("googleSignInAccount:" + defAccount);
            if (accJson == null) {
                return null;
            }
            JSONObject obj = new JSONObject(accJson);
            String id = obj.optString("id", null);
            String idToken = obj.optString("tokenId", null);
            String email = obj.optString("email", null);
            String displayName = obj.optString("displayName", null);
            String givenName = obj.optString("givenName", null);
            String familyName = obj.optString("familyName", null);
            String photoUrl = obj.optString("photoUrl", null);
            long exp = obj.optLong("expirationTime", 0L);
            if (exp <= (System.currentTimeMillis() / 1000L) + 60L) {
                return null;
            }
            ArrayList<String> grantedScopes = new ArrayList<>();
            JSONArray scopesJson = obj.optJSONArray("grantedScopes");
            if (scopesJson != null) {
                for (int i = 0; i < scopesJson.length(); i++) {
                    grantedScopes.add(scopesJson.getString(i));
                }
            }
            if (options != null) {
                if (!grantedScopes.containsAll(options.scopes)) {
                    return null;
                }
                if (options.account != null && !options.account.name.equals(email)) {
                    return null;
                }
                if (options.idTokenRequested && !isValidGoogleIdToken(idToken, options.serverClientId)) {
                    return null;
                }
            }
            Uri photoUri = (photoUrl == null || photoUrl.isEmpty()) ? null : Uri.parse(photoUrl);
            String obfuscatedId = obj.optString("obfuscatedIdentifier", id);
            return createGoogleSignInAccount(
                    null, packageName, userId, id, idToken, email, displayName, givenName, familyName,
                    photoUri, null, exp, obfuscatedId, grantedScopes);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String requestGoogleAccountId(Context context, Account account) {
        if (account == null) {
            return null;
        }
        Bundle b = new Bundle();
        b.putString("email", account.name);
        Bundle call = EmbeddedGoogleAuth.call(context, "accountId", b);
        return call != null ? call.getString("accountId") : null;
    }

    public static Bundle requestGoogleToken(
            Context context,
            Account account,
            String serverClientId,
            List<String> scopes,
            String callingPackage,
            int userId,
            boolean idTokenRequested,
            boolean serverAuthCodeRequested,
            boolean forceRefresh) {
        return EmbeddedGoogleAuth.signIn(
                context,
                account,
                callingPackage,
                userId,
                serverClientId,
                scopes,
                idTokenRequested,
                serverAuthCodeRequested,
                forceRefresh);
    }

    public static Class<?> resolveClass(String className, String packageName, int userId) {
        String pkg = (packageName != null && !packageName.isEmpty())
                ? packageName
                : BActivityThread.getAppPackageName();
        ClassLoader loader = getGuestClassLoader(BlackBoxCore.getContext(), pkg, userId);
        if (loader != null) {
            try {
                return loader.loadClass(className);
            } catch (Throwable ignored) {
            }
        }
        try {
            return Class.forName(className);
        } catch (Throwable ignored) {
        }
        try {
            ClassLoader ctxLoader = Thread.currentThread().getContextClassLoader();
            if (ctxLoader != null) {
                return ctxLoader.loadClass(className);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static void writeSafeParcelStatus(Parcel parcel, int statusCode, String statusMessage) {
        parcel.writeInt(-45243);
        int objLenPos = parcel.dataPosition();
        parcel.writeInt(0);
        int objStart = parcel.dataPosition();

        // Field 1: statusCode (int)
        parcel.writeInt(262145);
        parcel.writeInt(statusCode);

        // Field 2: statusMessage (String)
        if (statusMessage != null) {
            int msgHeaderPos = parcel.dataPosition();
            parcel.writeInt(0);
            int msgStart = parcel.dataPosition();
            parcel.writeString(statusMessage);
            int msgLen = parcel.dataPosition() - msgStart;
            int msgEnd = parcel.dataPosition();
            parcel.setDataPosition(msgHeaderPos);
            parcel.writeInt((msgLen << 16) | 2);
            parcel.setDataPosition(msgEnd);
        }

        // Field 1000: versionCode = 1
        parcel.writeInt(263144);
        parcel.writeInt(1);

        int objEnd = parcel.dataPosition();
        parcel.setDataPosition(objLenPos);
        parcel.writeInt(objEnd - objStart);
        parcel.setDataPosition(objEnd);
    }
}
