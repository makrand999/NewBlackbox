package top.niunaijun.blackbox.gms.embedded;

import android.content.Context;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.util.DisplayMetrics;

import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;

import top.niunaijun.blackbox.gms.GmsBridge;
import top.niunaijun.blackbox.gms.GoogleAuthRequestPlan;

/**
 * Embedded microG-compatible Google check-in, OAuth token, and profile backend.
 */
final class EmbeddedGoogleBackend {
    private final Context context;
    private final EmbeddedGoogleStore store;
    private final EmbeddedGoogleTransport transport = new EmbeddedGoogleTransport();
    private final ConcurrentHashMap<String, Object> profileLocks = new ConcurrentHashMap<>();

    public static final class AuthFailure extends IOException {
        final String code;

        public AuthFailure(String code) {
            super("Google authentication failed");
            this.code = code;
        }

        public String publicMessage() {
            if ("BadAuthentication".equals(code)) {
                return "Google requires you to sign in again";
            }
            if ("NeedsBrowser".equals(code)) {
                return "Google requires an additional account verification";
            }
            if ("UnregisteredOnApiConsole".equals(code)) {
                return "Google rejected this app's package/certificate OAuth registration";
            }
            if ("ServiceDisabled".equals(code)) {
                return "Google has disabled this account service";
            }
            return "Google could not authorize this sign-in";
        }
    }

    EmbeddedGoogleBackend(Context context, EmbeddedGoogleStore store) {
        this.context = context;
        this.store = store;
    }

    private static void addCookie(byte[] protoBytes, ArrayList<String> out) throws IOException {
        String name = null;
        String value = null;
        String domain = null;
        String path = null;
        for (MicroGAuthProtocol.Field field : MicroGAuthProtocol.decode(protoBytes)) {
            if (field.id == 1) {
                name = field.text();
            } else if (field.id == 2) {
                value = field.text();
            } else if (field.id == 3) {
                domain = field.text();
            } else if (field.id == 4) {
                path = field.text();
            }
        }
        if (name == null || value == null
                || !name.matches("[A-Za-z0-9_-]+")
                || value.contains("\n") || value.contains("\r") || value.contains(";")) {
            return;
        }
        if (domain == null || ".google.com".equals(domain)
                || "accounts.google.com".equals(domain) || "google.com".equals(domain)) {
            if (path != null && (path.contains(";") || path.contains("\r") || path.contains("\n"))) {
                return;
            }
            String safePath = (path != null && path.startsWith("/")) ? path : "/";
            out.add(name + "=" + value + "; Path=" + safePath + "; Secure");
        }
    }

    private static void requireOkay(Map<String, String> response) throws AuthFailure {
        String error = response.get("Error");
        if (error != null && !"OK".equals(error)) {
            throw new AuthFailure(error);
        }
    }

    private static String value(Map<String, String> map, String key) {
        String v = map.get(key);
        return v == null ? "" : v;
    }

    private Bundle resolution(Map<String, String> response, JSONObject accountObj, String guestPkg, String clientSig)
            throws Exception {
        String resB64 = response.get("ResolutionDataBase64");
        if (!"remote_consent".equals(response.get("issueAdvice")) || resB64 == null) {
            return null;
        }
        Bundle out = new Bundle();
        ArrayList<String> cookies = new ArrayList<>();
        String consentUrl = null;
        for (MicroGAuthProtocol.Field field : MicroGAuthProtocol.decode(Base64.decode(resB64, Base64.URL_SAFE))) {
            if (field.id == 3) {
                consentUrl = field.text();
            } else if (field.id == 4 && field.bytes != null) {
                addCookie(field.bytes, cookies);
            }
        }
        if (!EmbeddedGoogleAuth.isGoogleUrl(consentUrl)) {
            throw new IOException("Google returned an invalid consent URL");
        }
        Map<String, String> webloginFields = MicroGAuthProtocol.authFields(
                checkin(),
                accountObj.getString("email"),
                accountObj.getString("master"),
                "weblogin:url=https://accounts.google.com",
                MicroGAuthProtocol.GOOGLE_PACKAGE,
                MicroGAuthProtocol.GOOGLE_CERT);
        webloginFields.put("has_permission", "1");
        Map<String, String> webloginResp = transport.auth(webloginFields);
        requireOkay(webloginResp);
        String authPayload = webloginResp.get("Auth");
        if (authPayload == null) {
            throw new IOException("Google did not return consent-session cookies");
        }
        for (MicroGAuthProtocol.Field field : MicroGAuthProtocol.decode(Base64.decode(authPayload, Base64.URL_SAFE))) {
            if (field.id == 1 && field.bytes != null) {
                for (MicroGAuthProtocol.Field cookieField : MicroGAuthProtocol.decode(field.bytes)) {
                    if (cookieField.id == 2 && cookieField.bytes != null) {
                        addCookie(cookieField.bytes, cookies);
                    }
                }
            }
        }
        out.putString("consentUrl", consentUrl);
        out.putStringArrayList("cookies", cookies);
        return out;
    }

