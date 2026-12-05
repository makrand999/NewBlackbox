package top.niunaijun.blackbox.fake.service.libcore;

import android.os.Process;
import android.system.ErrnoException;
import android.system.OsConstants;

import java.lang.reflect.Method;

import black.libcore.io.BRLibcore;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.core.IOCore;
import top.niunaijun.blackbox.core.NativeCore;
import top.niunaijun.blackbox.fake.hook.ClassInvocationStub;
import top.niunaijun.blackbox.fake.hook.MethodHook;
import top.niunaijun.blackbox.fake.hook.ProxyMethod;
import top.niunaijun.blackbox.utils.Reflector;


public class OsStub extends ClassInvocationStub {
    public static final String TAG = "OsStub";
    private Object mBase;

    public OsStub() {
        mBase = BRLibcore.get().os();
    }

    @Override
    protected Object getWho() {
        return mBase;
    }

    @Override
    protected void inject(Object baseInvocation, Object proxyInvocation) {
        BRLibcore.get()._set_os(proxyInvocation);
    }

    @Override
    protected void onBindMethod() {
    }

    @Override
    public boolean isBadEnv() {
        return BRLibcore.get().os() != getProxyInvocation();
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (args != null) {
            boolean ioReady = IOCore.get().isRedirectEnabled();
            for (int i = 0; i < args.length; i++) {
                if (args[i] == null)
                    continue;
                if (args[i] instanceof String && ((String) args[i]).startsWith("/")) {
                    String orig = (String) args[i];
                    if (NativeCore.isSfiAuditEnabled() && containsHostMarker(orig)) {
                        NativeCore.recordJavaAuditEvent(
                                "CRITICAL_HOST_LEAK", "JAVA", orig, "LEAK_DETECTED", buildJavaStackSummary());
                    }
                    if (ioReady && NativeCore.isPathBlockedForGuest(orig)) {
                        if (NativeCore.isSfiAuditEnabled()) {
                            NativeCore.recordJavaAuditEvent("HOST_PATH_PROBE", "JAVA", orig, "BLOCKED", method.getName());
                        }
                        throw new ErrnoException(method.getName(), OsConstants.ENOENT);
                    }
                    String redirected = IOCore.get().redirectPath(orig);
                    if (NativeCore.isSfiAuditEnabled() && orig.startsWith("/proc/") && !orig.equals(redirected)) {
                        NativeCore.recordJavaAuditEvent("PROC_MAPS", "JAVA", orig, "SPOOFED", method.getName());
                    }
                    args[i] = redirected;
                }
            }
        }
        return super.invoke(proxy, method, args);
    }

    @ProxyMethod("getuid")
    public static class getuid extends MethodHook {

        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            int callUid = (int) method.invoke(who, args);
            return getFakeUid(callUid);
        }
    }

    @ProxyMethod("stat")
    public static class stat extends MethodHook {

        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            Object invoke = null;
            try {
                invoke = method.invoke(who, args);
            } catch (Throwable e) {
                throw e.getCause();
            }
            Reflector.with(invoke).field("st_uid").set(getFakeUid(-1));
            return invoke;
        }
    }

    @ProxyMethod("readlink")
    public static class readlink extends MethodHook {

        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            String linkPath = (args != null && args.length > 0 && args[0] instanceof String)
                    ? (String) args[0] : null;
            Object result;
            try {
                result = method.invoke(who, args);
            } catch (Throwable e) {
                throw e.getCause() != null ? e.getCause() : e;
            }
            if (result instanceof String) {
                String filtered = NativeCore.filterReadlinkTarget(linkPath, (String) result);
                if (filtered == null) {
                    if (NativeCore.isSfiAuditEnabled()) {
                        NativeCore.recordJavaAuditEvent("PROC_INFO", "JAVA", linkPath, "BLOCKED", "readlink");
                    }
                    throw new ErrnoException("readlink", OsConstants.ENOENT);
                }
                if (NativeCore.isSfiAuditEnabled() && !filtered.equals(result)) {
                    NativeCore.recordJavaAuditEvent("PROC_INFO", "JAVA", linkPath, "SPOOFED", "readlink");
                }
                return filtered;
            }
            return result;
        }
    }

    private static int getFakeUid(int callUid) {
        if (callUid > 0 && callUid <= Process.FIRST_APPLICATION_UID)
            return callUid;

        if (BActivityThread.isThreadInit() && BActivityThread.currentActivityThread().isInit()) {
            return BActivityThread.getBAppId();
        } else {
            return BlackBoxCore.getHostUid();
        }
    }

    private static boolean containsHostMarker(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        String hostPkg = BlackBoxCore.getHostPkg();
        return path.contains("/blackbox/")
                || path.contains("libblackbox.so")
                || (hostPkg != null && !hostPkg.isEmpty() && path.contains(hostPkg));
    }

    private static String buildJavaStackSummary() {
        StackTraceElement[] trace = Thread.currentThread().getStackTrace();
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (StackTraceElement el : trace) {
            String cls = el.getClassName();
            if (cls == null
                    || cls.startsWith("dalvik.system.")
                    || cls.startsWith("java.lang.Thread")
                    || cls.startsWith("java.lang.reflect.")
                    || cls.contains("OsStub")
                    || cls.contains("ClassInvocationStub")
                    || cls.contains("NativeCore")
                    || cls.startsWith("com.sun.proxy.")
                    || cls.startsWith("$Proxy")) {
                continue;
            }
            if (count > 0) sb.append(" <- ");
            int dot = cls.lastIndexOf('.');
            sb.append(dot >= 0 ? cls.substring(dot + 1) : cls)
                    .append('.')
                    .append(el.getMethodName())
                    .append(':')
                    .append(el.getLineNumber());
            if (++count >= 4) break;
        }
        return sb.toString();
    }
}
