package top.niunaijun.blackbox.gms.embedded;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.LinkedHashSet;

import top.niunaijun.blackbox.gms.GoogleAuthUi;

/**
 * Native OAuth scope-consent dialog shown before issuing credentials to a virtualized app.
 */
public final class EmbeddedGoogleConsentActivity extends Activity {
    private boolean granting;
    private GoogleAuthUi ui;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Bundle request = getIntent().getBundleExtra("request");
        if (request == null) {
            finish();
            return;
        }
        ui = new GoogleAuthUi(this);
        LinearLayout dialog = ui.dialog();
        dialog.addView(ui.brand("Google account"));
        ui.appHeading(
                dialog,
                request.getString("guest"),
                request.getInt("userId", 0),
                "You're in control of your account");

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(ui.compact() ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        LinearLayout left = ui.column();
        LinearLayout right = ui.column();
        if (ui.compact()) {
            body.addView(left, new LinearLayout.LayoutParams(0, -2, 0.95f));
            LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(0, -2, 1.05f);
            rightLp.setMarginStart(ui.dp(18.0f));
            body.addView(right, rightLp);
        } else {
            body.addView(left);
            body.addView(right);
        }
        dialog.addView(body);

        String email = request.getString("email", "");
        String displayTitle = email.contains("@") ? email.substring(0, email.indexOf('@')) : email;
        View row = ui.accountRow(displayTitle.isEmpty() ? "Google account" : displayTitle, email, false, () -> {});
        LinearLayout rowLayout = (LinearLayout) row;
        rowLayout.removeViewAt(rowLayout.getChildCount() - 1);
        row.setClickable(false);
        row.setFocusable(false);
        left.addView(row);
        if (!ui.compact()) {
            ui.space(left, 22);
        }

        right.addView(ui.text("This app will have access to", 14, true));
        ui.space(right, 12);

        LinearLayout scopeListLayout = ui.column();
        ArrayList<String> scopes = request.getStringArrayList("scopes");
        LinkedHashSet<String> labels = new LinkedHashSet<>();
        if (scopes != null) {
            for (String s : scopes) {
                if (s != null) {
                    labels.add(GoogleAuthUi.scopeLabel(s));
                }
            }
        }
        if (labels.isEmpty()) {
            labels.add("Basic account information");
        }
        int idx = 0;
        for (String label : labels) {
            LinearLayout item = new LinearLayout(this);
            item.setGravity(Gravity.CENTER_VERTICAL);
            TextView check = ui.text("✓", 15, true);
            check.setTextColor(ui.accent);
            item.addView(check, new LinearLayout.LayoutParams(ui.dp(28.0f), -2));
            item.addView(ui.caption(label), new LinearLayout.LayoutParams(0, -2, 1.0f));
            scopeListLayout.addView(item);
            ui.space(scopeListLayout, 12);
            ui.reveal(item, idx++);
        }
        ScrollView scopeScroll = new ScrollView(this);
        scopeScroll.setVerticalScrollBarEnabled(false);
        scopeScroll.addView(scopeListLayout);
        scopeScroll.setNestedScrollingEnabled(false);
        right.addView(scopeScroll, new LinearLayout.LayoutParams(-1, -2));

        ui.space(dialog, 8);
        LinearLayout buttons = new LinearLayout(this);
        buttons.addView(ui.button("Cancel", false, this::finish),
                new LinearLayout.LayoutParams(0, ui.dp(52.0f), 1.0f));
        LinearLayout.LayoutParams contLp = new LinearLayout.LayoutParams(0, ui.dp(52.0f), 1.0f);
        contLp.setMarginStart(ui.dp(10.0f));
        buttons.addView(ui.button("Continue", true, () -> {
            if (granting) {
                return;
            }
            granting = true;
            Bundle call = EmbeddedGoogleAuth.call(this, "grant", request);
            setResult((call == null || call.containsKey("errorCode")) ? RESULT_CANCELED : RESULT_OK);
            finish();
        }), contLp);
        ui.footer().addView(buttons);
    }

    @Override
    public void onDestroy() {
        if (ui != null) {
            ui.close();
        }
        super.onDestroy();
    }
}
