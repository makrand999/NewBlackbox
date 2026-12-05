package top.niunaijun.blackbox.bridge.scripts;

import android.app.Activity;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.inspector.WindowInspector;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runtime UI override engine (Tampermonkey / Stylus style) for virtualized Android APKs.
 * Watches active windows and view trees, applies declarative {@code ui_rules}, and snapshots
 * original View state so disabling scripts live-reverts UI modifications without restart.
 */
public final class ScriptUiEngine {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final long LAYOUT_DEBOUNCE_MS = 80L;
    private static final String BANNER_TAG_PREFIX = "bb_script_banner:";
    private static final Pattern SETTINGS_TOKEN = Pattern.compile("\\{\\{settings\\.([A-Za-z0-9_.-]+)\\}\\}");

    static final class UiRuleEntry {
        final String scriptId;
        final String ruleKey;
        final String activityContains;
        final JSONObject selector;
        final JSONObject action;
        final JSONObject settings;

        UiRuleEntry(String scriptId, String ruleKey, String activityContains,
                    JSONObject selector, JSONObject action, JSONObject settings) {
            this.scriptId = scriptId;
            this.ruleKey = ruleKey;
            this.activityContains = activityContains == null ? "" : activityContains;
            this.selector = selector;
            this.action = action;
            this.settings = settings == null ? new JSONObject() : settings;
        }
    }

    static final class ViewInfo {
        final String resourceName;
        final String resourceEntry;
        final String className;
        final String simpleClassName;
        final String text;
        final String contentDesc;
        final String tag;
        final float widthDp;
        final float heightDp;
        final List<String> ancestorIds;
        final List<String> descendantTexts;

        ViewInfo(String resourceName, String resourceEntry, String className, String simpleClassName,
                 String text, String contentDesc, String tag, float widthDp, float heightDp,
                 List<String> ancestorIds, List<String> descendantTexts) {
            this.resourceName = resourceName == null ? "" : resourceName;
            this.resourceEntry = resourceEntry == null ? "" : resourceEntry;
            this.className = className == null ? "" : className;
            this.simpleClassName = simpleClassName == null ? "" : simpleClassName;
            this.text = text == null ? "" : text;
            this.contentDesc = contentDesc == null ? "" : contentDesc;
            this.tag = tag == null ? "" : tag;
            this.widthDp = widthDp;
            this.heightDp = heightDp;
            this.ancestorIds = ancestorIds == null ? Collections.emptyList() : ancestorIds;
            this.descendantTexts = descendantTexts == null ? Collections.emptyList() : descendantTexts;
        }
    }

    private static final class ViewBackup {
        String appliedRuleKey;
        boolean hasVisibility;
        int visibility;
        boolean hasAlpha;
        float alpha;
        boolean hasText;
        CharSequence text;
        boolean hasTextColor;
        int textColor;
        boolean hasTextSize;
        float textSizePx;
        boolean hasBackground;
        Drawable background;
        boolean hasPadding;
        int padL, padT, padR, padB;
        boolean hasLayoutSize;
        int width, height;
        boolean hasMargins;
        int marL, marT, marR, marB;
        boolean hasClickable;
        boolean clickable;
        boolean hasEnabled;
        boolean enabled;
        boolean hasClickListener;
        View.OnClickListener clickListener;
    }

    private static final List<UiRuleEntry> ACTIVE_RULES = new ArrayList<>();
    private static final List<UiRuleEntry> DYNAMIC_RULES = new ArrayList<>();
    private static final IdentityHashMap<View, ViewBackup> BACKUPS = new IdentityHashMap<>();
    private static final WeakHashMap<View, Runnable> ROOT_PASSES = new WeakHashMap<>();
    private static final WeakHashMap<WebView, Map<String, String>> WEBVIEW_APPLIED = new WeakHashMap<>();
    private static final Map<String, Long> CLICK_COOLDOWNS = new HashMap<>();
    private static final Set<String> CLICKED_IN_WINDOW = new HashSet<>();
    private static final Set<WeakReference<Activity>> TRACKED_ACTIVITIES = new HashSet<>();

    private static WeakReference<Activity> currentActivity = new WeakReference<>(null);
    private static String currentWindowTag = "";

