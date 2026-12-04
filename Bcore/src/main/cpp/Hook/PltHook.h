#ifndef BLACKBOX_PLTHOOK_H
#define BLACKBOX_PLTHOOK_H

#include <stddef.h>

struct dl_phdr_info;

class PltHook {
public:
    static bool registerHook(const char *libName, const char *symbol, void *replacement, void **origOut);
    static void setRawDlIteratePhdr(int (*fn)(int (*)(struct dl_phdr_info *, size_t, void *), void *));
    static void applyAll();
};

#endif
