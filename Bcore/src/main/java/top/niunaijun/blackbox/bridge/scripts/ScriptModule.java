package top.niunaijun.blackbox.bridge.scripts;

/**
 * Entry point interface implemented by compiled {@code .dex} script modules.
 */
public interface ScriptModule {
    void install(ScriptContext context) throws Throwable;
}