    private static Field viewListenerInfoField;
    private static Field listenerInfoOnClickField;
    private static boolean clickFieldsResolved;

    private ScriptUiEngine() {}

    static synchronized void replaceRules(List<UiRuleEntry> rules) {
        ACTIVE_RULES.clear();
        if (rules != null) ACTIVE_RULES.addAll(rules);
    }

    static synchronized void addDynamicRule(String scriptId, JSONObject rawRule) {
        if (rawRule == null) return;
        JSONObject selector = rawRule.optJSONObject("selector");
        JSONObject action = rawRule.optJSONObject("action");
        if (selector == null || action == null) return;
        String id = rawRule.optString("id", "dyn-" + DYNAMIC_RULES.size());
        DYNAMIC_RULES.add(new UiRuleEntry(
                scriptId,
                scriptId + ":dyn:" + id,
                rawRule.optString("activity_contains", ""),
                selector,
                action,
                GuestScriptRuntime.getLiveSettings(scriptId)
        ));
        scheduleApplyAllWindows();
    }

    static synchronized void clearDynamicRules() {
        DYNAMIC_RULES.clear();
    }

    private static synchronized List<UiRuleEntry> snapshotRules() {
        List<UiRuleEntry> out = new ArrayList<>(ACTIVE_RULES.size() + DYNAMIC_RULES.size());
        out.addAll(ACTIVE_RULES);
        out.addAll(DYNAMIC_RULES);
        return out;
    }

    private static synchronized Set<String> activeRuleKeys() {
        Set<String> keys = new HashSet<>();
        for (UiRuleEntry r : ACTIVE_RULES) keys.add(r.ruleKey);
        for (UiRuleEntry r : DYNAMIC_RULES) keys.add(r.ruleKey);
        return keys;
    }

    public static void onActivityCreated(Activity activity) {
        if (activity == null) return;
        synchronized (TRACKED_ACTIVITIES) {
            pruneActivitiesLocked();
            TRACKED_ACTIVITIES.add(new WeakReference<>(activity));
        }
        MAIN.post(() -> attachWindowPass(activity));
    }

    public static void onActivityResumed(Activity activity) {
        if (activity == null) return;
        currentActivity = new WeakReference<>(activity);
        String nextTag = activity.getClass().getName() + "@" + System.identityHashCode(activity);
        if (!nextTag.equals(currentWindowTag)) {
            currentWindowTag = nextTag;
            CLICKED_IN_WINDOW.clear();
        }
        MAIN.post(() -> {
            attachWindowPass(activity);
            applyToAllWindowsNow();
        });
    }

    public static void onActivityDestroyed(Activity activity) {
        if (activity == null) return;
        synchronized (TRACKED_ACTIVITIES) {
            Iterator<WeakReference<Activity>> it = TRACKED_ACTIVITIES.iterator();
            while (it.hasNext()) {
                Activity a = it.next().get();
                if (a == null || a == activity) it.remove();
            }
        }
    }

    public static void scheduleApplyAllWindows() {
        MAIN.post(() -> {
            revertUnusedRules(activeRuleKeys());
            applyToAllWindowsNow();
        });
    }

    private static void pruneActivitiesLocked() {
        Iterator<WeakReference<Activity>> it = TRACKED_ACTIVITIES.iterator();
        while (it.hasNext()) {
            Activity a = it.next().get();
            if (a == null || a.isDestroyed() || a.isFinishing()) it.remove();
        }
    }

    private static void attachWindowPass(Activity activity) {
        if (activity == null || activity.getWindow() == null) return;
        View decor = activity.getWindow().getDecorView();
        if (decor != null) {
            ensureRootObserver(decor);
        }
    }

    private static void ensureRootObserver(View root) {
        if (root == null || ROOT_PASSES.containsKey(root)) return;
        final Runnable applyRunnable = ScriptUiEngine::applyToAllWindowsNow;
        ROOT_PASSES.put(root, applyRunnable);
        ViewTreeObserver observer = root.getViewTreeObserver();
        if (observer.isAlive()) {
            observer.addOnGlobalLayoutListener(() -> {
                MAIN.removeCallbacks(applyRunnable);
                MAIN.postDelayed(applyRunnable, LAYOUT_DEBOUNCE_MS);
            });
        }
    }

