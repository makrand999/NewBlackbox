package top.niunaijun.blackbox.gms;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

/**
 * Builds OAuth token-type requests and maps auth exceptions to GMS CommonStatusCodes.
 */
public final class GoogleAuthRequestPlan {
    private GoogleAuthRequestPlan() {
    }

    public static int statusCode(Throwable th) {
        for (Throwable cur = th; cur != null; cur = cur.getCause()) {
            String message = cur.getMessage();
            if (message != null && (message.contains("UnregisteredOnApiConsole")
                    || message.contains("UNREGISTERED_ON_API_CONSOLE"))) {
                return 10;
            }
        }
        for (Throwable cur = th; cur != null; cur = cur.getCause()) {
            if (cur instanceof TimeoutException) {
                return 14;
            }
        }
        for (Throwable cur = th; cur != null; cur = cur.getCause()) {
            if ((cur instanceof CancellationException)
                    || (cur instanceof InterruptedException)
                    || "OperationCanceledException".equals(cur.getClass().getSimpleName())) {
                return 16;
            }
            if (cur instanceof IOException) {
                return 7;
            }
            if ((cur instanceof IllegalArgumentException) || (cur instanceof SecurityException)) {
                return 10;
            }
        }
        return 8;
    }

    public static List<String> tokenTypes(
            String serverClientId, List<String> scopes, boolean idTokenRequested, boolean authCodeRequested) {
        if ((idTokenRequested || authCodeRequested)
                && (serverClientId == null || serverClientId.trim().isEmpty())) {
            throw new IllegalArgumentException("Google sign-in requires a server client ID");
        }
        LinkedHashSet<String> uniqueScopes = new LinkedHashSet<>();
        if (scopes != null) {
            for (String s : scopes) {
                if (s != null && !s.trim().isEmpty()) {
                    uniqueScopes.add(s.trim());
                }
            }
        }
        if (uniqueScopes.isEmpty()) {
            uniqueScopes.add("openid");
            uniqueScopes.add("email");
            uniqueScopes.add("profile");
        }
        StringBuilder joined = new StringBuilder();
        for (String scope : uniqueScopes) {
            if (joined.length() > 0) {
                joined.append(' ');
            }
            joined.append(scope);
        }
        String scopeStr = joined.toString();
        ArrayList<String> types = new ArrayList<>();
        if (idTokenRequested) {
            types.add("audience:server:client_id:" + serverClientId);
        }
        if (authCodeRequested) {
            types.add("oauth2:server:client_id:" + serverClientId + ":api_scope:" + scopeStr);
        }
        if (types.isEmpty()) {
            types.add("oauth2:" + scopeStr);
        }
        return types;
    }
}
