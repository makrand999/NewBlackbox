#ifndef BLACKBOX_SECCOMPHOOK_H
#define BLACKBOX_SECCOMPHOOK_H

class SeccompHook {
public:
    static void registerPltHooks();
    static bool init();
};

#endif
