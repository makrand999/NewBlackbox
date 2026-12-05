#ifndef BLACKBOX_FAULT_TRIPWIRE_H
#define BLACKBOX_FAULT_TRIPWIRE_H

#include <signal.h>
#include <stddef.h>
#include <stdint.h>

class FaultTripwire {
public:
    using SigactionFn = int (*)(int, const struct sigaction *, struct sigaction *);
    using Sigaction64Fn = int (*)(int, const struct sigaction64 *, struct sigaction64 *);

    static bool init(SigactionFn origSigaction, Sigaction64Fn origSigaction64);
    static bool isActive();

    static bool overlapsTripwire(uintptr_t addr, size_t len);
    static uintptr_t getPrimaryTripwireAddr();

    static int handleGuestSigaction(
            const struct sigaction *act,
            struct sigaction *oldact,
            uintptr_t callerPc,
            bool viaSyscall = false);

    static int handleGuestSigaction64(
            const struct sigaction64 *act,
            struct sigaction64 *oldact,
            uintptr_t callerPc);

    static long handleGuestRtSigaction(
            uintptr_t actPtr,
            uintptr_t oldActPtr,
            size_t sigsetSz,
            uintptr_t callerPc,
            bool fromSeccomp);
};

#endif
