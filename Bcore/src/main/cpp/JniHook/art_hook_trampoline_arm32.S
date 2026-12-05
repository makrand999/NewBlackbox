    .syntax unified
    .arch armv7-a
    .text
    .arm
    .align 4

    .extern ArtHookDispatchArm32

    .type art_hook_common_arm32, %function
art_hook_common_arm32:
    push {r0, r1, r2, r3}
    push {r4, lr}
    sub sp, sp, #8
    mov r4, #0
    str r4, [sp, #0]
    str r4, [sp, #4]

    mov r0, r12
    add r1, sp, #16
    add r2, sp, #32
    mov r3, sp
    bl ArtHookDispatchArm32

    ldr r0, [sp, #0]
    ldr r1, [sp, #4]
    add sp, sp, #8
    pop {r4, lr}
    add sp, sp, #16
    bx lr
    .size art_hook_common_arm32, .-art_hook_common_arm32

    .macro ART_HOOK_SLOT id
    .global art_hook_slot_\id
    .hidden art_hook_slot_\id
    .type art_hook_slot_\id, %function
    .align 2
art_hook_slot_\id:
    mov r12, #\id
    b art_hook_common_arm32
    .size art_hook_slot_\id, .-art_hook_slot_\id
    .endm

    ART_HOOK_SLOT 0
    ART_HOOK_SLOT 1
    ART_HOOK_SLOT 2
    ART_HOOK_SLOT 3
    ART_HOOK_SLOT 4
    ART_HOOK_SLOT 5
    ART_HOOK_SLOT 6
    ART_HOOK_SLOT 7
    ART_HOOK_SLOT 8
    ART_HOOK_SLOT 9
    ART_HOOK_SLOT 10
    ART_HOOK_SLOT 11
    ART_HOOK_SLOT 12
    ART_HOOK_SLOT 13
    ART_HOOK_SLOT 14
    ART_HOOK_SLOT 15
    ART_HOOK_SLOT 16
    ART_HOOK_SLOT 17
    ART_HOOK_SLOT 18
    ART_HOOK_SLOT 19
    ART_HOOK_SLOT 20
    ART_HOOK_SLOT 21
    ART_HOOK_SLOT 22
    ART_HOOK_SLOT 23
    ART_HOOK_SLOT 24
    ART_HOOK_SLOT 25
    ART_HOOK_SLOT 26
    ART_HOOK_SLOT 27
    ART_HOOK_SLOT 28
    ART_HOOK_SLOT 29
    ART_HOOK_SLOT 30
    ART_HOOK_SLOT 31
    ART_HOOK_SLOT 32
    ART_HOOK_SLOT 33
    ART_HOOK_SLOT 34
    ART_HOOK_SLOT 35
    ART_HOOK_SLOT 36
    ART_HOOK_SLOT 37
    ART_HOOK_SLOT 38
    ART_HOOK_SLOT 39
    ART_HOOK_SLOT 40
    ART_HOOK_SLOT 41
    ART_HOOK_SLOT 42
    ART_HOOK_SLOT 43
    ART_HOOK_SLOT 44
    ART_HOOK_SLOT 45
    ART_HOOK_SLOT 46
    ART_HOOK_SLOT 47
    ART_HOOK_SLOT 48
    ART_HOOK_SLOT 49
    ART_HOOK_SLOT 50
    ART_HOOK_SLOT 51
    ART_HOOK_SLOT 52
    ART_HOOK_SLOT 53
    ART_HOOK_SLOT 54
    ART_HOOK_SLOT 55
    ART_HOOK_SLOT 56
    ART_HOOK_SLOT 57
    ART_HOOK_SLOT 58
    ART_HOOK_SLOT 59
    ART_HOOK_SLOT 60
    ART_HOOK_SLOT 61
    ART_HOOK_SLOT 62
    ART_HOOK_SLOT 63
