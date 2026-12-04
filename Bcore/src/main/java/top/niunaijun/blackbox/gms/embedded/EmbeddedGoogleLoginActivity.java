package top.niunaijun.blackbox.gms.embedded;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.SslErrorHandler;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import top.niunaijun.blackbox.gms.GoogleAuthUi;
import top.niunaijun.blackbox.gms.WavyProgressIndicator;

/**
 * WebView-based Google login & OAuth remote consent activity.
 */
public final class EmbeddedGoogleLoginActivity extends Activity {
    private static final ExecutorService IO_EXECUTOR = Executors.newCachedThreadPool();

    private String androidId;
    private boolean completing;
    private WavyProgressIndicator progress;
    private String session;
    private TextView status;
    private GoogleAuthUi ui;
    private WebView web;

    public final class ConsentBridge {
        @JavascriptInterface
        public void cancel() {
            runOnUiThread(EmbeddedGoogleLoginActivity.this::finish);
        }

        @JavascriptInterface
        public int getModuleVersion() {
            return MicroGAuthProtocol.GMS_VERSION;
        }

        @JavascriptInterface
        public void setConsentResult(String result) {
            runOnUiThread(() -> completeConsent(result));
        }

        @JavascriptInterface
        public void showView() {
        }
    }

    public final class LoginBridge {
        @JavascriptInterface
        public void addAccount(String email) {
        }

        @JavascriptInterface
        public void attemptLogin(String email, String password) {
        }

        @JavascriptInterface
        public void backupSyncOptIn(String optIn) {
        }

        @JavascriptInterface
        public void clearOldLoginAttempts() {
        }

        @JavascriptInterface
        public void closeView() {
            runOnUiThread(EmbeddedGoogleLoginActivity.this::completeLogin);
        }

        @JavascriptInterface
        public String fetchVerifiedPhoneNumber() {
            return null;
        }

        @JavascriptInterface
        public String getAccounts() {
            return "[]";
        }

        @JavascriptInterface
        public String getAllowedDomains() {
            return "[]";
        }

        @JavascriptInterface
        public String getAndroidId() {
            return androidId;
        }

        @JavascriptInterface
        public int getAuthModuleVersionCode() {
            return MicroGAuthProtocol.GMS_VERSION;
        }

        @JavascriptInterface
        public int getBuildVersionSdk() {
            return android.os.Build.VERSION.SDK_INT;
        }

        @JavascriptInterface
        public int getDeviceContactsCount() {
            return -1;
        }

        @JavascriptInterface
        public int getDeviceDataVersionInfo() {
            return 1;
        }

        @JavascriptInterface
        public String getFactoryResetChallenges() {
            return "[]";
        }

        @JavascriptInterface
        public String getPhoneNumber() {
            return null;
        }

        @JavascriptInterface
        public int getPlayServicesVersionCode() {
            return MicroGAuthProtocol.GMS_VERSION;
        }

        @JavascriptInterface
        public String getSimSerial() {
            return null;
        }

        @JavascriptInterface
        public int getSimState() {
            return 0;
        }

        @JavascriptInterface
        public void goBack() {
            runOnUiThread(EmbeddedGoogleLoginActivity.this::onBackPressed);
        }

        @JavascriptInterface
        public boolean hasPhoneNumber() {
            return false;
        }

        @JavascriptInterface
        public boolean hasTelephony() {
            return false;
        }

        @JavascriptInterface
        public void hideKeyboard() {
        }

        @JavascriptInterface
        public boolean isUserOwner() {
            return true;
        }

        @JavascriptInterface
        public void log(String msg) {
        }

        @JavascriptInterface
        public void notifyOnTermsOfServiceAccepted() {
        }

        @JavascriptInterface
        public void setAccountIdentifier(String id) {
        }

        @JavascriptInterface
        public void setAllActionsEnabled(boolean enabled) {
        }

        @JavascriptInterface
        public void setBackButtonEnabled(boolean enabled) {
        }

        @JavascriptInterface
        public void setPrimaryActionEnabled(boolean enabled) {
        }

        @JavascriptInterface
        public void setPrimaryActionLabel(String label, int id) {
        }

        @JavascriptInterface
        public void setSecondaryActionEnabled(boolean enabled) {
        }

        @JavascriptInterface
        public void setSecondaryActionLabel(String label, int id) {
        }

        @JavascriptInterface
        public void showKeyboard() {
        }

        @JavascriptInterface
        public void showView() {
        }

        @JavascriptInterface
        public void skipLogin() {
            runOnUiThread(EmbeddedGoogleLoginActivity.this::finish);
        }
    }

