package top.niunaijun.blackbox.gms;

import android.accounts.Account;
import android.app.Activity;
import android.content.Intent;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.gms.embedded.EmbeddedGoogleAuth;

/**
 * Intercepts {@code SignInHubActivity}/{@code SignInCenterActivity} launches from virtualized apps
 * and returns real {@code GoogleSignInAccount}/{@code SignInAccount} results backed by {@link EmbeddedGoogleAuth}.
 */
public class GmsSignInBridgeActivity extends Activity {
    private static final ExecutorService SIGN_IN_EXECUTOR = Executors.newCachedThreadPool();
    private static final int RC_ADD_ACCOUNT = 9003;
    private static final int RC_CHOOSE_ACCOUNT = 9004;
    private static final int RC_CONSENT = 9002;

    private LinearLayout mAccountListLayout;
    private ScrollView mAccountsScroll;
    private String mCallingPackage;
    private int mCallingUserId;
    private LinearLayout mCardContainer;
    private int mConsentAttempts;
    private boolean mForceCodeForRefreshToken;
    private Intent mOriginalIntent;
    private LinearLayout mProgressLayout;
    private Account mSelectedAccount;
    private String mServerClientId;
    private TextView mStatusTextView;
    private GoogleAuthUi mUi;
    private List<String> mRequestedScopes = new ArrayList<>();
    private boolean mIdTokenRequested;
    private boolean mServerAuthCodeRequested;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    private void cancelAndFinish() {
        Parcelable status = GmsBridge.createStatus(16, "Canceled", mCallingPackage, mCallingUserId);
        Intent data = new Intent();
        if (status != null) {
            data.putExtra(GmsBridge.EXTRA_GOOGLE_SIGN_IN_STATUS, status);
        }
        setResult(RESULT_CANCELED, data);
        finish();
    }

    private static String escapeXml(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    private void failAndFinish(int code, String message) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        Parcelable status = GmsBridge.createStatus(code, message, mCallingPackage, mCallingUserId);
        Intent data = new Intent();
        if (status != null) {
            data.putExtra(GmsBridge.EXTRA_GOOGLE_SIGN_IN_STATUS, status);
        }
        setResult(RESULT_CANCELED, data);
        finish();
    }

    private void failAndFinish(String message) {
        failAndFinish(8, message);
    }

    private void launchAddAccount() {
        startActivityForResult(EmbeddedGoogleAuth.loginIntent(this, null), RC_ADD_ACCOUNT);
    }

    @SuppressWarnings("deprecation")
    private void parseSignInOptions() {
        if (mOriginalIntent == null) {
            throw new IllegalArgumentException("Missing Google sign-in intent");
        }
        ClassLoader guestLoader = GmsBridge.getGuestClassLoader(this, mCallingPackage, mCallingUserId);
        mOriginalIntent.setExtrasClassLoader(guestLoader);
        Bundle extras = mOriginalIntent.getExtras();
        Object configObj = extras != null ? extras.get("config") : null;
        if (configObj instanceof Bundle) {
            Bundle nested = (Bundle) configObj;
            nested.setClassLoader(guestLoader);
            Parcelable p = nested.getParcelable("config");
            configObj = p != null ? p : nested.getParcelable("signInConfiguration");
        }
        if (configObj == null) {
            configObj = mOriginalIntent.getParcelableExtra("signInConfiguration");
        }
        boolean isSignInConfiguration = configObj != null;
        if (configObj == null) {
            configObj = mOriginalIntent.getParcelableExtra("googleSignInOptions");
        }
        if (!(configObj instanceof Parcelable)) {
            throw new IllegalArgumentException("Missing Google sign-in options");
        }
        GmsSignInParcelCodec.Options opts = GmsSignInParcelCodec.readOptions((Parcelable) configObj, isSignInConfiguration);
        mServerClientId = opts.serverClientId;
        mRequestedScopes = opts.scopes;
        mIdTokenRequested = opts.idTokenRequested;
        mServerAuthCodeRequested = opts.serverAuthCodeRequested;
        mForceCodeForRefreshToken = opts.forceCodeForRefreshToken;
        GoogleAuthRequestPlan.tokenTypes(mServerClientId, mRequestedScopes, mIdTokenRequested, mServerAuthCodeRequested);
    }

