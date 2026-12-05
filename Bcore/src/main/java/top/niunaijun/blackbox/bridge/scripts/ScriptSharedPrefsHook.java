package top.niunaijun.blackbox.bridge.scripts;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import androidx.annotation.Nullable;

import org.json.JSONObject;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Intercepts {@link SharedPreferences} reads in guest processes so scripts can override
 * feature flags, toggles, and local preferences in memory (or optionally persist them)
 * without altering the APK.
 */
public final class ScriptSharedPrefsHook {
    private static final CopyOnWriteArrayList<Rule> RULES = new CopyOnWriteArrayList<>();
    private static final CopyOnWriteArrayList<Rule> DYNAMIC_RULES = new CopyOnWriteArrayList<>();
    private static final WeakHashMap<SharedPreferences, WrappedPrefs> WRAPPED_CACHE = new WeakHashMap<>();
    private static volatile Field mBaseField;
    private static volatile boolean baseFieldChecked;

    static final class Rule {
        final String scriptId;
        final String ruleKey;
        final String prefsName;
        final String key;
        final String keyPrefix;
        final String valueType;
        final Object value;
        final boolean persist;

        Rule(String scriptId, String ruleKey, JSONObject cfg) {
            this.scriptId = scriptId;
            this.ruleKey = ruleKey;
            this.prefsName = cfg.optString("prefs_name", "*");
            this.key = cfg.optString("key", "");
            this.keyPrefix = cfg.optString("key_prefix", "");
            this.valueType = cfg.optString("value_type", "boolean");
            this.value = cfg.opt("value");
            this.persist = cfg.optBoolean("persist", false);
        }

        boolean matches(String targetPrefsName, String targetKey) {
            if (targetKey == null) return false;
            if (!"*".equals(prefsName)) {
                if (targetPrefsName == null) return false;
                if (prefsName.endsWith("*")) {
                    String p = prefsName.substring(0, prefsName.length() - 1);
                    if (!targetPrefsName.startsWith(p)) return false;
                } else if (!prefsName.equals(targetPrefsName)) {
                    return false;
                }
            }
            if (!key.isEmpty() && !key.equals(targetKey)) return false;
            if (!keyPrefix.isEmpty() && !targetKey.startsWith(keyPrefix)) return false;
            return !key.isEmpty() || !keyPrefix.isEmpty();
        }
    }

    private ScriptSharedPrefsHook() {}

    static void replaceRules(CopyOnWriteArrayList<Rule> newRules) {
        RULES.clear();
        if (newRules != null) RULES.addAll(newRules);
    }

    static void addDynamicRule(String scriptId, JSONObject cfg) {
        if (cfg != null) {
            DYNAMIC_RULES.add(new Rule(scriptId, scriptId + ":dyn", cfg));
        }
    }

    static void clearDynamicRules() {
        DYNAMIC_RULES.clear();
    }

    static boolean hasRules() {
        return !RULES.isEmpty() || !DYNAMIC_RULES.isEmpty();
    }

    static Rule findMatch(String prefsName, String key) {
        for (Rule r : RULES) {
            if (r.matches(prefsName, key)) return r;
        }
        for (Rule r : DYNAMIC_RULES) {
            if (r.matches(prefsName, key)) return r;
        }
        return null;
    }

    public static void wrapContext(Context context) {
        if (!(context instanceof ContextWrapper)) return;
        try {
            ContextWrapper wrapper = (ContextWrapper) context;
            Context base = wrapper.getBaseContext();
            if (base == null || base instanceof ScriptContextWrapper) return;
            Field f = getBaseField();
            if (f == null) return;
            f.set(wrapper, new ScriptContextWrapper(base));
        } catch (Throwable ignored) {
        }
    }

    private static Field getBaseField() {
        if (!baseFieldChecked) {
            synchronized (ScriptSharedPrefsHook.class) {
                if (!baseFieldChecked) {
                    try {
                        Field f = ContextWrapper.class.getDeclaredField("mBase");
                        f.setAccessible(true);
                        mBaseField = f;
                    } catch (Throwable ignored) {
                    }
                    baseFieldChecked = true;
                }
            }
        }
        return mBaseField;
    }

    public static SharedPreferences wrap(String name, SharedPreferences delegate) {
        if (delegate == null || delegate instanceof WrappedPrefs) return delegate;
        synchronized (WRAPPED_CACHE) {
            WrappedPrefs existing = WRAPPED_CACHE.get(delegate);
            if (existing != null) return existing;
            WrappedPrefs wrapped = new WrappedPrefs(name, delegate);
            WRAPPED_CACHE.put(delegate, wrapped);
            return wrapped;
        }
    }

    private static final class ScriptContextWrapper extends ContextWrapper {
        ScriptContextWrapper(Context base) {
            super(base);
        }

        @Override
        public SharedPreferences getSharedPreferences(String name, int mode) {
            return wrap(name, super.getSharedPreferences(name, mode));
        }
    }

    private static final class WrappedPrefs implements SharedPreferences {
        private final String name;
        private final SharedPreferences delegate;

        WrappedPrefs(String name, SharedPreferences delegate) {
            this.name = name == null ? "" : name;
            this.delegate = delegate;
        }

        private Rule match(String key) {
            Rule r = findMatch(name, key);
            if (r != null) {
                GuestScriptRuntime.recordHit(r.scriptId);
                if (r.persist) {
                    applyPersistently(r, key);
                }
            }
            return r;
        }