    private void completeConsent(String consentResult) {
        if (session == null || completing) {
            return;
        }
        completing = true;
        Bundle req = new Bundle();
        req.putString("session", session);
        req.putString("consentResult", consentResult);
        Bundle call = EmbeddedGoogleAuth.call(this, "consent", req);
        setResult((call == null || call.containsKey("errorCode")) ? RESULT_CANCELED : RESULT_OK);
        CookieManager.getInstance().removeAllCookies(ignored -> finish());
    }

    private void completeLogin() {
        if (isFinishing() || completing || session != null || !EmbeddedGoogleAuth.isGoogleUrl(web.getUrl())) {
            return;
        }
        String cookieUrl = "/o/oauth2/programmatic_auth".equals(Uri.parse(web.getUrl()).getPath())
                ? "https://accounts.google.com/o/oauth2/programmatic_auth"
                : "https://accounts.google.com/EmbeddedSetup";
        String cookie = CookieManager.getInstance().getCookie(cookieUrl);
        String oauthToken = null;
        if (cookie != null) {
            for (String part : cookie.split(";")) {
                String trimmed = part.trim();
                if (trimmed.startsWith("oauth_token=")) {
                    oauthToken = trimmed.substring(12);
                }
            }
        }
        if (oauthToken == null || oauthToken.isEmpty()) {
            showError(EmbeddedGoogleAuth.error(8, "Google did not return a completed account session"));
            return;
        }
        completing = true;
        progress.setVisibility(View.VISIBLE);
        status.setText("Completing Google sign-in…");
        Bundle req = new Bundle();
        req.putString("oauthCookie", oauthToken);
        IO_EXECUTOR.execute(() -> {
            Bundle call = EmbeddedGoogleAuth.call(this, "login", req);
            req.remove("oauthCookie");
            runOnUiThread(() -> onLoginCompleted(call));
        });
    }