    private void populateAccounts() {
        mAccountListLayout.removeAllViews();
        mAccountListLayout.setVisibility(View.VISIBLE);
        mAccountsScroll.setVisibility(View.VISIBLE);
        mProgressLayout.setVisibility(View.GONE);

        Account[] accounts = GmsBridge.getRealGoogleAccounts(this);
        int count = accounts == null ? 0 : accounts.length;
        for (int i = 0; i < count; i++) {
            Account account = accounts[i];
            String title = account.name.contains("@")
                    ? account.name.substring(0, account.name.indexOf('@'))
                    : account.name;
            if (title.isEmpty()) {
                title = account.name;
            }
            View row = mUi.accountRow(title, account.name, false, () -> selectAccountAndSignIn(account));
            mAccountListLayout.addView(row, new LinearLayout.LayoutParams(-1, -2));
            mUi.reveal(row, i);
            mUi.space(mAccountListLayout, 8);
        }
        if (mUi.compact()) {
            mUi.footer().removeAllViews();
            LinearLayout buttons = new LinearLayout(this);
            buttons.addView(mUi.button("Cancel", false, this::cancelAndFinish),
                    new LinearLayout.LayoutParams(0, mUi.dp(48.0f), 1.0f));
            LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(0, mUi.dp(48.0f), 1.0f);
            addLp.setMarginStart(mUi.dp(10.0f));
            buttons.addView(mUi.button("Add account", count == 0, this::launchAddAccount), addLp);
            mUi.footer().addView(buttons);
            if (count == 0) {
                mAccountListLayout.addView(mUi.caption("Add a Google account to continue"));
            }
        } else {
            View addRow = mUi.accountRow(
                    count == 0 ? "Add a Google account" : "Use another account",
                    count == 0 ? "Sign in securely with Google" : "Add a Google account",
                    true,
                    this::launchAddAccount);
            mAccountListLayout.addView(addRow, new LinearLayout.LayoutParams(-1, -2));
            mUi.reveal(addRow, count);
        }
        mAccountsScroll.setNestedScrollingEnabled(false);
    }

