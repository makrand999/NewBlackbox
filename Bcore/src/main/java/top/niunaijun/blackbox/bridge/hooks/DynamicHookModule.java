package top.niunaijun.blackbox.bridge.hooks;

/**
 * Entry-point interface for agent-pushed dynamic {@code .dex} hook modules.
 *
 * <p>Modules are loaded inside the guest process via {@code InMemoryDexClassLoader}
 * immediately before {@code Application.onCreate()} runs, so hooks installed here take
 * effect before the target app initializes.</p>
 */
public interface DynamicHookModule {
    void install(DynamicHookContext context) throws Throwable;
}
