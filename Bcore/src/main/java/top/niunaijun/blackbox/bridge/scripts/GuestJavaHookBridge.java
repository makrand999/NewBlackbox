package top.niunaijun.blackbox.bridge.scripts;

import androidx.annotation.Keep;

import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import top.niunaijun.blackbox.core.NativeCore;
import top.niunaijun.blackbox.utils.Slog;

/**
 * In-process Java/Kotlin ART method hook manager backed by native ArtJavaHook slots.
 */
@Keep
public final class GuestJavaHookBridge {
    private static final String TAG = "GuestJavaHookBridge";

    public static final class MethodHookParam {
        public final Member member;
        public final Object thisObject;
        public Object[] args;
        public Object result;
        public Throwable throwable;
        public boolean skipOriginal;

        private final HookChain chain;

        MethodHookParam(Member member, Object thisObject, Object[] args, HookChain chain) {
            this.member = member;
            this.thisObject = thisObject;
            this.args = args != null ? args : new Object[0];
            this.chain = chain;
        }

        public Object getResult() {
            return result;
        }

        public void setResult(Object value) {
            this.result = value;
            this.throwable = null;
            this.skipOriginal = true;
        }

        public Throwable getThrowable() {
            return throwable;
        }

        public void setThrowable(Throwable t) {
            this.throwable = t;
            this.result = null;
            this.skipOriginal = true;
        }

        public Object invokeOriginal() throws Throwable {
            return chain.invokeBackup(thisObject, args);
        }
    }

    public interface Callback {
        default void before(MethodHookParam param) throws Throwable {}
        default void after(MethodHookParam param) throws Throwable {}
    }

    public interface HookHandle {
        void unhook();
    }

    private static final class RegisteredCallback {
        final String scriptId;
        final Callback callback;

        RegisteredCallback(String scriptId, Callback callback) {
            this.scriptId = scriptId;
            this.callback = callback;
        }
    }

    private static final class HookChain {
        final int slot;
        final Member target;
        final AccessibleObject backupMember;
        final Class<?> returnType;
        final boolean isConstructor;
        final String shorty;
        final CopyOnWriteArrayList<RegisteredCallback> callbacks = new CopyOnWriteArrayList<>();

        HookChain(int slot, Member target, AccessibleObject backupMember, Class<?> returnType, boolean isConstructor, String shorty) {
            this.slot = slot;
            this.target = target;
            this.backupMember = backupMember;
            this.returnType = returnType;
            this.isConstructor = isConstructor;
            this.shorty = shorty;
        }

        Object invokeBackup(Object receiver, Object[] args) throws Throwable {
            Object[] safeArgs = args == null ? new Object[0] : args;
            try {
                return ((Method) backupMember).invoke(receiver, safeArgs);
            } catch (InvocationTargetException ite) {
                throw ite.getTargetException() != null ? ite.getTargetException() : ite;
            }
        }
    }

    private static final Object LOCK = new Object();
    private static final HookChain[] SLOTS = new HookChain[ArtHookStubs.MAX_SLOTS];
    private static final Map<Member, HookChain> CHAINS = new HashMap<>();
    private static final Method[] STUB_METHODS = new Method[ArtHookStubs.MAX_SLOTS];
    private static boolean sStubsLoaded;

    private static final ThreadLocal<Set<Integer>> ACTIVE_SLOTS = ThreadLocal.withInitial(HashSet::new);

    private GuestJavaHookBridge() {}