    private void onLoginCompleted(Bundle bundle) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (bundle == null || bundle.containsKey("errorCode")) {
            completing = false;
            showError(bundle);
            return;
        }
        Intent result = new Intent();
        result.putExtras(bundle);
        setResult(RESULT_OK, result);
        CookieManager.getInstance().removeAllCookies(ignored -> finish());
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void configureWebView() {
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setSaveFormData(false);
        settings.setSupportMultipleWindows(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setUserAgentString(settings.getUserAgentString() + " MinuteMaid");
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, false);
        web.addJavascriptInterface(new LoginBridge(), "mm");
        web.addJavascriptInterface(new ConsentBridge(), "OAuthConsent");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                progress.setVisibility(View.GONE);
                if (EmbeddedGoogleAuth.isGoogleUrl(url)) {
                    status.setText("accounts.google.com");
                    web.animate().alpha(1.0f).setDuration(240L).start();
                    Uri parsed = Uri.parse(url);
                    if (session == null) {
                        if ("close".equals(parsed.getFragment())
                                || "/o/oauth2/programmatic_auth".equals(parsed.getPath())
                                || "/signin/continue".equals(parsed.getPath())) {
                            completeLogin();
                        }
                    }
                }
            }

            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                handler.cancel();
                showError(EmbeddedGoogleAuth.error(7, "Google's secure connection could not be verified"));
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return navigate(url);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return request.isForMainFrame() && navigate(request.getUrl().toString());
            }
        });
    }

    private void loadConsent() {
        Bundle req = new Bundle();
        req.putString("session", session);
        Bundle call = EmbeddedGoogleAuth.call(this, "pending", req);
        if (call == null || call.containsKey("errorCode")) {
            showError(call);
            return;
        }
        String consentUrl = call.getString("consentUrl");
        if (!EmbeddedGoogleAuth.isGoogleUrl(consentUrl)) {
            showError(EmbeddedGoogleAuth.error(8, "Invalid Google consent page"));
            return;
        }
        ArrayList<String> cookies = call.getStringArrayList("cookies");
        if (cookies != null) {
            for (String c : cookies) {
                CookieManager.getInstance().setCookie(consentUrl, c);
            }
        }
        CookieManager.getInstance().flush();
        web.loadUrl(consentUrl);
    }

    private void loadLogin() {
        Locale locale = Locale.getDefault();
        Uri.Builder builder = Uri.parse("https://accounts.google.com/EmbeddedSetup").buildUpon()
                .appendQueryParameter("source", "android")
                .appendQueryParameter("xoauth_display_name", "Google sign-in")
                .appendQueryParameter("lang", locale.getLanguage())
                .appendQueryParameter("cc", locale.getCountry().toLowerCase(Locale.US))
                .appendQueryParameter("langCountry", locale.toString().toLowerCase(Locale.US))
                .appendQueryParameter("hl", locale.toString().replace('_', '-'))
                .appendQueryParameter("tmpl", "new_account");
        String email = getIntent().getStringExtra("email");
        if (email != null) {
            builder.appendQueryParameter("Email", email);
        }
        web.loadUrl(builder.build().toString());
    }

    private boolean navigate(String url) {
        if (EmbeddedGoogleAuth.isGoogleUrl(url)) {
            return false;
        }
        status.setText("This Google sign-in step requires an unsupported external page");
        return true;
    }

    private void showError(Bundle bundle) {
        progress.setVisibility(View.GONE);
        status.setText(bundle != null
                ? bundle.getString("errorMessage", "Google sign-in could not be completed")
                : "Google sign-in could not be completed");
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            finish();
        }
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        ui = new GoogleAuthUi(this);
        int bgColor = Color.parseColor("#FF10131C");
        getWindow().setBackgroundDrawable(new ColorDrawable(bgColor));
        getWindow().setStatusBarColor(bgColor);
        getWindow().setNavigationBarColor(ui.dark ? Color.parseColor("#FF182230") : Color.parseColor("#FFEDF3FB"));

        FrameLayout root = new FrameLayout(this);
        root.setFitsSystemWindows(true);
        LinearLayout card = ui.column();
        ui.glassSurface(card, 28.0f);
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(-1, -1);
        cardLp.setMargins(ui.dp(12.0f), ui.dp(12.0f), ui.dp(12.0f), ui.dp(12.0f));
        root.addView(card, cardLp);

        LinearLayout header = new LinearLayout(this);
        header.setGravity(16);
        header.setPadding(ui.dp(20.0f), ui.dp(14.0f), ui.dp(12.0f), ui.dp(8.0f));
        header.addView(ui.brand("Sign in with Google"), new LinearLayout.LayoutParams(0, -2, 1.0f));

        Button closeBtn = ui.button("×", false, this::finish);
        closeBtn.setTextSize(24.0f);
        closeBtn.setPadding(0, 0, 0, 0);
        closeBtn.setMinimumHeight(0);
        closeBtn.setContentDescription("Close Google sign-in");
        header.addView(closeBtn, new LinearLayout.LayoutParams(ui.dp(40.0f), ui.dp(40.0f)));
        card.addView(header);

        status = ui.caption("Connecting to Google…");
        status.setGravity(17);
        status.setPadding(ui.dp(20.0f), 0, ui.dp(20.0f), ui.dp(14.0f));
        card.addView(status);

        progress = ui.loading();
        LinearLayout.LayoutParams progLp = new LinearLayout.LayoutParams(-1, ui.dp(20.0f));
        progLp.setMargins(ui.dp(20.0f), 0, ui.dp(20.0f), ui.dp(6.0f));
        card.addView(progress, progLp);

        FrameLayout webHost = new FrameLayout(this);
        webHost.setBackgroundColor(Color.WHITE);
        web = new WebView(this);
        web.setAlpha(0.0f);
        webHost.addView(web, new FrameLayout.LayoutParams(-1, -1));
        web.setBackgroundColor(Color.WHITE);
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);
        web.requestFocus(View.FOCUS_DOWN);
        web.setOnTouchListener((v, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP) {
                if (!v.hasFocus()) {
                    v.requestFocus(View.FOCUS_DOWN);
                }
                InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT);
                }
            }
            return false;
        });
        card.addView(webHost, new LinearLayout.LayoutParams(-1, 0, 1.0f));

        setContentView(root);
        ui.enter(card);
        configureWebView();

        session = getIntent().getStringExtra("session");
        if (session != null) {
            loadConsent();
        } else {
            IO_EXECUTOR.execute(() -> {
                Bundle call = EmbeddedGoogleAuth.call(this, "checkin", null);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    if (call == null || call.containsKey("errorCode")) {
                        showError(call);
                    } else {
                        androidId = call.getString("androidId");
                        loadLogin();
                    }
                });
            });
        }
    }

    @Override
    public void onDestroy() {
        if (web != null) {
            web.removeJavascriptInterface("mm");
            web.removeJavascriptInterface("OAuthConsent");
            web.stopLoading();
            web.destroy();
        }
        if (isFinishing()) {
            CookieManager.getInstance().removeAllCookies(null);
        }
        if (ui != null) {
            ui.close();
        }
        super.onDestroy();
    }
}