    private void selectAccountAndSignIn(Account account) {
        mSelectedAccount = account;
        showLoading("Signing in with " + account.name + "…");
        SIGN_IN_EXECUTOR.execute(() -> {
            try {
                Bundle res = GmsBridge.requestGoogleToken(
                        this,
                        account,
                        mServerClientId,
                        mRequestedScopes,
                        mCallingPackage,
                        mCallingUserId,
                        mIdTokenRequested,
                        mServerAuthCodeRequested,
                        mForceCodeForRefreshToken);
                if (res == null) {
                    mMainHandler.post(() -> failAndFinish(8, "Google returned an empty sign-in result"));
                    return;
                }
                if (res.containsKey("errorCode")) {
                    int code = res.getInt("errorCode", 8);
                    String msg = res.getString("errorMessage", "Google authorization failed");
                    mMainHandler.post(() -> failAndFinish(code, msg));
                    return;
                }
                Intent nextIntent = res.getParcelable("intent");
                if (nextIntent != null) {
                    mMainHandler.post(() -> launchConsentIntent(nextIntent));
                    return;
                }
                String idToken = res.getString(GmsBridge.EXTRA_ID_TOKEN);
                String serverAuthCode = res.getString(GmsBridge.EXTRA_SERVER_AUTH_CODE);
                String accountId = res.getString("accountId");
                if (idToken != null) {
                    accountId = new JSONObject(new String(
                            Base64.decode(idToken.split("\\.")[1], Base64.URL_SAFE), StandardCharsets.UTF_8))
                            .getString("sub");
                }
                if (accountId == null || accountId.isEmpty()) {
                    accountId = GmsBridge.requestGoogleAccountId(this, account);
                }
                final String finalAccountId = accountId;
                mMainHandler.post(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        finishWithAccount(
                                account,
                                finalAccountId,
                                idToken,
                                serverAuthCode,
                                res.getString("displayName"),
                                res.getString("givenName"),
                                res.getString("familyName"),
                                res.getString("photoUrl"));
                    }
                });
            } catch (Exception e) {
                int code = GoogleAuthRequestPlan.statusCode(e);
                mMainHandler.post(() -> failAndFinish(code, "Google authorization failed"));
            }
        });
    }

    private void launchConsentIntent(Intent intent) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        mConsentAttempts++;
        if (mConsentAttempts > 3) {
            failAndFinish(8, "Google consent did not return the requested credential");
            return;
        }
        try {
            startActivityForResult(intent, RC_CONSENT);
        } catch (Exception e) {
            failAndFinish(8, "Google consent screen could not be opened");
        }
    }

    private void saveAccountToGuestPrefs(
            String id,
            String idToken,
            String email,
            String displayName,
            String givenName,
            String familyName,
            String photoUrl,
            String serverAuthCode,
            long expSeconds) {
        if (mCallingPackage == null || mCallingPackage.isEmpty()) {
            return;
        }
        try {
            File prefsDir = new File(BEnvironment.getDataDir(mCallingPackage, mCallingUserId), "shared_prefs");
            if (!prefsDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                prefsDir.mkdirs();
            }
            File prefsFile = new File(prefsDir, "com.google.android.gms.signin.xml");
            JSONArray scopesArray = new JSONArray();
            if (mRequestedScopes != null && !mRequestedScopes.isEmpty()) {
                for (String s : mRequestedScopes) {
                    scopesArray.put(s);
                }
            } else {
                scopesArray.put("openid");
                scopesArray.put("email");
                scopesArray.put("profile");
            }
            JSONObject accountJson = new JSONObject();
            accountJson.put("id", id);
            accountJson.put("tokenId", idToken != null ? idToken : "");
            accountJson.put("email", email);
            accountJson.put("displayName", displayName);
            accountJson.put("givenName", givenName != null ? givenName : displayName);
            accountJson.put("familyName", familyName != null ? familyName : "");
            if (photoUrl != null && !photoUrl.isEmpty()) {
                accountJson.put("photoUrl", photoUrl);
            }
            accountJson.put("expirationTime", expSeconds);
            accountJson.put("obfuscatedIdentifier", id);
            accountJson.put("grantedScopes", scopesArray);

            JSONObject optionsJson = new JSONObject();
            optionsJson.put("scopes", scopesArray);
            JSONObject accMeta = new JSONObject();
            accMeta.put("name", email);
            accMeta.put("type", GmsBridge.GOOGLE_ACCOUNT_TYPE);
            optionsJson.put("account", accMeta);
            optionsJson.put("idTokenRequested", mIdTokenRequested || idToken != null);
            optionsJson.put("serverAuthCodeRequested", mServerAuthCodeRequested);
            optionsJson.put("forceCodeForRefreshToken", mForceCodeForRefreshToken);
            optionsJson.put("serverClientId", mServerClientId != null ? mServerClientId : "");

            String xml = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
                    + "<map>\n"
                    + "    <int name=\"bridgeCredentialVersion\" value=\"2\" />\n"
                    + "    <string name=\"defaultGoogleSignInAccount\">" + escapeXml(id) + "</string>\n"
                    + "    <string name=\"googleSignInAccount:" + escapeXml(id) + "\">"
                    + escapeXml(accountJson.toString()) + "</string>\n"
                    + "    <string name=\"googleSignInOptions:" + escapeXml(id) + "\">"
                    + escapeXml(optionsJson.toString()) + "</string>\n"
                    + "</map>\n";
            try (FileOutputStream fos = new FileOutputStream(prefsFile)) {
                fos.write(xml.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {
        }
    }

    private void finishWithAccount(
            Account account,
            String accountId,
            String idToken,
            String serverAuthCode,
            String displayName,
            String givenName,
            String familyName,
            String photoUrl) {
        if (account == null
                || (mIdTokenRequested && !GmsBridge.isValidGoogleIdToken(idToken, mServerClientId))
                || (mServerAuthCodeRequested && (serverAuthCode == null || serverAuthCode.isEmpty()))) {
            failAndFinish("Google did not return the requested credential");
            return;
        }
        String email = account.name;
        String resolvedDisplay = (displayName != null && !displayName.isEmpty())
                ? displayName
                : (email.contains("@") ? email.substring(0, email.indexOf('@')) : email);
        String resolvedGiven = (givenName != null && !givenName.isEmpty()) ? givenName : resolvedDisplay;
        String resolvedFamily = familyName != null ? familyName : "";
        String resolvedId = accountId;
        String resolvedPhoto = photoUrl;

        if (idToken != null && idToken.contains(".")) {
            try {
                String[] parts = idToken.split("\\.");
                if (parts.length >= 2) {
                    JSONObject claims = new JSONObject(new String(
                            Base64.decode(parts[1], Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP),
                            StandardCharsets.UTF_8));
                    if (claims.has("sub")) {
                        resolvedId = claims.getString("sub");
                    }
                    if (claims.has("email")) {
                        email = claims.getString("email");
                    }
                    if (claims.has("name")) {
                        resolvedDisplay = claims.getString("name");
                    }
                    if (claims.has("given_name")) {
                        resolvedGiven = claims.getString("given_name");
                    }
                    if (claims.has("family_name")) {
                        resolvedFamily = claims.getString("family_name");
                    }
                    if (claims.has("picture")) {
                        resolvedPhoto = claims.getString("picture");
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (resolvedId == null || resolvedId.isEmpty()) {
            failAndFinish("Google did not return an account identifier");
            return;
        }
        Uri photoUri = (resolvedPhoto == null || resolvedPhoto.isEmpty()) ? null : Uri.parse(resolvedPhoto);
        long expSeconds = (System.currentTimeMillis() / 1000L) + 3600L;
        if (idToken != null) {
            try {
                expSeconds = new JSONObject(new String(
                        Base64.decode(idToken.split("\\.")[1], Base64.URL_SAFE), StandardCharsets.UTF_8))
                        .getLong("exp");
            } catch (Exception e) {
                failAndFinish(8, "Google returned an invalid ID token");
                return;
            }
        }
        Parcelable googleAccount = GmsBridge.createGoogleSignInAccount(
                this,
                mCallingPackage,
                mCallingUserId,
                resolvedId,
                idToken,
                email,
                resolvedDisplay,
                resolvedGiven,
                resolvedFamily,
                photoUri,
                serverAuthCode,
                expSeconds,
                resolvedId,
                mRequestedScopes);
        Parcelable signInAccount = GmsBridge.createSignInAccount(
                mCallingPackage, mCallingUserId, email, googleAccount, resolvedId);
        if (googleAccount == null || signInAccount == null) {
            failAndFinish("Google sign-in result could not be constructed");
            return;
        }
        Parcelable status = GmsBridge.createStatus(0, null, mCallingPackage, mCallingUserId);
        if (status == null) {
            failAndFinish(8, "Google sign-in status could not be constructed");
            return;
        }
        saveAccountToGuestPrefs(
                resolvedId, idToken, email, resolvedDisplay, resolvedGiven,
                resolvedFamily, resolvedPhoto, serverAuthCode, expSeconds);

        Intent result = new Intent();
        result.putExtra(GmsBridge.EXTRA_SIGN_IN_ACCOUNT, signInAccount);
        result.putExtra(GmsBridge.EXTRA_GOOGLE_SIGN_IN_ACCOUNT, googleAccount);
        result.putExtra(GmsBridge.EXTRA_GOOGLE_SIGN_IN_STATUS, status);
        result.putExtra("status", status);
        Bundle bundle = new Bundle();
        bundle.putParcelable(GmsBridge.EXTRA_SIGN_IN_ACCOUNT, signInAccount);
        bundle.putParcelable(GmsBridge.EXTRA_GOOGLE_SIGN_IN_ACCOUNT, googleAccount);
        bundle.putParcelable(GmsBridge.EXTRA_GOOGLE_SIGN_IN_STATUS, status);
        bundle.putParcelable("status", status);
        result.putExtras(bundle);
        setResult(RESULT_OK, result);
        finish();
    }

    private void setupView() {
        mUi = new GoogleAuthUi(this);
        mCardContainer = mUi.dialog();
        mCardContainer.addView(mUi.brand("Sign in with Google"));
        mUi.appHeading(mCardContainer, mCallingPackage, mCallingUserId, "Choose an account to continue");

        mAccountsScroll = new ScrollView(this);
        mAccountsScroll.setFillViewport(false);
        mAccountsScroll.setVerticalScrollBarEnabled(false);
        mAccountListLayout = mUi.column();
        mAccountsScroll.addView(mAccountListLayout);
        mCardContainer.addView(mAccountsScroll, new LinearLayout.LayoutParams(-1, -2));

        mProgressLayout = mUi.column();
        mProgressLayout.setGravity(Gravity.CENTER);
        mProgressLayout.setPadding(0, mUi.dp(22.0f), 0, mUi.dp(22.0f));
        mProgressLayout.setVisibility(View.GONE);
        mProgressLayout.addView(mUi.loading(), new LinearLayout.LayoutParams(-1, mUi.dp(20.0f)));
        mUi.space(mProgressLayout, 16);
        mStatusTextView = mUi.caption("Signing in…");
        mStatusTextView.setGravity(Gravity.CENTER);
        mProgressLayout.addView(mStatusTextView);
        mCardContainer.addView(mProgressLayout);

        mUi.space(mCardContainer, mUi.compact() ? 0 : 12);
        mUi.footer().addView(mUi.button("Cancel", false, this::cancelAndFinish),
                new LinearLayout.LayoutParams(-1, mUi.dp(48.0f)));
    }

    private void showLoading(String message) {
        mAccountsScroll.setVisibility(View.GONE);
        mProgressLayout.setVisibility(View.VISIBLE);
        mStatusTextView.setText(message);
        mUi.footer().removeAllViews();
        mUi.footer().addView(mUi.button("Cancel", false, this::cancelAndFinish),
                new LinearLayout.LayoutParams(-1, mUi.dp(48.0f)));
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == RC_CHOOSE_ACCOUNT) {
            String authAccount = data != null ? data.getStringExtra("authAccount") : null;
            if (resultCode != RESULT_OK || authAccount == null || authAccount.isEmpty()) {
                cancelAndFinish();
            } else {
                selectAccountAndSignIn(new Account(authAccount, GmsBridge.GOOGLE_ACCOUNT_TYPE));
            }
            return;
        }
        if (requestCode == RC_CONSENT) {
            if (resultCode != RESULT_OK || mSelectedAccount == null) {
                cancelAndFinish();
            } else {
                selectAccountAndSignIn(mSelectedAccount);
            }
            return;
        }
        if (requestCode == RC_ADD_ACCOUNT) {
            String authAccount = data != null ? data.getStringExtra("authAccount") : null;
            if (resultCode != RESULT_OK || authAccount == null) {
                populateAccounts();
            } else {
                selectAccountAndSignIn(new Account(authAccount, GmsBridge.GOOGLE_ACCOUNT_TYPE));
            }
        }
    }

    @Override
    public void onBackPressed() {
        cancelAndFinish();
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(1);
        if (getWindow() != null) {
            getWindow().setBackgroundDrawable(new ColorDrawable(0));
        }
        Intent intent = getIntent();
        if (intent != null) {
            mOriginalIntent = intent.getParcelableExtra(GmsBridge.EXTRA_ORIGINAL_INTENT);
            mCallingPackage = intent.getStringExtra(GmsBridge.EXTRA_CALLING_PACKAGE);
            mCallingUserId = intent.getIntExtra(GmsBridge.EXTRA_CALLING_USER_ID, 0);
        }
        try {
            parseSignInOptions();
            if (savedInstanceState != null) {
                mSelectedAccount = savedInstanceState.getParcelable("selectedAccount");
                mConsentAttempts = savedInstanceState.getInt("consentAttempts");
            }
            setupView();
            populateAccounts();
        } catch (Exception e) {
            failAndFinish(10, "Google sign-in options could not be read");
        }
    }

    @Override
    public void onDestroy() {
        if (mUi != null) {
            mUi.close();
        }
        super.onDestroy();
    }

    @Override
    public void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putParcelable("selectedAccount", mSelectedAccount);
        outState.putInt("consentAttempts", mConsentAttempts);
    }
}
