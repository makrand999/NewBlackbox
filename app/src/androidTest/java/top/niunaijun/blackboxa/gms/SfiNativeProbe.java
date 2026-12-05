package top.niunaijun.blackboxa.gms;

public class SfiNativeProbe {
    static {
        System.loadLibrary("sfiprobe");
    }

    public static native int probeProcMapsPlt();

    public static native int probeProcMem();

    public static native int probeSyscallOpenatMaps();

    public static native int probeDlsymOpenat();

    public static native int probeMemorySyscalls(long addr);

    public static native boolean probeLinkerEnum();

    public static native boolean probeRawReadTripwire(long tripwireAddr);

    public static native int probeCriticalHostLeak(String path);

    public static native String probeSystemProperty(String key);

    public static native int probeGetppid();

    public static native String probeSelinuxAttr();

    public static native int probeGetxattr(String path, String attrName);

    public static native long probeStatfs(String path);

    public static native boolean probeDladdrClean();
}