    public JSONObject account(String email) throws Exception {
        JSONObject accounts = store.read().optJSONObject("accounts");
        JSONObject entry = accounts == null ? null : accounts.optJSONObject(email);
        if (entry != null) {
            return entry;
        }
        throw new IllegalArgumentException("Add this Google account first");
    }

    public String checkin() throws Exception {
        JSONObject existing = store.read();
        if (!existing.optString("androidId").isEmpty()) {
            return existing.getString("androidId");
        }
        byte[] buildInfo = new MicroGAuthProtocol.Proto()
                .string(1, Build.FINGERPRINT)
                .string(2, Build.HARDWARE)
                .string(3, Build.BRAND)
                .string(5, Build.BOOTLOADER)
                .string(6, "android-google")
                .number(7, Build.TIME / 1000)
                .string(9, Build.DEVICE)
                .number(10, Build.VERSION.SDK_INT)
                .string(11, Build.MODEL)
                .string(12, Build.MANUFACTURER)
                .string(13, Build.PRODUCT)
                .number(14, 0L)
                .encode();
        byte[] checkinProto = new MicroGAuthProtocol.Proto()
                .bytes(1, buildInfo)
                .number(2, 0L)
                .bytes(3, new MicroGAuthProtocol.Proto()
                        .string(1, "event_log_start")
                        .number(3, System.currentTimeMillis())
                        .encode())
                .string(8, "WIFI::")
                .number(9, 0L)
                .encode();
        DisplayMetrics dm = context.getResources().getDisplayMetrics();
        Configuration cfg = context.getResources().getConfiguration();
        MicroGAuthProtocol.Proto deviceConfig = new MicroGAuthProtocol.Proto()
                .number(1, cfg.touchscreen)
                .number(2, cfg.keyboard)
                .number(3, cfg.navigation)
                .number(4, cfg.screenLayout & 15)
                .number(5, cfg.keyboard == 2 ? 1L : 0L)
                .number(6, cfg.navigation == 2 ? 1L : 0L)
                .number(7, dm.densityDpi)
                .number(8, 196608L)
                .number(12, dm.widthPixels)
                .number(13, dm.heightPixels)
                .string(14, Locale.getDefault().toLanguageTag());
        for (String abi : Build.SUPPORTED_ABIS) {
            deviceConfig.string(11, abi);
        }
        byte[] request = new MicroGAuthProtocol.Proto()
                .number(2, 0L)
                .string(3, "")
                .bytes(4, checkinProto)
                .string(6, Locale.getDefault().toString())
                .number(7, new SecureRandom().nextLong())
                .string(11, "")
                .string(12, TimeZone.getDefault().getID())
                .number(14, 3L)
                .bytes(18, deviceConfig.encode())
                .number(20, 0L)
                .encode();
        long androidId = 0;
        long securityToken = 0;
        for (MicroGAuthProtocol.Field f : MicroGAuthProtocol.decode(transport.checkin(request))) {
            if (f.id == 7) {
                androidId = f.number;
            } else if (f.id == 8) {
                securityToken = f.number;
            }
        }
        if (androidId == 0 || securityToken == 0) {
            throw new IOException("Google check-in did not issue a device identity");
        }
        synchronized (store) {
            JSONObject root = store.read();
            root.put("androidId", Long.toHexString(androidId));
            root.put("checkinSecurityToken", Long.toHexString(securityToken));
            store.write(root);
        }
        return Long.toHexString(androidId);
    }

