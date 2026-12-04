#ifndef BLACKBOX_RAW_SYSCALL_H
#define BLACKBOX_RAW_SYSCALL_H

#include <stdint.h>
#include <sys/syscall.h>
#include <unistd.h>

namespace RawSyscall {

inline long syscall6(long number, long a0 = 0, long a1 = 0, long a2 = 0,
                     long a3 = 0, long a4 = 0, long a5 = 0) {
#if defined(__aarch64__)
    register long x8 __asm__("x8") = number;
    register long x0 __asm__("x0") = a0;
    register long x1 __asm__("x1") = a1;
    register long x2 __asm__("x2") = a2;
    register long x3 __asm__("x3") = a3;
    register long x4 __asm__("x4") = a4;
    register long x5 __asm__("x5") = a5;
    __asm__ __volatile__(
        "svc #0\n"
        : "+r"(x0)
        : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5)
        : "memory", "cc");
    return x0;
#elif defined(__arm__) && !defined(__thumb__)
    register long r7 __asm__("r7") = number;
    register long r0 __asm__("r0") = a0;
    register long r1 __asm__("r1") = a1;
    register long r2 __asm__("r2") = a2;
    register long r3 __asm__("r3") = a3;
    register long r4 __asm__("r4") = a4;
    register long r5 __asm__("r5") = a5;
    __asm__ __volatile__(
        "svc #0\n"
        : "+r"(r0)
        : "r"(r7), "r"(r1), "r"(r2), "r"(r3), "r"(r4), "r"(r5)
        : "memory", "cc");
    return r0;
#else
    long ret = ::syscall(number, a0, a1, a2, a3, a4, a5);
    return ret < 0 ? -errno : ret;
#endif
}

} // namespace RawSyscall

#endif
