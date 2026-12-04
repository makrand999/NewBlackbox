package top.niunaijun.blackbox.gms.embedded;

import android.app.ActivityManager;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.system.BProcessManagerService;
import top.niunaijun.blackbox.core.system.ProcessRecord;
import top.niunaijun.blackbox.core.system.pm.BPackageManagerService;
import top.niunaijun.blackbox.gms.GmsBridge;
import top.niunaijun.blackbox.gms.GoogleAuthRequestPlan;

/**
 * Private ContentProvider running in the BlackBox system service process (:black).
 * Stores master tokens/accounts securely and arbitrates guest token/sign-in requests.
 */
public final class EmbeddedGoogleProvider extends ContentProvider {
    private EmbeddedGoogleBackend backend;
    private EmbeddedGoogleStore store;
    private final ConcurrentHashMap<String, Bundle> pending = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> consents = new ConcurrentHashMap<>();

    private static String grantKey(String email, String guestPkg, String sha1) {
        return email + ":" + guestPkg + ":" + sha1;
    }

    private static Bundle intentBundle(Intent intent) {
        Bundle b = new Bundle();
        b.putParcelable("intent", intent);
        return b;
    }

    private void hostOnly() {
        if (Binder.getCallingUid() != Process.myUid()) {
            throw new SecurityException("Private embedded Google provider");
        }
        int callingPid = Binder.getCallingPid();
        if (callingPid == Process.myPid()) {
            return;
        }
        if (BProcessManagerService.get().findProcessByPid(callingPid) != null) {
            throw new SecurityException("Host login UI required");
        }
        Context ctx = getContext();
        if (ctx != null) {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
                if (procs != null) {
                    String hostPkg = BlackBoxCore.getHostPkg();
                    for (ActivityManager.RunningAppProcessInfo info : procs) {
                        if (info.pid == callingPid) {
                            String procName = info.processName;
                            if (hostPkg != null
                                    && (hostPkg.equals(procName) || (hostPkg + ":black").equals(procName))) {
                                return;
                            }
                            break;
                        }
                    }
                }
            }
        }
        throw new SecurityException("Host login UI required");
    }

    private String validateGuest(String guestPkg, int requestedUserId) {
        int callingPid = Binder.getCallingPid();
        ProcessRecord caller = callingPid == Process.myPid()
                ? null
                : BProcessManagerService.get().findProcessByPid(callingPid);
        if (caller == null) {
            hostOnly();
        }
        int userId = caller != null ? caller.userId : requestedUserId;
        if (guestPkg == null || !BPackageManagerService.get().isInstalled(guestPkg, userId)) {
            throw new SecurityException("Unknown cloned app");
        }
        if (caller != null && !guestPkg.equals(caller.getPackageName())) {
            throw new SecurityException("Cloned caller does not own this package");
        }
        String sha1 = GmsBridge.getSha1Fingerprint(guestPkg, userId);
        if (sha1 == null || sha1.length() != 40) {
            throw new SecurityException("Cloned app has no signing certificate");
        }
        return sha1;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (Binder.getCallingUid() != Process.myUid()) {
            throw new SecurityException("Private embedded Google provider");
        }
        Bundle args = extras != null ? extras : new Bundle();
        try {
            if ("accounts".equals(method)) {
                ArrayList<String> list = new ArrayList<>();
                JSONObject accounts = store.read().optJSONObject("accounts");
                if (accounts != null) {
                    Iterator<String> keys = accounts.keys();
                    while (keys.hasNext()) {
                        list.add(keys.next());
                    }
                }
                Bundle out = new Bundle();
                out.putStringArrayList("accounts", list);
                return out;
            }
            if ("checkin".equals(method)) {
                hostOnly();
                Bundle out = new Bundle();
                out.putString("androidId", backend.checkin());
                return out;
            }
            if ("profile".equals(method)) {
                hostOnly();
                return backend.profile(args.getString("email"), args.getBoolean("refresh"));
            }
            if ("login".equals(method)) {
                hostOnly();
                return backend.importLogin(args.getString("oauthCookie"));
            }
            if ("pending".equals(method)) {
                hostOnly();
                Bundle sessionBundle = pending.get(args.getString("session"));
                return sessionBundle == null
                        ? EmbeddedGoogleAuth.error(8, "This Google consent session has expired")
                        : new Bundle(sessionBundle);
            }
            if ("consent".equals(method)) {
                hostOnly();
                String sessionId = args.getString("session");
                Bundle pendingBundle = sessionId != null ? pending.remove(sessionId) : null;
                String consentResult = args.getString("consentResult");
                if (pendingBundle != null
                        && consentResult != null
                        && !consentResult.isEmpty()
                        && !"CAA".equals(consentResult)
                        && consentResult.length() <= 65536) {
                    String key = pendingBundle.getString("key");
                    if (key != null) {
                        consents.put(key, consentResult);
                    }
                    return new Bundle();
                }
                return EmbeddedGoogleAuth.error(16, "Google consent was canceled");
            }
            if ("grant".equals(method)) {
                hostOnly();
                String guest = args.getString("guest");
                int userId = args.getInt("userId", 0);
                String sha1 = validateGuest(guest, userId);
                String gKey = grantKey(args.getString("email"), guest, sha1);
                ArrayList<String> scopes = args.getStringArrayList("scopes");
                synchronized (store) {
                    JSONObject root = store.read();
                    JSONObject grants = root.optJSONObject("grants");
                    if (grants == null) {
                        grants = new JSONObject();
                    }
                    grants.put(gKey, new JSONObject()
                            .put("scopes", scopes == null ? new JSONArray() : new JSONArray(scopes))
                            .put("client", args.getString("client", "")));
                    root.put("grants", grants);
                    store.write(root);
                }
                return new Bundle();
            }
            if ("accountId".equals(method)) {
                Bundle out = new Bundle();
                out.putString("accountId", backend.account(args.getString("email")).optString("id"));
                return out;
            }
            if (!"signIn".equals(method) && !"rawToken".equals(method)) {
                return EmbeddedGoogleAuth.error(10, "Unknown embedded Google operation");
            }

            String guestPkg = args.getString("guest");
            int userId = args.getInt("userId", 0);
            String sha1 = validateGuest(guestPkg, userId);
            String email = args.getString("email");
            String gKey = grantKey(email, guestPkg, sha1);
            try {
                backend.account(email);
            } catch (IllegalArgumentException missing) {
                return intentBundle(EmbeddedGoogleAuth.loginIntent(getContext(), email));
            }

            if ("rawToken".equals(method)) {
                String type = args.getString("type");
                if ("^^_account_id_^^".equals(type)) {
                    Bundle out = new Bundle();
                    out.putString("authtoken", backend.account(email).optString("id"));
                    return out;
                }
                if (type != null && type.startsWith("oauth2:")) {
                    Bundle copy = new Bundle(args);
                    String trimmed = type.substring(7).trim();
                    ArrayList<String> scopeList = trimmed.isEmpty()
                            ? new ArrayList<>()
                            : new ArrayList<>(Arrays.asList(trimmed.split(" +")));
                    copy.putStringArrayList("scopes", scopeList);
                    args = copy;
                } else {
                    return EmbeddedGoogleAuth.error(10, "Unsupported embedded Google token type");
                }
            }

            JSONObject grants = store.read().optJSONObject("grants");
            JSONObject grant = grants != null ? grants.optJSONObject(gKey) : null;
            ArrayList<String> requestedScopes = args.getStringArrayList("scopes");
            boolean granted = grant != null && args.getString("client", "").equals(grant.optString("client"));
            if (granted) {
                JSONArray grantedArray = grant.optJSONArray("scopes");
                ArrayList<String> grantedScopes = new ArrayList<>();
                if (grantedArray != null) {
                    for (int i = 0; i < grantedArray.length(); i++) {
                        grantedScopes.add(grantedArray.getString(i));
                    }
                }
                granted = requestedScopes == null || grantedScopes.containsAll(requestedScopes);
            }
            if (!granted) {
                Intent consentIntent = new Intent(getContext(), EmbeddedGoogleConsentActivity.class);
                consentIntent.putExtra("request", args);
                return intentBundle(consentIntent);
            }

            String consentToken = consents.get(gKey);
            Bundle out;
            if ("rawToken".equals(method)) {
                Map<String, String> tokenResp = backend.token(
                        backend.account(email),
                        guestPkg,
                        sha1,
                        args.getString("type"),
                        consentToken,
                        false,
                        false);
                String auth = tokenResp.get("Auth");
                if (auth == null || auth.isEmpty()) {
                    return EmbeddedGoogleAuth.error(8, "Google did not issue a token");
                }
                out = new Bundle();
                out.putString("authtoken", auth);
            } else {
                out = backend.signIn(args, sha1, consentToken);
                if (out.containsKey("consentUrl")) {
                    String sessionId = UUID.randomUUID().toString();
                    out.putString("key", gKey);
                    pending.put(sessionId, out);
                    Intent loginIntent = new Intent(getContext(), EmbeddedGoogleLoginActivity.class);
                    loginIntent.putExtra("session", sessionId);
                    return intentBundle(loginIntent);
                }
            }
            consents.remove(gKey);
            out.putString("authAccount", email);
            out.putString("accountType", GmsBridge.GOOGLE_ACCOUNT_TYPE);
            return out;
        } catch (EmbeddedGoogleBackend.AuthFailure af) {
            return EmbeddedGoogleAuth.error(10, af.publicMessage());
        } catch (Exception e) {
            if ("checkin".equals(method) && (e instanceof IOException)) {
                return EmbeddedGoogleAuth.error(7, "Google check-in failed: " + e.getMessage());
            }
            String message = (e instanceof IllegalArgumentException)
                    ? e.getMessage()
                    : "Embedded Google sign-in could not be completed";
            return EmbeddedGoogleAuth.error(GoogleAuthRequestPlan.statusCode(e), message);
        }
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean onCreate() {
        store = new EmbeddedGoogleStore(getContext());
        backend = new EmbeddedGoogleBackend(getContext(), store);
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }
}