    private static List<View> collectWindowRoots() {
        List<View> roots = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                List<View> global = WindowInspector.getGlobalWindowViews();
                if (global != null) {
                    for (View v : global) {
                        if (v != null && v.isAttachedToWindow()) {
                            roots.add(v);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (roots.isEmpty()) {
            Activity act = currentActivity.get();
            if (act != null && act.getWindow() != null) {
                View decor = act.getWindow().peekDecorView();
                if (decor != null) roots.add(decor);
            }
        }
        return roots;
    }

    private static void applyToAllWindowsNow() {
        List<UiRuleEntry> rules = snapshotRules();
        if (rules.isEmpty() && BACKUPS.isEmpty()) return;

        List<View> roots = collectWindowRoots();
        if (roots.isEmpty()) return;

        Activity act = currentActivity.get();
        String activityName = act != null ? act.getClass().getName() : "";

        for (View root : roots) {
            ensureRootObserver(root);
        }

        if (rules.isEmpty()) {
            revertUnusedRules(Collections.emptySet());
            return;
        }

        for (View root : roots) {
            applyRulesToRoot(root, activityName, rules);
        }
    }

    private static void applyRulesToRoot(View root, String activityName, List<UiRuleEntry> rules) {
        List<View> flat = new ArrayList<>();
        flattenViews(root, flat);

        for (UiRuleEntry rule : rules) {
            if (!rule.activityContains.isEmpty() && !activityName.contains(rule.activityContains)) {
                continue;
            }
            int targetIndex = rule.selector.optInt("index", -1);
            int matchCounter = 0;
            for (View v : flat) {
                if (v == null) continue;
                Object tagObj = v.getTag();
                if (tagObj instanceof String && ((String) tagObj).startsWith(BANNER_TAG_PREFIX)) {
                    continue;
                }
                ViewInfo info = extractViewInfo(v);
                if (!matchesSelector(info, rule.selector)) continue;
                if (targetIndex >= 0 && matchCounter != targetIndex) {
                    matchCounter++;
                    continue;
                }
                matchCounter++;
                applyAction(v, rule);
                if (targetIndex >= 0) break;
            }
        }
    }

    private static void flattenViews(View view, List<View> out) {
        if (view == null || out.size() >= 2500) return;
        out.add(view);
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                flattenViews(vg.getChildAt(i), out);
            }
        }
    }

    static ViewInfo extractViewInfo(View v) {
        String resName = "";
        String resEntry = "";
        int id = v.getId();
        if (id != View.NO_ID && id != 0) {
            try {
                Resources res = v.getResources();
                if (res != null) {
                    resName = res.getResourceName(id);
                    resEntry = res.getResourceEntryName(id);
                }
            } catch (Throwable ignored) {
            }
        }
        String text = (v instanceof TextView) && ((TextView) v).getText() != null
                ? ((TextView) v).getText().toString() : "";
        String desc = v.getContentDescription() != null ? v.getContentDescription().toString() : "";
        String tag = v.getTag() != null ? String.valueOf(v.getTag()) : "";
        float density = v.getResources() != null ? v.getResources().getDisplayMetrics().density : 1f;
        if (density <= 0f) density = 1f;
        float wDp = v.getWidth() / density;
        float hDp = v.getHeight() / density;

        List<String> ancestors = new ArrayList<>();
        ViewParent p = v.getParent();
        int depth = 0;
        while (p instanceof View && depth < 12) {
            View pv = (View) p;
            int pid = pv.getId();
            if (pid != View.NO_ID && pid != 0) {
                try {
                    ancestors.add(pv.getResources().getResourceName(pid));
                } catch (Throwable ignored) {}
            }
            p = pv.getParent();
            depth++;
        }

        List<String> childTexts = new ArrayList<>();
        if (v instanceof ViewGroup) {
            collectDescendantTexts((ViewGroup) v, childTexts, 32);
        }

        return new ViewInfo(
                resName, resEntry,
                v.getClass().getName(), v.getClass().getSimpleName(),
                text, desc, tag, wDp, hDp, ancestors, childTexts
        );
    }

    private static void collectDescendantTexts(ViewGroup vg, List<String> out, int limit) {
        for (int i = 0; i < vg.getChildCount() && out.size() < limit; i++) {
            View child = vg.getChildAt(i);
            if (child instanceof TextView) {
                CharSequence t = ((TextView) child).getText();
                if (t != null && t.length() > 0) out.add(t.toString());
            } else if (child instanceof ViewGroup) {
                collectDescendantTexts((ViewGroup) child, out, limit);
            }
        }
    }

    /** Pure selector matcher exposed for unit testing. */
    static boolean matchesSelector(ViewInfo info, JSONObject sel) {
        if (info == null || sel == null || sel.length() == 0) return false;

        String resId = sel.optString("resource_id", "");
        if (!resId.isEmpty() && !resId.equals(info.resourceName) && !resId.equals(info.resourceEntry)) {
            return false;
        }
        String resIdContains = sel.optString("resource_id_contains", "");
        if (!resIdContains.isEmpty() && !info.resourceName.contains(resIdContains)
                && !info.resourceEntry.contains(resIdContains)) {
            return false;
        }
        String cls = sel.optString("class_name", "");
        if (!cls.isEmpty() && !cls.equals(info.className) && !cls.equals(info.simpleClassName)) {
            return false;
        }
        String clsContains = sel.optString("class_contains", "");
        if (!clsContains.isEmpty() && !info.className.contains(clsContains)) {
            return false;
        }
        String text = sel.optString("text", "");
        if (!text.isEmpty() && !text.equals(info.text)) {
            return false;
        }
        String textContains = sel.optString("text_contains", "");
        if (!textContains.isEmpty() && !info.text.contains(textContains)) {
            return false;
        }
        String textRegex = sel.optString("text_regex", "");
        if (!textRegex.isEmpty()) {
            try {
                if (!Pattern.compile(textRegex).matcher(info.text).find()) return false;
            } catch (Exception invalidRegex) {
                return false;
            }
        }
        String desc = sel.optString("content_desc", "");
        if (!desc.isEmpty() && !desc.equals(info.contentDesc)) {
            return false;
        }
        String descContains = sel.optString("content_desc_contains", "");
        if (!descContains.isEmpty() && !info.contentDesc.contains(descContains)) {
            return false;
        }
        String tag = sel.optString("tag", "");
        if (!tag.isEmpty() && !tag.equals(info.tag)) {
            return false;
        }
        String parentIdContains = sel.optString("parent_id_contains", "");
        if (!parentIdContains.isEmpty()) {
            boolean found = false;
            for (String a : info.ancestorIds) {
                if (a.contains(parentIdContains)) {
                    found = true;
                    break;
                }
            }
            if (!found) return false;
        }
        String childTextContains = sel.optString("child_text_contains", "");
        if (!childTextContains.isEmpty()) {
            boolean found = false;
            for (String ct : info.descendantTexts) {
                if (ct.contains(childTextContains)) {
                    found = true;
                    break;
                }
            }
            if (!found) return false;
        }
        if (sel.has("min_width_dp") && info.widthDp < sel.optDouble("min_width_dp", 0)) return false;
        if (sel.has("max_width_dp") && info.widthDp > sel.optDouble("max_width_dp", Double.MAX_VALUE)) return false;
        if (sel.has("min_height_dp") && info.heightDp < sel.optDouble("min_height_dp", 0)) return false;
        if (sel.has("max_height_dp") && info.heightDp > sel.optDouble("max_height_dp", Double.MAX_VALUE)) return false;
        return true;
    }

    static String interpolateTemplate(String template, String originalText, JSONObject settings) {
        if (template == null) return "";
        String result = template.replace("{{original}}", originalText == null ? "" : originalText);
        if (settings == null || !result.contains("{{settings.")) return result;
        Matcher m = SETTINGS_TOKEN.matcher(result);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String key = m.group(1);
            String val = settings.has(key) ? String.valueOf(settings.opt(key)) : "";
            m.appendReplacement(sb, Matcher.quoteReplacement(val));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    static Integer parseColorSafe(String raw, JSONObject settings) {
        if (raw == null || raw.isEmpty()) return null;
        String resolved = interpolateTemplate(raw, "", settings).trim();
        if (resolved.isEmpty()) return null;
        if (!resolved.startsWith("#")) resolved = "#" + resolved;
        try {
            return Color.parseColor(resolved);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static ViewBackup backupFor(View v, String ruleKey) {
        ViewBackup b = BACKUPS.get(v);
        if (b == null) {
            b = new ViewBackup();
            BACKUPS.put(v, b);
        }
        b.appliedRuleKey = ruleKey;
        return b;
    }

    private static void applyAction(View v, UiRuleEntry rule) {
        JSONObject act = rule.action;
        String type = act.optString("type", "");
        float density = v.getResources() != null ? v.getResources().getDisplayMetrics().density : 1f;
        if (density <= 0f) density = 1f;

        GuestScriptRuntime.recordHit(rule.scriptId);

        switch (type) {
            case "hide": {
                ViewBackup b = backupFor(v, rule.ruleKey);
                if (!b.hasVisibility) {
                    b.hasVisibility = true;
                    b.visibility = v.getVisibility();
                }
                if (v.getVisibility() != View.GONE) v.setVisibility(View.GONE);
                break;
            }
            case "invisible": {
                ViewBackup b = backupFor(v, rule.ruleKey);
                if (!b.hasVisibility) {
                    b.hasVisibility = true;
                    b.visibility = v.getVisibility();
                }
                if (v.getVisibility() != View.INVISIBLE) v.setVisibility(View.INVISIBLE);
                break;
            }
            case "show": {
                ViewBackup b = backupFor(v, rule.ruleKey);
                if (!b.hasVisibility) {
                    b.hasVisibility = true;
                    b.visibility = v.getVisibility();
                }
                if (v.getVisibility() != View.VISIBLE) v.setVisibility(View.VISIBLE);
                break;
            }
            case "collapse": {
                ViewBackup b = backupFor(v, rule.ruleKey);
                if (!b.hasVisibility) {
                    b.hasVisibility = true;
                    b.visibility = v.getVisibility();
                }
                ViewGroup.LayoutParams lp = v.getLayoutParams();
                if (lp != null) {
                    if (!b.hasLayoutSize) {
                        b.hasLayoutSize = true;
                        b.width = lp.width;
                        b.height = lp.height;
                    }
                    if (lp.width != 0 || lp.height != 0) {
                        lp.width = 0;
                        lp.height = 0;
                        v.setLayoutParams(lp);
                    }
                }
                if (v.getVisibility() != View.GONE) v.setVisibility(View.GONE);
                break;
            }
            case "set_text":
            case "replace_text":
            case "append_text": {
                if (!(v instanceof TextView)) break;
                TextView tv = (TextView) v;
                ViewBackup b = backupFor(v, rule.ruleKey);
                if (!b.hasText) {
                    b.hasText = true;
                    b.text = tv.getText();
                }
                String orig = b.text != null ? b.text.toString() : "";
                String next;
                if ("set_text".equals(type)) {
                    next = interpolateTemplate(act.optString("text", ""), orig, rule.settings);
                } else if ("append_text".equals(type)) {
                    next = orig + interpolateTemplate(act.optString("text", ""), orig, rule.settings);
                } else {
                    String match = act.optString("match", "");
                    String rep = interpolateTemplate(act.optString("replacement", ""), orig, rule.settings);
                    next = match.isEmpty() ? rep : orig.replace(match, rep);
                }
                if (!next.equals(tv.getText() == null ? "" : tv.getText().toString())) {
                    tv.setText(next);
                }
                break;
            }
            case "set_text_color": {
                if (!(v instanceof TextView)) break;
                Integer color = parseColorSafe(act.optString("color", ""), rule.settings);
                if (color == null) break;
                TextView tv = (TextView) v;
                ViewBackup b = backupFor(v, rule.ruleKey);
                if (!b.hasTextColor) {
                    b.hasTextColor = true;
                    b.textColor = tv.getCurrentTextColor();
                }
                if (tv.getCurrentTextColor() != color) tv.setTextColor(color);
                break;
            }
            case "set_text_size_sp": {
                if (!(v instanceof TextView)) break;
                float sp = (float) act.optDouble("size_sp", 0);
                if (sp <= 0f) break;
                TextView tv = (TextView) v;
                ViewBackup b = backupFor(v, rule.ruleKey);
                if (!b.hasTextSize) {
                    b.hasTextSize = true;
                    b.textSizePx = tv.getTextSize();
                }
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
                break;
            }
            case "set_background_color": {
                Integer color = parseColorSafe(act.optString("color", ""), rule.settings);
                if (color == null) break;
                ViewBackup b = backupFor(v, rule.ruleKey);
                if (!b.hasBackground) {
                    b.hasBackground = true;
                    b.background = v.getBackground();
                }
                Drawable bg = v.getBackground();
                if (!(bg instanceof ColorDrawable) || ((ColorDrawable) bg).getColor() != color) {
                    v.setBackgroundColor(color);
                }
                break;
            }
            case "set_alpha": {
                float alpha = (float) Math.max(0.0, Math.min(1.0, act.optDouble("alpha", 1.0)));
                ViewBackup b = backupFor(v, rule.ruleKey);
                if (!b.hasAlpha) {
                    b.hasAlpha = true;
                    b.alpha = v.getAlpha();
                }
                if (Math.abs(v.getAlpha() - alpha) > 0.001f) v.setAlpha(alpha);
                break;
            }
            case "set_padding_dp": {
                ViewBackup b = backupFor(v, rule.ruleKey);
                if (!b.hasPadding) {
                    b.hasPadding = true;
                    b.padL = v.getPaddingLeft();
                    b.padT = v.getPaddingTop();
                    b.padR = v.getPaddingRight();
                    b.padB = v.getPaddingBottom();
                }
                int l = act.has("left") ? Math.round((float) act.optDouble("left", 0) * density) : v.getPaddingLeft();
                int t = act.has("top") ? Math.round((float) act.optDouble("top", 0) * density) : v.getPaddingTop();
                int r = act.has("right") ? Math.round((float) act.optDouble("right", 0) * density) : v.getPaddingRight();
                int bt = act.has("bottom") ? Math.round((float) act.optDouble("bottom", 0) * density) : v.getPaddingBottom();
                v.setPadding(l, t, r, bt);
                break;
            }
            case "set_margin_dp": {
                ViewGroup.LayoutParams lp = v.getLayoutParams();
                if (!(lp instanceof ViewGroup.MarginLayoutParams)) break;
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                ViewBackup b = backupFor(v, rule.ruleKey);
                if (!b.hasMargins) {
                    b.hasMargins = true;
                    b.marL = mlp.leftMargin;
                    b.marT = mlp.topMargin;
                    b.marR = mlp.rightMargin;
                    b.marB = mlp.bottomMargin;
                }
                int l = act.has("left") ? Math.round((float) act.optDouble("left", 0) * density) : mlp.leftMargin;
                int t = act.has("top") ? Math.round((float) act.optDouble("top", 0) * density) : mlp.topMargin;
                int r = act.has("right") ? Math.round((float) act.optDouble("right", 0) * density) : mlp.rightMargin;
                int bt = act.has("bottom") ? Math.round((float) act.optDouble("bottom", 0) * density) : mlp.bottomMargin;
                if (mlp.leftMargin != l || mlp.topMargin != t || mlp.rightMargin != r || mlp.bottomMargin != bt) {
                    mlp.setMargins(l, t, r, bt);
                    v.setLayoutParams(mlp);
                }
                break;
            }
            case "set_size_dp": {
                ViewGroup.LayoutParams lp = v.getLayoutParams();
                if (lp == null) break;
                ViewBackup b = backupFor(v, rule.ruleKey);
                if (!b.hasLayoutSize) {
                    b.hasLayoutSize = true;
                    b.width = lp.width;
                    b.height = lp.height;
                }
                int w = lp.width;
                int h = lp.height;
                if (act.has("width_dp")) {
                    double wd = act.optDouble("width_dp", -2);
                    w = wd < 0 ? (int) wd : Math.round((float) wd * density);
                }
                if (act.has("height_dp")) {
                    double hd = act.optDouble("height_dp", -2);
                    h = hd < 0 ? (int) hd : Math.round((float) hd * density);
                }
                if (lp.width != w || lp.height != h) {
                    lp.width = w;
                    lp.height = h;
                    v.setLayoutParams(lp);
                }
                break;
            }
            case "set_clickable": {
                boolean val = act.optBoolean("value", true);
                ViewBackup b = backupFor(v, rule.ruleKey);
                if (!b.hasClickable) {
                    b.hasClickable = true;
                    b.clickable = v.isClickable();
                }
                v.setClickable(val);
                break;
            }
            case "set_enabled": {
                boolean val = act.optBoolean("value", true);
                ViewBackup b = backupFor(v, rule.ruleKey);
                if (!b.hasEnabled) {
                    b.hasEnabled = true;
                    b.enabled = v.isEnabled();
                }
                v.setEnabled(val);
                break;
            }
            case "block_click": {
                ViewBackup b = backupFor(v, rule.ruleKey);
                if (!b.hasClickListener) {
                    b.hasClickListener = true;
                    b.clickListener = getClickListener(v);
                }
                final String msg = interpolateTemplate(act.optString("message", ""), "", rule.settings);
                v.setOnClickListener(clicked -> {
                    if (!msg.isEmpty()) {
                        Toast.makeText(clicked.getContext(), msg, Toast.LENGTH_SHORT).show();
                    }
                });
                break;
            }
            case "auto_click": {
                if (!v.isShown() || !v.isEnabled()) break;
                boolean oncePerWindow = act.optBoolean("once_per_window", true);
                long cooldownMs = Math.max(300L, act.optLong("cooldown_ms", 2500L));
                String key = rule.ruleKey;
                if (oncePerWindow && CLICKED_IN_WINDOW.contains(key)) break;
                long now = SystemClock.elapsedRealtime();
                Long last = CLICK_COOLDOWNS.get(key);
                if (last != null && now - last < cooldownMs) break;
                CLICK_COOLDOWNS.put(key, now);
                if (oncePerWindow) CLICKED_IN_WINDOW.add(key);
                v.post(v::performClick);
                break;
            }
            case "webview_eval_js": {
                if (!(v instanceof WebView)) break;
                WebView wv = (WebView) v;
                String js = interpolateTemplate(act.optString("js", ""), "", rule.settings);
                if (js.isEmpty()) break;
                String url = wv.getUrl() == null ? "" : wv.getUrl();
                String sig = url + "\n" + js.hashCode();
                Map<String, String> applied = WEBVIEW_APPLIED.get(wv);
                if (applied == null) {
                    applied = new HashMap<>();
                    WEBVIEW_APPLIED.put(wv, applied);
                }
                if (!sig.equals(applied.get(rule.ruleKey))) {
                    applied.put(rule.ruleKey, sig);
                    wv.post(() -> wv.evaluateJavascript(js, null));
                }
                break;
            }
            case "inject_banner": {
                if (!(v instanceof ViewGroup)) break;
                ViewGroup vg = (ViewGroup) v;
                String bannerTag = BANNER_TAG_PREFIX + rule.ruleKey;
                View existing = vg.findViewWithTag(bannerTag);
                String text = interpolateTemplate(act.optString("text", ""), "", rule.settings);
                Integer bgColor = parseColorSafe(act.optString("background_color", "#1E293B"), rule.settings);
                Integer txtColor = parseColorSafe(act.optString("text_color", "#F8FAFC"), rule.settings);
                int bg = bgColor != null ? bgColor : Color.parseColor("#1E293B");
                int fg = txtColor != null ? txtColor : Color.parseColor("#F8FAFC");
                if (existing instanceof TextView) {
                    TextView tv = (TextView) existing;
                    tv.setText(text);
                    tv.setBackgroundColor(bg);
                    tv.setTextColor(fg);
                    break;
                }
                TextView banner = new TextView(vg.getContext());
                banner.setTag(bannerTag);
                banner.setText(text);
                banner.setBackgroundColor(bg);
                banner.setTextColor(fg);
                banner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
                banner.setGravity(Gravity.CENTER_VERTICAL);
                int hPad = Math.round(12 * density);
                int vPad = Math.round(6 * density);
                banner.setPadding(hPad, vPad, hPad, vPad);
                int heightDp = act.optInt("height_dp", 0);
                int lpHeight = heightDp > 0 ? Math.round(heightDp * density) : ViewGroup.LayoutParams.WRAP_CONTENT;
                ViewGroup.LayoutParams lp;
                if (vg instanceof LinearLayout) {
                    lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, lpHeight);
                } else if (vg instanceof FrameLayout) {
                    FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, lpHeight);
                    flp.gravity = "bottom".equalsIgnoreCase(act.optString("position", "top"))
                            ? Gravity.BOTTOM : Gravity.TOP;
                    lp = flp;
                } else {
                    lp = new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, lpHeight);
                }
                if ("bottom".equalsIgnoreCase(act.optString("position", "top"))) {
                    vg.addView(banner, lp);
                } else {
                    vg.addView(banner, 0, lp);
                }
                break;
            }
        }
    }

    private static void revertUnusedRules(Set<String> activeKeys) {
        Iterator<Map.Entry<View, ViewBackup>> it = BACKUPS.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<View, ViewBackup> entry = it.next();
            View v = entry.getKey();
            ViewBackup b = entry.getValue();
            if (v == null) {
                it.remove();
                continue;
            }
            if (activeKeys.contains(b.appliedRuleKey)) continue;
            restoreBackup(v, b);
            it.remove();
        }
        for (View root : collectWindowRoots()) {
            removeUnusedBanners(root, activeKeys);
        }
    }