    public static HookHandle hook(String scriptId, Member target, Callback callback) {
        if (target == null || callback == null) {
            throw new IllegalArgumentException("target and callback are required");
        }
        if (!(target instanceof Method) && !(target instanceof Constructor<?>)) {
            throw new IllegalArgumentException("Unsupported member type: " + target);
        }
        if (Modifier.isAbstract(target.getModifiers())) {
            throw new IllegalArgumentException("Cannot hook abstract method: " + target);
        }

        HookChain chain;
        synchronized (LOCK) {
            chain = CHAINS.get(target);
            if (chain == null) {
                ensureStubsLoaded();
                int freeIdx = -1;
                for (int i = 0; i < SLOTS.length; i++) {
                    if (SLOTS[i] == null) {
                        freeIdx = i;
                        break;
                    }
                }
                if (freeIdx < 0) {
                    // Reclaim an unused passthrough slot whose callbacks were already removed.
                    for (int i = 0; i < SLOTS.length; i++) {
                        if (SLOTS[i] != null && SLOTS[i].callbacks.isEmpty()) {
                            NativeCore.unhookJavaMethod(SLOTS[i].slot);
                            CHAINS.remove(SLOTS[i].target);
                            SLOTS[i] = null;
                            freeIdx = i;
                            break;
                        }
                    }
                }
                if (freeIdx < 0) {
                    throw new IllegalStateException("All " + ArtHookStubs.MAX_SLOTS + " ART hook slots are in use");
                }

                boolean isConstructor = target instanceof Constructor<?>;
                boolean isStatic = !isConstructor && Modifier.isStatic(target.getModifiers());
                Class<?> returnType = isConstructor ? Void.TYPE : ((Method) target).getReturnType();
                Class<?>[] paramTypes = isConstructor
                        ? ((Constructor<?>) target).getParameterTypes()
                        : ((Method) target).getParameterTypes();
                String shorty = buildShorty(returnType, paramTypes);
                String memberName = isConstructor ? "<init>" : target.getName();
                String jniSig = buildJniSignature(returnType, paramTypes);

                Object[] outBackup = new Object[1];
                int slot = NativeCore.hookJavaMethod(
                        target,
                        target.getDeclaringClass(),
                        STUB_METHODS[freeIdx],
                        isStatic,
                        isConstructor,
                        memberName,
                        jniSig,
                        shorty,
                        outBackup);
                if (slot < 0 || slot >= SLOTS.length || !(outBackup[0] instanceof AccessibleObject)) {
                    throw new IllegalStateException("Native ART hook failed for " + target);
                }

                AccessibleObject backup = (AccessibleObject) outBackup[0];
                backup.setAccessible(true);
                chain = new HookChain(slot, target, backup, returnType, isConstructor, shorty);
                SLOTS[slot] = chain;
                CHAINS.put(target, chain);
            }
        }

        final RegisteredCallback entry = new RegisteredCallback(scriptId == null ? "" : scriptId, callback);
        chain.callbacks.add(entry);
        final HookChain attachedChain = chain;
        return () -> attachedChain.callbacks.remove(entry);
    }

    public static void clearScriptHooks(String scriptId) {
        synchronized (LOCK) {
            for (HookChain chain : CHAINS.values()) {
                if (scriptId == null) {
                    chain.callbacks.clear();
                } else {
                    for (RegisteredCallback cb : chain.callbacks) {
                        if (scriptId.equals(cb.scriptId)) {
                            chain.callbacks.remove(cb);
                        }
                    }
                }
            }
        }
    }

    public static void clearAllHooks() {
        clearScriptHooks(null);
    }

    public static int activeHookCount() {
        int count = 0;
        synchronized (LOCK) {
            for (HookChain chain : CHAINS.values()) {
                count += chain.callbacks.size();
            }
        }
        return count;
    }

    public static Member resolveMember(ClassLoader classLoader, String className, String methodName, List<String> paramTypes)
            throws Exception {
        Class<?> cls = loadClass(classLoader, className);
        if (cls == null) {
            throw new ClassNotFoundException("Class not found: " + className);
        }
        boolean matchConstructor = "<init>".equals(methodName);
        Class<?>[] expectedParams = null;
        if (paramTypes != null) {
            expectedParams = new Class<?>[paramTypes.size()];
            for (int i = 0; i < paramTypes.size(); i++) {
                expectedParams[i] = resolveType(classLoader, paramTypes.get(i));
            }
        }

        if (matchConstructor) {
            if (expectedParams != null) {
                return cls.getDeclaredConstructor(expectedParams);
            }
            Constructor<?>[] ctors = cls.getDeclaredConstructors();
            if (ctors.length == 1) return ctors[0];
            if (ctors.length > 0) return ctors[0];
            throw new NoSuchMethodException(className + ".<init>");
        }

        if (expectedParams != null) {
            Class<?> cur = cls;
            while (cur != null) {
                try {
                    return cur.getDeclaredMethod(methodName, expectedParams);
                } catch (NoSuchMethodException ignored) {
                    cur = cur.getSuperclass();
                }
            }
            throw new NoSuchMethodException(className + "." + methodName);
        }

        // Fallback: first matching name on class hierarchy when paramTypes omitted.
        Class<?> cur = cls;
        while (cur != null) {
            for (Method m : cur.getDeclaredMethods()) {
                if (m.getName().equals(methodName)) {
                    return m;
                }
            }
            cur = cur.getSuperclass();
        }
        throw new NoSuchMethodException(className + "." + methodName);
    }