    public Bundle importLogin(String oauthCookie) throws Exception {
        if (oauthCookie == null || oauthCookie.isEmpty() || oauthCookie.length() > 16384) {
            throw new IllegalArgumentException("Google login did not return an account session");
        }
        Map<String, String> fields = MicroGAuthProtocol.authFields(
                checkin(),
                null,
                oauthCookie,
                "ac2dm",
                MicroGAuthProtocol.GOOGLE_PACKAGE,
                MicroGAuthProtocol.GOOGLE_CERT);
        fields.put("callerPkg", MicroGAuthProtocol.GOOGLE_PACKAGE);
        fields.put("ACCESS_TOKEN", "1");
        fields.put("add_account", "1");
        fields.put("droidguard_results", "null");
        Map<String, String> resp = transport.auth(fields);
        requireOkay(resp);
        String email = resp.get("Email");
        String master = resp.get("Token");
        if (email == null || !email.contains("@") || master == null || master.isEmpty()) {
            throw new IOException("Google did not issue the embedded account credential");
        }
        JSONObject accountEntry = new JSONObject()
                .put("master", master)
                .put("email", email)
                .put("id", value(resp, "accountId"))
                .put("givenName", value(resp, "firstName"))
                .put("familyName", value(resp, "lastName"));
        synchronized (store) {
            JSONObject root = store.read();
            JSONObject accounts = root.optJSONObject("accounts");
            if (accounts == null) {
                accounts = new JSONObject();
            }
            accounts.put(email, accountEntry);
            root.put("accounts", accounts);
            store.write(root);
        }
        Bundle result = new Bundle();
        result.putString("authAccount", email);
        result.putString("accountType", GmsBridge.GOOGLE_ACCOUNT_TYPE);
        return result;
    }

    public Bundle profile(String email, boolean refresh) throws Exception {
        Object lock = new Object();
        Object existing = profileLocks.putIfAbsent(email, lock);
        if (existing != null) {
            lock = existing;
        }
        synchronized (lock) {
            return profileLocked(email, refresh);
        }
    }

    private Bundle profileLocked(String email, boolean refresh) throws Exception {
        account(email);
        long now = System.currentTimeMillis();
        JSONObject accountSnap;
        boolean shouldRefresh = false;
        synchronized (store) {
            accountSnap = account(email);
            if (refresh
                    && (now - accountSnap.optLong("profileUpdated")) > 21600000L
                    && (now - accountSnap.optLong("profileAttempt")) > 600000L) {
                JSONObject root = store.read();
                JSONObject mutableAcc = root.getJSONObject("accounts").getJSONObject(email);
                mutableAcc.put("profileAttempt", now);
                store.write(root);
                accountSnap = mutableAcc;
                shouldRefresh = true;
            }
        }
        if (shouldRefresh) {
            try {
                Map<String, String> tokenResp = token(
                        accountSnap,
                        MicroGAuthProtocol.GOOGLE_PACKAGE,
                        MicroGAuthProtocol.GOOGLE_CERT,
                        "oauth2:openid https://www.googleapis.com/auth/userinfo.profile https://www.googleapis.com/auth/userinfo.email",
                        null,
                        false,
                        false);
                String accessToken = tokenResp.get("Auth");
                if (accessToken == null || accessToken.isEmpty()) {
                    throw new IOException("Google profile access is unavailable");
                }
                byte[] userinfoRaw = GoogleProfileImages.get(
                        "https://openidconnect.googleapis.com/v1/userinfo", accessToken, 65536);
                JSONObject userinfo = new JSONObject(new String(userinfoRaw, StandardCharsets.UTF_8));
                String sub = userinfo.optString("sub");
                String existingId = accountSnap.optString("id");
                if (sub.isEmpty() || (!existingId.isEmpty() && !sub.equals(existingId))) {
                    throw new IOException("Google profile does not match this account");
                }
                String userEmail = userinfo.optString("email", email);
                if (!userEmail.equalsIgnoreCase(email)) {
                    throw new IOException("Google profile account mismatch");
                }
                synchronized (store) {
                    JSONObject root = store.read();
                    JSONObject mutableAcc = root.getJSONObject("accounts").getJSONObject(email);
                    if (!mutableAcc.optString("master").equals(accountSnap.optString("master"))) {
                        return profile(email, false);
                    }
                    mutableAcc.put("displayName", userinfo.optString("name"));
                    mutableAcc.put("givenName", userinfo.optString("given_name"));
                    mutableAcc.put("familyName", userinfo.optString("family_name"));
                    mutableAcc.put("id", sub);
                    String picture = userinfo.optString("picture");
                    if (!picture.equals(mutableAcc.optString("photoUrl"))) {
                        GoogleProfileImages.invalidate(context, email);
                    }
                    mutableAcc.put("photoUrl", GoogleProfileImages.trustedPhotoUrl(picture) ? picture : "");
                    mutableAcc.put("profileUpdated", now);
                    store.write(root);
                }
            } catch (Exception ignored) {
            }
        }
        JSONObject latest = account(email);
        if (refresh) {
            String photoUrl = latest.optString("photoUrl");
            if (!photoUrl.isEmpty() && GoogleProfileImages.cached(context, email) == null) {
                try {
                    GoogleProfileImages.download(context, email, photoUrl);
                } catch (Exception ignored) {
                }
            }
        }
        Bundle out = new Bundle();
        for (String key : new String[]{"displayName", "givenName", "familyName", "photoUrl"}) {
            out.putString(key, latest.optString(key));
        }
        out.putByteArray("avatar", GoogleProfileImages.cached(context, email));
        return out;
    }

