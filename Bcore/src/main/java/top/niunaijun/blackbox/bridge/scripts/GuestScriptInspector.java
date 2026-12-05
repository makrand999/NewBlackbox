package top.niunaijun.blackbox.bridge.scripts;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.webkit.WebView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import dalvik.system.BaseDexClassLoader;
import dalvik.system.DexFile;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.core.NativeCore;

/**
 * Agent-only deep runtime inspector running inside the guest {@code :pN} process.
 */
public final class GuestScriptInspector {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private GuestScriptInspector() {}

    public static JSONObject inspectUi(JSONObject args, long deadline) throws Exception {
        final boolean includeInvisible = args.optBoolean("include_invisible", false);
        final String textFilter = args.optString("text_contains", "").toLowerCase(Locale.US);
        final String idFilter = args.optString("id_contains", "").toLowerCase(Locale.US);
        final String classFilter = args.optString("class_contains", "").toLowerCase(Locale.US);
        final int maxNodes = Math.max(1, Math.min(800, args.optInt("max_nodes", 250)));

        long budget = Math.max(250L, Math.min(5000L, deadline - SystemClock.elapsedRealtime()));
        CompletableFuture<JSONObject> future = new CompletableFuture<>();
        MAIN.post(() -> {
            try {
                future.complete(collectUiSnapshot(includeInvisible, textFilter, idFilter, classFilter, maxNodes));
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        return future.get(budget, TimeUnit.MILLISECONDS);
    }

    private static JSONObject collectUiSnapshot(
            boolean includeInvisible, String textFilter, String idFilter, String classFilter, int maxNodes) throws Exception {
        Activity resumed = ScriptUiEngine.currentResumedActivity();
        String activityName = resumed != null ? resumed.getClass().getName() : "";

        List<View> roots = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                List<View> global = WindowInspector.getGlobalWindowViews();
                if (global != null) {
                    for (View v : global) {
                        if (v != null && v.isAttachedToWindow()) roots.add(v);
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (roots.isEmpty() && resumed != null && resumed.getWindow() != null) {
            View decor = resumed.getWindow().peekDecorView();
            if (decor != null) roots.add(decor);
        }

        JSONArray windows = new JSONArray();
        JSONArray nodes = new JSONArray();
        for (int w = 0; w < roots.size(); w++) {
            View root = roots.get(w);
            windows.put(new JSONObject()
                    .put("window_index", w)
                    .put("root_class", root.getClass().getName())
                    .put("width_px", root.getWidth())
                    .put("height_px", root.getHeight())
                    .put("has_focus", root.hasWindowFocus()));
            collectViewNode(root, w, 0, includeInvisible, textFilter, idFilter, classFilter, maxNodes, nodes);
        }

        return new JSONObject()
                .put("package_name", BActivityThread.getAppPackageName())
                .put("activity_name", activityName)
                .put("window_count", roots.size())
                .put("windows", windows)
                .put("node_count", nodes.length())
                .put("nodes", nodes);
    }

    private static void collectViewNode(
            View v, int windowIndex, int depth, boolean includeInvisible,
            String textFilter, String idFilter, String classFilter, int maxNodes, JSONArray out) throws Exception {
        if (v == null || out.length() >= maxNodes) return;
        int vis = v.getVisibility();
        if (!includeInvisible && vis != View.VISIBLE) return;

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
            } catch (Throwable ignored) {}
        }
        String cls = v.getClass().getName();
        String text = (v instanceof TextView && ((TextView) v).getText() != null)
                ? ((TextView) v).getText().toString() : "";
        String hint = (v instanceof TextView && ((TextView) v).getHint() != null)
                ? ((TextView) v).getHint().toString() : "";
        String desc = v.getContentDescription() != null ? v.getContentDescription().toString() : "";

        boolean matches = true;
        if (!textFilter.isEmpty() && !text.toLowerCase(Locale.US).contains(textFilter)
                && !hint.toLowerCase(Locale.US).contains(textFilter)
                && !desc.toLowerCase(Locale.US).contains(textFilter)) {
            matches = false;
        }
        if (matches && !idFilter.isEmpty() && !resName.toLowerCase(Locale.US).contains(idFilter)) {
            matches = false;
        }
        if (matches && !classFilter.isEmpty() && !cls.toLowerCase(Locale.US).contains(classFilter)) {
            matches = false;
        }

        if (matches) {
            float density = v.getResources() != null ? v.getResources().getDisplayMetrics().density : 1f;
            if (density <= 0f) density = 1f;
            Rect r = new Rect();
            int[] loc = new int[2];
            v.getLocationInWindow(loc);
            r.set(loc[0], loc[1], loc[0] + v.getWidth(), loc[1] + v.getHeight());

            JSONObject node = new JSONObject()
                    .put("window_index", windowIndex)
                    .put("depth", depth)
                    .put("view_class", cls)
                    .put("visibility", vis == View.VISIBLE ? "VISIBLE" : (vis == View.INVISIBLE ? "INVISIBLE" : "GONE"))
                    .put("alpha", Math.round(v.getAlpha() * 100f) / 100f)
                    .put("width_dp", Math.round(v.getWidth() / density))
                    .put("height_dp", Math.round(v.getHeight() / density))
                    .put("bounds_px", new JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom))
                    .put("clickable", v.isClickable())
                    .put("has_click_listener", ScriptUiEngine.hasClickListener(v))
                    .put("enabled", v.isEnabled());
            if (!resName.isEmpty()) node.put("resource_id", resName);
            if (!resEntry.isEmpty()) node.put("resource_entry", resEntry);
            if (!text.isEmpty()) node.put("text", text.length() > 300 ? text.substring(0, 300) : text);
            if (!hint.isEmpty()) node.put("hint", hint.length() > 160 ? hint.substring(0, 160) : hint);
            if (!desc.isEmpty()) node.put("content_desc", desc.length() > 160 ? desc.substring(0, 160) : desc);
            if (v.getTag() != null) node.put("tag", String.valueOf(v.getTag()));
            if (v instanceof TextView) {
                node.put("text_color", String.format(Locale.US, "#%08X", ((TextView) v).getCurrentTextColor()));
            }
            Drawable bg = v.getBackground();
            if (bg instanceof ColorDrawable) {
                node.put("bg_color", String.format(Locale.US, "#%08X", ((ColorDrawable) bg).getColor()));
            }
            if (v instanceof WebView) {
                String url = ((WebView) v).getUrl();
                if (url != null) node.put("webview_url", url);
            }
            out.put(node);
        }

        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount() && out.length() < maxNodes; i++) {
                collectViewNode(vg.getChildAt(i), windowIndex, depth + 1, includeInvisible,
                        textFilter, idFilter, classFilter, maxNodes, out);
            }
        }
    }