    @Keep
    public static Object onHookTriggered(int slot, Object thiz, Object[] args) throws Throwable {
        if (slot < 0 || slot >= SLOTS.length) return null;
        HookChain chain = SLOTS[slot];
        if (chain == null) return null;

        Set<Integer> active = ACTIVE_SLOTS.get();
        if (active != null && !active.add(slot)) {
            return chain.invokeBackup(thiz, args);
        }

        try {
            if (chain.callbacks.isEmpty()) {
                return chain.invokeBackup(thiz, args);
            }

            MethodHookParam param = new MethodHookParam(chain.target, thiz, args, chain);
            for (RegisteredCallback entry : chain.callbacks) {
                try {
                    entry.callback.before(param);
                } catch (Throwable t) {
                    Slog.e(TAG, "Hook before() error on " + chain.target + ": " + t.getMessage(), t);
                }
            }

            if (!param.skipOriginal && param.throwable == null) {
                try {
                    param.result = chain.invokeBackup(param.thisObject, param.args);
                } catch (Throwable t) {
                    param.throwable = t;
                }
            }

            for (RegisteredCallback entry : chain.callbacks) {
                try {
                    entry.callback.after(param);
                } catch (Throwable t) {
                    Slog.e(TAG, "Hook after() error on " + chain.target + ": " + t.getMessage(), t);
                }
            }

            if (param.throwable != null) {
                sneakyThrow(param.throwable);
            }
            return coerceReturn(param.result, chain.returnType);
        } finally {
            if (active != null) {
                active.remove(slot);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void sneakyThrow(Throwable t) throws T {
        throw (T) t;
    }

    private static void ensureStubsLoaded() {
        if (sStubsLoaded) return;
        for (int i = 0; i < ArtHookStubs.MAX_SLOTS; i++) {
            try {
                Method m = ArtHookStubs.class.getDeclaredMethod("stub" + i);
                m.setAccessible(true);
                STUB_METHODS[i] = m;
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException("Missing ArtHookStubs.stub" + i, e);
            }
        }
        sStubsLoaded = true;
    }

    private static String buildShorty(Class<?> returnType, Class<?>[] params) {
        StringBuilder sb = new StringBuilder(1 + params.length);
        sb.append(typeToShortyChar(returnType));
        for (Class<?> p : params) {
            sb.append(typeToShortyChar(p));
        }
        return sb.toString();
    }

    private static String buildJniSignature(Class<?> returnType, Class<?>[] params) {
        StringBuilder sb = new StringBuilder("(");
        for (Class<?> p : params) {
            appendJniType(sb, p);
        }
        sb.append(')');
        appendJniType(sb, returnType);
        return sb.toString();
    }

    private static void appendJniType(StringBuilder sb, Class<?> cls) {
        if (cls == Void.TYPE) { sb.append('V'); return; }
        if (cls == Boolean.TYPE) { sb.append('Z'); return; }
        if (cls == Byte.TYPE) { sb.append('B'); return; }
        if (cls == Character.TYPE) { sb.append('C'); return; }
        if (cls == Short.TYPE) { sb.append('S'); return; }
        if (cls == Integer.TYPE) { sb.append('I'); return; }
        if (cls == Long.TYPE) { sb.append('J'); return; }
        if (cls == Float.TYPE) { sb.append('F'); return; }
        if (cls == Double.TYPE) { sb.append('D'); return; }
        if (cls.isArray()) {
            sb.append(cls.getName().replace('.', '/'));
            return;
        }
        sb.append('L').append(cls.getName().replace('.', '/')).append(';');
    }

    private static char typeToShortyChar(Class<?> cls) {
        if (cls == Void.TYPE) return 'V';
        if (cls == Boolean.TYPE) return 'Z';
        if (cls == Byte.TYPE) return 'B';
        if (cls == Character.TYPE) return 'C';
        if (cls == Short.TYPE) return 'S';
        if (cls == Integer.TYPE) return 'I';
        if (cls == Long.TYPE) return 'J';
        if (cls == Float.TYPE) return 'F';
        if (cls == Double.TYPE) return 'D';
        return 'L';
    }

    private static Class<?> loadClass(ClassLoader cl, String name) throws ClassNotFoundException {
        if (name == null || name.isEmpty()) {
            throw new ClassNotFoundException("Empty class name");
        }
        String trimmed = name.trim();
        if (trimmed.endsWith("[]")) {
            int dims = 0;
            String base = trimmed;
            while (base.endsWith("[]")) {
                dims++;
                base = base.substring(0, base.length() - 2).trim();
            }
            String elemDesc;
            switch (base) {
                case "boolean": elemDesc = "Z"; break;
                case "byte": elemDesc = "B"; break;
                case "char": elemDesc = "C"; break;
                case "short": elemDesc = "S"; break;
                case "int": elemDesc = "I"; break;
                case "long": elemDesc = "J"; break;
                case "float": elemDesc = "F"; break;
                case "double": elemDesc = "D"; break;
                default: elemDesc = "L" + base + ";"; break;
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < dims; i++) sb.append('[');
            sb.append(elemDesc);
            trimmed = sb.toString();
        }
        if (cl != null) {
            try {
                return Class.forName(trimmed, false, cl);
            } catch (ClassNotFoundException ignored) {}
        }
        ClassLoader ctxCl = Thread.currentThread().getContextClassLoader();
        if (ctxCl != null && ctxCl != cl) {
            try {
                return Class.forName(trimmed, false, ctxCl);
            } catch (ClassNotFoundException ignored) {}
        }
        return Class.forName(trimmed, false, GuestJavaHookBridge.class.getClassLoader());
    }

    private static Class<?> resolveType(ClassLoader cl, String name) throws ClassNotFoundException {
        if (name == null) return Object.class;
        switch (name.trim()) {
            case "boolean": return Boolean.TYPE;
            case "byte": return Byte.TYPE;
            case "char": return Character.TYPE;
            case "short": return Short.TYPE;
            case "int": return Integer.TYPE;
            case "long": return Long.TYPE;
            case "float": return Float.TYPE;
            case "double": return Double.TYPE;
            case "void": return Void.TYPE;
            default:
                return loadClass(cl, name.trim());
        }
    }

    static Object coerceReturn(Object val, Class<?> targetType) {
        if (targetType == Void.TYPE) return null;
        if (val == null || val == org.json.JSONObject.NULL) return null;
        if (targetType == Boolean.TYPE || targetType == Boolean.class) {
            if (val instanceof Boolean) return val;
            if (val instanceof Number) return ((Number) val).intValue() != 0;
            return Boolean.parseBoolean(String.valueOf(val));
        }
        if (targetType == Integer.TYPE || targetType == Integer.class) {
            if (val instanceof Number) return ((Number) val).intValue();
            return Integer.parseInt(String.valueOf(val).trim());
        }
        if (targetType == Long.TYPE || targetType == Long.class) {
            if (val instanceof Number) return ((Number) val).longValue();
            return Long.parseLong(String.valueOf(val).trim());
        }
        if (targetType == Float.TYPE || targetType == Float.class) {
            if (val instanceof Number) return ((Number) val).floatValue();
            return Float.parseFloat(String.valueOf(val).trim());
        }
        if (targetType == Double.TYPE || targetType == Double.class) {
            if (val instanceof Number) return ((Number) val).doubleValue();
            return Double.parseDouble(String.valueOf(val).trim());
        }
        if (targetType == Byte.TYPE || targetType == Byte.class) {
            if (val instanceof Number) return ((Number) val).byteValue();
            return Byte.parseByte(String.valueOf(val).trim());
        }
        if (targetType == Short.TYPE || targetType == Short.class) {
            if (val instanceof Number) return ((Number) val).shortValue();
            return Short.parseShort(String.valueOf(val).trim());
        }
        if (targetType == Character.TYPE || targetType == Character.class) {
            if (val instanceof Character) return val;
            String s = String.valueOf(val);
            return s.isEmpty() ? '\0' : s.charAt(0);
        }
        if (targetType == String.class) {
            return String.valueOf(val);
        }
        return val;
    }
}
