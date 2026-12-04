package top.niunaijun.blackbox.gms.embedded;

import android.accounts.Account;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.gms.GmsBridge;

/**
 * Client facade for talking to {@link EmbeddedGoogleProvider}.
 */
public final class EmbeddedGoogleAuth {
    private EmbeddedGoogleAuth() {
    }

    public static String getAuthority(Context context) {
        String hostPkg = BlackBoxCore.getHostPkg();
        if (hostPkg == null || hostPkg.isEmpty()) {
            Context c = context != null ? context : BlackBoxCore.getContext();
            hostPkg = c != null ? c.getPackageName() : "top.niunaijun.blackbox";
        }
        return hostPkg + ".embedded.google";
    }

    public static Account[] accounts(Context context) {
        Bundle res = call(context, "accounts", null);
        ArrayList<String> list = res != null ? res.getStringArrayList("accounts") : null;
        if (list == null) {
            return new Account[0];
        }
        Account[] out = new Account[list.size()];
        for (int i = 0; i < list.size(); i++) {
            out[i] = new Account(list.get(i), GmsBridge.GOOGLE_ACCOUNT_TYPE);
        }
        return out;
    }

    public static Bundle call(Context context, String method, Bundle extras) {
        Context ctx = context != null ? context : BlackBoxCore.getContext();
        if (ctx == null) {
            return error(8, "Embedded Google account provider is unavailable");
        }
        Uri uri = Uri.parse("content://" + getAuthority(ctx));
        try {
            Bundle result = ctx.getContentResolver().call(uri, method, null, extras);
            return result != null ? result : error(8, "Embedded Google account provider returned null");
        } catch (Exception e) {
            return error(8, "Embedded Google account provider is unavailable");
        }
    }

    public static Bundle error(int code, String message) {
        Bundle b = new Bundle();
        b.putInt("errorCode", code);
        b.putString("errorMessage", message);
        return b;
    }

    public static boolean isGoogleUrl(String url) {
        if (url == null) {
            return false;
        }
        try {
            URI uri = new URI(url);
            return "https".equalsIgnoreCase(uri.getScheme())
                    && "accounts.google.com".equalsIgnoreCase(uri.getHost())
                    && uri.getRawUserInfo() == null
                    && (uri.getPort() == -1 || uri.getPort() == 443);
        } catch (Exception e) {
            return false;
        }
    }

    public static Intent loginIntent(Context context, String email) {
        Context ctx = context != null ? context : BlackBoxCore.getContext();
        Intent intent = new Intent(ctx, EmbeddedGoogleLoginActivity.class);
        if (email != null) {
            intent.putExtra("email", email);
        }
        return intent;
    }

    public static Bundle signIn(
            Context context,
            Account account,
            String guestPkg,
            int userId,
            String clientId,
            List<String> scopes,
            boolean idToken,
            boolean authCode,
            boolean forceRefresh) {
        Bundle b = new Bundle();
        b.putString("email", account.name);
        b.putString("guest", guestPkg);
        b.putInt("userId", userId);
        b.putString("client", clientId);
        b.putStringArrayList("scopes", scopes == null ? new ArrayList<>() : new ArrayList<>(scopes));
        b.putBoolean("idToken", idToken);
        b.putBoolean("authCode", authCode);
        b.putBoolean("forceRefresh", forceRefresh);
        return call(context, "signIn", b);
    }
}