    public static JSONObject inspectClasses(JSONObject args) throws Exception {
        ClassLoader loader = GuestScriptRuntime.getGuestClassLoader();
        if (loader == null && BActivityThread.getApplication() != null) {
            loader = BActivityThread.getApplication().getClassLoader();
        }
        if (loader == null) {
            return new JSONObject().put("available", false).put("error", "guest_classloader_unavailable");
        }

        String className = args.optString("class_name", "").trim();
        if (!className.isEmpty()) {
            Class<?> cls = loader.loadClass(className);
            JSONObject out = new JSONObject()
                    .put("class_name", cls.getName())
                    .put("modifiers", Modifier.toString(cls.getModifiers()));
            if (cls.getSuperclass() != null) out.put("superclass", cls.getSuperclass().getName());
            JSONArray ifaces = new JSONArray();
            for (Class<?> iface : cls.getInterfaces()) ifaces.put(iface.getName());
            out.put("interfaces", ifaces);

            JSONArray ctors = new JSONArray();
            for (Constructor<?> c : cls.getDeclaredConstructors()) {
                JSONArray params = new JSONArray();
                for (Class<?> p : c.getParameterTypes()) params.put(p.getName());
                ctors.put(new JSONObject().put("modifiers", Modifier.toString(c.getModifiers())).put("params", params));
            }
            out.put("constructors", ctors);

            JSONArray methods = new JSONArray();
            for (Method m : cls.getDeclaredMethods()) {
                JSONArray params = new JSONArray();
                for (Class<?> p : m.getParameterTypes()) params.put(p.getName());
                methods.put(new JSONObject()
                        .put("name", m.getName())
                        .put("modifiers", Modifier.toString(m.getModifiers()))
                        .put("return_type", m.getReturnType().getName())
                        .put("params", params));
            }
            out.put("methods", methods);

            JSONArray fields = new JSONArray();
            for (Field f : cls.getDeclaredFields()) {
                JSONObject fj = new JSONObject()
                        .put("name", f.getName())
                        .put("type", f.getType().getName())
                        .put("modifiers", Modifier.toString(f.getModifiers()));
                if (Modifier.isStatic(f.getModifiers())) {
                    try {
                        f.setAccessible(true);
                        Object v = f.get(null);
                        fj.put("static_value", v == null ? JSONObject.NULL : String.valueOf(v));
                    } catch (Throwable ignored) {}
                }
                fields.put(fj);
            }
            out.put("fields", fields);
            return out;
        }

        String query = args.optString("query", "").trim().toLowerCase(Locale.US);
        int limit = Math.max(1, Math.min(300, args.optInt("limit", 100)));
        JSONArray matched = new JSONArray();
        int totalScanned = 0;

        if (loader instanceof BaseDexClassLoader) {
            Field pathListField = BaseDexClassLoader.class.getDeclaredField("pathList");
            pathListField.setAccessible(true);
            Object pathList = pathListField.get(loader);
            if (pathList != null) {
                Field dexElementsField = pathList.getClass().getDeclaredField("dexElements");
                dexElementsField.setAccessible(true);
                Object[] elements = (Object[]) dexElementsField.get(pathList);
                if (elements != null) {
                    for (Object elem : elements) {
                        if (elem == null || matched.length() >= limit) continue;
                        Field dexFileField = elem.getClass().getDeclaredField("dexFile");
                        dexFileField.setAccessible(true);
                        Object dfObj = dexFileField.get(elem);
                        if (dfObj instanceof DexFile) {
                            Enumeration<String> entries = ((DexFile) dfObj).entries();
                            while (entries.hasMoreElements()) {
                                String name = entries.nextElement();
                                totalScanned++;
                                if (query.isEmpty() || name.toLowerCase(Locale.US).contains(query)) {
                                    matched.put(name);
                                    if (matched.length() >= limit) break;
                                }
                            }
                        }
                    }
                }
            }
        }
        return new JSONObject()
                .put("query", query)
                .put("total_scanned", totalScanned)
                .put("count", matched.length())
                .put("classes", matched);
    }