    private static void removeUnusedBanners(View v, Set<String> activeKeys) {
        if (!(v instanceof ViewGroup)) return;
        ViewGroup vg = (ViewGroup) v;
        for (int i = vg.getChildCount() - 1; i >= 0; i--) {
            View child = vg.getChildAt(i);
            Object tag = child.getTag();
            if (tag instanceof String && ((String) tag).startsWith(BANNER_TAG_PREFIX)) {
                String key = ((String) tag).substring(BANNER_TAG_PREFIX.length());
                if (!activeKeys.contains(key)) {
                    vg.removeViewAt(i);
                }
            } else if (child instanceof ViewGroup) {
                removeUnusedBanners(child, activeKeys);
            }
        }
    }

    private static void restoreBackup(View v, ViewBackup b) {
        if (b.hasVisibility) v.setVisibility(b.visibility);
        if (b.hasAlpha) v.setAlpha(b.alpha);
        if (b.hasText && v instanceof TextView) ((TextView) v).setText(b.text);
        if (b.hasTextColor && v instanceof TextView) ((TextView) v).setTextColor(b.textColor);
        if (b.hasTextSize && v instanceof TextView) ((TextView) v).setTextSize(TypedValue.COMPLEX_UNIT_PX, b.textSizePx);
        if (b.hasBackground) v.setBackground(b.background);
        if (b.hasPadding) v.setPadding(b.padL, b.padT, b.padR, b.padB);
        if (b.hasLayoutSize) {
            ViewGroup.LayoutParams lp = v.getLayoutParams();
            if (lp != null) {
                lp.width = b.width;
                lp.height = b.height;
                v.setLayoutParams(lp);
            }
        }
        if (b.hasMargins && v.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) v.getLayoutParams();
            mlp.setMargins(b.marL, b.marT, b.marR, b.marB);
            v.setLayoutParams(mlp);
        }
        if (b.hasClickable) v.setClickable(b.clickable);
        if (b.hasEnabled) v.setEnabled(b.enabled);
        if (b.hasClickListener) v.setOnClickListener(b.clickListener);
    }

    private static View.OnClickListener getClickListener(View v) {
        try {
            if (!clickFieldsResolved) {
                clickFieldsResolved = true;
                viewListenerInfoField = View.class.getDeclaredField("mListenerInfo");
                viewListenerInfoField.setAccessible(true);
                Class<?> infoClass = Class.forName("android.view.View$ListenerInfo");
                listenerInfoOnClickField = infoClass.getDeclaredField("mOnClickListener");
                listenerInfoOnClickField.setAccessible(true);
            }
            if (viewListenerInfoField == null || listenerInfoOnClickField == null) return null;
            Object info = viewListenerInfoField.get(v);
            if (info == null) return null;
            Object listener = listenerInfoOnClickField.get(info);
            return listener instanceof View.OnClickListener ? (View.OnClickListener) listener : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static boolean hasClickListener(View v) {
        return v != null && getClickListener(v) != null;
    }

    static Activity currentResumedActivity() {
        return currentActivity.get();
    }
}