    public Bundle signIn(Bundle request, String guestSig, String consentResult) throws Exception {
        String email = request.getString("email");
        String guestPkg = request.getString("guest");
        JSONObject acc = account(email);
        ArrayList<String> scopes = request.getStringArrayList("scopes");
        boolean wantIdToken = request.getBoolean("idToken");
        boolean wantAuthCode = request.getBoolean("authCode");
        String clientId = request.getString("client");
        List<String> tokenTypes = GoogleAuthRequestPlan.tokenTypes(clientId, scopes, wantIdToken, wantAuthCode);

        Map<String, String> baseResp = token(
                acc,
                guestPkg,
                guestSig,
                GoogleAuthRequestPlan.tokenTypes(null, scopes, false, false).get(0),
                consentResult,
                false,
                consentResult == null);
        Bundle res = resolution(baseResp, acc, guestPkg, guestSig);
        if (res != null) {
            return res;
        }
        if (value(baseResp, "Auth").isEmpty()) {
            throw new IOException("Google did not authorize the requested scopes");
        }
        String accountId = value(baseResp, "accountId");
        if (accountId.isEmpty()) {
            accountId = acc.optString("id");
        }
        Bundle result = new Bundle();
        result.putString("accountId", accountId);
        result.putString("givenName", acc.optString("givenName"));
        result.putString("familyName", acc.optString("familyName"));
        result.putString("displayName", acc.optString("displayName"));
        result.putString("photoUrl", acc.optString("photoUrl"));

        for (String tokenType : tokenTypes) {
            Map<String, String> tokenResp;
            if (wantIdToken || wantAuthCode) {
                boolean forceRefresh = request.getBoolean("forceRefresh");
                tokenResp = token(acc, guestPkg, guestSig, tokenType, consentResult, forceRefresh, false);
            } else {
                tokenResp = baseResp;
            }
            Bundle tokenRes = resolution(tokenResp, acc, guestPkg, guestSig);
            if (tokenRes != null) {
                return tokenRes;
            }
            String tokenValue = tokenResp.get("Auth");
            if (tokenValue == null || tokenValue.isEmpty()) {
                throw new IOException("Google did not issue the requested credential");
            }
            if (tokenType.startsWith("audience:")) {
                if (!GmsBridge.isValidGoogleIdToken(tokenValue, clientId)) {
                    throw new IOException("Google ID token claims do not match the request");
                }
                result.putString(GmsBridge.EXTRA_ID_TOKEN, tokenValue);
            } else if (tokenType.startsWith("oauth2:server:")) {
                result.putString(GmsBridge.EXTRA_SERVER_AUTH_CODE, tokenValue);
            } else {
                result.putString("authtoken", tokenValue);
            }
        }
        if (accountId.isEmpty()) {
            throw new IOException("Google did not return the account identifier");
        }
        return result;
    }

    public Map<String, String> token(
            JSONObject accountObj,
            String guestPkg,
            String clientSig,
            String service,
            String consentResult,
            boolean forceRefresh,
            boolean withConsentChallenge) throws Exception {
        Map<String, String> fields = MicroGAuthProtocol.authFields(
                checkin(),
                accountObj.getString("email"),
                accountObj.getString("master"),
                service,
                guestPkg,
                clientSig);
        fields.put("has_permission", "1");
        fields.put("oauth2_foreground", "1");
        fields.put("oauth2_include_email", "1");
        fields.put("oauth2_include_profile", "1");
        fields.put("include_granted_scopes", "1");
        if (service.startsWith("oauth2:server:")) {
            fields.put("oauth2_prompt", forceRefresh ? "consent" : "auto");
            fields.put("it_caveat_types", "2");
        }
        if (withConsentChallenge) {
            byte[] nonce = new byte[16];
            new SecureRandom().nextBytes(nonce);
            byte[] opts = new MicroGAuthProtocol.Proto()
                    .number(7, 1L)
                    .number(10, 3L)
                    .string(11, Base64.encodeToString(nonce, Base64.NO_WRAP))
                    .encode();
            fields.put("token_request_options", Base64.encodeToString(opts, Base64.NO_WRAP));
        }
        if (consentResult != null) {
            fields.put("consent_result", consentResult);
        }
        Map<String, String> resp = transport.auth(fields);
        if ("remote_consent".equals(resp.get("issueAdvice")) && resp.get("ResolutionDataBase64") != null) {
            return resp;
        }
        requireOkay(resp);
        return resp;
    }
}