        private void applyPersistently(Rule r, String key) {
            try {
                Editor ed = delegate.edit();
                switch (r.valueType) {
                    case "remove": ed.remove(key); break;
                    case "boolean": ed.putBoolean(key, asBool(r.value, false)); break;
                    case "int": ed.putInt(key, asInt(r.value, 0)); break;
                    case "long": ed.putLong(key, asLong(r.value, 0L)); break;
                    case "float": ed.putFloat(key, asFloat(r.value, 0f)); break;
                    case "string": ed.putString(key, r.value == null ? "" : String.valueOf(r.value)); break;
                }
                ed.apply();
            } catch (Throwable ignored) {
            }
        }

        @Override
        public Map<String, ?> getAll() {
            Map<String, Object> out = new HashMap<>(delegate.getAll());
            for (Rule r : RULES) {
                applyRuleToMap(r, out);
            }
            for (Rule r : DYNAMIC_RULES) {
                applyRuleToMap(r, out);
            }
            return out;
        }

        private void applyRuleToMap(Rule r, Map<String, Object> out) {
            if (!r.key.isEmpty() && r.matches(name, r.key)) {
                if ("remove".equals(r.valueType)) {
                    out.remove(r.key);
                } else {
                    out.put(r.key, typedValue(r));
                }
            } else if (!r.keyPrefix.isEmpty()) {
                Set<String> keys = new HashSet<>(out.keySet());
                for (String k : keys) {
                    if (r.matches(name, k)) {
                        if ("remove".equals(r.valueType)) {
                            out.remove(k);
                        } else {
                            out.put(k, typedValue(r));
                        }
                    }
                }
            }
        }

        @Nullable
        @Override
        public String getString(String key, @Nullable String defValue) {
            Rule r = match(key);
            if (r != null) {
                if ("remove".equals(r.valueType)) return defValue;
                if ("string".equals(r.valueType)) {
                    return r.value == null ? defValue : String.valueOf(r.value);
                }
            }
            return delegate.getString(key, defValue);
        }

        @Nullable
        @Override
        public Set<String> getStringSet(String key, @Nullable Set<String> defValues) {
            Rule r = match(key);
            if (r != null && "remove".equals(r.valueType)) return defValues;
            return delegate.getStringSet(key, defValues);
        }

        @Override
        public int getInt(String key, int defValue) {
            Rule r = match(key);
            if (r != null) {
                if ("remove".equals(r.valueType)) return defValue;
                if ("int".equals(r.valueType)) return asInt(r.value, defValue);
            }
            return delegate.getInt(key, defValue);
        }

        @Override
        public long getLong(String key, long defValue) {
            Rule r = match(key);
            if (r != null) {
                if ("remove".equals(r.valueType)) return defValue;
                if ("long".equals(r.valueType) || "int".equals(r.valueType)) return asLong(r.value, defValue);
            }
            return delegate.getLong(key, defValue);
        }

        @Override
        public float getFloat(String key, float defValue) {
            Rule r = match(key);
            if (r != null) {
                if ("remove".equals(r.valueType)) return defValue;
                if ("float".equals(r.valueType) || "int".equals(r.valueType)) return asFloat(r.value, defValue);
            }
            return delegate.getFloat(key, defValue);
        }

        @Override
        public boolean getBoolean(String key, boolean defValue) {
            Rule r = match(key);
            if (r != null) {
                if ("remove".equals(r.valueType)) return defValue;
                if ("boolean".equals(r.valueType)) return asBool(r.value, defValue);
            }
            return delegate.getBoolean(key, defValue);
        }

        @Override
        public boolean contains(String key) {
            Rule r = match(key);
            if (r != null) {
                return !"remove".equals(r.valueType);
            }
            return delegate.contains(key);
        }

        @Override
        public Editor edit() {
            return delegate.edit();
        }

        @Override
        public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
            delegate.registerOnSharedPreferenceChangeListener(listener);
        }

        @Override
        public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
            delegate.unregisterOnSharedPreferenceChangeListener(listener);
        }

        private static Object typedValue(Rule r) {
            switch (r.valueType) {
                case "boolean": return asBool(r.value, false);
                case "int": return asInt(r.value, 0);
                case "long": return asLong(r.value, 0L);
                case "float": return asFloat(r.value, 0f);
                default: return r.value == null ? "" : String.valueOf(r.value);
            }
        }

        private static boolean asBool(Object v, boolean def) {
            if (v instanceof Boolean) return (Boolean) v;
            if (v instanceof Number) return ((Number) v).intValue() != 0;
            if (v != null) return Boolean.parseBoolean(String.valueOf(v));
            return def;
        }

        private static int asInt(Object v, int def) {
            if (v instanceof Number) return ((Number) v).intValue();
            try {
                return v == null ? def : Integer.parseInt(String.valueOf(v).trim());
            } catch (Exception e) {
                return def;
            }
        }

        private static long asLong(Object v, long def) {
            if (v instanceof Number) return ((Number) v).longValue();
            try {
                return v == null ? def : Long.parseLong(String.valueOf(v).trim());
            } catch (Exception e) {
                return def;
            }
        }

        private static float asFloat(Object v, float def) {
            if (v instanceof Number) return ((Number) v).floatValue();
            try {
                return v == null ? def : Float.parseFloat(String.valueOf(v).trim());
            } catch (Exception e) {
                return def;
            }
        }
    }
}