    public static JSONObject inspectLibs(JSONObject args) throws Exception {
        String filter = args.optString("filter", "");
        String library = args.optString("library", "").trim();
        if (!library.isEmpty()) {
            String symFilter = args.optString("symbol_filter", "");
            int limit = Math.max(1, Math.min(300, args.optInt("limit", 100)));
            return new JSONObject(NativeCore.queryGuestLibrarySymbols(library, symFilter, limit));
        }
        return new JSONObject(NativeCore.listGuestLoadedLibraries(filter));
    }

    public static JSONObject inspectPrefs(JSONObject args) throws Exception {
        Context ctx = BActivityThread.getApplication();
        if (ctx == null) ctx = GuestScriptRuntime.getPackageContext();
        if (ctx == null) return new JSONObject().put("available", false);

        String dataDir = ctx.getApplicationInfo().dataDir;
        File prefsDir = new File(dataDir, "shared_prefs");
        JSONArray files = new JSONArray();
        if (prefsDir.isDirectory()) {
            File[] listed = prefsDir.listFiles();
            if (listed != null) {
                for (File f : listed) {
                    String n = f.getName();
                    if (n.endsWith(".xml")) {
                        files.put(n.substring(0, n.length() - 4));
                    }
                }
            }
        }

        JSONObject out = new JSONObject().put("available", true).put("prefs_files", files);
        String prefsName = args.optString("prefs_name", "").trim();
        if (!prefsName.isEmpty()) {
            SharedPreferences sp = ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE);
            Map<String, ?> all = sp.getAll();
            JSONObject entries = new JSONObject();
            for (Map.Entry<String, ?> e : all.entrySet()) {
                Object val = e.getValue();
                entries.put(e.getKey(), new JSONObject()
                        .put("type", val == null ? "null" : val.getClass().getSimpleName())
                        .put("value", val == null ? JSONObject.NULL : val));
            }
            out.put("prefs_name", prefsName).put("entries", entries);
        }
        return out;
    }

    public static JSONObject inspectInstances(JSONObject args) throws Exception {
        String className = args.optString("class_name", "").trim();
        if (className.isEmpty()) throw new IllegalArgumentException("class_name required");
        ClassLoader loader = GuestScriptRuntime.getGuestClassLoader();
        if (loader == null && BActivityThread.getApplication() != null) {
            loader = BActivityThread.getApplication().getClassLoader();
        }
        if (loader == null) return new JSONObject().put("available", false);

        Class<?> cls = loader.loadClass(className);
        boolean includeSubclasses = args.optBoolean("include_subclasses", true);
        int maxInstances = Math.max(1, Math.min(50, args.optInt("max_instances", 20)));

        Class<?> vmDebug = Class.forName("dalvik.system.VMDebug");
        Method getInstances = vmDebug.getMethod("getInstancesOfClasses", Class[].class, boolean.class);
        Object[][] found = (Object[][]) getInstances.invoke(null, new Class<?>[]{cls}, includeSubclasses);
        Object[] objs = (found != null && found.length > 0 && found[0] != null) ? found[0] : new Object[0];

        String setField = args.optString("set_field", "").trim();
        Object setValue = args.opt("set_value");
        String invokeMethod = args.optString("invoke_method", "").trim();
        int targetIndex = args.optInt("instance_index", -1);

        JSONArray instances = new JSONArray();
        int limit = Math.min(objs.length, maxInstances);
        for (int i = 0; i < limit; i++) {
            Object obj = objs[i];
            if (obj == null) continue;
            if ((targetIndex < 0 || targetIndex == i) && !setField.isEmpty()) {
                setInstanceField(obj, setField, setValue);
            }
            JSONObject entry = new JSONObject()
                    .put("index", i)
                    .put("identity_hash", Integer.toHexString(System.identityHashCode(obj)))
                    .put("class_name", obj.getClass().getName())
                    .put("fields", serializeObjectFields(obj));
            if ((targetIndex < 0 || targetIndex == i) && !invokeMethod.isEmpty()) {
                try {
                    Method m = findZeroArgMethod(obj.getClass(), invokeMethod);
                    if (m != null) {
                        m.setAccessible(true);
                        Object res = m.invoke(obj);
                        entry.put("invoke_result", res == null ? JSONObject.NULL : String.valueOf(res));
                    }
                } catch (Throwable t) {
                    entry.put("invoke_error", String.valueOf(t.getMessage()));
                }
            }
            instances.put(entry);
        }
        return new JSONObject()
                .put("class_name", className)
                .put("total_found", objs.length)
                .put("instances", instances);
    }

    public static JSONObject invokeMethod(JSONObject args) throws Exception {
        String className = args.optString("class_name", "").trim();
        if (className.isEmpty()) throw new IllegalArgumentException("class_name required");
        ClassLoader loader = GuestScriptRuntime.getGuestClassLoader();
        if (loader == null && BActivityThread.getApplication() != null) {
            loader = BActivityThread.getApplication().getClassLoader();
        }
        if (loader == null) return new JSONObject().put("available", false);

        Class<?> cls = loader.loadClass(className);
        String fieldName = args.optString("field_name", "").trim();
        if (!fieldName.isEmpty()) {
            Field f = findField(cls, fieldName);
            if (f == null) throw new IllegalArgumentException("Field not found: " + fieldName);
            f.setAccessible(true);
            if (args.has("set_value")) {
                f.set(null, coerceArg(f.getType(), args.opt("set_value")));
            }
            Object cur = f.get(null);
            return new JSONObject()
                    .put("class_name", className)
                    .put("field_name", fieldName)
                    .put("value", cur == null ? JSONObject.NULL : String.valueOf(cur));
        }

        String methodName = args.optString("method_name", "").trim();
        if (methodName.isEmpty()) throw new IllegalArgumentException("method_name or field_name required");
        JSONArray argArr = args.optJSONArray("args");
        int argCount = argArr == null ? 0 : argArr.length();
        Method target = null;
        for (Method m : cls.getDeclaredMethods()) {
            if (m.getName().equals(methodName) && m.getParameterTypes().length == argCount) {
                target = m;
                break;
            }
        }
        if (target == null) {
            for (Method m : cls.getMethods()) {
                if (m.getName().equals(methodName) && m.getParameterTypes().length == argCount) {
                    target = m;
                    break;
                }
            }
        }
        if (target == null) throw new IllegalArgumentException("Method not found: " + methodName);
        target.setAccessible(true);
        Class<?>[] pTypes = target.getParameterTypes();
        Object[] callArgs = new Object[argCount];
        for (int i = 0; i < argCount; i++) {
            callArgs[i] = coerceArg(pTypes[i], argArr.opt(i));
        }
        Object ret = target.invoke(null, callArgs);
        return new JSONObject()
                .put("class_name", className)
                .put("method_name", methodName)
                .put("return_value", ret == null ? JSONObject.NULL : String.valueOf(ret));
    }

    public static JSONObject inspectDatabases(JSONObject args) throws Exception {
        Context ctx = BActivityThread.getApplication();
        if (ctx == null) ctx = GuestScriptRuntime.getPackageContext();
        if (ctx == null) return new JSONObject().put("available", false);

        File dbDir = new File(ctx.getApplicationInfo().dataDir, "databases");
        JSONArray dbFiles = new JSONArray();
        if (dbDir.isDirectory()) {
            File[] listed = dbDir.listFiles();
            if (listed != null) {
                for (File f : listed) {
                    String n = f.getName();
                    if (!n.endsWith("-journal") && !n.endsWith("-wal") && !n.endsWith("-shm")) {
                        dbFiles.put(n);
                    }
                }
            }
        }
        JSONObject out = new JSONObject().put("available", true).put("databases", dbFiles);
        String dbName = args.optString("db_name", "").trim();
        if (dbName.isEmpty()) return out;
        if (dbName.contains("..") || dbName.contains("/") || dbName.contains("\\")) {
            throw new IllegalArgumentException("Invalid db_name");
        }
        File targetDb = new File(dbDir, dbName);
        if (!targetDb.isFile()) throw new IllegalArgumentException("Database not found: " + dbName);

        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(targetDb.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY)) {
            JSONArray tables = new JSONArray();
            try (Cursor tc = db.rawQuery("SELECT name, sql FROM sqlite_master WHERE type='table'", null)) {
                while (tc.moveToNext()) {
                    tables.put(new JSONObject().put("name", tc.getString(0)).put("sql", tc.getString(1)));
                }
            }
            out.put("db_name", dbName).put("tables", tables);

            String sql = args.optString("sql", "").trim();
            if (!sql.isEmpty()) {
                String upper = sql.toUpperCase(Locale.US);
                if (!upper.startsWith("SELECT ") && !upper.startsWith("PRAGMA ")) {
                    throw new IllegalArgumentException("Only SELECT and PRAGMA queries are allowed");
                }
                int maxRows = Math.max(1, Math.min(200, args.optInt("limit", 50)));
                JSONArray rows = new JSONArray();
                try (Cursor c = db.rawQuery(sql, null)) {
                    String[] cols = c.getColumnNames();
                    while (c.moveToNext() && rows.length() < maxRows) {
                        JSONObject row = new JSONObject();
                        for (int i = 0; i < cols.length; i++) {
                            int type = c.getType(i);
                            if (type == Cursor.FIELD_TYPE_NULL) row.put(cols[i], JSONObject.NULL);
                            else if (type == Cursor.FIELD_TYPE_INTEGER) row.put(cols[i], c.getLong(i));
                            else if (type == Cursor.FIELD_TYPE_FLOAT) row.put(cols[i], c.getDouble(i));
                            else if (type == Cursor.FIELD_TYPE_BLOB) row.put(cols[i], "<blob:" + c.getBlob(i).length + "B>");
                            else row.put(cols[i], c.getString(i));
                        }
                        rows.put(row);
                    }
                }
                out.put("rows", rows);
            }
        }
        return out;
    }

    public static JSONObject memoryMaps(JSONObject args) throws Exception {
        return new JSONObject(NativeCore.getGuestMemoryMaps(args.optString("filter", "")));
    }

    public static JSONObject memoryScan(JSONObject args) throws Exception {
        String filter = args.optString("filter", "");
        String query = args.optString("query", "");
        String mode = args.optString("mode", "aob");
        int limit = Math.max(1, Math.min(250, args.optInt("limit", 100)));
        StringBuilder prevCsv = new StringBuilder();
        JSONArray prevArr = args.optJSONArray("previous_addresses");
        if (prevArr != null) {
            for (int i = 0; i < prevArr.length(); i++) {
                if (i > 0) prevCsv.append(',');
                prevCsv.append(prevArr.optString(i));
            }
        }
        return new JSONObject(NativeCore.scanGuestMemory(filter, query, mode, prevCsv.toString(), limit));
    }

    public static JSONObject memoryRead(JSONObject args) throws Exception {
        long addr = parseAddress(args.optString("address", ""));
        int size = Math.max(1, Math.min(4096, args.optInt("size", 64)));
        return new JSONObject(NativeCore.readGuestMemory(addr, size));
    }

    public static JSONObject memoryWrite(JSONObject args) throws Exception {
        long addr = parseAddress(args.optString("address", ""));
        String hex = args.optString("hex", "").trim();
        boolean codePatch = args.optBoolean("code_patch", false);
        boolean ok = NativeCore.writeGuestMemory(addr, hex, codePatch);
        return new JSONObject().put("written", ok).put("address", "0x" + Long.toHexString(addr));
    }

    public static JSONObject memoryPointerChain(JSONObject args) throws Exception {
        String lib = args.optString("library", "").trim();
        StringBuilder offsetsCsv = new StringBuilder();
        JSONArray arr = args.optJSONArray("offsets");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                if (i > 0) offsetsCsv.append(',');
                offsetsCsv.append(arr.optString(i));
            }
        }
        int size = Math.max(0, Math.min(4096, args.optInt("size", 8)));
        return new JSONObject(NativeCore.resolveGuestPointerChain(lib, offsetsCsv.toString(), size));
    }

    public static JSONObject memoryFreeze(JSONObject args) throws Exception {
        String action = args.optString("action", "set").trim();
        String id = args.optString("id", "adhoc-freeze").trim();
        if ("list".equals(action)) {
            return new JSONObject(NativeCore.listGuestMemoryFreezes());
        }
        if ("clear".equals(action)) {
            NativeCore.clearGuestMemoryFreezes();
            return new JSONObject().put("cleared", true).put("count", 0);
        }
        if ("remove".equals(action) || "unfreeze".equals(action)) {
            boolean removed = NativeCore.removeGuestMemoryFreeze(id);
            return new JSONObject().put("removed", removed).put("id", id);
        }
        String lib = args.optString("library", "").trim();
        String addrStr = args.optString("address", "").trim();
        long addr = addrStr.isEmpty() ? 0L : parseAddress(addrStr);
        StringBuilder offsetsCsv = new StringBuilder();
        JSONArray arr = args.optJSONArray("offsets");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                if (i > 0) offsetsCsv.append(',');
                offsetsCsv.append(arr.optString(i));
            }
        }
        String vtype = args.optString("value_type", "i32").trim();
        String value = args.has("value") && !args.isNull("value") ? String.valueOf(args.get("value")) : "";
        boolean ok = NativeCore.setGuestMemoryFreeze(id, lib, addr, offsetsCsv.toString(), vtype, value);
        return new JSONObject()
                .put("frozen", ok)
                .put("id", id)
                .put("status", new JSONObject(NativeCore.listGuestMemoryFreezes()));
    }

    public static JSONObject nativePatch(JSONObject args) throws Exception {
        String id = args.optString("id", "adhoc-patch").trim();
        if (args.optBoolean("revert", false)) {
            return new JSONObject().put("reverted", NativeCore.revertGuestCodePatch(id)).put("id", id);
        }
        String library = args.optString("library", "*").trim();
        long offset = parseAddressOrLong(args.opt("offset"));
        String hex = args.optString("hex", "").trim();
        boolean ok = NativeCore.patchGuestCode(id, library, offset, hex);
        return new JSONObject().put("patched", ok).put("id", id);
    }

    private static long parseAddress(String s) {
        String t = s == null ? "" : s.trim();
        if (t.isEmpty()) throw new IllegalArgumentException("address required");
        if (t.startsWith("0x") || t.startsWith("0X")) return Long.parseUnsignedLong(t.substring(2), 16);
        return Long.parseUnsignedLong(t, 16);
    }

    private static long parseAddressOrLong(Object v) {
        if (v instanceof Number) return ((Number) v).longValue();
        String t = v == null ? "" : String.valueOf(v).trim();
        if (t.startsWith("0x") || t.startsWith("0X")) return Long.parseLong(t.substring(2), 16);
        return Long.parseLong(t);
    }

    private static JSONObject serializeObjectFields(Object obj) {
        JSONObject fields = new JSONObject();
        Class<?> cur = obj.getClass();
        int count = 0;
        while (cur != null && cur != Object.class && count < 64) {
            for (Field f : cur.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                if (count++ >= 64) break;
                try {
                    f.setAccessible(true);
                    Object v = f.get(obj);
                    if (v == null) fields.put(f.getName(), JSONObject.NULL);
                    else if (v instanceof Boolean || v instanceof Number || v instanceof String) fields.put(f.getName(), v);
                    else fields.put(f.getName(), String.valueOf(v));
                } catch (Throwable ignored) {}
            }
            cur = cur.getSuperclass();
        }
        return fields;
    }

    private static Field findField(Class<?> cls, String name) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                return cur.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private static Method findZeroArgMethod(Class<?> cls, String name) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                return cur.getDeclaredMethod(name);
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private static void setInstanceField(Object obj, String fieldName, Object val) throws Exception {
        Field f = findField(obj.getClass(), fieldName);
        if (f == null) throw new IllegalArgumentException("Field not found: " + fieldName);
        f.setAccessible(true);
        f.set(obj, coerceArg(f.getType(), val));
    }

    private static Object coerceArg(Class<?> type, Object val) {
        if (val == null || val == JSONObject.NULL) return null;
        if (type == boolean.class || type == Boolean.class) {
            return val instanceof Boolean ? val : Boolean.parseBoolean(String.valueOf(val));
        }
        if (type == int.class || type == Integer.class) {
            return val instanceof Number ? ((Number) val).intValue() : Integer.parseInt(String.valueOf(val).trim());
        }
        if (type == long.class || type == Long.class) {
            return val instanceof Number ? ((Number) val).longValue() : Long.parseLong(String.valueOf(val).trim());
        }
        if (type == float.class || type == Float.class) {
            return val instanceof Number ? ((Number) val).floatValue() : Float.parseFloat(String.valueOf(val).trim());
        }
        if (type == double.class || type == Double.class) {
            return val instanceof Number ? ((Number) val).doubleValue() : Double.parseDouble(String.valueOf(val).trim());
        }
        if (type == String.class) return String.valueOf(val);
        return val;
    }
}
