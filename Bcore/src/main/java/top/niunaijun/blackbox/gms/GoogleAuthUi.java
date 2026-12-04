package top.niunaijun.blackbox.gms;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.app.Activity;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Insets;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.view.animation.PathInterpolator;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.R;
import top.niunaijun.blackbox.gms.embedded.EmbeddedGoogleAuth;

/**
 * Glassmorphic UI kit shared by {@link GmsSignInBridgeActivity},
 * {@link top.niunaijun.blackbox.gms.embedded.EmbeddedGoogleLoginActivity}, and
 * {@link top.niunaijun.blackbox.gms.embedded.EmbeddedGoogleConsentActivity}.
 */
public final class GoogleAuthUi implements AutoCloseable {
    private static final ExecutorService PROFILE_EXECUTOR = Executors.newCachedThreadPool();

    public final int accent = 0xFF2467EA;
    public final Activity activity;
    private BlurCompat blur;
    public final boolean dark;
    private LinearLayout footer;
    public final int ink;
    public final int muted;

    public final class AdaptiveDialogLayout extends LinearLayout {
        public AdaptiveDialogLayout() {
            super(GoogleAuthUi.this.activity);
            setOrientation(VERTICAL);
        }

        @Override
        public void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            int h = Math.min(getMeasuredHeight(), availableHeight());
            if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
                h = Math.min(h, MeasureSpec.getSize(heightMeasureSpec));
            }
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
        }
    }

    public static final class AvatarDrawable extends Drawable {
        private final Bitmap bitmap;
        private final Matrix matrix = new Matrix();
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

        public AvatarDrawable(Bitmap bitmap) {
            this.bitmap = bitmap;
            this.paint.setShader(new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            float scale = Math.max((float) b.width() / bitmap.getWidth(), (float) b.height() / bitmap.getHeight());
            matrix.setScale(scale, scale);
            matrix.postTranslate(
                    b.exactCenterX() - ((bitmap.getWidth() * scale) / 2.0f),
                    b.exactCenterY() - ((bitmap.getHeight() * scale) / 2.0f));
            paint.getShader().setLocalMatrix(matrix);
            canvas.drawCircle(b.exactCenterX(), b.exactCenterY(), Math.min(b.width(), b.height()) / 2.0f, paint);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }

        @Override
        public void getOutline(Outline outline) {
            outline.setOval(getBounds());
            outline.setAlpha(1.0f);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
            invalidateSelf();
        }
    }

    @TargetApi(31)
    public static final class BlurCompat {
        final Activity activity;
        final Consumer<Boolean> listener;

        public BlurCompat(Activity activity, GlassDrawable glass, int radius, boolean blurBehind) {
            this.activity = activity;
            this.listener = enabled -> {
                glass.setBlurEnabled(enabled);
                if (!blurBehind) {
                    activity.getWindow().setBackgroundBlurRadius(enabled ? radius : 0);
                } else {
                    WindowManager.LayoutParams lp = activity.getWindow().getAttributes();
                    if (enabled) {
                        lp.flags |= WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
                    } else {
                        lp.flags &= ~WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
                    }
                    lp.setBlurBehindRadius(enabled ? radius : 0);
                    activity.getWindow().setAttributes(lp);
                }
            };
            WindowManager wm = activity.getWindowManager();
            wm.addCrossWindowBlurEnabledListener(activity.getMainExecutor(), listener);
            listener.accept(wm.isCrossWindowBlurEnabled());
        }

        public void close() {
            activity.getWindowManager().removeCrossWindowBlurEnabledListener(listener);
        }
    }

    @TargetApi(30)
    public static final class BoundsCompat {
        private BoundsCompat() {
        }

        public static int usableHeight(Activity activity) {
            WindowMetrics metrics = activity.getWindowManager().getCurrentWindowMetrics();
            WindowInsets insets = metrics.getWindowInsets();
            Insets sys = insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            return metrics.getBounds().height() - sys.top - sys.bottom;
        }
    }

    public static final class GlassDrawable extends Drawable {
        boolean blurred;
        final boolean dark;
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final float radius;

        public GlassDrawable(boolean dark, float radius) {
            this.dark = dark;
            this.radius = radius;
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            RectF rect = new RectF(b);
            int topColor = dark ? (blurred ? -1087818940 : -181849276) : (blurred ? -603979777 : -167772161);
            int bottomColor = dark ? (blurred ? -820567759 : -15261391) : (blurred ? -1075121670 : -1182983);
            paint.setShader(new LinearGradient(
                    b.left, b.top, b.right, b.bottom, topColor, bottomColor, Shader.TileMode.CLAMP));
            paint.setStyle(Paint.Style.FILL);
            canvas.drawRoundRect(rect, radius, radius, paint);

            paint.setShader(null);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.5f);
            paint.setColor(dark ? 1090519039 : -1056964609);
            rect.inset(1.0f, 1.0f);
            canvas.drawRoundRect(rect, radius, radius, paint);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }

        @Override
        public void getOutline(Outline outline) {
            outline.setRoundRect(getBounds(), radius);
        }

        @Override
        public void setAlpha(int alpha) {
        }

        public void setBlurEnabled(boolean enabled) {
            this.blurred = enabled;
            invalidateSelf();
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
        }
    }

    public GoogleAuthUi(Activity activity) {
        this.activity = activity;
        this.dark = (activity.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        this.ink = dark ? 0xFFF5F7FC : 0xFF182230;
        this.muted = dark ? 0xFFB5BECC : 0xFF657183;
    }

    private ApplicationInfo appInfo(String pkg, int userId) {
        if (pkg == null) {
            return null;
        }
        try {
            ApplicationInfo virtualInfo = BlackBoxCore.getBPackageManager().getApplicationInfo(pkg, 0, userId);
            if (virtualInfo != null) {
                return virtualInfo;
            }
        } catch (Exception ignored) {
        }
        try {
            return activity.getPackageManager().getApplicationInfo(pkg, 0);
        } catch (Exception ignored) {
            return null;
        }
    }

    private void applyProfile(Bundle profile, TextView nameView, FrameLayout avatarHolder, TextView initialView) {
        if (activity.isFinishing() || activity.isDestroyed() || profile == null) {
            return;
        }
        String display = profile.getString("displayName", "").trim();
        if (display.isEmpty()) {
            display = (profile.getString("givenName", "") + " " + profile.getString("familyName", "")).trim();
        }
        if (!display.isEmpty()) {
            nameView.setText(display);
            initialView.setText(display.substring(0, display.offsetByCodePoints(0, 1)).toUpperCase(Locale.getDefault()));
        }
        byte[] avatarBytes = profile.getByteArray("avatar");
        if (avatarBytes == null || avatarBytes.length > 65536) {
            return;
        }
        int tag = Arrays.hashCode(avatarBytes);
        if (Integer.valueOf(tag).equals(avatarHolder.getTag())) {
            return;
        }
        Bitmap bmp = BitmapFactory.decodeByteArray(avatarBytes, 0, avatarBytes.length);
        if (bmp != null) {
            avatarHolder.setBackground(new AvatarDrawable(bmp));
            avatarHolder.setTag(tag);
            initialView.setVisibility(View.GONE);
        }
    }

    private int availableHeight() {
        int h = activity.getResources().getDisplayMetrics().heightPixels;
        if (Build.VERSION.SDK_INT >= 30) {
            h = BoundsCompat.usableHeight(activity);
        }
        return Math.max(dp(120.0f), h - dp(24.0f));
    }

    private void bindProfile(String email, TextView nameView, FrameLayout avatarHolder, TextView initialView) {
        PROFILE_EXECUTOR.execute(() -> {
            Bundle req = new Bundle();
            req.putString("email", email);
            Bundle cached = EmbeddedGoogleAuth.call(activity, "profile", req);
            activity.runOnUiThread(() -> applyProfile(cached, nameView, avatarHolder, initialView));
            if (activity.isDestroyed() || activity.isFinishing()) {
                return;
            }
            req.putBoolean("refresh", true);
            Bundle refreshed = EmbeddedGoogleAuth.call(activity, "profile", req);
            activity.runOnUiThread(() -> applyProfile(refreshed, nameView, avatarHolder, initialView));
        });
    }

    private boolean motionEnabled() {
        return Settings.Global.getFloat(
                activity.getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1.0f) != 0.0f;
    }

    public static String scopeLabel(String scope) {
        if ("openid".equals(scope)) {
            return "Basic account information";
        }
        if ("email".equals(scope) || scope.endsWith("userinfo.email")) {
            return "Your email address";
        }
        if ("profile".equals(scope) || scope.endsWith("userinfo.profile")) {
            return "Your name and profile photo";
        }
        if (scope.contains("games")) {
            return "Your Google Play Games profile";
        }
        return scope;
    }

    public View accountRow(String title, String subtitle, boolean isAddAccount, Runnable onClick) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14.0f), dp(14.0f), dp(14.0f), dp(14.0f));
        row.setMinimumHeight(dp(72.0f));
        rowSurface(row);

        String glyph = isAddAccount
                ? "+"
                : title.substring(0, title.offsetByCodePoints(0, 1)).toUpperCase(Locale.getDefault());
        TextView badgeText = text(glyph, 19, true);
        badgeText.setGravity(Gravity.CENTER);
        badgeText.setTextColor(isAddAccount ? muted : (dark ? 0xFFC5DBFF : 0xFF315BB0));
        int badgeBg = isAddAccount ? (dark ? 0x18FFFFFF : 0xFFF0F4F7) : (dark ? 0xFF233750 : 0xFFE3EDFC);
        badgeText.setBackground(rounded(badgeBg, 24.0f));
        badgeText.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);

        FrameLayout avatarHolder = new FrameLayout(activity);
        avatarHolder.setBackground(rounded(badgeBg, 24.0f));
        avatarHolder.setClipToOutline(true);
        avatarHolder.addView(badgeText, new FrameLayout.LayoutParams(-1, -1));
        row.addView(avatarHolder, new LinearLayout.LayoutParams(dp(42.0f), dp(42.0f)));

        LinearLayout textCol = column();
        TextView titleView = text(title, 15, true);
        titleView.setMaxLines(2);
        textCol.addView(titleView);
        if (subtitle != null && !subtitle.isEmpty()) {
            space(textCol, 4);
            TextView subView = caption(subtitle);
            subView.setMaxLines(2);
            textCol.addView(subView);
        }
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(0, -2, 1.0f);
        colLp.setMarginStart(dp(13.0f));
        row.addView(textCol, colLp);

        TextView chevron = text("›", 24, false);
        chevron.setTextColor(muted);
        chevron.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(chevron);

        press(row, onClick);
        if (!isAddAccount && subtitle != null && !subtitle.isEmpty()) {
            bindProfile(subtitle, titleView, avatarHolder, badgeText);
        }
        return row;
    }

    public void appHeading(LinearLayout parent, String packageName, int userId, String subtitle) {
        String label = appName(packageName, userId);
        Drawable icon = appIcon(packageName, userId);
        if (!compact()) {
            space(parent, 24);
            ImageView iconView = image(icon, 56, label);
            LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(56.0f), dp(56.0f));
            iconLp.gravity = Gravity.CENTER_HORIZONTAL;
            parent.addView(iconView, iconLp);
            space(parent, 16);
            TextView heading = text("Continue to " + label, 24, true);
            heading.setGravity(Gravity.CENTER_HORIZONTAL);
            parent.addView(heading, new LinearLayout.LayoutParams(-1, -2));
            space(parent, 8);
            TextView sub = caption(subtitle);
            sub.setGravity(Gravity.CENTER_HORIZONTAL);
            parent.addView(sub, new LinearLayout.LayoutParams(-1, -2));
            space(parent, 24);
            return;
        }
        space(parent, 6);
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(image(icon, 36, label));
        LinearLayout col = column();
        col.addView(text("Continue to " + label, 19, true));
        space(col, 4);
        TextView sub = caption(subtitle);
        sub.setTextSize(12.0f);
        col.addView(sub);
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(0, -2, 1.0f);
        colLp.setMarginStart(dp(14.0f));
        row.addView(col, colLp);
        parent.addView(row);
        space(parent, 10);
    }

    public Drawable appIcon(String packageName, int userId) {
        ApplicationInfo ai = appInfo(packageName, userId);
        PackageManager pm = activity.getPackageManager();
        if (ai != null) {
            try {
                return ai.loadIcon(pm);
            } catch (Exception ignored) {
            }
        }
        return pm.getDefaultActivityIcon();
    }

    public String appName(String packageName, int userId) {
        ApplicationInfo ai = appInfo(packageName, userId);
        if (ai != null) {
            try {
                return ai.loadLabel(activity.getPackageManager()).toString();
            } catch (Exception ignored) {
            }
        }
        return packageName == null ? "your app" : packageName;
    }

    public LinearLayout brand(String label) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER);
        row.addView(image(googleLogo(), 20, "Google"));
        TextView tv = text(label, 14, true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMarginStart(dp(10.0f));
        row.addView(tv, lp);
        return row;
    }

    public Button button(String label, boolean primary, Runnable onClick) {
        Button btn = new Button(activity);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setTextSize(15.0f);
        btn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        btn.setTextColor(primary ? 0xFFFFFFFF : ink);
        int bgColor = primary ? accent : (dark ? 0x18FFFFFF : 0x76FFFFFF);
        int rippleColor = primary ? 0x34FFFFFF : 0x182467EA;
        btn.setBackground(new RippleDrawable(
                ColorStateList.valueOf(rippleColor), rounded(bgColor, 26.0f), null));
        btn.setMinHeight(0);
        btn.setMinimumHeight(dp(52.0f));
        btn.setMinWidth(0);
        btn.setPadding(dp(20.0f), 0, dp(20.0f), 0);
        press(btn, onClick);
        return btn;
    }

    public TextView caption(String label) {
        TextView tv = text(label, 13, false);
        tv.setTextColor(muted);
        return tv;
    }

    @Override
    public void close() {
        if (blur != null) {
            blur.close();
        }
    }

    public LinearLayout column() {
        LinearLayout col = new LinearLayout(activity);
        col.setOrientation(LinearLayout.VERTICAL);
        return col;
    }

    public boolean compact() {
        return activity.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    public LinearLayout dialog() {
        AdaptiveDialogLayout root = new AdaptiveDialogLayout();
        root.setPadding(dp(24.0f), dp(compact() ? 12.0f : 24.0f), dp(24.0f), dp(compact() ? 12.0f : 14.0f));
        LinearLayout body = column();
        ScrollView scroll = new ScrollView(activity);
        scroll.setFillViewport(false);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1.0f));

        footer = column();
        footer.setPadding(0, dp(compact() ? 8.0f : 12.0f), 0, 0);
        root.addView(footer, new LinearLayout.LayoutParams(-1, -2));

        activity.setContentView(root);
        Window win = activity.getWindow();
        GlassDrawable glass = new GlassDrawable(dark, dp(30.0f));
        win.setBackgroundDrawable(glass);
        win.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        win.setDimAmount(0.18f);
        win.setLayout(
                Math.min(dp(compact() ? 560.0f : 392.0f),
                        activity.getResources().getDisplayMetrics().widthPixels - dp(32.0f)),
                -2);
        win.setGravity(Gravity.CENTER);
        activity.setFinishOnTouchOutside(false);
        if (Build.VERSION.SDK_INT >= 31) {
            blur = new BlurCompat(activity, glass, dp(64.0f), false);
        }
        enter(root);
        return body;
    }

    public int dp(float dp) {
        return Math.round(dp * activity.getResources().getDisplayMetrics().density);
    }

    public void enter(View view) {
        view.setAlpha(0.0f);
        view.setTranslationY(dp(18.0f));
        view.setScaleX(0.96f);
        view.setScaleY(0.96f);
        if (motionEnabled()) {
            view.animate()
                    .alpha(1.0f)
                    .translationY(0.0f)
                    .scaleX(1.0f)
                    .scaleY(1.0f)
                    .setDuration(360L)
                    .setInterpolator(new PathInterpolator(0.18f, 0.75f, 0.2f, 1.0f))
                    .start();
        } else {
            view.setAlpha(1.0f);
            view.setTranslationY(0.0f);
            view.setScaleX(1.0f);
            view.setScaleY(1.0f);
        }
    }

    public LinearLayout footer() {
        return footer;
    }

    public void glassSurface(View view, float radiusDp) {
        GlassDrawable glass = new GlassDrawable(dark, dp(radiusDp));
        view.setBackground(glass);
        view.setClipToOutline(true);
        if (Build.VERSION.SDK_INT >= 31) {
            blur = new BlurCompat(activity, glass, dp(48.0f), true);
        }
    }

    @SuppressLint("UseCompatLoadingForDrawables")
    public Drawable googleLogo() {
        try {
            Context gmsCtx = activity.createPackageContext(GmsBridge.GMS_PACKAGE, 0);
            String[] names = {"googleg_standard_color_24_vd", "auth_ic_googleg", "google_g_logo"};
            for (String n : names) {
                int id = gmsCtx.getResources().getIdentifier(n, "drawable", GmsBridge.GMS_PACKAGE);
                if (id != 0) {
                    return gmsCtx.getResources().getDrawable(id, gmsCtx.getTheme());
                }
            }
        } catch (Exception ignored) {
        }
        return activity.getDrawable(R.drawable.ic_gms_google_logo);
    }

    public ImageView image(Drawable drawable, int sizeDp, String contentDescription) {
        ImageView iv = new ImageView(activity);
        iv.setImageDrawable(drawable);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setContentDescription(contentDescription);
        iv.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return iv;
    }

    public WavyProgressIndicator loading() {
        return new WavyProgressIndicator(activity, accent);
    }

    @SuppressLint("ClickableViewAccessibility")
    public void press(View view, Runnable onClick) {
        view.setClickable(true);
        view.setFocusable(true);
        view.setOnClickListener(v -> onClick.run());
        view.setOnTouchListener((v, event) -> {
            if (motionEnabled()) {
                int action = event.getActionMasked();
                boolean down = action == MotionEvent.ACTION_DOWN;
                if (down || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    v.animate()
                            .scaleX(down ? 0.975f : 1.0f)
                            .scaleY(down ? 0.975f : 1.0f)
                            .setDuration(down ? 100L : 220L)
                            .setInterpolator(new PathInterpolator(0.2f, 0.0f, 0.0f, 1.0f))
                            .start();
                }
            }
            return false;
        });
    }

    public void reveal(View view, int index) {
        if (motionEnabled()) {
            view.setAlpha(0.0f);
            view.setTranslationY(dp(8.0f));
            view.animate()
                    .alpha(1.0f)
                    .translationY(0.0f)
                    .setStartDelay(Math.min(index, 5) * 35L)
                    .setDuration(280L)
                    .setInterpolator(new PathInterpolator(0.2f, 0.0f, 0.0f, 1.0f))
                    .start();
        }
    }

    public Drawable rounded(int color, float radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(dp(radiusDp));
        return gd;
    }

    public void rowSurface(View view) {
        int ripple = dark ? 0x22FFFFFF : 0x142467EA;
        int fill = dark ? 0x10FFFFFF : 0x70FFFFFF;
        view.setBackground(new RippleDrawable(
                ColorStateList.valueOf(ripple), rounded(fill, 18.0f), rounded(0xFFFFFFFF, 18.0f)));
    }

    public void space(LinearLayout parent, int heightDp) {
        parent.addView(new View(activity), new LinearLayout.LayoutParams(1, dp(heightDp)));
    }

    public TextView text(String label, int sp, boolean medium) {
        TextView tv = new TextView(activity);
        tv.setText(label);
        tv.setTextSize(sp);
        tv.setTextColor(ink);
        tv.setTypeface(Typeface.create(medium ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        tv.setIncludeFontPadding(false);
        tv.setLineSpacing(dp(3.0f), 1.0f);
        return tv;
    }
}
